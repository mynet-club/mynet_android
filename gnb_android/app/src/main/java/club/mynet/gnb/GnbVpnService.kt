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
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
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
    }

    private var tunInterface: ParcelFileDescriptor? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var statusTask: ScheduledFuture<*>? = null
    private var preserveErrorStatus = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.getStringExtra(EXTRA_ACTION) ?: ACTION_START) {
            ACTION_START -> startGnb()
            ACTION_STOP -> {
                preserveErrorStatus = false
                stopGnb()
            }
            ACTION_STATUS -> {
                val summary = GnbNative.nativeGetStatusSummary()
                writeStatus(summary)
                Log.i(TAG, "STATUS: $summary")
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked by system")
        stopGnb()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopGnb()
        scheduler.shutdownNow()
        super.onDestroy()
    }

    private fun startGnb() {
        if (GnbNative.nativeIsRunning()) {
            Log.i(TAG, "GNB already running")
            return
        }
        preserveErrorStatus = false

        val confDir = getConfDir(this)
        val runDir = getRunDir(this)

        val spec = try {
            GnbConfigParser.parseAndValidate(confDir)
        } catch (e: Exception) {
            val msg = "CONFIG_ERROR: ${e.message}"
            Log.e(TAG, msg, e)
            preserveErrorStatus = true
            writeStatus(msg)
            stopSelf()
            return
        }

        startForegroundWithNotification("GNB starting (node ${spec.nodeId})...")

        val builder = Builder()
            .setSession("OpenGNB-${spec.nodeId}")
            .setMtu(spec.mtu)
            .addAddress(spec.localIpv4, spec.ipv4PrefixLength)
            .addAddress(spec.localIpv6, 96)

        for (route in spec.routes) {
            builder.addRoute(route.network, route.prefixLength)
        }
        builder.addRoute("64:ff9b::", 96)

        // Secondary loop protection alongside VpnService.protect(fd)
        try {
            builder.addDisallowedApplication(packageName)
        } catch (e: Exception) {
            Log.w(TAG, "addDisallowedApplication failed: ${e.message}")
        }

        val pfd = builder.establish()
        if (pfd == null) {
            val msg = "TUN_ERROR: VpnService.Builder.establish() returned null (permission missing?)"
            Log.e(TAG, msg)
            preserveErrorStatus = true
            writeStatus(msg)
            stopForegroundCompat()
            stopSelf()
            return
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
            return
        }

        registerNetworkMonitor()
        startStatusReporter()
        updateNotification("GNB running: ${spec.localIpv4}/${spec.ipv4PrefixLength} (node ${spec.nodeId})")
        Log.i(TAG, "GNB started: node=${spec.nodeId} ip=${spec.localIpv4}/${spec.ipv4PrefixLength} mtu=${spec.mtu}")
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

        if (!preserveErrorStatus) {
            writeStatus("STOPPED")
        }
        stopForegroundCompat()
        stopSelf()
        Log.i(TAG, "GNB stopped")
    }

    private fun registerNetworkMonitor() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.i(TAG, "Underlying network available: $network")
                runCatching { setUnderlyingNetworks(arrayOf(network)) }
            }

            override fun onLost(network: Network) {
                Log.w(TAG, "Underlying network lost: $network")
                runCatching { setUnderlyingNetworks(null) }
            }
        }
        networkCallback = cb
        runCatching { cm.registerDefaultNetworkCallback(cb) }
    }

    private fun unregisterNetworkMonitor() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun startStatusReporter() {
        statusTask?.cancel(false)
        statusTask = scheduler.scheduleWithFixedDelay({
            val summary = GnbNative.nativeGetStatusSummary()
            writeStatus(summary)
        }, 1, 2, TimeUnit.SECONDS)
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
