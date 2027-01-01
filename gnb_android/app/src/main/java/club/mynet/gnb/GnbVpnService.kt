package club.mynet.gnb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class GnbVpnService : VpnService() {

    companion object {
        private const val TAG = "GnbVpn"
        private const val CHANNEL_ID = "gnb_vpn_channel"
        private const val NOTIF_ID = 1001
        // 启动后的自动重连静默期（毫秒）：避免刚连上就被注册回调的初始事件触发"假重连"
        private const val AUTO_RECONNECT_GUARD_MS = 3_000L
        private const val MAX_AUTO_RECONNECT_ATTEMPTS = 3
        private const val STATUS_INTERVAL_FG_MS = 2_000L
        private const val STATUS_INTERVAL_BG_MS = 10_000L

        private val REGEX_IP = Regex("ip=([0-9.]+)")
        private val REGEX_PEERS = Regex("peers=(\\d+)/(\\d+)")
        private val REGEX_RX = Regex("rx=(\\d+)B")
        private val REGEX_TX = Regex("tx=(\\d+)B")

        const val EXTRA_ACTION = "gnb_action"
        const val EXTRA_MODE = "gnb_mode"
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_RECONNECT = "reconnect"
        @Volatile private var utcFailureNode = ""
        fun utcFailed(node: String) = node.isNotEmpty() && utcFailureNode == node

        const val ACTION_STATUS = "status"

        @Volatile
        var connectedSinceMs: Long = 0L

        @Volatile
        var currentVirtualIp: String = ""

        @Volatile
        var currentNodeId: String = ""

        @Volatile
        var isReconnecting: Boolean = false

        @Volatile
        var lastStatusSummary: String = "STOPPED"

        @Volatile
        var isUiForeground: Boolean = false

        // Native GNB is process-wide. Finish old service cleanup before a new instance starts.
        private val vpnExec = Executors.newSingleThreadExecutor()
        private val pending = java.util.concurrent.atomic.AtomicInteger()
        @Volatile private var latestAction = ""
        val pendingAction: String get() = if (pending.get() > 0) latestAction else ""

        fun getConfDir(context: Context): File {
            val base = context.getExternalFilesDir(null) ?: context.filesDir
            return File(base, "conf").apply { mkdirs() }
        }

        fun getRunDir(context: Context): File {
            return File(context.filesDir, "run").apply { mkdirs() }
        }

        fun getStatusFile(context: Context): File {
            return File(getRunDir(context), "status.txt")
        }

        fun resolveEffectiveConfDir(
            context: Context,
            state: AgentState? = runCatching { MynetAgentNative.getState() }.getOrNull()
        ): File {
            val agentConf = state?.confDir?.takeIf { it.isNotBlank() }?.let { File(it) }
            if (agentConf != null && File(agentConf, "node.conf").isFile) {
                return agentConf
            }
            return getConfDir(context)
        }
    }

    private var controlGeneration = 0L
    private val lifecycleLock = Any()
    @Volatile private var tunInterface: ParcelFileDescriptor? = null
    private data class TunnelProfile(
        val directory: File, val spec: GnbTunSpec, val region: String,
        val exclusions: List<Pair<java.net.InetAddress, Int>>
    )
    private var attachedProfile: TunnelProfile? = null
    @Volatile private var pollEpoch = 0L
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val availableNetworks = LinkedHashSet<Network>()
    private var networkWasLost = false
    @Volatile
    private var lastStartAtMs: Long = 0L
    @Volatile
    private var activeNetwork: Network? = null
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    // Only accessed on vpnExec. A late stop must never consume a newer start.
    private var commandId = 0
    @Volatile private var destroyed = false
    @Volatile private var userStopped = false
    private var autoReconnectAttempts = 0
    private var lastWrittenStatus = ""
    private var statusTask: ScheduledFuture<*>? = null
    private var reconnectTask: ScheduledFuture<*>? = null
    private var preserveErrorStatus = false
    @Volatile
    private var activeMode: GnbRouteMode = GnbRouteMode.RULE

    private fun enqueue(action: String, id: Int, work: () -> Unit) {
        val requested = SystemClock.elapsedRealtime()
        latestAction = action
        pending.incrementAndGet()
        Log.i(TAG, "queued $action id=$id")
        vpnExec.execute {
            try {
                if (destroyed) return@execute
                if (id != 0) commandId = id
                work()
            } catch (e: Exception) {
                Log.e(TAG, "VPN action failed id=$id: ${e.javaClass.simpleName}")
                preserveErrorStatus = true
                runCatching { writeStatus("VPN_ERROR: ${e.javaClass.simpleName}") }
                stopGnb()
            } finally {
                pending.decrementAndGet()
                Log.i(TAG, "finished $action id=$id in ${SystemClock.elapsedRealtime() - requested}ms")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.getStringExtra(EXTRA_ACTION) ?: ACTION_START
        return when (action) {
            ACTION_START -> {
                val modeOverride = GnbRouteMode.fromString(intent?.getStringExtra(EXTRA_MODE))
                userStopped = false
                startForegroundWithNotification("正在建立加密隧道...")
                enqueue(action, startId) {
                    autoReconnectAttempts = 0
                    startGnb(modeOverride)
                }
                START_STICKY
            }
            ACTION_RECONNECT -> {
                val modeOverride = GnbRouteMode.fromString(intent?.getStringExtra(EXTRA_MODE)) ?: activeMode
                userStopped = false
                startForegroundWithNotification("正在重连...")
                enqueue(action, startId) {
                    autoReconnectAttempts = 0
                    restartGnbInPlace(modeOverride, "手动重连", reuse = false)
                }
                START_STICKY
            }
            ACTION_STOP -> {
                userStopped = true
                GnbNative.nativeStopEpoch(true)
                reconnectTask?.cancel(false)
                enqueue(action, startId) { preserveErrorStatus = false; stopGnb() }
                START_NOT_STICKY
            }
            ACTION_STATUS -> {
                vpnExec.execute {
                    val summary = formatStatus(GnbNative.nativeGetStatusSummary())
                    writeStatus(summary)
                    Log.i(TAG, "STATUS: $summary")
                }
                if (GnbNative.nativeIsRunning()) START_STICKY else START_NOT_STICKY
            }
            else -> START_NOT_STICKY
        }
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked by system")
        userStopped = true
        GnbNative.nativeStopEpoch(true)
        reconnectTask?.cancel(false)
        enqueue(ACTION_STOP, 0) { preserveErrorStatus = false; stopGnb() }
    }

    override fun onDestroy() {
        destroyed = true
        userStopped = true
        GnbNative.nativeStopEpoch(true)
        reconnectTask?.cancel(false)
        statusTask?.cancel(false)
        vpnExec.execute {
            try {
                if (tunInterface != null || networkCallback != null || GnbNative.nativeIsRunning()) {
                    stopGnb()
                }
            } finally {
                scheduler.shutdownNow()
            }
        }
        super.onDestroy()
    }

    private fun startGnb(modeOverride: GnbRouteMode?): Boolean = synchronized(lifecycleLock) {
        if (GnbNative.nativeIsRunning()) {
            Log.i(TAG, "GNB already running")
            return true
        }
        preserveErrorStatus = false

        // Always enter foreground immediately to satisfy startForegroundService() contract on Android 8+
        startForegroundWithNotification("正在建立加密隧道...")

        return establishTunnelLocked(modeOverride)
    }

    private fun restartGnbInPlace(modeOverride: GnbRouteMode?, reason: String, reuse: Boolean = true): Boolean = synchronized(lifecycleLock) {
        Log.i(TAG, "Reconnecting GNB in-place ($reason)...")
        reconnectTask?.cancel(false)
        reconnectTask = null
        isReconnecting = true
        startForegroundWithNotification("网络变化，正在重连...")
        ++pollEpoch
        statusTask?.cancel(false)
        statusTask = null

        try {
            // The Android driver borrows the service-owned descriptor. Stop
            // and join all workers without detaching it during a handoff.
            if (reuse && tunInterface != null) GnbNative.nativeStop(-1) else releaseTunnel()
            establishTunnelLocked(modeOverride)
        } finally {
            isReconnecting = false
        }
    }

    private fun establishTunnelLocked(modeOverride: GnbRouteMode?): Boolean {
        val epoch = GnbNative.nativeStopEpoch(false)
        if (userStopped || destroyed) return false
        val totalStart = SystemClock.elapsedRealtime()
        runCatching { MynetAgentNative.ensureStarted(this) }
        val control = runCatching { MynetAgentNative.getState() }.getOrNull()
        val confDir = resolveEffectiveConfDir(this, control)
        val runDir = File(getRunDir(this), "nodes/" + java.util.UUID.nameUUIDFromBytes(confDir.absolutePath.toByteArray())).apply { mkdirs() }

        val parseStart = SystemClock.elapsedRealtime()
        val spec = try {
            GnbConfigParser.parseAndValidate(confDir, modeOverride)
        } catch (e: Exception) {
            val msg = "CONFIG_ERROR: ${e.message}"
            Log.e(TAG, msg, e)
            preserveErrorStatus = true
            writeStatus(msg)
            stopGnb()
            return false
        }
        val parseMs = SystemClock.elapsedRealtime() - parseStart

        activeMode = spec.routeMode
        val modeCn = when (spec.routeMode) {
            GnbRouteMode.RULE -> "仅内网"
            GnbRouteMode.BYPASS_LAN -> "智能分流"
            GnbRouteMode.GLOBAL -> "全局模式"
        }
        updateNotification("正在连接 · $modeCn (${spec.localIpv4})")

        val builder = Builder()
            .setSession("MyNet-${spec.nodeId}-${spec.routeMode.wireValue}")
            .setMtu(spec.mtu)
            .addAddress(spec.localIpv4, spec.ipv4PrefixLength)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        // In RULE mode (overlay only) or when IPv6 route is explicitly enabled, allow AF_INET6.
        // In BYPASS_LAN / GLOBAL IPv4-only proxy modes, do NOT call allowFamily(AF_INET6),
        // otherwise Android leaks IPv6 traffic (e.g. Google/Play Store AAAA) directly out wlan0/wwan.
        builder.allowFamily(OsConstants.AF_INET)
        if (spec.enableIpv6Route || spec.routeMode == GnbRouteMode.RULE) {
            builder.allowFamily(OsConstants.AF_INET6)
        }

        if (spec.enableIpv6Route) {
            builder.addAddress(spec.localIpv6, 96)
            builder.addRoute("64:ff9b::", 96)
        }

        val region = if (spec.routeMode == GnbRouteMode.BYPASS_LAN) SplitRoutingHelper.detectRegion(this) else ""
        var exclusions: List<Pair<java.net.InetAddress, Int>> = emptyList()
        when (spec.routeMode) {
            GnbRouteMode.RULE -> {
                for (route in spec.routes) {
                    builder.addRoute(route.network, route.prefixLength)
                }
            }
            GnbRouteMode.BYPASS_LAN -> {
                builder.addRoute("0.0.0.0", 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    // 1. 排除所有内网与保留段（不含 127.0.0.0/8，Android 禁止对 loopback 调 excludeRoute）
                    val lanCidrs = listOf(
                        "10.0.0.0" to 8,
                        "172.16.0.0" to 12,
                        "192.168.0.0" to 16,
                        "100.64.0.0" to 10,
                        "169.254.0.0" to 16,
                        "224.0.0.0" to 4,
                        "255.255.255.255" to 32
                    )
                    var lanExcluded = 0
                    for ((net, prefix) in lanCidrs) {
                        val addr = SplitRoutingHelper.parseIpv4Address(net) ?: continue
                        runCatching {
                            builder.excludeRoute(android.net.IpPrefix(addr, prefix))
                            lanExcluded++
                        }.onFailure {
                            Log.w(TAG, "excludeRoute($net/$prefix) failed: ${it.message}")
                        }
                    }
                    // 2. 按所在区域排除国内（domestic -> chinaip.txt，international -> interip.txt）
                    exclusions = SplitRoutingHelper.loadBypassCidrs(this, region)
                    var geoExcluded = 0
                    for ((addr, prefix) in exclusions) {
                        runCatching {
                            builder.excludeRoute(android.net.IpPrefix(addr, prefix))
                            geoExcluded++
                        }
                    }
                    // 3. 逐行添加 route.conf 中的组网内网地址段（最长前缀匹配优先走 tun0）
                    for (route in spec.routes) {
                        builder.addRoute(route.network, route.prefixLength)
                    }
                    // 4. 虚拟智能 DNS (198.18.0.53/32) + 海外干净 DNS (/32) 均走 tun0
                    val virtualDnsAddr = SplitRoutingHelper.parseIpv4Address("198.18.0.53")
                    if (virtualDnsAddr != null) {
                        runCatching { builder.addRoute(virtualDnsAddr, 32) }
                    }
                    for (dns in spec.dnsServers) {
                        val dnsAddr = SplitRoutingHelper.parseIpv4Address(dns) ?: continue
                        runCatching {
                            builder.addRoute(dnsAddr, 32)
                        }.onFailure {
                            Log.w(TAG, "addRoute($dns/32) failed: ${it.message}")
                        }
                    }
                    Log.i(TAG, "BYPASS_LAN applied: region=$region, lanExcluded=$lanExcluded, geoExcluded=$geoExcluded, overlayRoutes=${spec.routes.size}, smartDns=198.18.0.53")
                } else {
                    Log.w(TAG, "BYPASS_LAN on API ${Build.VERSION.SDK_INT}: excludeRoute requires API 33+, falling back to 0.0.0.0/0")
                }
                if (!spec.hasDefaultGatewayInRouteConf && !spec.hasProxyExitInProxyConf) {
                    Log.w(TAG, "BYPASS_LAN mode enabled without 0.0.0.0/0 gateway or proxy.conf exit")
                }
            }
            GnbRouteMode.GLOBAL -> {
                builder.addRoute("0.0.0.0", 0)
                if (!spec.hasDefaultGatewayInRouteConf && !spec.hasProxyExitInProxyConf) {
                    Log.w(TAG, "GLOBAL mode enabled without 0.0.0.0/0 gateway or proxy.conf exit")
                }
            }
        }

        val overseasDns = spec.dnsServers.filter { GnbConfigParser.isValidIpv4(it) }.distinct().take(2).joinToString(",").ifEmpty { "1.1.1.1" }
        val useSmartDns = (spec.routeMode == GnbRouteMode.BYPASS_LAN)
        if (useSmartDns) {
            val pdnsMode = runCatching {
                android.provider.Settings.Global.getString(contentResolver, "private_dns_mode")
            }.getOrNull()
            if (pdnsMode == "hostname") {
                val pdnsHost = runCatching {
                    android.provider.Settings.Global.getString(contentResolver, "private_dns_specifier")
                }.getOrNull().orEmpty()
                Log.w(TAG, "System Private DNS strict mode active ($pdnsHost); Android netd DoT may bypass virtual smart DNS 198.18.0.53")
            }
            runCatching { builder.addDnsServer("198.18.0.53") }
                .onFailure { Log.w(TAG, "addDnsServer(198.18.0.53) failed: ${it.message}") }
        } else {
            for (dns in spec.dnsServers) {
                runCatching { builder.addDnsServer(dns) }
                    .onFailure { Log.w(TAG, "addDnsServer($dns) failed: ${it.message}") }
            }
        }

        if (spec.allowedApps.isNotEmpty()) {
            for (pkg in spec.allowedApps) {
                if (pkg == packageName) continue
                runCatching { builder.addAllowedApplication(pkg) }
                    .onFailure { Log.w(TAG, "addAllowedApplication($pkg) failed: ${it.message}") }
            }
        } else {
            val excluded = linkedSetOf(packageName).apply { addAll(spec.disallowedApps) }
            for (pkg in excluded) {
                runCatching { builder.addDisallowedApplication(pkg) }
                    .onFailure { Log.w(TAG, "addDisallowedApplication($pkg) failed: ${it.message}") }
            }
        }

        val tunStart = SystemClock.elapsedRealtime()
        val profile = TunnelProfile(confDir, spec, region, exclusions)
        val previous = tunInterface
        val reuse = previous != null && attachedProfile == profile && previous.fileDescriptor.valid()
        val pfd = if (reuse) previous else builder.establish()
        val tunMs = SystemClock.elapsedRealtime() - tunStart
        if (pfd == null) {
            val msg = "TUN_ERROR: VPN 授权未完成或系统拒绝建立隧道"
            Log.e(TAG, msg)
            preserveErrorStatus = true
            writeStatus(msg)
            stopGnb()
            return false
        }

        if (previous != null && previous !== pfd) runCatching { previous.close() }
        attachedProfile = profile
        tunInterface = pfd
        Log.i(TAG, "TUN reused=$reuse")
        if (networkCallback == null) registerNetworkMonitor()
        runCatching { setUnderlyingNetworks(activeNetwork?.let { arrayOf(it) }) }
        GnbNative.attachVpnService(this)
        GnbNative.nativeSetSmartDns(useSmartDns, overseasDns)

        val nativeStartBegin = SystemClock.elapsedRealtime()
        val rc = GnbNative.nativeStart(confDir.absolutePath, runDir.absolutePath, pfd.fd, epoch, spec.routeMode != GnbRouteMode.RULE)
        utcFailureNode = if (rc == -6 && !userStopped && !destroyed) spec.nodeId.toString() else ""
        val nativeStartMs = SystemClock.elapsedRealtime() - nativeStartBegin
        if (rc != 0) {
            val msg = "NATIVE_START_ERROR: rc=$rc"
            Log.e(TAG, msg)
            preserveErrorStatus = true
            writeStatus(msg)
            stopGnb()
            return false
        }

        if (connectedSinceMs == 0L) {
            connectedSinceMs = System.currentTimeMillis()
        }
        currentVirtualIp = spec.localIpv4
        currentNodeId = spec.nodeId.toString()
        controlGeneration = control?.takeIf { it.nodeId == currentNodeId && it.confDir == confDir.absolutePath }?.generation ?: 0L
        lastStartAtMs = SystemClock.elapsedRealtime()
        autoReconnectAttempts = 0

        val summary = GnbNative.nativeGetStatusSummary()
        if (isReconnecting && summary.startsWith("RUNNING")) {
            pushStatsToAgent(summary, controlGeneration)
            runCatching { MynetAgentNative.nativeNetworkRebound(controlGeneration) }
        }
        writeStatus(formatStatus(summary))
        startStatusReporter()
        updateNotification("已连接 · ${spec.localIpv4} · $modeCn")
        MyNetTileService.requestRefresh(this)
        val totalMs = SystemClock.elapsedRealtime() - totalStart
        Log.i(TAG, "MyNet started: mode=${spec.routeMode.wireValue} node=${spec.nodeId} ip=${spec.localIpv4}/${spec.ipv4PrefixLength} mtu=${spec.mtu} routes=${spec.routes.size} timing(parse=${parseMs}ms tun=${tunMs}ms native=${nativeStartMs}ms total=${totalMs}ms)")
        return true
    }

    private fun releaseTunnel() {
        val stopBegin = SystemClock.elapsedRealtime()
        val pfd = tunInterface
        tunInterface = null
        attachedProfile = null
        try {
            GnbNative.nativeStop(pfd?.detachFd() ?: -1)
        } finally {
            GnbNative.attachVpnService(null)
            runCatching { pfd?.close() }
        }
        Log.i(TAG, "releaseTunnel done in ${SystemClock.elapsedRealtime() - stopBegin}ms")
    }

    private fun stopGnb() = synchronized(lifecycleLock) {
        val stopBegin = SystemClock.elapsedRealtime()
        reconnectTask?.cancel(false)
        reconnectTask = null
        statusTask?.cancel(false)
        statusTask = null
        unregisterNetworkMonitor()

        releaseTunnel()

        connectedSinceMs = 0L
        currentVirtualIp = ""
        currentNodeId = ""
        isReconnecting = false

        runCatching { MynetAgentNative.nativeUpdateVpnStats(controlGeneration, false, "", 0, 0, 0L, 0L) }
        if (!preserveErrorStatus) {
            writeStatus("STOPPED")
        }
        MyNetTileService.requestRefresh(this)
        if (!destroyed && stopSelfResult(commandId)) stopForegroundCompat()
        Log.i(TAG, "MyNet stopped in ${SystemClock.elapsedRealtime() - stopBegin}ms")
    }

    // Only the currently selected infrastructure Wi-Fi network can supply LAN evidence.
    // Never accept VPN, cellular, USB, P2P/Wi-Fi Direct, hotspot or virtual interfaces.
    private fun isDisallowedWifiInterface(name: String): Boolean {
        val n = name.lowercase()
        return n.isBlank() ||
            n == "lo" ||
            n.startsWith("p2p-") ||
            n.startsWith("ap") ||
            n.startsWith("swlan") ||
            n.startsWith("softap") ||
            n.startsWith("tun") ||
            n.startsWith("tap") ||
            n.startsWith("ppp") ||
            n.startsWith("rmnet") ||
            n.startsWith("wwan") ||
            n.startsWith("ccmni") ||
            n.startsWith("ncm") ||
            n.startsWith("rndis") ||
            n.startsWith("usb") ||
            n.startsWith("dummy")
    }

    internal data class WifiDisplayInfo(val localV4: Int, val gatewayV4: Int, val ifName: String, val networkHandle: Long)

    internal fun wifiDisplayPath(): WifiDisplayInfo? {
        val network = activeNetwork ?: return null
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) return null
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val wifiInfo = caps.transportInfo as? android.net.wifi.WifiInfo
            if (wifiInfo != null) {
                when (wifiInfo.supplicantState) {
                    android.net.wifi.SupplicantState.UNINITIALIZED,
                    android.net.wifi.SupplicantState.DISCONNECTED,
                    android.net.wifi.SupplicantState.INVALID,
                    android.net.wifi.SupplicantState.INTERFACE_DISABLED,
                    android.net.wifi.SupplicantState.INACTIVE,
                    android.net.wifi.SupplicantState.SCANNING -> return null
                    else -> Unit
                }
            }
        }
        val link = cm.getLinkProperties(network) ?: return null
        val ifName = link.interfaceName ?: return null
        if (isDisallowedWifiInterface(ifName)) return null
        val local = link.linkAddresses.map { it.address }.filterIsInstance<java.net.Inet4Address>().singleOrNull()
            ?: return null
        if (local.isLoopbackAddress || local.isLinkLocalAddress || local.isAnyLocalAddress) return null
        val gateway = link.routes.filter { it.isDefaultRoute }
            .mapNotNull { it.gateway as? java.net.Inet4Address }
            .filterNot { it.isAnyLocalAddress || it.isLoopbackAddress }
            .distinct().singleOrNull() ?: return null
        if (local == gateway) return null
        if (network != activeNetwork) return null
        return WifiDisplayInfo(
            java.nio.ByteBuffer.wrap(local.address).int,
            java.nio.ByteBuffer.wrap(gateway.address).int,
            ifName, network.networkHandle
        )
    }

    // protect() excludes the tunnel but does not select the new bearer.
    // Only bind transport sockets, never the process or unrelated apps.
    internal fun bindTransport(fd: Int) {
        val network = activeNetwork ?: return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val caps = cm.getNetworkCapabilities(network) ?: return
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return
        try {
            ParcelFileDescriptor.fromFd(fd).use { network.bindSocket(it.fileDescriptor) }
            Log.i(TAG, "GNB socket bound to physical network $network")
        } catch (e: java.io.IOException) {
            Log.w(TAG, "Physical network changed during bind, retaining protected socket", e)
        }
    }

    private fun registerNetworkMonitor() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        availableNetworks.clear()
        networkWasLost = false
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        fun path(network: Network): PhysicalPath? {
            val caps = cm.getNetworkCapabilities(network) ?: return null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
            return PhysicalPath(
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            )
        }
        @Suppress("DEPRECATION")
        val initial = cm.allNetworks.filter { path(it) != null }
        availableNetworks.addAll(initial)
        activeNetwork = preferredNetwork(initial, cm.activeNetwork, ::path)

        fun reselect() {
            val prev = activeNetwork
            val next = preferredNetwork(availableNetworks, prev, ::path)
            if (prev == next) return
            activeNetwork = next
            refreshLanContext()
            val wasLost = networkWasLost
            networkWasLost = next == null
            runCatching { setUnderlyingNetworks(next?.let { arrayOf(it) }) }
            Log.i(TAG, "Physical network changed: $prev -> $next")
            if (next == null) {
                reconnectTask?.cancel(false)
                reconnectTask = null
            } else if ((wasLost || prev != null) && GnbNative.nativeIsRunning()) {
                scheduleAutoReconnect("物理网络切换 ($prev -> $next)")
            }
        }
        val cellular = CellularAddresses<Network>()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                vpnExec.execute {
                    if (destroyed || networkCallback !== this || network !in availableNetworks) return@execute
                    if (network == activeNetwork) refreshLanContext()
                    if (cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) != true) return@execute
                    val addresses = properties.linkAddresses.mapNotNull {
                        (it.address as? java.net.Inet4Address)?.hostAddress
                    }.toSet()
                    if (cellular.changed(network, addresses) && activeNetwork == network && GnbNative.nativeIsRunning()) {
                        scheduleAutoReconnect("蜂窝 IPv4 更新 ($network)", leaseChanged = true)
                    }
                }
            }

            override fun onAvailable(network: Network) {
                vpnExec.execute {
                    if (destroyed || networkCallback !== this) return@execute
                    availableNetworks.add(network)
                    reselect()
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                vpnExec.execute {
                    if (destroyed || networkCallback !== this || network !in availableNetworks) return@execute
                    // Re-read the latest snapshot in case validation changed while queued.
                    reselect()
                }
            }

            override fun onLost(network: Network) {
                vpnExec.execute {
                    if (destroyed || networkCallback !== this) return@execute
                    cellular.lost(network)
                    availableNetworks.remove(network)
                    reselect()
                }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(request, cb) }.onFailure { networkCallback = null }
    }

    private fun scheduleAutoReconnect(reason: String, leaseChanged: Boolean = false) {
        if (userStopped || destroyed) return
        // Coalesce real changes during startup instead of losing the final bearer.
        val guardLeft = AUTO_RECONNECT_GUARD_MS - (SystemClock.elapsedRealtime() - lastStartAtMs)
        if (autoReconnectAttempts >= MAX_AUTO_RECONNECT_ATTEMPTS) {
            Log.w(TAG, "Auto reconnect reached max attempts ($MAX_AUTO_RECONNECT_ATTEMPTS), skipping ($reason)")
            return
        }
        reconnectTask?.cancel(false)
        val tunnel = tunInterface ?: return
        val target = activeNetwork ?: return
        val epoch = pollEpoch
        val settled = getSystemService(ConnectivityManager::class.java)?.getNetworkCapabilities(target)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val debounce = when {
            !settled -> 1500L
            leaseChanged -> 300L
            else -> 600L
        }
        val delayMs = maxOf(guardLeft, debounce shl autoReconnectAttempts.coerceAtMost(2))
        Log.i(TAG, "Scheduling auto reconnect #${autoReconnectAttempts + 1} in ${delayMs}ms ($reason)")
        reconnectTask = scheduler.schedule({
            if (!destroyed && !userStopped && activeNetwork != null && GnbNative.nativeIsRunning()) {
                enqueue(ACTION_RECONNECT, 0) {
                    if (!userStopped && epoch == pollEpoch && tunInterface === tunnel && activeNetwork == target && GnbNative.nativeIsRunning()) {
                        autoReconnectAttempts++
                        if (restartGnbInPlace(activeMode, reason)) checkHandoffRecovery(target)
                    }
                }
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    // Only an actual handoff can arm this one-shot check. Never restart a
    // healthy tunnel, a managed UTC transport or an idle session.
    private fun checkHandoffRecovery(target: Network) {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val tunnel = tunInterface ?: return
        val caps = cm.getNetworkCapabilities(target) ?: return
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return
        val epoch = pollEpoch
        val recovery = CellularRecovery(SystemClock.elapsedRealtime())
        for (delay in 2L..40L step 2) {
            scheduler.schedule({
                if (destroyed || userStopped || tunInterface !== tunnel) return@schedule
                enqueue("handoff_check", 0) {
                    if (recovery.finished || userStopped || epoch != pollEpoch || tunInterface !== tunnel || activeNetwork != target ||
                        reconnectTask != null || !GnbNative.nativeIsRunning()) return@enqueue
                    val pending = GnbNative.nativeUnansweredRequests()
                    val empty = delay == 4L && emptyReboundPath(GnbNative.nativeGetStatusSummary())
                    if (delay <= 8L || pending > 0) Log.i(TAG, "handoff t=$delay pending=$pending empty=$empty")
                    val valid = cm.getNetworkCapabilities(target)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                    if (!recovery.sample(SystemClock.elapsedRealtime(), if (valid) pending else 0, empty)) return@enqueue
                    if (GnbNative.nativeUtcState() > GnbNative.UTC_IDLE || GnbNative.nativeUnansweredRequests() < 3) return@enqueue
                    restartGnbInPlace(activeMode, "换网后持续无回包，单次重连")
                }
            }, delay, TimeUnit.SECONDS)
        }
    }

    private fun unregisterNetworkMonitor() {
        val cb = networkCallback ?: return
        networkCallback = null
        activeNetwork = null
        availableNetworks.clear()
        networkWasLost = false
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    // LAN registration must also work with the node list closed.
    private fun refreshLanContext() {
        val path = runCatching { wifiDisplayPath() }.getOrNull()
        GnbNative.nativeLanContext(path?.localV4 ?: 0, path?.gatewayV4 ?: 0, path?.networkHandle ?: 0L)
    }

    private fun startStatusReporter() {
        refreshLanContext()
        statusTask?.cancel(false)
        val tunnel = tunInterface ?: return
        scheduleNextStatusPoll(tunnel, controlGeneration, 1000L, ++pollEpoch, rebound = isReconnecting)
    }

    private fun scheduleNextStatusPoll(tunnel: ParcelFileDescriptor, generation: Long, delayMs: Long, epoch: Long, rebound: Boolean = false) {
        if (destroyed || scheduler.isShutdown) return
        statusTask = scheduler.schedule({
            if (destroyed || pollEpoch != epoch || tunInterface !== tunnel || !GnbNative.nativeIsRunning()) return@schedule
            if (!GnbNative.nativeUtcHealthy()) {
                // Serialize with network callbacks. A failed poll can beat the
                // debounce timer. Retire the old tunnel immediately and only
                // consume a handover already requested for this tunnel.
                enqueue("health_failure", 0) {
                    if (pollEpoch != epoch || tunInterface !== tunnel || userStopped) return@enqueue
                    val handover = activeNetwork != null && reconnectTask?.isCancelled == false
                    Log.w(TAG, "UTC health failed, pending handover=$handover")
                    if (handover) {
                        restartGnbInPlace(activeMode, "网络切换期间承载失效")
                    } else {
                        preserveErrorStatus = true
                        utcFailureNode = currentNodeId
                        writeStatus("UTC_UNAVAILABLE")
                        stopGnb()
                    }
                }
                return@schedule
            }
            runCatching {
                val raw = GnbNative.nativeGetStatusSummary()
                if (epoch != pollEpoch || tunInterface !== tunnel || userStopped) return@schedule
                refreshLanContext()
                pushStatsToAgent(raw, generation)
                // Retry after first traffic if startup status was busy or the
                // five-second Agent heartbeat limiter coalesced a fast rebind.
                if (rebound && !userStopped && tunInterface === tunnel && raw.startsWith("RUNNING")) {
                    MynetAgentNative.nativeNetworkRebound(generation)
                }
                writeStatus(formatStatus(raw))
            }
            val nextDelay = if (isUiForeground) STATUS_INTERVAL_FG_MS else STATUS_INTERVAL_BG_MS
            if (epoch == pollEpoch && tunInterface === tunnel && !userStopped) scheduleNextStatusPoll(tunnel, generation, nextDelay, epoch)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun pushStatsToAgent(raw: String, generation: Long) {
        if (!raw.startsWith("RUNNING")) {
            runCatching { MynetAgentNative.nativeUpdateVpnStats(generation, false, "", 0, 0, 0L, 0L) }
            return
        }
        val ip = REGEX_IP.find(raw)?.groupValues?.getOrNull(1) ?: ""
        if (ip.isNotBlank()) currentVirtualIp = ip
        val peersMatch = REGEX_PEERS.find(raw)
        val peersOnline = peersMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val peersTotal = peersMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
        val rx = REGEX_RX.find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val tx = REGEX_TX.find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        runCatching { MynetAgentNative.nativeUpdateVpnStats(generation, true, ip, peersOnline, peersTotal, rx, tx) }
    }

    private fun formatStatus(nativeSummary: String): String {
        return if (nativeSummary.startsWith("RUNNING")) {
            "RUNNING [${activeMode.wireValue.uppercase()}]" + nativeSummary.removePrefix("RUNNING")
        } else {
            nativeSummary
        }
    }

    private fun writeStatus(text: String) {
        lastStatusSummary = text
        if (text == lastWrittenStatus) return
        lastWrittenStatus = text
        runCatching {
            getStatusFile(this).writeText(text)
        }
    }

    private fun startForegroundWithNotification(content: String) {
        ensureNotificationChannel()
        val notif = buildNotification(content)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(content: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(content))
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "MyNet 组网服务",
                    NotificationManager.IMPORTANCE_LOW
                )
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(content: String): Notification {
        val openPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, GnbVpnService::class.java).apply {
            putExtra(EXTRA_ACTION, ACTION_STOP)
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "断开",
            stopPi
        ).build()

        return builder
            .setContentTitle("MyNet")
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_mynet_status)
            .setContentIntent(openPi)
            .addAction(stopAction)
            .setOngoing(true)
            .build()
    }
}
