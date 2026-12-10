package club.mynet.gnb

import android.content.Intent
import android.graphics.Typeface
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File

/**
 * Minimal Phase-1 debug shell:
 * - Grants Android VpnService permission
 * - Displays USB-pushable conf directory path
 * - Rule (route.conf /32 + subnets) vs Global (0.0.0.0/0) mode toggle
 * - Start / Stop buttons + live std.log tail
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "gnb_android_prefs"
        private const val KEY_ROUTE_MODE = "route_mode"
    }

    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var modeBtn: Button
    private var selectedMode: GnbRouteMode = GnbRouteMode.RULE
    private val handler = Handler(Looper.getMainLooper())

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            sendVpnAction(GnbVpnService.ACTION_START)
        } else {
            statusView.text = "Status: VPN permission denied"
        }
    }

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshUi()
            handler.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        selectedMode = GnbRouteMode.fromString(prefs.getString(KEY_ROUTE_MODE, null)) ?: GnbRouteMode.RULE

        val confDir = GnbVpnService.getConfDir(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }

        val infoView = TextView(this).apply {
            text = "OpenGNB 1.6.9 Android PoC\nConf dir (adb push):\n${confDir.absolutePath}"
            textSize = 13f
        }

        statusView = TextView(this).apply {
            text = "Status: STOPPED"
            textSize = 14f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(0, 16, 0, 16)
        }

        val btnRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        fun btnParams() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

        val startBtn = Button(this).apply {
            text = "Start"
            layoutParams = btnParams()
            setOnClickListener {
                statusView.text = "Status: STARTING [${selectedMode.wireValue.uppercase()}]..."
                requestAndStartVpn()
            }
        }

        val stopBtn = Button(this).apply {
            text = "Stop"
            layoutParams = btnParams()
            setOnClickListener {
                statusView.text = "Status: STOPPING..."
                sendVpnAction(GnbVpnService.ACTION_STOP)
            }
        }

        modeBtn = Button(this).apply {
            layoutParams = btnParams()
            setOnClickListener {
                selectedMode = if (selectedMode == GnbRouteMode.RULE) GnbRouteMode.GLOBAL else GnbRouteMode.RULE
                prefs.edit().putString(KEY_ROUTE_MODE, selectedMode.wireValue).apply()
                updateModeButtonText()
            }
        }
        updateModeButtonText()

        val refreshBtn = Button(this).apply {
            text = "Refresh"
            layoutParams = btnParams()
            setOnClickListener { refreshUi() }
        }

        btnRow1.addView(startBtn)
        btnRow1.addView(stopBtn)
        btnRow2.addView(modeBtn)
        btnRow2.addView(refreshBtn)

        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setPadding(0, 16, 0, 0)
        }

        val scroll = ScrollView(this).apply {
            addView(logView)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        root.addView(infoView)
        root.addView(statusView)
        root.addView(btnRow1)
        root.addView(btnRow2)
        root.addView(scroll)
        setContentView(root)
    }

    private fun updateModeButtonText() {
        modeBtn.text = if (selectedMode == GnbRouteMode.RULE) "Mode: Rule" else "Mode: Global"
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshRunnable)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    private fun requestAndStartVpn() {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            sendVpnAction(GnbVpnService.ACTION_START)
        }
    }

    private fun sendVpnAction(action: String) {
        val intent = Intent(this, GnbVpnService::class.java)
            .putExtra(GnbVpnService.EXTRA_ACTION, action)
        if (action == GnbVpnService.ACTION_START) {
            intent.putExtra(GnbVpnService.EXTRA_MODE, selectedMode.wireValue)
        }
        if (action == GnbVpnService.ACTION_START && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        handler.postDelayed({ refreshUi() }, 500)
    }

    private fun refreshUi() {
        val statusFile = GnbVpnService.getStatusFile(this)
        statusView.text = "Status: " + if (statusFile.isFile) statusFile.readText() else "STOPPED"

        val logFile = File(GnbVpnService.getRunDir(this), "logs/std.log")
        logView.text = if (logFile.isFile) {
            runCatching {
                logFile.readLines().takeLast(80).joinToString("\n")
            }.getOrElse { "Failed to read std.log: ${it.message}" }
        } else {
            "(no std.log yet; push node.conf / route.conf / address.conf / security/ via adb)"
        }
    }
}
