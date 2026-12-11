package club.mynet.gnb

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "mynet_prefs"
        private const val KEY_ROUTE_MODE = "route_mode"
    }

    private enum class AppProxyMode { ALL, ALLOW, DENY }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val bgExec = Executors.newSingleThreadExecutor()

    private var selectedMode: GnbRouteMode = GnbRouteMode.RULE
    private var activeTab = 0
    private var settingsSubTab = 0

    // Throughput delta state
    private var lastRxBytes: Long = -1L
    private var lastTxBytes: Long = -1L
    private var lastSampleMs: Long = 0L
    private var lastConnectedBundleRev: Long = 0L

    // Branded Title Area views
    private lateinit var topSubtitleView: TextView
    private lateinit var topIpPill: TextView

    // Main tab containers & bottom nav buttons
    private lateinit var tabConnect: View
    private lateinit var tabDevices: View
    private lateinit var tabSettings: View
    private lateinit var navBtns: List<Button>

    // Tab 0 (Connect) views
    private lateinit var onboardingCard: LinearLayout
    private lateinit var bundleBanner: LinearLayout
    private lateinit var connectBadgeView: TextView
    private lateinit var virtualIpView: TextView
    private lateinit var connectMetaView: TextView
    private lateinit var connectToggleBtn: Button
    private lateinit var metricsRow: LinearLayout
    private lateinit var metricUptimeVal: TextView
    private lateinit var metricPeersVal: TextView
    private lateinit var metricSpeedVal: TextView
    private lateinit var metricTotalView: TextView
    private lateinit var heartbeatView: TextView
    private lateinit var modeRuleBtn: Button
    private lateinit var modeGlobalBtn: Button
    private lateinit var modeHintView: TextView

    // Tab 1 (Devices) views
    private lateinit var peersCountHeader: TextView
    private lateinit var peersContainer: LinearLayout
    private lateinit var nodesStatusView: TextView
    private lateinit var nodesListContainer: LinearLayout

    // Tab 2 (Settings) horizontal sub-tabs & panels
    private lateinit var settingsSubBtns: List<Button>
    private lateinit var settingsSubPanels: List<View>
    private lateinit var tokenInput: EditText
    private lateinit var tokenResultView: TextView
    private lateinit var gatewayInput: EditText
    private lateinit var emailInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var tenantInput: EditText
    private lateinit var authResultView: TextView
    private lateinit var appModeBtns: List<Button>
    private lateinit var appPickBtn: Button
    private lateinit var ipv6Check: CheckBox
    private lateinit var dnsInput: EditText
    private lateinit var confSourceView: TextView
    private lateinit var logView: TextView

    private var appProxyMode: AppProxyMode = AppProxyMode.ALL
    private val selectedAppPkgs = linkedSetOf<String>()
    private var installedAppsCache: List<Pair<String, String>>? = null

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            sendVpnAction(GnbVpnService.ACTION_START)
        } else {
            toast("已取消 VPN 授权")
        }
    }

    private val qrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val raw = result.data?.getStringExtra(QrScanActivity.EXTRA_SCAN_RESULT) ?: ""
        if (raw.isNotBlank()) {
            switchTab(2)
            switchSettingsSubTab(0)
            tokenInput.setText(raw.trim())
            toast("扫码成功，已填入配对信息")
        }
    }

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshUi()
            uiHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()

        // Seamless dark status bar matching the branded Title area
        window.statusBarColor = Color.parseColor("#0F172A")
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        selectedMode = GnbRouteMode.fromString(prefs.getString(KEY_ROUTE_MODE, null)) ?: GnbRouteMode.RULE

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F1F5F9"))
        }

        // Branded Title Area (header)
        val headerBg = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.parseColor("#0F172A"), Color.parseColor("#1E293B"))
        )
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = headerBg
            elevation = 6f
            setPadding(dp(16), dp(12), dp(14), dp(14))
        }

        val brandIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_mynet_brand)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                marginEnd = dp(10)
            }
        }
        val titleStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleView = TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 18.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        topSubtitleView = TextView(this).apply {
            text = "私人加密组网"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        titleStack.addView(titleView)
        titleStack.addView(topSubtitleView)

        topIpPill = TextView(this).apply {
            text = ""
            textSize = 11.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#86EFAC"))
            background = roundBg("#14532D", 14)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            visibility = View.GONE
            setOnClickListener {
                val ip = text.toString().removePrefix("● ").trim()
                if (ip.isNotEmpty()) copyToClipboard("MyNet IP", ip)
            }
        }

        val quickScanBtn = TextView(this).apply {
            text = "扫码"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundBg("#2563EB", 14)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { launchBuiltInScanner() }
        }

        topBar.addView(brandIcon)
        topBar.addView(titleStack)
        topBar.addView(topIpPill)
        topBar.addView(quickScanBtn)
        root.addView(topBar)

        val contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        tabConnect = buildConnectTab(prefs)
        tabDevices = buildDevicesTab()
        tabSettings = buildSettingsTab()
        contentHost.addView(tabConnect)
        contentHost.addView(tabDevices)
        contentHost.addView(tabSettings)

        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.WHITE)
            elevation = 10f
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val labels = listOf("连接", "设备", "设置")
        navBtns = labels.mapIndexed { idx, label ->
            Button(this).apply {
                text = label
                textSize = 13.5f
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                setOnClickListener { switchTab(idx) }
            }.also { navBar.addView(it) }
        }

        root.addView(contentHost)
        root.addView(navBar)

        // Apply system bar insets cleanly: top inset goes to dark header, bottom inset to navBar
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(dp(16), bars.top + dp(10), dp(14), dp(12))
            navBar.setPadding(dp(10), dp(6), dp(10), bars.bottom + dp(6))
            insets
        }

        setContentView(root)
        switchTab(0)

        bgExec.execute {
            val res = MynetAgentNative.ensureStarted(applicationContext)
            val st = MynetAgentNative.getState()
            uiHandler.post {
                if (st.gateway.isNotBlank() && gatewayInput.text.isBlank()) {
                    gatewayInput.setText(st.gateway)
                }
                if (st.email.isNotBlank() && emailInput.text.isBlank()) {
                    emailInput.setText(st.email)
                }
                if (st.tenantId.isNotBlank() && tenantInput.text.isBlank()) {
                    tenantInput.setText(st.tenantId)
                }
                if (!res.optBoolean("ok", true)) {
                    toast("服务初始化提示: ${res.optString("error")}")
                }
                refreshUi()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post(refreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(refreshRunnable)
    }

    private fun switchTab(idx: Int) {
        activeTab = idx
        tabConnect.visibility = if (idx == 0) View.VISIBLE else View.GONE
        tabDevices.visibility = if (idx == 1) View.VISIBLE else View.GONE
        tabSettings.visibility = if (idx == 2) View.VISIBLE else View.GONE
        navBtns.forEachIndexed { i, b ->
            if (i == idx) {
                b.background = roundBg("#1D4ED8", 10)
                b.setTextColor(Color.WHITE)
            } else {
                b.setBackgroundColor(Color.TRANSPARENT)
                b.setTextColor(Color.parseColor("#475569"))
            }
        }
        refreshUi()
    }

    private fun switchSettingsSubTab(subIdx: Int) {
        settingsSubTab = subIdx
        settingsSubPanels.forEachIndexed { i, panel ->
            panel.visibility = if (i == subIdx) View.VISIBLE else View.GONE
        }
        settingsSubBtns.forEachIndexed { i, b ->
            if (i == subIdx) {
                b.background = roundBg("#FFFFFF", 8)
                b.setTextColor(Color.parseColor("#1D4ED8"))
                b.setTypeface(null, Typeface.BOLD)
            } else {
                b.setBackgroundColor(Color.TRANSPARENT)
                b.setTextColor(Color.parseColor("#475569"))
                b.setTypeface(null, Typeface.NORMAL)
            }
        }
        if (subIdx == 3) refreshUi()
    }

    // ── Tab 0: Connect ──────────────────────────────────────────

    private fun buildConnectTab(prefs: android.content.SharedPreferences): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        // Onboarding card (only visible before node is claimed)
        onboardingCard = makeCard().apply {
            background = roundBg("#EFF6FF", 14)
            visibility = View.GONE
        }
        onboardingCard.addView(TextView(this).apply {
            text = "欢迎使用 MyNet"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1E3A8A"))
        })
        onboardingCard.addView(TextView(this).apply {
            text = "当前设备尚未绑定到组网网络。扫码认领或登录账号即可 30 秒完成配置。"
            textSize = 13f
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, dp(6), 0, dp(12))
        })
        val onboardBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val goScanBtn = Button(this).apply {
            text = "扫码绑定"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#1D4ED8", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { launchBuiltInScanner() }
        }
        val goLoginBtn = Button(this).apply {
            text = "账号登录"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.parseColor("#1E3A8A"))
            background = roundBg("#DBEAFE", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
            setOnClickListener {
                switchTab(2)
                switchSettingsSubTab(1)
                emailInput.requestFocus()
            }
        }
        onboardBtns.addView(goScanBtn)
        onboardBtns.addView(goLoginBtn)
        onboardingCard.addView(onboardBtns)
        col.addView(onboardingCard)

        // Bundle updated banner
        bundleBanner = makeCard().apply {
            background = roundBg("#FEF3C7", 12)
            visibility = View.GONE
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(12)
        }
        val bannerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bannerRow.addView(TextView(this).apply {
            text = "云端组网配置已更新，重连即可生效"
            textSize = 13f
            setTextColor(Color.parseColor("#92400E"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        bannerRow.addView(Button(this).apply {
            text = "立即重连"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#D97706", 8)
            setPadding(dp(12), dp(4), dp(12), dp(4))
            setOnClickListener {
                sendVpnAction(GnbVpnService.ACTION_RECONNECT)
                toast("正在应用新配置重连...")
            }
        })
        bundleBanner.addView(bannerRow)
        col.addView(bundleBanner)

        // Hero status card
        val heroCard = makeCard()
        connectBadgeView = TextView(this).apply {
            text = "● 未连接"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#64748B"))
        }
        virtualIpView = TextView(this).apply {
            text = ""
            textSize = 24f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
            setOnClickListener {
                val ip = text.toString().trim()
                if (ip.isNotEmpty()) copyToClipboard("MyNet 虚拟 IP", ip)
            }
        }
        connectMetaView = TextView(this).apply {
            text = "尚未绑定设备"
            textSize = 13f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(4), 0, 0)
        }
        heartbeatView = TextView(this).apply {
            text = "控制面初始化中..."
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, 0)
        }
        heroCard.addView(connectBadgeView)
        heroCard.addView(virtualIpView)
        heroCard.addView(connectMetaView)
        heroCard.addView(heartbeatView)

        metricsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundBg("#F8FAFC", 10)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            visibility = View.GONE
        }
        metricUptimeVal = addMetricCell(metricsRow, "已连接", "00:00:00")
        metricPeersVal = addMetricCell(metricsRow, "在线设备", "0 / 0")
        metricSpeedVal = addMetricCell(metricsRow, "实时速率", "0 B/s")
        heroCard.addView(metricsRow)

        metricTotalView = TextView(this).apply {
            text = ""
            textSize = 11.5f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        heroCard.addView(metricTotalView)
        col.addView(heroCard)

        connectToggleBtn = Button(this).apply {
            text = "一键连接"
            textSize = 17f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundBg("#16A34A", 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(54)
            ).apply {
                topMargin = dp(14)
                bottomMargin = dp(14)
            }
            setOnClickListener {
                if (GnbNative.nativeIsRunning()) {
                    sendVpnAction(GnbVpnService.ACTION_STOP)
                } else {
                    val effConf = GnbVpnService.resolveEffectiveConfDir(this@MainActivity)
                    if (!File(effConf, "node.conf").isFile) {
                        toast("请先绑定设备后再连接")
                        switchTab(2)
                        switchSettingsSubTab(0)
                        return@setOnClickListener
                    }
                    requestAndStartVpn()
                }
            }
        }
        col.addView(connectToggleBtn)

        val modeCard = makeCard()
        modeCard.addView(sectionTitle("路由模式"))
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        modeRuleBtn = Button(this).apply {
            text = "智能分流"
            textSize = 13.5f
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                selectedMode = GnbRouteMode.RULE
                prefs.edit().putString(KEY_ROUTE_MODE, selectedMode.wireValue).apply()
                updateModeButtons()
                if (GnbNative.nativeIsRunning()) {
                    sendVpnAction(GnbVpnService.ACTION_RECONNECT)
                    toast("已切换为智能分流")
                }
            }
        }
        modeGlobalBtn = Button(this).apply {
            text = "全局模式"
            textSize = 13.5f
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
            setOnClickListener {
                selectedMode = GnbRouteMode.GLOBAL
                prefs.edit().putString(KEY_ROUTE_MODE, selectedMode.wireValue).apply()
                updateModeButtons()
                if (GnbNative.nativeIsRunning()) {
                    sendVpnAction(GnbVpnService.ACTION_RECONNECT)
                    toast("已切换为全局模式")
                }
            }
        }
        modeRow.addView(modeRuleBtn)
        modeRow.addView(modeGlobalBtn)
        modeCard.addView(modeRow)
        modeHintView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(8), 0, 0)
        }
        modeCard.addView(modeHintView)
        updateModeButtons()
        col.addView(modeCard)

        scroll.addView(col)
        return scroll
    }

    private fun addMetricCell(parent: LinearLayout, label: String, initial: String): TextView {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        box.addView(TextView(this).apply {
            text = label
            textSize = 11f
            setTextColor(Color.parseColor("#64748B"))
        })
        val valueTv = TextView(this).apply {
            text = initial
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            setPadding(0, dp(3), 0, 0)
        }
        box.addView(valueTv)
        parent.addView(box)
        return valueTv
    }

    private fun updateModeButtons() {
        val isRule = selectedMode == GnbRouteMode.RULE
        modeRuleBtn.background = roundBg(if (isRule) "#1D4ED8" else "#E2E8F0", 10)
        modeRuleBtn.setTextColor(if (isRule) Color.WHITE else Color.parseColor("#334155"))
        modeGlobalBtn.background = roundBg(if (!isRule) "#1D4ED8" else "#E2E8F0", 10)
        modeGlobalBtn.setTextColor(if (!isRule) Color.WHITE else Color.parseColor("#334155"))
        modeHintView.text = if (isRule) {
            "仅组网内网段与子网路由走隧道，日常上网直连，延迟更低。"
        } else {
            "全部流量经组网默认出口转发（需网络内已配置出口节点）。"
        }
    }

    // ── Tab 1: Devices ──────────────────────────────────────────

    private fun buildDevicesTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val peersCard = makeCard()
        peersCountHeader = sectionTitle("在线互联设备")
        peersCard.addView(peersCountHeader)
        peersCard.addView(TextView(this).apply {
            text = "点击任意设备卡片可复制其虚拟 IP"
            textSize = 11.5f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(2), 0, dp(8))
        })
        peersContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        peersCard.addView(peersContainer)
        col.addView(peersCard)

        val cloudCard = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        cloudCard.addView(sectionTitle("云端设备与配置"))
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(8))
        }
        val syncBtn = Button(this).apply {
            text = "同步最新配置"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#0284C7", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { runSyncBundle() }
        }
        val listBtn = Button(this).apply {
            text = "切换云端设备"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#1D4ED8", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
            setOnClickListener { runFetchNodes() }
        }
        btnRow.addView(syncBtn)
        btnRow.addView(listBtn)
        cloudCard.addView(btnRow)

        nodesStatusView = TextView(this).apply {
            text = "登录后可从云端拉取设备列表并一键切换本机绑定。"
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
        }
        cloudCard.addView(nodesStatusView)

        nodesListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        cloudCard.addView(nodesListContainer)
        col.addView(cloudCard)

        scroll.addView(col)
        return scroll
    }

    // ── Tab 2: Settings (Horizontal Sub-Tabs) ───────────────────

    private fun buildSettingsTab(): View {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Horizontal Segmented Tab Bar
        val subBarHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.WHITE)
            elevation = 3f
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val pillContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundBg("#E2E8F0", 10)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val subLabels = listOf("设备绑定", "账号网关", "网络分流", "诊断日志")
        settingsSubBtns = subLabels.mapIndexed { idx, label ->
            Button(this).apply {
                text = label
                textSize = 12.5f
                isAllCaps = false
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(4), dp(8), dp(4), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { switchSettingsSubTab(idx) }
            }.also { pillContainer.addView(it) }
        }
        subBarHost.addView(pillContainer)
        wrapper.addView(subBarHost)

        val panelHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        val panelBind = buildSettingsBindPanel()
        val panelAuth = buildSettingsAuthPanel()
        val panelNet = buildSettingsNetPanel()
        val panelDiag = buildSettingsDiagPanel()
        settingsSubPanels = listOf(panelBind, panelAuth, panelNet, panelDiag)
        settingsSubPanels.forEach { panelHost.addView(it) }

        wrapper.addView(panelHost)

        loadExistingVpnPolicy()
        updateAppModeButtons()
        switchSettingsSubTab(0)

        return wrapper
    }

    private fun buildSettingsBindPanel(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val tokenCard = makeCard()
        tokenCard.addView(sectionTitle("扫码 / 配对码免登录绑定"))
        tokenCard.addView(TextView(this).apply {
            text = "使用内置相机扫码，或粘贴控制台生成的 64 位配对码 / 认领命令 / 二维码链接，本机将自动生成密钥并完成配置。"
            textSize = 12.5f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(6), 0, dp(10))
        })
        tokenInput = EditText(this).apply {
            hint = "粘贴配对码 / mynet install ... / 二维码链接"
            textSize = 13f
            minLines = 3
            maxLines = 5
            gravity = Gravity.TOP or Gravity.START
        }
        tokenCard.addView(tokenInput)

        val tokenBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val pasteBtn = Button(this).apply {
            text = "粘贴"
            textSize = 13f
            isAllCaps = false
            background = roundBg("#E2E8F0", 10)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()?.trim()
                if (!clip.isNullOrEmpty()) {
                    tokenInput.setText(clip)
                    toast("已粘贴剪贴板内容")
                } else {
                    toast("剪贴板为空")
                }
            }
        }
        val scanBtn = Button(this).apply {
            text = "内置扫码"
            textSize = 13f
            isAllCaps = false
            background = roundBg("#1D4ED8", 10)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { launchBuiltInScanner() }
        }
        val claimBtn = Button(this).apply {
            text = "立即绑定"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#16A34A", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f)
            setOnClickListener { runClaimToken() }
        }
        tokenBtnRow.addView(pasteBtn)
        tokenBtnRow.addView(scanBtn)
        tokenBtnRow.addView(claimBtn)
        tokenCard.addView(tokenBtnRow)

        tokenResultView = TextView(this).apply {
            text = ""
            textSize = 12.5f
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, dp(10), 0, 0)
        }
        tokenCard.addView(tokenResultView)
        col.addView(tokenCard)
        scroll.addView(col)
        return scroll
    }

    private fun buildSettingsAuthPanel(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val authCard = makeCard()
        authCard.addView(sectionTitle("账号与网关"))
        authCard.addView(TextView(this).apply {
            text = "登录账号后可在【设备】页直接拉取并切换云端设备。"
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, dp(8))
        })
        gatewayInput = EditText(this).apply {
            hint = "网关地址（如 https://gw.mynet.club）"
            textSize = 13.5f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        emailInput = EditText(this).apply {
            hint = "账号邮箱"
            textSize = 13.5f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        passwordInput = EditText(this).apply {
            hint = "密码"
            textSize = 13.5f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = PasswordTransformationMethod.getInstance()
        }
        tenantInput = EditText(this).apply {
            hint = "网络区 ID（可选，通用网关通常自动识别）"
            textSize = 13f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        authCard.addView(gatewayInput)
        authCard.addView(emailInput)
        authCard.addView(passwordInput)
        authCard.addView(tenantInput)

        val authBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val saveGwBtn = Button(this).apply {
            text = "保存网关"
            textSize = 13f
            isAllCaps = false
            background = roundBg("#E2E8F0", 10)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { runSaveGateway() }
        }
        val loginBtn = Button(this).apply {
            text = "登录"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#1D4ED8", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { runLogin() }
        }
        val logoutBtn = Button(this).apply {
            text = "退出"
            textSize = 13f
            isAllCaps = false
            background = roundBg("#E2E8F0", 10)
            setTextColor(Color.parseColor("#334155"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f)
            setOnClickListener { runLogout() }
        }
        authBtnRow.addView(saveGwBtn)
        authBtnRow.addView(loginBtn)
        authBtnRow.addView(logoutBtn)
        authCard.addView(authBtnRow)

        authResultView = TextView(this).apply {
            text = ""
            textSize = 12.5f
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, dp(10), 0, 0)
        }
        authCard.addView(authResultView)
        col.addView(authCard)
        scroll.addView(col)
        return scroll
    }

    private fun buildSettingsNetPanel(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        // App split card
        val appCard = makeCard()
        appCard.addView(sectionTitle("应用分流"))
        val appModeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(8))
        }
        val appModeLabels = listOf("全部应用", "仅选中应用", "排除选中应用")
        appModeBtns = appModeLabels.mapIndexed { idx, lbl ->
            Button(this).apply {
                text = lbl
                textSize = 12f
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < 2) marginEnd = dp(6)
                }
                setOnClickListener {
                    appProxyMode = AppProxyMode.values()[idx]
                    updateAppModeButtons()
                }
            }.also { appModeRow.addView(it) }
        }
        appCard.addView(appModeRow)

        appPickBtn = Button(this).apply {
            textSize = 13f
            isAllCaps = false
            background = roundBg("#E2E8F0", 10)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { showAppPicker() }
        }
        appCard.addView(appPickBtn)
        col.addView(appCard)

        // Advanced network card
        val advCard = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        advCard.addView(sectionTitle("高级网络"))
        ipv6Check = CheckBox(this).apply {
            text = "启用 IPv6 隧道路由（64:ff9b::/96，5G 下建议关闭）"
            textSize = 12.5f
            setPadding(0, dp(8), 0, dp(4))
        }
        dnsInput = EditText(this).apply {
            hint = "自定义 DNS（逗号分隔，留空使用系统 DNS）"
            textSize = 13f
            isSingleLine = true
        }
        val savePolicyBtn = Button(this).apply {
            text = "保存分流与网络策略"
            textSize = 13.5f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#1D4ED8", 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnClickListener { saveAndroidVpnConf() }
        }
        advCard.addView(ipv6Check)
        advCard.addView(dnsInput)
        advCard.addView(savePolicyBtn)
        col.addView(advCard)

        scroll.addView(col)
        return scroll
    }

    private fun buildSettingsDiagPanel(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val diagCard = makeCard()
        diagCard.addView(sectionTitle("GNB 运行诊断与日志 (std.log)"))
        confSourceView = TextView(this).apply {
            text = ""
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(8), 0, dp(8))
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        val refreshLogBtn = Button(this).apply {
            text = "刷新日志"
            textSize = 12.5f
            isAllCaps = false
            background = roundBg("#E2E8F0", 10)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { refreshUi(); toast("日志已刷新") }
        }
        val copyLogBtn = Button(this).apply {
            text = "复制日志"
            textSize = 12.5f
            isAllCaps = false
            background = roundBg("#0F172A", 10)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
            setOnClickListener { copyToClipboard("MyNet 诊断日志", logView.text.toString()) }
        }
        btnRow.addView(refreshLogBtn)
        btnRow.addView(copyLogBtn)

        logView = TextView(this).apply {
            text = "(暂无 std.log 诊断日志)"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#1E293B"))
            background = roundBg("#F8FAFC", 8)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        diagCard.addView(confSourceView)
        diagCard.addView(btnRow)
        diagCard.addView(logView)
        col.addView(diagCard)

        scroll.addView(col)
        return scroll
    }

    // ── Agent Actions ───────────────────────────────────────────

    private fun launchBuiltInScanner() {
        qrScanLauncher.launch(Intent(this, QrScanActivity::class.java))
    }

    private fun runClaimToken() {
        val raw = tokenInput.text.toString().trim()
        if (raw.isEmpty()) {
            toast("请先扫码或粘贴配对码")
            return
        }
        tokenResultView.text = "正在生成本机密钥并向网关绑定设备..."
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val gwText = gatewayInput.text.toString().trim()
            if (gwText.isNotEmpty() && !raw.contains("://")) {
                MynetAgentNative.nativeSetGateway(gwText)
            }
            val resp = runCatching { JSONObject(MynetAgentNative.nativeClaimToken(raw)) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            uiHandler.post {
                if (resp.optBoolean("ok", false)) {
                    val nid = resp.optString("node_id")
                    tokenResultView.text = "✓ 绑定成功（设备 $nid），正在跳转连接页..."
                    toast("设备绑定完成")
                    switchTab(0)
                } else {
                    tokenResultView.text = "✗ 绑定失败: ${formatApiError(resp.optString("error"))}"
                }
            }
        }
    }

    private fun runSaveGateway() {
        val gw = gatewayInput.text.toString().trim()
        if (gw.isEmpty()) {
            toast("请输入网关地址")
            return
        }
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val resp = runCatching { JSONObject(MynetAgentNative.nativeSetGateway(gw)) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            uiHandler.post {
                if (resp.optBoolean("ok", false)) {
                    val norm = resp.optString("gateway")
                    gatewayInput.setText(norm)
                    authResultView.text = "✓ 网关已保存: $norm"
                } else {
                    authResultView.text = "✗ ${formatApiError(resp.optString("error"))}"
                }
                refreshUi()
            }
        }
    }

    private fun runLogin() {
        val gw = gatewayInput.text.toString().trim()
        val email = emailInput.text.toString().trim()
        val pass = passwordInput.text.toString()
        val tenant = tenantInput.text.toString().trim()
        if (email.isEmpty() || pass.isEmpty()) {
            toast("请填写邮箱和密码")
            return
        }
        if (tenant.isNotEmpty() && !tenant.all { it.isDigit() }) {
            authResultView.text = "✗ 网络区 ID 须为纯数字；邀请码仅用于注册"
            return
        }
        authResultView.text = "正在经网关登录..."
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            if (gw.isNotEmpty()) {
                MynetAgentNative.nativeSetGateway(gw)
            }
            val resp = runCatching { JSONObject(MynetAgentNative.nativeLogin(email, pass, tenant)) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            uiHandler.post {
                if (resp.optBoolean("ok", false)) {
                    passwordInput.setText("")
                    authResultView.text = "✓ 登录成功: ${resp.optString("email", email)}\n可切换到【设备】页选择或切换云端设备。"
                    toast("登录成功")
                    refreshUi()
                } else {
                    val errRaw = resp.optString("error")
                    val friendly = formatApiError(errRaw)
                    val hint = if (friendly.contains("租户") || friendly.contains("网络区") ||
                        errRaw.contains("tenant", true) || errRaw.contains("403")
                    ) {
                        "\n提示：若通用网关无法自动识别网络区，请填入数字网络区 ID 或改用专属域名（https://<slug>.mynet.club）。"
                    } else ""
                    authResultView.text = "✗ 登录失败: $friendly$hint"
                }
            }
        }
    }

    private fun runLogout() {
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            MynetAgentNative.nativeLogout()
            uiHandler.post {
                authResultView.text = "已退出登录"
                refreshUi()
            }
        }
    }

    private fun runSyncBundle() {
        nodesStatusView.text = "正在同步最新配置..."
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val resp = runCatching { JSONObject(MynetAgentNative.nativeSyncBundle(true)) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            uiHandler.post {
                if (resp.optBoolean("ok", false)) {
                    val nid = resp.optString("node_id")
                    val rev = resp.optLong("bundle_revision")
                    nodesStatusView.text = "✓ 配置已同步 (设备 $nid · 版本 $rev)" +
                        if (GnbNative.nativeIsRunning()) "\n提示：如路由有变，请重连使其生效。" else ""
                    toast("配置同步完成")
                    refreshUi()
                } else {
                    nodesStatusView.text = "✗ 同步失败: ${formatApiError(resp.optString("error"))}"
                }
            }
        }
    }

    private fun runFetchNodes() {
        nodesStatusView.text = "正在拉取云端设备列表..."
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val resp = runCatching { JSONObject(MynetAgentNative.nativeListNodes()) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            uiHandler.post {
                nodesListContainer.removeAllViews()
                if (!resp.optBoolean("ok", false)) {
                    nodesStatusView.text = "✗ 获取失败: ${formatApiError(resp.optString("error"))}"
                    return@post
                }
                val arr = extractNodeArray(resp)
                if (arr == null || arr.length() == 0) {
                    nodesStatusView.text = "当前账号暂无设备（请先在【设置 → 账号网关】登录，或在控制台创建设备）"
                    return@post
                }
                nodesStatusView.text = "共 ${arr.length()} 台云端设备，点击即可绑定到本机："
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val nid = item.optString("node_id").ifBlank { item.optString("id") }
                    val name = item.optString("name").ifBlank { item.optString("node_name", nid) }
                    val vip = normalizeIp(item.optString("virtual_ip").ifBlank { item.optString("vpn_ip", "") })
                    val vpnType = normalizeVpnType(item.optString("vpn_type", "gnb"))
                    val btn = Button(this).apply {
                        text = "$name  ($nid)\n虚拟 IP: ${vip.ifBlank { "-" }}  ·  $vpnType"
                        textSize = 12.5f
                        isAllCaps = false
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = roundBg("#EFF6FF", 10)
                        setTextColor(Color.parseColor("#1E3A8A"))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(8) }
                        setOnClickListener { runClaimNode(nid, name) }
                    }
                    nodesListContainer.addView(btn)
                }
            }
        }
    }

    private fun normalizeIp(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty() || s.equals("null", true)) return ""
        if (s.contains('.')) return s
        val v = s.toLongOrNull() ?: return s
        if (v <= 0 || v > 0xFFFFFFFFL) return s
        return "${(v shr 24) and 0xFF}.${(v shr 16) and 0xFF}.${(v shr 8) and 0xFF}.${v and 0xFF}"
    }

    private fun normalizeVpnType(raw: String): String {
        val s = raw.trim()
        if (!s.startsWith("[")) return s.ifBlank { "gnb" }
        return runCatching {
            val arr = JSONArray(s)
            (0 until arr.length()).joinToString("+") { arr.optString(it) }
        }.getOrDefault("gnb")
    }

    private fun extractNodeArray(resp: JSONObject): JSONArray? {
        val data = resp.opt("data")
        if (data is JSONArray) return data
        if (data is JSONObject) {
            for (k in listOf("nodes", "items", "data", "list")) {
                data.optJSONArray(k)?.let { return it }
            }
            data.optJSONObject("data")?.let { inner ->
                for (k in listOf("nodes", "items", "list")) {
                    inner.optJSONArray(k)?.let { return it }
                }
            }
        }
        return null
    }

    private fun runClaimNode(nodeId: String, name: String) {
        nodesStatusView.text = "正在切换到设备 $name ($nodeId)..."
        bgExec.execute {
            val resp = runCatching { JSONObject(MynetAgentNative.nativeClaimNode(nodeId)) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            uiHandler.post {
                if (resp.optBoolean("ok", false)) {
                    nodesStatusView.text = "✓ 已切换到设备 $name ($nodeId)，配置已就绪！"
                    toast("已切换到 $name")
                    refreshUi()
                } else {
                    nodesStatusView.text = "✗ 切换失败: ${formatApiError(resp.optString("error"))}"
                }
            }
        }
    }

    private fun saveAndroidVpnConf() {
        val dir = GnbVpnService.resolveEffectiveConfDir(this)
        dir.mkdirs()
        val lines = mutableListOf(
            "mode=${selectedMode.wireValue}",
            "ipv6_route=${if (ipv6Check.isChecked) "on" else "off"}"
        )
        val dns = dnsInput.text.toString().trim()
        if (dns.isNotEmpty()) lines.add("dns=$dns")
        when (appProxyMode) {
            AppProxyMode.ALL -> {}
            AppProxyMode.ALLOW -> {
                if (selectedAppPkgs.isEmpty()) {
                    toast("「仅选中应用」尚未选择应用，将对全部应用生效")
                } else {
                    lines.add("allowed_apps=${selectedAppPkgs.joinToString(",")}")
                }
            }
            AppProxyMode.DENY -> {
                if (selectedAppPkgs.isEmpty()) {
                    toast("「排除选中应用」尚未选择应用，将对全部应用生效")
                } else {
                    lines.add("disallowed_apps=${selectedAppPkgs.joinToString(",")}")
                }
            }
        }
        runCatching {
            File(dir, "android_vpn.conf").writeText(lines.joinToString("\n") + "\n")
            toast("策略已保存，重连后生效")
        }.onFailure {
            toast("保存失败: ${it.message}")
        }
    }

    // ── VPN Control & Live UI Refresh ───────────────────────────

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
        if (action == GnbVpnService.ACTION_START || action == GnbVpnService.ACTION_RECONNECT) {
            intent.putExtra(GnbVpnService.EXTRA_MODE, selectedMode.wireValue)
        }
        if ((action == GnbVpnService.ACTION_START || action == GnbVpnService.ACTION_RECONNECT) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
        ) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        if (action == GnbVpnService.ACTION_START || action == GnbVpnService.ACTION_RECONNECT) {
            lastConnectedBundleRev = MynetAgentNative.getState().bundleRevision
        }
        uiHandler.postDelayed({ refreshUi() }, 400)
    }

    private fun refreshUi() {
        val running = GnbNative.nativeIsRunning()
        val reconnecting = GnbVpnService.isReconnecting
        val statusFile = GnbVpnService.getStatusFile(this)
        val rawStatus = if (statusFile.isFile) statusFile.readText().trim() else "STOPPED"
        val st = MynetAgentNative.getState()
        val effConf = GnbVpnService.resolveEffectiveConfDir(this)
        val hasConf = File(effConf, "node.conf").isFile

        // Update branded header subtitle dynamically
        val modeCn = if (selectedMode == GnbRouteMode.RULE) "智能分流" else "全局模式"
        topSubtitleView.text = when {
            reconnecting -> "网络切换中 · 自动重连"
            running -> "加密隧道运行中 · $modeCn"
            activeTab == 1 -> "设备拓扑与云端同步"
            activeTab == 2 -> "设备绑定与网络策略"
            else -> "私人加密组网"
        }

        onboardingCard.visibility = if (!hasConf && !running) View.VISIBLE else View.GONE
        if (onboardingCard.visibility == View.VISIBLE) {
            (onboardingCard.layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(12)
        }

        if (running && lastConnectedBundleRev == 0L && st.bundleRevision > 0L) {
            lastConnectedBundleRev = st.bundleRevision
        }
        bundleBanner.visibility = if (running && st.bundleRevision > lastConnectedBundleRev && lastConnectedBundleRev > 0L) {
            View.VISIBLE
        } else {
            View.GONE
        }

        val ip = Regex("ip=([0-9.]+)").find(rawStatus)?.groupValues?.getOrNull(1)
            ?: GnbVpnService.currentVirtualIp
        val peersMatch = Regex("peers=(\\d+)/(\\d+)").find(rawStatus)
        val peersOnline = peersMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val peersTotal = peersMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
        val rx = Regex("rx=(\\d+)B").find(rawStatus)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val tx = Regex("tx=(\\d+)B").find(rawStatus)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L

        if (reconnecting) {
            connectBadgeView.text = "● 正在重连..."
            connectBadgeView.setTextColor(Color.parseColor("#D97706"))
            connectToggleBtn.text = "断开连接"
            connectToggleBtn.background = roundBg("#DC2626", 14)
        } else if (running) {
            connectBadgeView.text = "● 已连接"
            connectBadgeView.setTextColor(Color.parseColor("#16A34A"))
            connectToggleBtn.text = "断开连接"
            connectToggleBtn.background = roundBg("#DC2626", 14)
        } else {
            val isErr = rawStatus.contains("ERROR")
            connectBadgeView.text = if (isErr) "● 连接失败" else "● 未连接"
            connectBadgeView.setTextColor(Color.parseColor(if (isErr) "#DC2626" else "#64748B"))
            connectToggleBtn.text = "一键连接"
            connectToggleBtn.background = roundBg("#16A34A", 14)
            lastRxBytes = -1L
            lastTxBytes = -1L
            lastSampleMs = 0L
        }

        if (running && ip.isNotBlank()) {
            virtualIpView.text = ip
            virtualIpView.visibility = View.VISIBLE
            topIpPill.text = "● $ip"
            topIpPill.visibility = View.VISIBLE
        } else {
            virtualIpView.visibility = View.GONE
            topIpPill.visibility = View.GONE
        }

        val nodeLabel = st.nodeId.ifBlank { if (hasConf) "本地配置" else "未绑定" }
        val acctLabel = if (st.loggedIn) st.email else "免登录设备"
        connectMetaView.text = "设备: $nodeLabel  ·  $acctLabel"

        val wsText = if (st.wsConnected) "控制面在线 (WS 已连)" else "控制面待连 (WS 待连)"
        val hbText = when {
            st.heartbeatOk && st.lastHeartbeatAt > 0 -> {
                val ago = ((System.currentTimeMillis() / 1000L) - st.lastHeartbeatAt).coerceAtLeast(0)
                "心跳正常 (${ago}s前)"
            }
            st.nodeId.isNotBlank() -> "心跳待上报"
            else -> "未绑定设备"
        }
        val obs = if (st.observedIp.isNotBlank()) " · 出口 ${st.observedIp}" else ""
        heartbeatView.text = "$wsText · $hbText$obs" +
            if (st.lastError.isNotBlank()) "\n提示: ${formatApiError(st.lastError)}" else ""

        if (running) {
            metricsRow.visibility = View.VISIBLE
            metricTotalView.visibility = View.VISIBLE
            val uptimeSec = if (GnbVpnService.connectedSinceMs > 0L) {
                ((System.currentTimeMillis() - GnbVpnService.connectedSinceMs) / 1000L).coerceAtLeast(0L)
            } else 0L
            metricUptimeVal.text = fmtDuration(uptimeSec)
            metricPeersVal.text = "$peersOnline / $peersTotal"

            val now = System.currentTimeMillis()
            val dtMs = (now - lastSampleMs).coerceAtLeast(1L)
            if (lastRxBytes >= 0 && lastSampleMs > 0 && rx >= lastRxBytes && tx >= lastTxBytes) {
                val totalSpeedBps = ((rx - lastRxBytes) + (tx - lastTxBytes)) * 1000L / dtMs
                metricSpeedVal.text = "${fmtBytes(totalSpeedBps)}/s"
            } else {
                metricSpeedVal.text = "0 B/s"
            }
            lastRxBytes = rx
            lastTxBytes = tx
            lastSampleMs = now
            metricTotalView.text = "累计流量: ↓ ${fmtBytes(rx)}  ↑ ${fmtBytes(tx)}"
        } else {
            metricsRow.visibility = View.GONE
            metricTotalView.visibility = View.GONE
        }

        if (activeTab == 1) {
            renderPeersCards()
        }

        if (activeTab == 2 && settingsSubTab == 3) {
            confSourceView.text = "配置目录: ${effConf.absolutePath}" +
                if (hasConf) " (✓ node.conf)" else " (✗ 缺 node.conf，请去【设置 → 设备绑定 / 账号网关】认领)"
            val logFile = File(GnbVpnService.getRunDir(this), "logs/std.log")
            logView.text = if (logFile.isFile) {
                runCatching { logFile.readLines().takeLast(80).joinToString("\n") }
                    .getOrElse { "读取日志失败: ${it.message}" }
            } else {
                "(暂无 std.log 诊断日志)"
            }
        }
    }

    private fun renderPeersCards() {
        peersContainer.removeAllViews()
        if (!GnbNative.nativeIsRunning()) {
            peersCountHeader.text = "在线互联设备"
            peersContainer.addView(TextView(this).apply {
                text = "连接后可查看实时互联设备、直连/中继状态与延迟。"
                textSize = 13f
                setTextColor(Color.parseColor("#64748B"))
                setPadding(0, dp(8), 0, dp(4))
            })
            return
        }
        val raw = runCatching { GnbNative.nativeGetPeersJson() }.getOrDefault("[]")
        val arr = runCatching { JSONArray(raw) }.getOrNull()
        if (arr == null || arr.length() == 0) {
            peersCountHeader.text = "在线互联设备 (0)"
            peersContainer.addView(TextView(this).apply {
                text = "正在探测互联节点..."
                textSize = 13f
                setTextColor(Color.parseColor("#64748B"))
                setPadding(0, dp(8), 0, dp(4))
            })
            return
        }
        val rows = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            .sortedWith(compareByDescending<JSONObject> { it.optBoolean("direct") }
                .thenBy { it.optLong("latency_ms", Long.MAX_VALUE) })

        val onlineCount = rows.count { it.optBoolean("direct") || it.optLong("latency_ms", 0) > 0 }
        peersCountHeader.text = "在线互联设备 ($onlineCount / ${rows.size})"

        for (p in rows) {
            val ip = p.optString("ip").ifBlank { "-" }
            val nodeId = p.optString("id")
            val direct = p.optBoolean("direct")
            val latMs = p.optLong("latency_ms", 0)
            val rx = p.optLong("rx", 0)
            val tx = p.optLong("tx", 0)

            val rowCard = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundBg("#F8FAFC", 10)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    if (ip != "-") copyToClipboard("设备 IP", ip)
                }
            }

            val leftCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            leftCol.addView(TextView(this).apply {
                text = ip
                textSize = 15f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(Color.parseColor("#0F172A"))
            })
            leftCol.addView(TextView(this).apply {
                text = "节点 $nodeId · ↓${fmtBytes(rx)} ↑${fmtBytes(tx)}"
                textSize = 11.5f
                setTextColor(Color.parseColor("#64748B"))
                setPadding(0, dp(2), 0, 0)
            })

            val rightCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
            }
            val badge = TextView(this).apply {
                text = if (direct) "直连" else "中继"
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (direct) "#15803D" else "#B45309"))
                background = roundBg(if (direct) "#DCFCE7" else "#FEF3C7", 8)
                setPadding(dp(8), dp(2), dp(8), dp(2))
            }
            val latView = TextView(this).apply {
                text = if (latMs > 0) "${latMs} ms" else "-"
                textSize = 11.5f
                setTextColor(Color.parseColor("#475569"))
                setPadding(0, dp(3), 0, 0)
            }
            rightCol.addView(badge)
            rightCol.addView(latView)

            rowCard.addView(leftCol)
            rowCard.addView(rightCol)
            peersContainer.addView(rowCard)
        }
    }

    private fun fmtDuration(sec: Long): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return String.format("%02d:%02d:%02d", h, m, s)
    }

    private fun fmtBytes(v: Long): String = when {
        v >= 1024L * 1024 * 1024 -> String.format("%.2f GB", v / 1024.0 / 1024 / 1024)
        v >= 1024L * 1024 -> String.format("%.1f MB", v / 1024.0 / 1024)
        v >= 1024L -> String.format("%.1f KB", v / 1024.0)
        else -> "$v B"
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("已复制 $text")
    }

    // ── Per-app VPN policy (android_vpn.conf) ───────────────────

    private fun loadExistingVpnPolicy() {
        val f = File(GnbVpnService.resolveEffectiveConfDir(this), "android_vpn.conf")
        if (!f.isFile) return
        f.forEachLine { raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) return@forEachLine
            val parts = line.split(Regex("[\\s=]+"), limit = 2)
            if (parts.size < 2) return@forEachLine
            val value = parts[1].trim()
            when (parts[0].trim().lowercase()) {
                "ipv6_route" -> ipv6Check.isChecked = value.lowercase() in setOf("on", "true", "1", "yes")
                "dns" -> dnsInput.setText(value)
                "allowed_apps" -> {
                    val pkgs = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    if (pkgs.isNotEmpty()) {
                        appProxyMode = AppProxyMode.ALLOW
                        selectedAppPkgs.clear()
                        selectedAppPkgs.addAll(pkgs)
                    }
                }
                "disallowed_apps" -> {
                    val pkgs = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    if (pkgs.isNotEmpty()) {
                        appProxyMode = AppProxyMode.DENY
                        selectedAppPkgs.clear()
                        selectedAppPkgs.addAll(pkgs)
                    }
                }
            }
        }
    }

    private fun updateAppModeButtons() {
        appModeBtns.forEachIndexed { i, b ->
            val active = AppProxyMode.values()[i] == appProxyMode
            b.background = roundBg(if (active) "#1D4ED8" else "#E2E8F0", 10)
            b.setTextColor(if (active) Color.WHITE else Color.parseColor("#334155"))
        }
        updateAppPickButton()
    }

    private fun updateAppPickButton() {
        appPickBtn.text = when (appProxyMode) {
            AppProxyMode.ALL -> "全部应用均走隧道"
            AppProxyMode.ALLOW -> "选择走隧道的应用（已选 ${selectedAppPkgs.size}）"
            AppProxyMode.DENY -> "选择不走隧道的应用（已选 ${selectedAppPkgs.size}）"
        }
        appPickBtn.isEnabled = appProxyMode != AppProxyMode.ALL
    }

    private fun loadInstalledApps(callback: (List<Pair<String, String>>) -> Unit) {
        installedAppsCache?.let { callback(it); return }
        bgExec.execute {
            val pm = packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(intent, 0)
                .map {
                    it.activityInfo.packageName to
                        (it.loadLabel(pm)?.toString() ?: it.activityInfo.packageName)
                }
                .distinctBy { it.first }
                .sortedBy { it.second.lowercase() }
            installedAppsCache = apps
            uiHandler.post { callback(apps) }
        }
    }

    private fun showAppPicker() {
        if (appProxyMode == AppProxyMode.ALL) return
        loadInstalledApps { apps ->
            val labels = apps.map { "${it.second}  (${it.first})" }.toTypedArray()
            val checked = BooleanArray(apps.size) { selectedAppPkgs.contains(apps[it].first) }
            val picked = checked.copyOf()
            val title = if (appProxyMode == AppProxyMode.ALLOW) "选择走隧道的应用" else "选择不走隧道的应用"
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMultiChoiceItems(labels, checked) { _, which, isChecked -> picked[which] = isChecked }
                .setPositiveButton("确定") { _, _ ->
                    selectedAppPkgs.clear()
                    apps.forEachIndexed { i, (pkg, _) -> if (picked[i]) selectedAppPkgs.add(pkg) }
                    updateAppPickButton()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    // ── UI Helpers ──────────────────────────────────────────────

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundBg("#FFFFFF", 14)
        elevation = 3f
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 14.5f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.parseColor("#0F172A"))
    }

    private fun roundBg(hex: String, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(hex))
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun formatApiError(raw: String): String {
        val jsonIdx = raw.indexOf('{')
        if (jsonIdx >= 0) {
            val extracted = runCatching {
                val obj = JSONObject(raw.substring(jsonIdx))
                obj.optString("message").ifBlank { obj.optString("error") }
            }.getOrNull()
            if (!extracted.isNullOrBlank()) return extracted
        }
        return raw
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
