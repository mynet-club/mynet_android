package club.mynet.gnb

import android.net.VpnService
import android.util.Log
import java.lang.ref.WeakReference

object GnbNative {
    private const val TAG = "GnbNative"

    @Volatile
    private var vpnServiceRef: WeakReference<VpnService>? = null

    init {
        System.loadLibrary("gnb")
    }

    fun attachVpnService(service: VpnService?) {
        vpnServiceRef = if (service != null) WeakReference(service) else null
    }

    @JvmStatic
    fun protectSocketFromNative(fd: Int): Boolean {
        val svc = vpnServiceRef?.get()
        if (svc == null) {
            Log.e(TAG, "protectSocketFromNative(fd=$fd): VpnService is null")
            return false
        }
        return try {
            if (!svc.protect(fd)) return false
            (svc as? GnbVpnService)?.bindTransport(fd)
            true
        } catch (e: Exception) {
            Log.e(TAG, "protectSocketFromNative(fd=$fd) threw exception", e)
            false
        }
    }

    @JvmStatic
    external fun nativeStart(confDir: String, runDir: String, tunFd: Int, epoch: Long, useExits: Boolean): Int

    @JvmStatic
    external fun nativeStopEpoch(cancel: Boolean): Long

    /** Build capability only. Does not acquire the runtime state lock. */
    @JvmStatic
    external fun nativeUtcSupported(): Boolean

    const val UTC_IDLE = 0
    const val UTC_STARTING = 1
    const val UTC_RUNNING = 2
    const val UTC_STOPPED = 3
    const val UTC_BUSY = 4

    /** Query only on supported builds. Unsupported builds retain -1 for compatibility. */
    @JvmStatic
    external fun nativeUtcState(): Int

    @JvmStatic
    external fun nativeUtcHealthy(): Boolean

    @JvmStatic
    external fun nativeStop(detachedTunFd: Int)

    @JvmStatic
    external fun nativeIsRunning(): Boolean

    @JvmStatic
    external fun nativeUnansweredRequests(): Int

    @JvmStatic
    external fun nativeGetStatusSummary(): String

    @JvmStatic
    external fun nativeLanContext(localV4: Int, gatewayV4: Int, networkHandle: Long)

    @JvmStatic
    fun nativeGetPeersJson(): String {
        val wifi = runCatching { (vpnServiceRef?.get() as? GnbVpnService)?.wifiDisplayPath() }.getOrNull()
        return nativePeerSnapshot(wifi?.localV4 ?: 0, wifi?.gatewayV4 ?: 0, wifi?.networkHandle ?: 0L)
    }

    @JvmStatic
    private external fun nativePeerSnapshot(localV4: Int, gatewayV4: Int, networkHandle: Long): String

    @JvmStatic
    external fun nativeSetSmartDns(enabled: Boolean, overseasDnsIpv4: String)
}
