package club.mynet.gnb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.util.Log

class AdbControlReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "GnbAdbCtl"
        const val ACTION_START = "club.mynet.gnb.ACTION_START"
        const val ACTION_STOP = "club.mynet.gnb.ACTION_STOP"
        const val ACTION_STATUS = "club.mynet.gnb.ACTION_STATUS"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.i(TAG, "Received broadcast: $action")
        when (action) {
            ACTION_START -> {
                if (VpnService.prepare(context) != null) {
                    Log.e(TAG, "VPN permission not granted yet. Launch MainActivity once to authorize.")
                    return
                }
                val svc = Intent(context, GnbVpnService::class.java)
                    .putExtra(GnbVpnService.EXTRA_ACTION, GnbVpnService.ACTION_START)
                intent.getStringExtra(GnbVpnService.EXTRA_MODE)?.let { mode ->
                    svc.putExtra(GnbVpnService.EXTRA_MODE, mode)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svc)
                } else {
                    context.startService(svc)
                }
            }
            ACTION_STOP -> {
                val svc = Intent(context, GnbVpnService::class.java)
                    .putExtra(GnbVpnService.EXTRA_ACTION, GnbVpnService.ACTION_STOP)
                context.startService(svc)
            }
            ACTION_STATUS -> {
                val statusFile = GnbVpnService.getStatusFile(context)
                val status = if (statusFile.isFile) statusFile.readText() else "STOPPED"
                Log.i(TAG, "GNB STATUS => $status")
            }
        }
    }
}
