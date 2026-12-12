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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "mynet_prefs"
        private const val KEY_ROUTE_MODE = "route_mode"
        private const val KEY_NODE_NAME_PREFIX = "node_name_"
        private const val DEFAULT_GATEWAY_HOST = "gw.mynet.club"
    }

    private enum class AppProxyMode { ALL, ALLOW, DENY }

    private data class CloudNodeItem(
        val nodeId: String,
        val name: String,
        val virtualIp: String,
        val vpnType: String,
        val statusCode: Int,       // -1=unconfigured, 0=disabled, 1=enabled(offline), 2=online, 99=maintenance
        val statusLabel: String,
        val isAvailable: Boolean,  // true if unconfigured (-1)
        val isInUse: Boolean       // true if configured/online (1, 2, 99)
    )

    private val uiHandler = Handler(Looper.getMainLooper())
    private val bgExec = Executors.newSingleThreadExecutor()

    private var selectedMode: GnbRouteMode = GnbRouteMode.RULE
    private var activeTab = 0          // 0=连接, 1=设置
    private var settingsSubTab = 0     // 0=设备绑定, 1=账号网关, 2=网络分流, 3=诊断日志
    private var editingGateway = false
    private var nodeNamesLoadedOnce = false

    // Local cache: nodeId -> node_name (used for Home hero card & Peers cards)
    private val nodeNameCache = ConcurrentHashMap<String, String>()

    // Throughput delta state
    private var lastRxBytes: Long = -1L
    private var lastTxBytes: Long = -1L
    private var lastSampleMs: Long = 0L
    private var lastConnectedBundleRev: Long = 0L

    // Branded Title Area views
    private lateinit var topSubtitleView: TextView
    private lateinit var topIpPill: TextView

    // Main tab containers & bottom nav buttons (2 tabs: 连接 / 设置)
    private lateinit var tabConnect: View
    private lateinit var tabSettings: View
    private lateinit var navBtns: List<Button>

    // Tab 0 (Connect + integrated Devices/Peers) views
    private lateinit var onboardingCard: LinearLayout
    private lateinit var bundleBanner: LinearLayout
    private lateinit var connectBadgeView: TextView
    private lateinit var nodeNameTitleView: TextView
    private lateinit var virtualIpView: TextView
    private lateinit var metaIdView: TextView
    private lateinit var metaAccountView: TextView
    private lateinit var metaControlView: TextView
    private lateinit var metaHeartbeatView: TextView
    private lateinit var metaEgressView: TextView
    private lateinit var metaHintView: TextView
    private lateinit var connectToggleBtn: Button
    private lateinit var metricsRow: LinearLayout
    private lateinit var metricUptimeVal: TextView
    private lateinit var metricPeersVal: TextView
    private lateinit var metricSpeedVal: TextView
    private lateinit var metricTotalView: TextView
    private lateinit var modeRuleBtn: Button
    private lateinit var modeGlobalBtn: Button
    private lateinit var modeHintView: TextView
    private lateinit var peersCountHeader: TextView
    // 本机 overlay IP（从 status.txt 解析），供互联设备列表里的「本机」行显示
    private var selfOverlayIp: String = ""
    // 离线设备默认折叠，避免几十个不可达节点把页面撑长
    private var offlineExpanded = false
    private lateinit var peersContainer: LinearLayout

    // Tab 1 (Settings) horizontal sub-tabs & panels
    private lateinit var settingsSubBtns: List<Button>
    private lateinit var settingsSubPanels: List<View>
    private lateinit var tokenInput: EditText
    private lateinit var tokenResultView: TextView
    private lateinit var gatewayChipText: TextView
    private lateinit var gatewayToggleBtn: TextView
    private lateinit var gatewayEditBox: LinearLayout
    private lateinit var gatewayInput: EditText
    private lateinit var loggedInBox: LinearLayout
    private lateinit var accountEmailView: TextView
    private lateinit var loginFormBox: LinearLayout
    private lateinit var emailInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var authResultView: TextView
    private lateinit var appModeBtns: List<Button>
    private lateinit var appPickBtn: Button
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
            switchTab(1)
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

        @Suppress("DEPRECATION")
        window.statusBarColor = Color.parseColor("#0F172A")
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        selectedMode = GnbRouteMode.fromString(prefs.getString(KEY_ROUTE_MODE, null)) ?: GnbRouteMode.RULE
        loadCachedNodeNames(prefs)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F1F5F9"))
        }

        // Branded Title Area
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
        tabSettings = buildSettingsTab()
        contentHost.addView(tabConnect)
        contentHost.addView(tabSettings)

        // Clean 2-Tab Bottom Navigation: 连接 / 设置
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.WHITE)
            elevation = 10f
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        val labels = listOf("连接", "设置")
        navBtns = labels.mapIndexed { idx, label ->
            Button(this).apply {
                text = label
                textSize = 14f
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(6)
                    marginEnd = dp(6)
                }
                setOnClickListener { switchTab(idx) }
            }.also { navBar.addView(it) }
        }

        root.addView(contentHost)
        root.addView(navBar)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(dp(16), bars.top + dp(10), dp(14), dp(12))
            navBar.setPadding(dp(12), dp(6), dp(12), bars.bottom + dp(6))
            insets
        }

        setContentView(root)
        switchTab(0)

        bgExec.execute {
            val res = MynetAgentNative.ensureStarted(applicationContext)
            val st = MynetAgentNative.getState()
            readNodeNameFromBundle(st.nodeId)
            val gwRes = LocalApiClient.getGateway()
            val gwHost = gwRes.data?.optString("host")?.ifBlank {
                gwRes.data?.optString("default_host") ?: ""
            }?.ifBlank { extractHost(st.gateway) } ?: extractHost(st.gateway)
            val zoneLabel = fetchZoneLabelFromLocalApi()
            val names = LocalApiClient.getPeerNames(listOfNotNull(st.nodeId.takeIf { it.isNotBlank() }))
            names.forEach { (id, nm) -> saveNodeName(id, nm) }
            nodeNamesLoadedOnce = names.isNotEmpty()
            uiHandler.post {
                updateGatewayDisplay(gwHost, zoneLabel)
                if (st.email.isNotBlank() && emailInput.text.isBlank()) {
                    emailInput.setText(st.email)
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
        tabSettings.visibility = if (idx == 1) View.VISIBLE else View.GONE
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
        if (subIdx == 1 || subIdx == 3) refreshUi()
    }

    // ── Tab 0: Connect (Integrated Device Switcher + Peers) ─────

    private fun buildConnectTab(prefs: android.content.SharedPreferences): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        // Onboarding card (visible before any node is bound)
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
            text = "当前手机尚未绑定设备。扫码认领或登录账号选择空闲节点，30 秒即可安全组网。"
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
                switchTab(1)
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

        // Hero status + current device card (with Switch Device & Sync buttons)
        val heroCard = makeCard()
        val heroTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        connectBadgeView = TextView(this).apply {
            text = "● 未连接"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#64748B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val syncPillBtn = TextView(this).apply {
            text = "同步"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0369A1"))
            background = roundBg("#E0F2FE", 10)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener { runSyncBundle() }
        }
        val switchDeviceBtn = TextView(this).apply {
            text = "切换 / 添加设备"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1D4ED8"))
            background = roundBg("#DBEAFE", 10)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { openDeviceSwitcherDialog() }
        }
        heroTopRow.addView(connectBadgeView)
        heroTopRow.addView(syncPillBtn)
        heroTopRow.addView(switchDeviceBtn)
        heroCard.addView(heroTopRow)

        // Prominent Node Name (instead of raw ID)
        nodeNameTitleView = TextView(this).apply {
            text = "未绑定设备"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            setPadding(0, dp(8), 0, 0)
        }
        heroCard.addView(nodeNameTitleView)

        virtualIpView = TextView(this).apply {
            text = ""
            textSize = 21f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#1D4ED8"))
            setPadding(0, dp(2), 0, 0)
            setOnClickListener {
                val ip = text.toString().trim()
                if (ip.isNotEmpty()) copyToClipboard("MyNet 虚拟 IP", ip)
            }
        }
        heroCard.addView(virtualIpView)

        // 固定的「标签 + 值」网格：名称由上方大标题承担，其余逐行对齐，不再挤成两行自由文本
        val metaRowsHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        heroCard.addView(metaRowsHost)
        fun metaRow(label: String): TextView {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, 0)
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(Color.parseColor("#64748B"))
                layoutParams = LinearLayout.LayoutParams(dp(66), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            val value = TextView(this).apply {
                text = "—"
                textSize = 12.5f
                setTextColor(Color.parseColor("#0F172A"))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(value)
            metaRowsHost.addView(row)
            return value
        }
        metaIdView = metaRow("节点 ID")
        metaAccountView = metaRow("账号")
        metaControlView = metaRow("控制面")
        metaHeartbeatView = metaRow("心跳")
        metaEgressView = metaRow("出口 IP")
        metaHintView = metaRow("提示")

        metricsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundBg("#F8FAFC", 10)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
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

        // Primary Connect / Disconnect Button
        connectToggleBtn = Button(this).apply {
            text = "一键连接"
            textSize = 17f
            isAllCaps = false
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundBg("#16A34A", 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(12)
            }
            setOnClickListener {
                if (GnbNative.nativeIsRunning()) {
                    sendVpnAction(GnbVpnService.ACTION_STOP)
                } else {
                    val effConf = GnbVpnService.resolveEffectiveConfDir(this@MainActivity)
                    if (!File(effConf, "node.conf").isFile) {
                        toast("请先绑定设备后再连接")
                        openDeviceSwitcherDialog()
                        return@setOnClickListener
                    }
                    requestAndStartVpn()
                }
            }
        }
        col.addView(connectToggleBtn)

        // Routing Mode card
        val modeCard = makeCard()
        modeCard.addView(sectionTitle("路由模式"))
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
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
            setPadding(0, dp(6), 0, 0)
        }
        modeCard.addView(modeHintView)
        updateModeButtons()
        col.addView(modeCard)

        // Integrated Live Mesh Peers Card (moved from old Devices tab)
        val peersCard = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        peersCountHeader = sectionTitle("在线互联设备")
        peersCard.addView(peersCountHeader)
        peersCard.addView(TextView(this).apply {
            text = "点击任意设备查看详情（本机含隧道与心跳，互联设备仅基础信息）"
            textSize = 11.5f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(2), 0, dp(8))
        })
        peersContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        peersCard.addView(peersContainer)
        col.addView(peersCard)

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

    // ── Safe Device Switcher Dialog (Available by default, Confirm Takeover) ──

    private fun openDeviceSwitcherDialog() {
        val st = MynetAgentNative.getState()
        if (!st.loggedIn) {
            AlertDialog.Builder(this)
                .setTitle("切换 / 添加设备")
                .setMessage("当前未登录账号。你可以扫码绑定新设备，或先登录账号从云端选择空闲节点。")
                .setPositiveButton("扫码绑定") { _, _ -> launchBuiltInScanner() }
                .setNeutralButton("去登录账号") { _, _ ->
                    switchTab(1)
                    switchSettingsSubTab(1)
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }
        val statusTv = TextView(this).apply {
            text = "正在加载云端设备列表..."
            textSize = 12.5f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, 0, 0, dp(10))
        }
        val listHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(this).apply {
            addView(listHost)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(340)
            )
        }
        container.addView(statusTv)
        container.addView(scroll)

        val dialog = AlertDialog.Builder(this)
            .setTitle("选择或切换设备")
            .setView(container)
            .setNeutralButton("扫码绑定") { _, _ -> launchBuiltInScanner() }
            .setNegativeButton("关闭", null)
            .create()
        dialog.show()

        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val res = LocalApiClient.getCloudNodes()
            val currentNodeId = MynetAgentNative.getState().nodeId
            val nodes = if (res.ok && res.raw != null) parseCloudNodes(res.raw) else emptyList()
            cacheCloudNodeNames(nodes)

            uiHandler.post {
                if (!res.ok) {
                    statusTv.text = if (res.needLogin) {
                        "登录会话已失效，请前往【设置 → 账号网关】重新登录。"
                    } else {
                        "✗ 获取设备失败: ${formatApiError(res.message)}"
                    }
                    return@post
                }
                if (nodes.isEmpty()) {
                    statusTv.text = "当前账号暂无设备，请在控制台创建设备后重试。"
                    return@post
                }
                renderDeviceSwitcherList(dialog, statusTv, listHost, nodes, currentNodeId, showAll = false)
            }
        }
    }

    private fun renderDeviceSwitcherList(
        dialog: AlertDialog,
        statusTv: TextView,
        listHost: LinearLayout,
        allNodes: List<CloudNodeItem>,
        currentNodeId: String,
        showAll: Boolean
    ) {
        listHost.removeAllViews()
        val availableOrCurrent = allNodes.filter { it.nodeId == currentNodeId || it.isAvailable }
        val inUseOthers = allNodes.filter { it.nodeId != currentNodeId && !it.isAvailable }
        val visible = if (showAll) allNodes else availableOrCurrent

        statusTv.text = if (showAll) {
            "显示全部 ${allNodes.size} 台设备（接管「使用中」节点需二次确认）"
        } else {
            "默认仅显示空闲可用节点（${availableOrCurrent.size} 台），已隐藏 ${inUseOthers.size} 台他人/已配置设备以防误抢"
        }

        if (visible.isEmpty()) {
            listHost.addView(TextView(this).apply {
                text = "当前没有空闲未配置节点。\n建议在控制台新建一个手机节点，或展开下方全部列表接管已有节点。"
                textSize = 12.5f
                setTextColor(Color.parseColor("#64748B"))
                setPadding(dp(4), dp(8), dp(4), dp(12))
            })
        } else {
            for (item in visible) {
                val isCurrent = item.nodeId == currentNodeId
                val bgHex = when {
                    isCurrent -> "#DCFCE7"
                    item.isAvailable -> "#EFF6FF"
                    else -> "#FFF7ED"
                }
                val badgeHex = when {
                    isCurrent -> "#15803D"
                    item.isAvailable -> "#1D4ED8"
                    else -> "#C2410C"
                }
                val badgeText = when {
                    isCurrent -> "当前本机"
                    item.isAvailable -> "可用"
                    else -> item.statusLabel
                }

                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundBg(bgHex, 10)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                    setOnClickListener {
                        if (isCurrent) {
                            toast("当前已绑定此设备")
                            dialog.dismiss()
                        } else if (item.isInUse) {
                            confirmTakeoverNode(dialog, item)
                        } else {
                            dialog.dismiss()
                            runClaimNode(item.nodeId, item.name)
                        }
                    }
                }
                val left = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                left.addView(TextView(this).apply {
                    text = item.name
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#0F172A"))
                })
                left.addView(TextView(this).apply {
                    text = "IP: ${item.virtualIp.ifBlank { "待分配" }} · ID ${item.nodeId}"
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#475569"))
                    setPadding(0, dp(2), 0, 0)
                })
                val badge = TextView(this).apply {
                    text = badgeText
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(badgeHex))
                }
                row.addView(left)
                row.addView(badge)
                listHost.addView(row)
            }
        }

        if (inUseOthers.isNotEmpty()) {
            val toggleBtn = Button(this).apply {
                text = if (showAll) {
                    "▴ 仅显示空闲可用节点"
                } else {
                    "▾ 展开全部节点（含 ${inUseOthers.size} 台已配置 / 在线设备）"
                }
                textSize = 12f
                isAllCaps = false
                setTextColor(Color.parseColor("#475569"))
                background = roundBg("#F1F5F9", 8)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
                setOnClickListener {
                    renderDeviceSwitcherList(dialog, statusTv, listHost, allNodes, currentNodeId, !showAll)
                }
            }
            listHost.addView(toggleBtn)
        }
    }

    private fun confirmTakeoverNode(parentDialog: AlertDialog, item: CloudNodeItem) {
        AlertDialog.Builder(this)
            .setTitle("高危操作：确认取代该节点？")
            .setMessage(
                "节点「${item.name}」当前处于【${item.statusLabel}】状态，可能正被其他设备使用。\n\n" +
                    "强行接管将在本机重新生成密钥并覆盖云端公钥，原设备将立即断网失效。\n\n" +
                    "确定要取代并绑定到本机吗？"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("确认取代") { _, _ ->
                parentDialog.dismiss()
                runClaimNode(item.nodeId, item.name)
            }
            .show()
    }

    // ── Tab 1: Settings (Horizontal Sub-Tabs) ───────────────────

    private fun buildSettingsTab(): View {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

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

        // Key-security & QR source explanation card
        val guideCard = makeCard().apply {
            background = roundBg("#EFF6FF", 12)
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(12)
        }
        guideCard.addView(TextView(this).apply {
            text = "配对码获取与本地密钥安全说明"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1E3A8A"))
        })
        guideCard.addView(TextView(this).apply {
            text = "1. 获取方式：在 PC 端 MyNet 桌面端 / 控制台 →「我的设备」→ 目标节点详情 → 点击「签发装机令牌」，获取 10 分钟有效的一次性配对码或本地生成的二维码。\n" +
                "2. 私钥零上云：二维码与配对码仅含「网关地址 + 一次性认领票据」，绝不包含私钥；本机扫码后将在手机本地离线生成 Ed25519 密钥对，仅上传公钥完成绑定，私钥永不离机。"
            textSize = 12f
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, dp(6), 0, 0)
        })
        col.addView(guideCard)

        val tokenCard = makeCard()
        tokenCard.addView(sectionTitle("扫码 / 配对码免登录绑定"))
        tokenInput = EditText(this).apply {
            hint = "粘贴 64 位配对码 / mynet node claim --token ... / mynet://claim?..."
            textSize = 13f
            minLines = 3
            maxLines = 5
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(8), dp(10), dp(8), dp(8))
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
        authCard.addView(sectionTitle("账号"))
        authCard.addView(TextView(this).apply {
            text = "按网关域名自动识别所属网络区，无需手动填写网络区 ID。"
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, dp(10))
        })

        // Collapsible Gateway Chip Row (matches mynet_gui MynetLoginDialog)
        val gwChipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg("#EFF6FF", 10)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        gatewayChipText = TextView(this).apply {
            text = "当前网关：$DEFAULT_GATEWAY_HOST"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1D4ED8"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        gatewayToggleBtn = TextView(this).apply {
            text = "修改"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#2563EB"))
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener {
                editingGateway = !editingGateway
                gatewayEditBox.visibility = if (editingGateway) View.VISIBLE else View.GONE
                text = if (editingGateway) "收起" else "修改"
            }
        }
        gwChipRow.addView(gatewayChipText)
        gwChipRow.addView(gatewayToggleBtn)
        authCard.addView(gwChipRow)

        // Hidden by default; expands only when user taps "修改"
        gatewayEditBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg("#F8FAFC", 10)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            visibility = View.GONE
        }
        gatewayInput = EditText(this).apply {
            hint = "输入网关域名，如 gw.mynet.club"
            textSize = 13f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val applyGwBtn = Button(this).apply {
            text = "应用"
            textSize = 12.5f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#1D4ED8", 8)
            setPadding(dp(12), dp(4), dp(12), dp(4))
            setOnClickListener { runSaveGateway() }
        }
        gatewayEditBox.addView(gatewayInput)
        gatewayEditBox.addView(applyGwBtn)
        authCard.addView(gatewayEditBox)

        // 已登录态：只显示账号与退出，不再把登录表单摆在最显眼的位置
        loggedInBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg("#F0FDF4", 12)
            setPadding(dp(14), dp(12), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            visibility = View.GONE
        }
        loggedInBox.addView(TextView(this).apply {
            text = "已登录"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#15803D"))
        })
        accountEmailView = TextView(this).apply {
            text = ""
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            setPadding(0, dp(2), 0, dp(6))
        }
        loggedInBox.addView(accountEmailView)
        val logoutInBox = Button(this).apply {
            text = "退出登录"
            textSize = 13f
            isAllCaps = false
            background = roundBg("#E2E8F0", 10)
            setTextColor(Color.parseColor("#334155"))
            setOnClickListener { runLogout() }
        }
        loggedInBox.addView(logoutInBox)
        authCard.addView(loggedInBox)

        // 未登录态的登录表单（已登录时整块隐藏）
        loginFormBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        authCard.addView(loginFormBox)

        // Clean Email + Password only (no tenant ID field)
        emailInput = EditText(this).apply {
            hint = "账号邮箱"
            textSize = 14f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        passwordInput = EditText(this).apply {
            hint = "密码"
            textSize = 14f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = PasswordTransformationMethod.getInstance()
        }
        loginFormBox.addView(emailInput)
        loginFormBox.addView(passwordInput)

        val authBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val loginBtn = Button(this).apply {
            text = "登录"
            textSize = 14f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#1D4ED8", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.6f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { runLogin() }
        }
        val logoutBtn = Button(this).apply {
            text = "退出登录"
            textSize = 13f
            isAllCaps = false
            background = roundBg("#E2E8F0", 10)
            setTextColor(Color.parseColor("#334155"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { runLogout() }
        }
        authBtnRow.addView(loginBtn)
        authBtnRow.addView(logoutBtn)
        loginFormBox.addView(authBtnRow)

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

        val advCard = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        advCard.addView(sectionTitle("高级网络"))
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

    private fun fetchZoneLabelFromLocalApi(): String {
        val zRes = LocalApiClient.getZoneContext()
        val d = zRes.data ?: return ""
        if (!d.optBoolean("resolved", false)) return ""
        val name = d.optString("name").ifBlank {
            if (d.optBoolean("is_default_gateway", false)) "默认网络区" else "网络区"
        }
        val host = d.optString("gateway_host")
        return if (host.isNotBlank()) "$name（$host）" else name
    }

    private fun updateGatewayDisplay(rawGw: String, zoneLabel: String = "") {
        val host = extractHost(rawGw).ifBlank { DEFAULT_GATEWAY_HOST }
        gatewayChipText.text = if (zoneLabel.isNotBlank()) {
            "当前网络区：$zoneLabel"
        } else {
            "当前网关：$host"
        }
        gatewayInput.setText(host)
    }

    private fun extractHost(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        return runCatching {
            val normalized = if (s.contains("://")) s else "https://$s"
            java.net.URI(normalized).host ?: s
        }.getOrDefault(s)
    }

    private fun runClaimToken() {
        val raw = tokenInput.text.toString().trim()
        if (raw.isEmpty()) {
            toast("请先扫码或粘贴配对码")
            return
        }
        // 先问本机：这个载荷要绑的节点是不是已经有密钥了。有就先问用户，绝不直接覆盖。
        tokenResultView.text = "正在检查本机是否已有该设备..."
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val probe = runCatching { JSONObject(MynetAgentNative.nativeClaimProbe(raw)) }.getOrNull()
            val hasLocalKey = probe?.optBoolean("has_local_key", false) == true
            uiHandler.post {
                if (hasLocalKey) {
                    confirmRebuildKeys(
                        nodeId = probe?.optString("node_id").orEmpty(),
                        keyPath = probe?.optString("key_path").orEmpty(),
                    ) { startClaimToken(raw, rebuildKeys = true) }
                } else {
                    startClaimToken(raw, rebuildKeys = false)
                }
            }
        }
    }

    private fun confirmRebuildKeys(nodeId: String, keyPath: String, onConfirm: () -> Unit) {
        val who = if (nodeId.isBlank()) "该设备" else "设备 ${displayNodeName(nodeId)}"
        AlertDialog.Builder(this)
            .setTitle("$who 已在本机绑定过")
            .setMessage(
                buildString {
                    append("本机已有该设备的私钥")
                    if (keyPath.isNotBlank()) append("：\n").append(keyPath)
                    append("\n\n重建密钥会替换旧私钥，旧设备与已同步旧公钥的对端将失联。\n")
                    append("如果只是想重新连接，请取消本对话框，直接去【连接】页点连接。")
                }
            )
            .setNegativeButton("取消（保留原密钥）") { _, _ ->
                tokenResultView.text = "已取消：原密钥保持不变"
            }
            .setPositiveButton("重建密钥") { _, _ -> onConfirm() }
            .show()
    }

    private fun startClaimToken(raw: String, rebuildKeys: Boolean) {
        tokenResultView.text =
            if (rebuildKeys) "正在按确认重建密钥并绑定..." else "正在本机生成 Ed25519 密钥并向网关绑定..."
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val resp = runCatching {
                JSONObject(
                    if (rebuildKeys) {
                        MynetAgentNative.nativeClaimTokenForce(raw)
                    } else {
                        MynetAgentNative.nativeClaimToken(raw)
                    }
                )
            }.getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            val nid = resp.optString("node_id")
            if (nid.isNotBlank()) readNodeNameFromBundle(nid)
            uiHandler.post {
                when {
                    // 后端/CLI 也拦住了未确认的重建：给用户同一个确认框，确认后带 force 重试
                    resp.optBoolean("needs_confirm", false) && !rebuildKeys -> {
                        tokenResultView.text = "该设备已在本机绑定过，等待你确认是否重建密钥"
                        confirmRebuildKeys(
                            nodeId = resp.optString("node_id").orEmpty(),
                            keyPath = "",
                        ) { startClaimToken(raw, rebuildKeys = true) }
                    }
                    resp.optBoolean("ok", false) -> {
                        tokenResultView.text = "✓ 绑定成功（设备 ${displayNodeName(nid)}），正在跳转连接页..."
                        toast(if (rebuildKeys) "已重建密钥并绑定" else "设备绑定完成")
                        switchTab(0)
                    }
                    else -> {
                        tokenResultView.text = "✗ 绑定失败: ${formatApiError(resp.optString("error"))}"
                    }
                }
            }
        }
    }

    private fun runSaveGateway() {
        val gw = gatewayInput.text.toString().trim()
        if (gw.isEmpty()) {
            toast("请输入网关域名")
            return
        }
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val res = LocalApiClient.setGateway(gw)
            if (res.ok) {
                // Keep embedded WS supervisor aligned with the updated gateway
                runCatching { MynetAgentNative.nativeSetGateway(gw) }
            }
            val host = res.data?.optString("host")?.ifBlank { extractHost(gw) } ?: extractHost(gw)
            val zoneLabel = if (res.ok) fetchZoneLabelFromLocalApi() else ""
            uiHandler.post {
                if (res.ok) {
                    updateGatewayDisplay(host, zoneLabel)
                    editingGateway = false
                    gatewayEditBox.visibility = View.GONE
                    gatewayToggleBtn.text = "修改"
                    authResultView.text = "✓ 已切换到网关: $host"
                } else {
                    authResultView.text = "✗ ${formatApiError(res.message)}"
                }
                refreshUi()
            }
        }
    }

    private fun runLogin() {
        val email = emailInput.text.toString().trim()
        val pass = passwordInput.text.toString()
        if (email.isEmpty() || pass.isEmpty()) {
            toast("请填写邮箱和密码")
            return
        }
        authResultView.text = "正在登录..."
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val res = LocalApiClient.login(email, pass)
            uiHandler.post {
                if (res.ok) {
                    passwordInput.setText("")
                    val loggedEmail = res.data?.optString("user_email")?.ifBlank { email } ?: email
                    authResultView.text = "✓ 登录成功: $loggedEmail"
                    toast("登录成功")
                    prefetchNodeNamesSilently()
                    refreshUi()
                } else {
                    val friendly = formatApiError(res.message)
                    val hint = if (friendly.contains("租户") || friendly.contains("网络区")) {
                        "\n提示：请点击上方「修改」将网关切换为你的专属网络区域名（如 <slug>.mynet.club）。"
                    } else ""
                    authResultView.text = "✗ 登录失败: $friendly$hint"
                }
            }
        }
    }

    private fun runLogout() {
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val res = LocalApiClient.logout()
            uiHandler.post {
                authResultView.text = if (res.ok) "已退出登录" else "退出提示: ${formatApiError(res.message)}"
                refreshUi()
            }
        }
    }

    private fun runSyncBundle() {
        toast("正在同步最新配置...")
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val resp = runCatching { JSONObject(MynetAgentNative.nativeSyncBundle(true)) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            val nid = resp.optString("node_id")
            if (nid.isNotBlank()) readNodeNameFromBundle(nid)
            uiHandler.post {
                if (resp.optBoolean("ok", false)) {
                    val rev = resp.optLong("bundle_revision")
                    toast("配置已同步 (rev $rev)")
                    refreshUi()
                } else {
                    toast("同步失败: ${formatApiError(resp.optString("error"))}")
                }
            }
        }
    }

    private fun runClaimNode(nodeId: String, name: String) {
        toast("正在切换到 $name ...")
        bgExec.execute {
            val resp = runCatching { JSONObject(MynetAgentNative.nativeClaimNode(nodeId)) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            if (resp.optBoolean("ok", false)) {
                saveNodeName(nodeId, name)
                readNodeNameFromBundle(nodeId)
            }
            uiHandler.post {
                if (resp.optBoolean("ok", false)) {
                    toast("已切换到 $name")
                    if (GnbNative.nativeIsRunning()) {
                        sendVpnAction(GnbVpnService.ACTION_RECONNECT)
                    }
                    refreshUi()
                } else {
                    toast("切换失败: ${formatApiError(resp.optString("error"))}")
                }
            }
        }
    }

    // ── Node Name Cache & Cloud Node Parsing ────────────────────

    private fun loadCachedNodeNames(prefs: android.content.SharedPreferences) {
        for ((k, v) in prefs.all) {
            if (k.startsWith(KEY_NODE_NAME_PREFIX) && v is String && v.isNotBlank()) {
                nodeNameCache[k.removePrefix(KEY_NODE_NAME_PREFIX)] = v
            }
        }
    }

    private fun saveNodeName(nodeId: String, name: String) {
        if (nodeId.isBlank() || name.isBlank() || name == nodeId) return
        nodeNameCache[nodeId] = name
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(KEY_NODE_NAME_PREFIX + nodeId, name)
            .apply()
    }

    private fun displayNodeName(nodeId: String): String {
        if (nodeId.isBlank()) return ""
        return nodeNameCache[nodeId]?.takeIf { it.isNotBlank() } ?: nodeId
    }

    private fun readNodeNameFromBundle(nodeId: String) {
        if (nodeId.isBlank()) return
        runCatching {
            val f = File(MynetAgentNative.getMynetHomeDir(applicationContext), "var/bundle.json")
            if (!f.isFile) return
            val obj = JSONObject(f.readText())
            val nodeObj = obj.optJSONObject("node")
            val name = obj.optString("node_name")
                .ifBlank { nodeObj?.optString("node_name") ?: "" }
                .ifBlank { nodeObj?.optString("name") ?: "" }
                .ifBlank { obj.optString("name") }
            if (name.isNotBlank()) saveNodeName(nodeId, name)
        }
    }

    private fun prefetchNodeNamesSilently() {
        nodeNamesLoadedOnce = true
        bgExec.execute {
            val names = LocalApiClient.getPeerNames()
            names.forEach { (id, nm) -> saveNodeName(id, nm) }
            if (names.isEmpty()) {
                val res = LocalApiClient.getCloudNodes()
                if (res.ok && res.raw != null) {
                    cacheCloudNodeNames(parseCloudNodes(res.raw))
                }
            }
            uiHandler.post { refreshUi() }
        }
    }

    private fun cacheCloudNodeNames(nodes: List<CloudNodeItem>) {
        for (n in nodes) {
            saveNodeName(n.nodeId, n.name)
        }
    }

    private fun parseCloudNodes(resp: JSONObject): List<CloudNodeItem> {
        val arr = extractNodeArray(resp) ?: return emptyList()
        val result = mutableListOf<CloudNodeItem>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val nid = item.optString("node_id").ifBlank { item.optString("id") }
            if (nid.isBlank()) continue
            val name = item.optString("node_name")
                .ifBlank { item.optString("name") }
                .ifBlank { nid }
            val vip = normalizeIp(
                item.optString("node_ip")
                    .ifBlank { item.optString("virtual_ip") }
                    .ifBlank { item.optString("vpn_ip") }
            )
            val vpnType = normalizeVpnType(item.optString("vpn_type", "gnb"))
            val rawStatus = item.opt("node_status") ?: item.opt("status")
            val statusCode = parseNodeStatusCode(rawStatus)
            val statusLabel = when (statusCode) {
                -1 -> "未配置"
                0 -> "已禁用"
                1 -> "已配置(离线)"
                2 -> "在线使用中"
                99 -> "维护中"
                else -> "已配置"
            }
            val isAvailable = statusCode == -1
            val isInUse = statusCode == 1 || statusCode == 2 || statusCode == 99
            result.add(
                CloudNodeItem(
                    nodeId = nid,
                    name = name,
                    virtualIp = vip,
                    vpnType = vpnType,
                    statusCode = statusCode,
                    statusLabel = statusLabel,
                    isAvailable = isAvailable,
                    isInUse = isInUse
                )
            )
        }
        return result
    }

    private fun parseNodeStatusCode(raw: Any?): Int {
        if (raw is Number) return raw.toInt()
        val s = raw?.toString()?.trim()?.lowercase() ?: return -1
        s.toIntOrNull()?.let { return it }
        return when (s) {
            "unconfigured", "pending", "new" -> -1
            "disabled", "inactive" -> 0
            "enabled", "offline" -> 1
            "online", "active" -> 2
            "maintenance" -> 99
            else -> 1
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

    private fun saveAndroidVpnConf() {
        val dir = GnbVpnService.resolveEffectiveConfDir(this)
        dir.mkdirs()
        // IPv6 隧道开关已下线：保留配置文件里已有的值（缺省 off），不再在 UI 暴露。
        val keepIpv6 = File(dir, "android_vpn.conf").takeIf { it.isFile }?.let { f ->
            runCatching {
                f.readLines().firstOrNull { it.trimStart().startsWith("ipv6_route") }
                    ?.substringAfter('=', "")?.trim()?.lowercase()
            }.getOrNull()
        }.takeUnless { it.isNullOrBlank() } ?: "off"
        val lines = mutableListOf(
            "mode=${selectedMode.wireValue}",
            "ipv6_route=$keepIpv6"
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

    // 账号面板：已登录 = 只展示账号 + 退出；未登录 = 展示登录表单。
    // 之前不管登录与否都把表单摆在最上面，刷新后看起来像"登录态丢了"。
    private fun applyAccountState(st: AgentState) {
        if (!::loggedInBox.isInitialized) return
        loggedInBox.visibility = if (st.loggedIn) View.VISIBLE else View.GONE
        loginFormBox.visibility = if (st.loggedIn) View.GONE else View.VISIBLE
        if (st.loggedIn) {
            accountEmailView.text = st.email.ifBlank { "—" }
        }
    }

    private fun refreshUi() {
        val running = GnbNative.nativeIsRunning()
        val reconnecting = GnbVpnService.isReconnecting
        val statusFile = GnbVpnService.getStatusFile(this)
        val rawStatus = if (statusFile.isFile) statusFile.readText().trim() else "STOPPED"
        val st = MynetAgentNative.getState()
        val effConf = GnbVpnService.resolveEffectiveConfDir(this)
        val hasConf = File(effConf, "node.conf").isFile

        // 顶部标题区保持干净：连接/重连/状态一切只在主卡片与心跳条体现，不改这里的文案。
        topSubtitleView.text = "私人加密组网"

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
        selfOverlayIp = ip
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

        // Display Node Name prominently, with ID & account in subtle meta line
        val friendlyName = when {
            st.nodeId.isNotBlank() -> displayNodeName(st.nodeId)
            hasConf -> "本地配置节点"
            else -> "未绑定设备"
        }
        nodeNameTitleView.text = friendlyName

        // 卡片布局固定：不靠 visibility 增删行，避免连接瞬间卡片塌缩/跳动
        if (running && ip.isNotBlank()) {
            virtualIpView.text = ip
            virtualIpView.setTextColor(Color.parseColor("#1D4ED8"))
            topIpPill.text = "● $ip"
            topIpPill.visibility = View.VISIBLE
        } else {
            virtualIpView.text = "—"
            virtualIpView.setTextColor(Color.parseColor("#94A3B8"))
            topIpPill.visibility = View.GONE
        }

        metaIdView.text = st.nodeId.ifBlank { "—" }
        metaAccountView.text = if (st.loggedIn) st.email.ifBlank { "—" } else "免登录设备"
        metaControlView.text = if (st.wsConnected) "WS 已连" else "WS 未连"
        metaHeartbeatView.text = when {
            st.heartbeatOk && st.lastHeartbeatAt > 0 -> {
                val ago = ((System.currentTimeMillis() / 1000L) - st.lastHeartbeatAt).coerceAtLeast(0)
                "正常 · ${ago}s 前"
            }
            st.nodeId.isNotBlank() -> "待上报"
            st.lastError.isNotBlank() -> "失败"
            else -> "—"
        }
        metaEgressView.text = st.observedIp.ifBlank { "—" }
        applyAccountState(st)
        metaHintView.text = if (st.lastError.isNotBlank()) formatApiError(st.lastError) else "—"
        metaHintView.setTextColor(Color.parseColor(if (st.lastError.isNotBlank()) "#B45309" else "#94A3B8"))

        metricsRow.visibility = View.VISIBLE
        metricTotalView.visibility = View.VISIBLE
        if (running) {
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
            metricUptimeVal.text = "00:00:00"
            metricPeersVal.text = "0 / $peersTotal"
            metricSpeedVal.text = "0 B/s"
            metricTotalView.text = "累计流量: —"
            lastRxBytes = -1L
            lastTxBytes = -1L
            lastSampleMs = 0L
        }

        if (activeTab == 0) {
            renderPeersCards()
        }

        if (activeTab == 1 && settingsSubTab == 3) {
            val wsText = if (st.wsConnected) "wss 已连接" else "wss 未连接"
            val hbText = when {
                st.heartbeatOk -> "正常"
                st.lastError.isNotBlank() -> "失败"
                else -> "未上报"
            }
            confSourceView.text = "配置目录: ${effConf.absolutePath}" +
                if (hasConf) " (✓ node.conf)" else " (✗ 缺 node.conf，请去【设置 → 设备绑定 / 账号网关】认领)" +
                "\n网关: $wsText · 心跳: $hbText" +
                if (st.lastError.isNotBlank()) "\n最近错误: ${st.lastError}" else ""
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
            peersCountHeader.text = "互联设备"
            peersContainer.addView(TextView(this).apply {
                text = "连接后可查看实时互联设备、直连/中继状态与延迟。"
                textSize = 13f
                setTextColor(Color.parseColor("#64748B"))
                setPadding(0, dp(6), 0, dp(4))
            })
            return
        }
        val raw = runCatching { GnbNative.nativeGetPeersJson() }.getOrDefault("[]")
        val arr = runCatching { JSONArray(raw) }.getOrNull()
        if (arr == null || arr.length() == 0) {
            peersCountHeader.text = "互联设备"
            peersContainer.addView(TextView(this).apply {
                text = "正在探测互联节点..."
                textSize = 13f
                setTextColor(Color.parseColor("#64748B"))
                setPadding(0, dp(6), 0, dp(4))
            })
            return
        }
        val rows = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        fun isOnline(p: JSONObject) = p.optBoolean("direct") || p.optLong("latency_ms", 0) > 0
        val online = rows.filter { isOnline(it) }.sortedWith(
            compareByDescending<JSONObject> { it.optBoolean("direct") }
                .thenBy { it.optLong("latency_ms", Long.MAX_VALUE) }
        )
        val offline = rows.filterNot { isOnline(it) }
        peersCountHeader.text = "互联设备（在线 ${online.size} · 离线 ${offline.size}）"

        val selfId = MynetAgentNative.getState().nodeId
        if (selfId.isNotBlank()) {
            val selfObj = JSONObject()
                .put("id", selfId)
                .put("ip", selfOverlayIp)
                .put("direct", true)
                .put("latency_ms", 0)
                .put("rx", 0)
                .put("tx", 0)
            peersContainer.addView(peerRowCard(selfObj, true, selfId) { showPeerDetail(selfObj, true) })
        }
        if (online.isNotEmpty()) {
            peersContainer.addView(peerGroupLabel("在线 ${online.size}", "#15803D"))
            online.forEach { peersContainer.addView(peerRowCard(it, true, selfId)) }
        }
        if (offline.isNotEmpty()) {
            val label = TextView(this).apply {
                text = if (offlineExpanded) "离线 ${offline.size}  ▾ 收起" else "离线 ${offline.size}  ▸ 展开"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(dp(2), dp(10), 0, dp(6))
                setOnClickListener {
                    offlineExpanded = !offlineExpanded
                    renderPeersCards()
                }
            }
            peersContainer.addView(label)
            if (offlineExpanded) {
                offline.forEach { peersContainer.addView(peerRowCard(it, false, selfId)) }
            }
        }
    }

    private fun peerGroupLabel(text: String, colorHex: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.parseColor(colorHex))
        setPadding(dp(2), dp(10), 0, dp(6))
    }

    private fun peerRowCard(
        p: JSONObject,
        online: Boolean,
        selfId: String,
        onClick: (() -> Unit)? = null,
    ): LinearLayout {
        val ip = p.optString("ip").ifBlank { "-" }
        val nodeId = p.optString("id")
        val peerName = displayNodeName(nodeId)
        val direct = p.optBoolean("direct")
        val latMs = p.optLong("latency_ms", 0)
        val rx = p.optLong("rx", 0)
        val tx = p.optLong("tx", 0)
        val isSelf = nodeId.isNotBlank() && nodeId == selfId

        val rowCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg("#F8FAFC", 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            alpha = if (online) 1f else 0.62f
            setOnClickListener {
                if (onClick != null) onClick() else showPeerDetail(p, isSelf)
            }
        }

        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        leftCol.addView(TextView(this).apply {
            text = when {
                isSelf && peerName != nodeId -> "$peerName（本机）  $ip"
                peerName != nodeId -> "$peerName  ($ip)"
                else -> ip
            }
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        })
        leftCol.addView(TextView(this).apply {
            text = "↓${fmtBytes(rx)} ↑${fmtBytes(tx)} · ID $nodeId"
            textSize = 11.5f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(2), 0, 0)
        })

        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        val badgeText = when {
            isSelf -> "本机"
            !online -> "离线"
            direct -> "直连"
            else -> "中继"
        }
        val badgeFg = when {
            !online -> "#64748B"
            isSelf -> "#1D4ED8"
            direct -> "#15803D"
            else -> "#B45309"
        }
        val badgeBg = when {
            !online -> "#E2E8F0"
            isSelf -> "#DBEAFE"
            direct -> "#DCFCE7"
            else -> "#FEF3C7"
        }
        rightCol.addView(TextView(this).apply {
            text = badgeText
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(badgeFg))
            background = roundBg(badgeBg, 8)
            setPadding(dp(8), dp(2), dp(8), dp(2))
        })
        rightCol.addView(TextView(this).apply {
            text = if (latMs > 0) "${latMs} ms" else "-"
            textSize = 11.5f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(3), 0, 0)
        })

        rowCard.addView(leftCol)
        rowCard.addView(rightCol)
        return rowCard
    }

    private fun showPeerDetail(p: JSONObject, isSelf: Boolean) {
        val ip = p.optString("ip").ifBlank { "-" }
        val nodeId = p.optString("id")
        val peerName = displayNodeName(nodeId)
        val direct = p.optBoolean("direct")
        val latMs = p.optLong("latency_ms", 0)
        val rx = p.optLong("rx", 0)
        val tx = p.optLong("tx", 0)
        val online = direct || latMs > 0
        val st = MynetAgentNative.getState()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), 0)
        }
        fun detailRow(label: String, value: String) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(7), 0, dp(7))
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(Color.parseColor("#64748B"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(TextView(this).apply {
                text = value
                textSize = 13f
                setTextColor(Color.parseColor("#0F172A"))
                gravity = Gravity.END
                setTypeface(null, Typeface.BOLD)
            })
            col.addView(row)
        }

        detailRow("设备", if (peerName != nodeId) peerName else "未命名设备")
        detailRow("节点 ID", nodeId.ifBlank { "-" })
        detailRow("虚拟 IP", ip)
        detailRow("状态", when {
            !online -> "离线"
            isSelf -> "本机 · 在线"
            else -> "在线"
        })
        detailRow("链路", when {
            !online -> "不可达"
            direct -> "直连"
            else -> "中继"
        })
        if (latMs > 0) detailRow("延迟", "${latMs} ms")
        detailRow("收 / 发", "↓${fmtBytes(rx)}  ↑${fmtBytes(tx)}")

        // 自己的设备给详细信息；朋友的只给基础信息
        if (isSelf) {
            val running = GnbNative.nativeIsRunning()
            detailRow("隧道", if (running) "运行中 · tun0" else "未运行")
            detailRow("路由模式", if (selectedMode == GnbRouteMode.RULE) "智能分流（规则）" else "全局模式")
            detailRow("网关", st.gateway.ifBlank { "-" })
            detailRow("心跳上报", when {
                st.heartbeatOk -> "正常" + if (st.lastHeartbeatAt > 0) " · ${fmtAgo(st.lastHeartbeatAt)}" else ""
                st.lastError.isNotBlank() -> "失败"
                else -> "尚未上报"
            })
            if (st.observedIp.isNotBlank()) detailRow("公网出口", st.observedIp)
            if (st.bundleRevision > 0) detailRow("配置版本", "rev ${st.bundleRevision}")
            if (st.email.isNotBlank()) detailRow("账号", st.email)
        }

        AlertDialog.Builder(this)
            .setTitle(if (isSelf) "本机设备详情" else "互联设备详情")
            .setView(col)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun fmtAgo(ts: Long): String {
        val sec = (System.currentTimeMillis() / 1000 - ts).coerceAtLeast(0)
        return when {
            sec < 60 -> "${sec} 秒前"
            sec < 3600 -> "${sec / 60} 分钟前"
            else -> "${sec / 3600} 小时前"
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
            val picked = BooleanArray(apps.size) { selectedAppPkgs.contains(apps[it].first) }
            val title = if (appProxyMode == AppProxyMode.ALLOW) "选择走隧道的应用" else "选择不走隧道的应用"

            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(6), dp(18), 0)
            }

            val summary = TextView(this).apply {
                textSize = 12.5f
                setTextColor(Color.parseColor("#475569"))
                setPadding(0, dp(2), 0, dp(8))
            }
            root.addView(summary)

            val search = EditText(this).apply {
                hint = "搜索应用名或包名"
                textSize = 13.5f
                isSingleLine = true
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = roundBg("#F1F5F9", 12)
                setCompoundDrawablesWithIntrinsicBounds(android.R.drawable.ic_menu_search, 0, 0, 0)
                compoundDrawablePadding = dp(8)
            }
            root.addView(search)

            val listScroll = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(360)
                ).apply { topMargin = dp(8) }
                isFillViewport = true
            }
            val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            listScroll.addView(listCol)
            root.addView(listScroll)

            fun updateSummary() {
                val n = picked.count { it }
                summary.text = "已选 $n 个应用 · 共 ${apps.size} 个·点击行即可勾选"
            }

            fun render() {
                listCol.removeAllViews()
                val q = search.text.toString().trim().lowercase()
                var shown = 0
                for ((i, app) in apps.withIndex()) {
                    val pkg = app.first
                    val label = app.second
                    if (q.isNotEmpty() && !label.lowercase().contains(q) && !pkg.lowercase().contains(q)) continue
                    shown++
                    val checked = picked[i]
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(8), dp(8), dp(8), dp(8))
                        background = roundBg(if (checked) "#EFF6FF" else "#FFFFFF", 12)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(2) }
                        setOnClickListener {
                            picked[i] = !picked[i]
                            render()
                            updateSummary()
                        }
                    }
                    val icon = runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()
                    if (icon != null) {
                        row.addView(ImageView(this).apply {
                            setImageDrawable(icon)
                            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(10) }
                        })
                    }
                    val nameCol = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    nameCol.addView(TextView(this).apply {
                        text = label
                        textSize = 13.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#0F172A"))
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    nameCol.addView(TextView(this).apply {
                        text = pkg
                        textSize = 11f
                        setTextColor(Color.parseColor("#94A3B8"))
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    row.addView(nameCol)
                    row.addView(CheckBox(this).apply {
                        isChecked = checked
                        isClickable = false
                        isFocusable = false
                    })
                    listCol.addView(row)
                }
                if (shown == 0) {
                    listCol.addView(TextView(this).apply {
                        text = "没有匹配的应用"
                        textSize = 13f
                        setTextColor(Color.parseColor("#94A3B8"))
                        setPadding(dp(6), dp(18), 0, dp(18))
                    })
                }
            }

            search.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { render() }
            })

            render()
            updateSummary()

            AlertDialog.Builder(this)
                .setTitle(title)
                .setView(root)
                .setPositiveButton("确定") { _, _ ->
                    selectedAppPkgs.clear()
                    apps.forEachIndexed { i, app -> if (picked[i]) selectedAppPkgs.add(app.first) }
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
