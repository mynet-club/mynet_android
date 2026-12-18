package club.mynet.gnb

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import java.io.File

class MyNetTileService : TileService() {

    companion object {
        fun requestRefresh(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, MyNetTileService::class.java)
                )
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        if (GnbVpnService.pendingAction.isNotEmpty()) {
            return
        }
        if (GnbNative.nativeIsRunning() || GnbVpnService.isReconnecting) {
            val stopIntent = Intent(this, GnbVpnService::class.java).apply {
                putExtra(GnbVpnService.EXTRA_ACTION, GnbVpnService.ACTION_STOP)
            }
            startService(stopIntent)
            syncTile(forceRunning = false)
            return
        }

        val prep = VpnService.prepare(this)
        val effConf = GnbVpnService.resolveEffectiveConfDir(this)
        val hasConf = File(effConf, "node.conf").isFile
        if (prep != null || !hasConf) {
            openMainActivity()
            return
        }

        val prefs = getSharedPreferences("mynet_prefs", MODE_PRIVATE)
        val savedMode = prefs.getString("route_mode", GnbRouteMode.RULE.wireValue)
            ?: GnbRouteMode.RULE.wireValue
        val startIntent = Intent(this, GnbVpnService::class.java).apply {
            putExtra(GnbVpnService.EXTRA_ACTION, GnbVpnService.ACTION_START)
            putExtra(GnbVpnService.EXTRA_MODE, savedMode)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(startIntent)
        } else {
            startService(startIntent)
        }
        syncTile(forceRunning = true)
    }

    private fun openMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                201,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun syncTile(forceRunning: Boolean? = null) {
        val tile = qsTile ?: return
        val running = forceRunning ?: GnbNative.nativeIsRunning()
        tile.label = getString(R.string.tile_label)
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) {
                GnbVpnService.currentVirtualIp.ifBlank { "已连接" }
            } else {
                "未连接"
            }
        }
        tile.updateTile()
    }
}
