package club.mynet.gnb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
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

        const val EXTRA_ACTION = "gnb_action"
        const val EXTRA_MODE = "gnb_mode"
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_STATUS = "status"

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

    private var tunInterface: ParcelFileDescriptor? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var activeNetwork: Network? = null
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var statusTask: ScheduledFuture<*>? = null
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

    private fun startGnb(modeOverride: GnbRouteMode?): Boolean {
        if (GnbNative.nativeIsRunning()) {
            Log.i(TAG, "GNB already running")
            return true
        }
        preserveErrorStatus = false

        // Always enter foreground immediately to satisfy startForegroundService() contract on Android 8+
        startForegroundWithNotification("GNB starting...")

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
            stopForegroundCompat()
            stopSelf()
            return false
        }

        activeMode = spec.routeMode
        updateNotification("GNB [${spec.routeMode.wireValue.uppercase()}] starting (node ${spec.nodeId})...")

        val builder = Builder()
            .setSession("OpenGNB-${spec.nodeId}-${spec.routeMode.wireValue}")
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
                    Log.w(TAG, "GLOBAL mode enabled without 0.0.0.0/0 gateway peer in route.conf; internet traffic requires a GNB default-gateway peer")
                }
            }
        }

        for (dns in spec.dnsServers) {
            runCatching { builder.addDnsServer(dns) }
                .onFailure { Log.w(TAG, "addDnsServer($dns) failed: ${it.message}") }
        }

        // Per-app VPN access control (allowed_apps and disallowed_apps are mutually exclusive)
        if (spec.allowedApps.isNotEmpty()) {
            for (pkg in spec.allowedApps) {
                if (pkg == packageName) continue
                runCatching { builder.addAllowedApplication(pkg) }
                    .onFailure { Log.w(TAG, "addAllowedApplication($pkg) failed: ${it.message}") }
            }
        } else {
            // Secondary loop protection alongside VpnService.protect(fd)
            val excluded = linkedSetOf(packageName).apply { addAll(spec.disallowedApps) }
            for (pkg in excluded) {
                runCatching { builder.addDisallowedApplication(pkg) }
                    .onFailure { Log.w(TAG, "addDisallowedApplication($pkg) failed: ${it.message}") }
            }
        }

        val pfd = builder.establish()
        if (pfd == null) {
            val msg = "TUN_ERROR: VpnService.Builder.establish() returned null (permission missing?)"
            Log.e(TAG, msg)
            preserveErrorStatus = true
            writeStatus(msg)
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
            stopForegroundCompat()
            stopSelf()
            return false
        }

        runCatching { setUnderlyingNetworks(null) }
        writeStatus(formatStatus(GnbNative.nativeGetStatusSummary()))
        registerNetworkMonitor()
        startStatusReporter()
        val modeLabel = spec.routeMode.wireValue.uppercase()
        updateNotification("GNB [$modeLabel]: ${spec.localIpv4}/${spec.ipv4PrefixLength} (node ${spec.nodeId})")
        Log.i(TAG, "GNB started: mode=$modeLabel node=${spec.nodeId} ip=${spec.localIpv4}/${spec.ipv4PrefixLength} mtu=${spec.mtu} routes=${spec.routes.size} ipv6=${spec.enableIpv6Route}")
        return true
    }

    private fun stopGnb() {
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

        runCatching { MynetAgentNative.nativeUpdateVpnStats(false, "", 0, 0, 0L, 0L) }
        if (!preserveErrorStatus) {
            writeStatus("STOPPED")
        }
        stopForegroundCompat()
        stopSelf()
        Log.i(TAG, "GNB stopped")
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
                    Log.d(TAG, "Ignoring VPN/invalid network callback: $network")
                    return
                }
                activeNetwork = network
                Log.i(TAG, "Physical network available: $network")
                // Use null so Android tracks the system default non-VPN network (Wi-Fi/5G handoff)
                // without pinning to a stale network or looping onto the VPN itself.
                runCatching { setUnderlyingNetworks(null) }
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
                    "GNB VPN Service",
                    NotificationManager.IMPORTANCE_LOW
                )
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(content: String): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("GNB Android (1.6.9)")
            .setContentText(content)
            .setSmallIcon(android.R.drawable.stat_sys_vp_phone_call)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
