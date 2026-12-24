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
            svc.protect(fd)
        } catch (e: Exception) {
            Log.e(TAG, "protectSocketFromNative(fd=$fd) threw exception", e)
            false
        }
    }

    @JvmStatic
    external fun nativeStart(confDir: String, runDir: String, tunFd: Int, utcConfig: String?, epoch: Long): Int

    @JvmStatic
    external fun nativeStopEpoch(cancel: Boolean): Long

    @JvmStatic
    external fun nativeUtcState(): Int

    @JvmStatic
    external fun nativeUtcHealthy(): Boolean

    @JvmStatic
    external fun nativeStop(detachedTunFd: Int)

    @JvmStatic
    external fun nativeIsRunning(): Boolean

    @JvmStatic
    external fun nativeGetStatusSummary(): String

    @JvmStatic
    external fun nativeGetPeersJson(): String

    @JvmStatic
    external fun nativeSetSmartDns(enabled: Boolean, overseasDnsIpv4: String)
}
