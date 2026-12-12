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
        // 启动后的自动重连静默期（毫秒）：避免刚连上就被网络回调触发一次"假重连"
        private const val AUTO_RECONNECT_GUARD_MS = 15_000L

        const val EXTRA_ACTION = "gnb_action"
        const val EXTRA_MODE = "gnb_mode"
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_RECONNECT = "reconnect"
        const val ACTION_STATUS = "status"

        @Volatile
        var connectedSinceMs: Long = 0L

        @Volatile
        var currentVirtualIp: String = ""

        @Volatile
        var currentNodeId: String = ""

        @Volatile
        var isReconnecting: Boolean = false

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

        fun resolveEffectiveConfDir(context: Context): File {
            val state = runCatching { MynetAgentNative.getState() }.getOrNull()
            val agentConf = state?.confDir?.takeIf { it.isNotBlank() }?.let { File(it) }
            if (agentConf != null && File(agentConf, "node.conf").isFile) {
                return agentConf
            }
            return getConfDir(context)
        }
    }

    private val lifecycleLock = Any()
    private var tunInterface: ParcelFileDescriptor? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var lastStartAtMs: Long = 0L
    @Volatile
    private var activeNetwork: Network? = null
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var statusTask: ScheduledFuture<*>? = null
    private var reconnectTask: ScheduledFuture<*>? = null
    private var preserveErrorStatus = false
    @Volatile
    private var activeMode: GnbRouteMode = GnbRouteMode.RULE

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.getStringExtra(EXTRA_ACTION) ?: ACTION_START
        return when (action) {
            ACTION_START -> {
                val modeOverride = GnbRouteMode.fromString(intent?.getStringExtra(EXTRA_MODE))
                if (startGnb(modeOverride)) START_STICKY else START_NOT_STICKY
            }
            ACTION_RECONNECT -> {
                val modeOverride = GnbRouteMode.fromString(intent?.getStringExtra(EXTRA_MODE)) ?: activeMode
                if (restartGnbInPlace(modeOverride, "手动重连")) START_STICKY else START_NOT_STICKY
            }
            ACTION_STOP -> {
                preserveErrorStatus = false
                stopGnb()
                START_NOT_STICKY
            }
            ACTION_STATUS -> {
                val summary = formatStatus(GnbNative.nativeGetStatusSummary())
                writeStatus(summary)
                Log.i(TAG, "STATUS: $summary")
                if (GnbNative.nativeIsRunning()) START_STICKY else START_NOT_STICKY
            }
            else -> START_NOT_STICKY
        }
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked by system")
        preserveErrorStatus = false
        stopGnb()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopGnb()
        scheduler.shutdownNow()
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

    private fun restartGnbInPlace(modeOverride: GnbRouteMode?, reason: String): Boolean = synchronized(lifecycleLock) {
        Log.i(TAG, "Reconnecting GNB in-place ($reason)...")
        isReconnecting = true
        startForegroundWithNotification("网络变化，正在重连...")
        statusTask?.cancel(false)
        statusTask = null

        if (GnbNative.nativeIsRunning()) {
            GnbNative.nativeStop()
        }
        GnbNative.attachVpnService(null)
        tunInterface?.let { runCatching { it.close() } }
        tunInterface = null

        val ok = establishTunnelLocked(modeOverride)
        isReconnecting = false
        return ok
    }

    private fun establishTunnelLocked(modeOverride: GnbRouteMode?): Boolean {
        runCatching { MynetAgentNative.ensureStarted(this) }
        val confDir = resolveEffectiveConfDir(this)
        val runDir = getRunDir(this)

        val spec = try {
            GnbConfigParser.parseAndValidate(confDir, modeOverride)
        } catch (e: Exception) {
            val msg = "CONFIG_ERROR: ${e.message}"
            Log.e(TAG, msg, e)
            preserveErrorStatus = true
            writeStatus(msg)
            connectedSinceMs = 0L
            currentVirtualIp = ""
            MyNetTileService.requestRefresh(this)
            stopForegroundCompat()
            stopSelf()
            return false
        }

        activeMode = spec.routeMode
        val modeCn = if (spec.routeMode == GnbRouteMode.RULE) "智能分流" else "全局模式"
        updateNotification("正在连接 · $modeCn (${spec.localIpv4})")

        val builder = Builder()
            .setSession("MyNet-${spec.nodeId}-${spec.routeMode.wireValue}")
            .setMtu(spec.mtu)
            .addAddress(spec.localIpv4, spec.ipv4PrefixLength)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        // Align with WireGuard Android: allow both AF_INET and AF_INET6 dual-stack sockets
        // even when only IPv4 routes are installed (prevents apps using IPv6 dual-stack sockets from failing).
        builder.allowFamily(OsConstants.AF_INET)
        builder.allowFamily(OsConstants.AF_INET6)

        if (spec.enableIpv6Route) {
            builder.addAddress(spec.localIpv6, 96)
            builder.addRoute("64:ff9b::", 96)
        }

        when (spec.routeMode) {
            GnbRouteMode.RULE -> {
                for (route in spec.routes) {
                    builder.addRoute(route.network, route.prefixLength)
                }
            }
            GnbRouteMode.GLOBAL -> {
                builder.addRoute("0.0.0.0", 0)
                if (!spec.hasDefaultGatewayInRouteConf) {
                    Log.w(TAG, "GLOBAL mode enabled without 0.0.0.0/0 gateway peer in route.conf")
                }
            }
        }

        for (dns in spec.dnsServers) {
            runCatching { builder.addDnsServer(dns) }
                .onFailure { Log.w(TAG, "addDnsServer($dns) failed: ${it.message}") }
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

        val pfd = builder.establish()
        if (pfd == null) {
            val msg = "TUN_ERROR: VPN 授权未完成或系统拒绝建立隧道"
            Log.e(TAG, msg)
            preserveErrorStatus = true
            writeStatus(msg)
            connectedSinceMs = 0L
            currentVirtualIp = ""
            MyNetTileService.requestRefresh(this)
            stopForegroundCompat()
            stopSelf()
            return false
        }

        tunInterface = pfd
        GnbNative.attachVpnService(this)

        val rc = GnbNative.nativeStart(confDir.absolutePath, runDir.absolutePath, pfd.fd)
        if (rc != 0) {
            val msg = "NATIVE_START_ERROR: rc=$rc"
            Log.e(TAG, msg)
            preserveErrorStatus = true
            writeStatus(msg)
            GnbNative.attachVpnService(null)
            runCatching { pfd.close() }
            tunInterface = null
            connectedSinceMs = 0L
            currentVirtualIp = ""
            MyNetTileService.requestRefresh(this)
            stopForegroundCompat()
            stopSelf()
            return false
        }

        if (connectedSinceMs == 0L) {
            connectedSinceMs = System.currentTimeMillis()
        }
        currentVirtualIp = spec.localIpv4
        currentNodeId = spec.nodeId.toString()
        lastStartAtMs = SystemClock.elapsedRealtime()

        runCatching { setUnderlyingNetworks(null) }
        writeStatus(formatStatus(GnbNative.nativeGetStatusSummary()))
        if (networkCallback == null) {
            registerNetworkMonitor()
        }
        startStatusReporter()
        updateNotification("已连接 · ${spec.localIpv4} · $modeCn")
        MyNetTileService.requestRefresh(this)
        Log.i(TAG, "MyNet started: mode=${spec.routeMode.wireValue} node=${spec.nodeId} ip=${spec.localIpv4}/${spec.ipv4PrefixLength} mtu=${spec.mtu} routes=${spec.routes.size}")
        return true
    }

    private fun stopGnb() = synchronized(lifecycleLock) {
        reconnectTask?.cancel(false)
        reconnectTask = null
        statusTask?.cancel(false)
        statusTask = null
        unregisterNetworkMonitor()

        if (GnbNative.nativeIsRunning()) {
            GnbNative.nativeStop()
        }
        GnbNative.attachVpnService(null)

        tunInterface?.let {
            runCatching { it.close() }
        }
        tunInterface = null

        connectedSinceMs = 0L
        currentVirtualIp = ""
        isReconnecting = false

        runCatching { MynetAgentNative.nativeUpdateVpnStats(false, "", 0, 0, 0L, 0L) }
        if (!preserveErrorStatus) {
            writeStatus("STOPPED")
        }
        MyNetTileService.requestRefresh(this)
        stopForegroundCompat()
        stopSelf()
        Log.i(TAG, "MyNet stopped")
    }

    private fun registerNetworkMonitor() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = cm.getNetworkCapabilities(network)
                if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    return
                }
                val prev = activeNetwork
                activeNetwork = network
                Log.i(TAG, "Physical network available: $network (prev=$prev)")
                runCatching { setUnderlyingNetworks(null) }

                // Wi-Fi <-> 5G handoff: debounce 1.5s then rebind GNB UDP sockets cleanly
                if (prev != null && prev != network && GnbNative.nativeIsRunning()) {
                    scheduleAutoReconnect("物理网络切换 ($prev -> $network)")
                }
            }

            override fun onLost(network: Network) {
                if (activeNetwork == network) {
                    activeNetwork = null
                }
                Log.w(TAG, "Physical network lost: $network")
                runCatching { setUnderlyingNetworks(null) }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(request, cb) }
    }

    private fun scheduleAutoReconnect(reason: String) {
        // 刚连上就自动重连没有意义：启动后 15s 内的网络回调一律忽略。
        // 否则表现就是「显示已连接 → 立刻又重连一次」，用户会以为第一次没连上。
        if (lastStartAtMs > 0L && SystemClock.elapsedRealtime() - lastStartAtMs < AUTO_RECONNECT_GUARD_MS) {
            Log.i(TAG, "Ignoring auto reconnect $AUTO_RECONNECT_GUARD_MS ms after start ($reason)")
            return
        }
        reconnectTask?.cancel(false)
        reconnectTask = scheduler.schedule({
            if (GnbNative.nativeIsRunning() && activeNetwork != null) {
                restartGnbInPlace(activeMode, reason)
            }
        }, 1500, TimeUnit.MILLISECONDS)
    }

    private fun unregisterNetworkMonitor() {
        val cb = networkCallback ?: return
        networkCallback = null
        activeNetwork = null
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun startStatusReporter() {
        statusTask?.cancel(false)
        statusTask = scheduler.scheduleWithFixedDelay({
            val raw = GnbNative.nativeGetStatusSummary()
            pushStatsToAgent(raw)
            val summary = formatStatus(raw)
            writeStatus(summary)
        }, 1, 2, TimeUnit.SECONDS)
    }

    private fun pushStatsToAgent(raw: String) {
        if (!raw.startsWith("RUNNING")) {
            runCatching { MynetAgentNative.nativeUpdateVpnStats(false, "", 0, 0, 0L, 0L) }
            return
        }
        val ip = Regex("ip=([0-9.]+)").find(raw)?.groupValues?.getOrNull(1) ?: ""
        if (ip.isNotBlank()) currentVirtualIp = ip
        val peersMatch = Regex("peers=(\\d+)/(\\d+)").find(raw)
        val peersOnline = peersMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val peersTotal = peersMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
        val rx = Regex("rx=(\\d+)B").find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val tx = Regex("tx=(\\d+)B").find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        runCatching { MynetAgentNative.nativeUpdateVpnStats(true, ip, peersOnline, peersTotal, rx, tx) }
    }

    private fun formatStatus(nativeSummary: String): String {
        return if (nativeSummary.startsWith("RUNNING")) {
            "RUNNING [${activeMode.wireValue.uppercase()}]" + nativeSummary.removePrefix("RUNNING")
        } else {
            nativeSummary
        }
    }

    private fun writeStatus(text: String) {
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
