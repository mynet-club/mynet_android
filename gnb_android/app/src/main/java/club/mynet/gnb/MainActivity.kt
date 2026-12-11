package club.mynet.gnb

import android.app.AlertDialog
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Phase 2 Android UI:
 * - Embedded mynet_agent (libmynet_agent.so): gateway relay, login, QR/token claim, bundle sync, heartbeat
 * - 3-Tab layout: Connect / Nodes / Setup
 * - Seamless handoff to GnbVpnService + libgnb.so
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "gnb_android_prefs"
        private const val KEY_ROUTE_MODE = "route_mode"
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val bgExec = Executors.newSingleThreadExecutor()

    private var selectedMode: GnbRouteMode = GnbRouteMode.RULE
    private var activeTab = 0

    // Tab containers & nav buttons
    private lateinit var tabConnect: View
    private lateinit var tabNodes: View
    private lateinit var tabSetup: View
    private lateinit var navBtns: List<Button>

    // Connect tab views
    private lateinit var connectBadgeView: TextView
    private lateinit var connectMetaView: TextView
    private lateinit var heartbeatView: TextView
    private lateinit var connectToggleBtn: Button
    private lateinit var modeRuleBtn: Button
    private lateinit var modeGlobalBtn: Button
    private lateinit var metricsView: TextView
    private lateinit var confSourceView: TextView

    // Nodes tab views
    private lateinit var nodesStatusView: TextView
    private lateinit var nodesListContainer: LinearLayout
    private lateinit var peersView: TextView
    private lateinit var logView: TextView

    // Setup tab views
    private lateinit var tokenInput: EditText
    private lateinit var tokenResultView: TextView
    private lateinit var gatewayInput: EditText
    private lateinit var emailInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var tenantInput: EditText
    private lateinit var authResultView: TextView
    private lateinit var ipv6Check: CheckBox
    private lateinit var dnsInput: EditText

    private enum class AppProxyMode { ALL, ALLOW, DENY }

    private var appProxyMode: AppProxyMode = AppProxyMode.ALL
    private val selectedAppPkgs = linkedSetOf<String>()
    private var installedAppsCache: List<Pair<String, String>>? = null
    private lateinit var appModeBtns: List<Button>
    private lateinit var appPickBtn: Button

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            sendVpnAction(GnbVpnService.ACTION_START)
        } else {
            toast("VPN 权限被拒绝")
        }
    }

    private val qrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val scanned = result.data?.getStringExtra("SCAN_RESULT")
                ?: result.data?.getStringExtra("result")
                ?: result.data?.dataString
            if (!scanned.isNullOrBlank()) {
                tokenInput.setText(scanned)
                toast("已填入扫码结果，点击认领即可")
            }
        }
    }

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshUi()
            uiHandler.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        selectedMode = GnbRouteMode.fromString(prefs.getString(KEY_ROUTE_MODE, null)) ?: GnbRouteMode.RULE

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F4F6F9"))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        val topBar = TextView(this).apply {
            text = "MyNet Android"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        root.addView(topBar)

        val contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        tabConnect = buildConnectTab(prefs)
        tabNodes = buildNodesTab()
        tabSetup = buildSetupTab()
        contentHost.addView(tabConnect)
        contentHost.addView(tabNodes)
        contentHost.addView(tabSetup)

        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.WHITE)
            elevation = 8f
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val labels = listOf("连接", "节点与日志", "配置与账号")
        navBtns = labels.mapIndexed { idx, label ->
            Button(this).apply {
                text = label
                textSize = 13f
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { switchTab(idx) }
            }.also { navBar.addView(it) }
        }

        root.addView(contentHost)
        root.addView(navBar)
        setContentView(root)
        switchTab(0)

        // Start embedded mynet_agent (localapi + WS + heartbeat) in background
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
                    toast("Agent 启动提示: ${res.optString("error")}")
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
        uiHandler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    private fun switchTab(idx: Int) {
        activeTab = idx
        tabConnect.visibility = if (idx == 0) View.VISIBLE else View.GONE
        tabNodes.visibility = if (idx == 1) View.VISIBLE else View.GONE
        tabSetup.visibility = if (idx == 2) View.VISIBLE else View.GONE
        navBtns.forEachIndexed { i, b ->
            if (i == idx) {
                b.setBackgroundColor(Color.parseColor("#1D4ED8"))
                b.setTextColor(Color.WHITE)
            } else {
                b.setBackgroundColor(Color.TRANSPARENT)
                b.setTextColor(Color.parseColor("#475569"))
            }
        }
    }

    // ── Tab 1: Connect ──────────────────────────────────────────

    private fun buildConnectTab(prefs: android.content.SharedPreferences): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val statusCard = makeCard()
        connectBadgeView = TextView(this).apply {
            text = "● 未连接"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#64748B"))
        }
        connectMetaView = TextView(this).apply {
            text = "等待配置节点..."
            textSize = 13f
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, dp(6), 0, 0)
        }
        heartbeatView = TextView(this).apply {
            text = "控制面: 初始化中..."
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, 0)
        }
        statusCard.addView(connectBadgeView)
        statusCard.addView(connectMetaView)
        statusCard.addView(heartbeatView)

        connectToggleBtn = Button(this).apply {
            text = "一键连接"
            textSize = 17f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#16A34A", 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(54)
            ).apply { topMargin = dp(14) }
            setOnClickListener {
                if (GnbNative.nativeIsRunning()) {
                    connectBadgeView.text = "● 正在断开..."
                    sendVpnAction(GnbVpnService.ACTION_STOP)
                } else {
                    connectBadgeView.text = "● 正在连接 (${selectedMode.wireValue.uppercase()})..."
                    requestAndStartVpn()
                }
            }
        }

        val modeCard = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        modeCard.addView(sectionTitle("路由模式"))
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        modeRuleBtn = Button(this).apply {
            text = "规则分流 (Rule)"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(6) }
            setOnClickListener {
                selectedMode = GnbRouteMode.RULE
                prefs.edit().putString(KEY_ROUTE_MODE, selectedMode.wireValue).apply()
                updateModeButtons()
            }
        }
        modeGlobalBtn = Button(this).apply {
            text = "全局模式 (Global)"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(6) }
            setOnClickListener {
                selectedMode = GnbRouteMode.GLOBAL
                prefs.edit().putString(KEY_ROUTE_MODE, selectedMode.wireValue).apply()
                updateModeButtons()
            }
        }
        modeRow.addView(modeRuleBtn)
        modeRow.addView(modeGlobalBtn)
        modeCard.addView(modeRow)
        updateModeButtons()

        val metricCard = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        metricCard.addView(sectionTitle("隧道实时状态"))
        metricsView = TextView(this).apply {
            text = "尚未建立隧道"
            typeface = Typeface.MONOSPACE
            textSize = 12.5f
            setTextColor(Color.parseColor("#1E293B"))
            setPadding(0, dp(6), 0, 0)
        }
        confSourceView = TextView(this).apply {
            text = ""
            textSize = 11.5f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(6), 0, 0)
        }
        metricCard.addView(metricsView)
        metricCard.addView(confSourceView)

        col.addView(statusCard)
        col.addView(connectToggleBtn)
        col.addView(modeCard)
        col.addView(metricCard)
        scroll.addView(col)
        return scroll
    }

    private fun updateModeButtons() {
        val isRule = selectedMode == GnbRouteMode.RULE
        modeRuleBtn.background = roundBg(if (isRule) "#1D4ED8" else "#E2E8F0", 10)
        modeRuleBtn.setTextColor(if (isRule) Color.WHITE else Color.parseColor("#334155"))
        modeGlobalBtn.background = roundBg(if (!isRule) "#1D4ED8" else "#E2E8F0", 10)
        modeGlobalBtn.setTextColor(if (!isRule) Color.WHITE else Color.parseColor("#334155"))
    }

    // ── Tab 2: Nodes & Logs ─────────────────────────────────────

    private fun buildNodesTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val actionCard = makeCard()
        actionCard.addView(sectionTitle("节点配置与同步"))
        nodesStatusView = TextView(this).apply {
            text = "点击刷新拉取云端节点列表，或一键同步当前节点配置"
            textSize = 12.5f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(6), 0, dp(8))
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val syncBtn = Button(this).apply {
            text = "同步最新配置"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#0284C7", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(6) }
            setOnClickListener { runSyncBundle() }
        }
        val listBtn = Button(this).apply {
            text = "刷新云端节点"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#1D4ED8", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(6) }
            setOnClickListener { runFetchNodes() }
        }
        row.addView(syncBtn)
        row.addView(listBtn)
        actionCard.addView(nodesStatusView)
        actionCard.addView(row)

        nodesListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        actionCard.addView(nodesListContainer)

        val peersCard = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        peersCard.addView(sectionTitle("Peers 详情"))
        peersView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11.5f
            setTextColor(Color.parseColor("#1E293B"))
            setPadding(0, dp(6), 0, 0)
            text = "(隧道未运行)"
        }
        peersCard.addView(peersView)

        val logCard = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        logCard.addView(sectionTitle("GNB 运行日志 (std.log)"))
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(Color.parseColor("#1E293B"))
            setPadding(0, dp(6), 0, 0)
            text = "(暂无日志)"
        }
        logCard.addView(logView)

        col.addView(actionCard)
        col.addView(peersCard)
        col.addView(logCard)
        scroll.addView(col)
        return scroll
    }

    // ── Tab 3: Setup & Account ──────────────────────────────────

    private fun buildSetupTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        // Card 1: QR / Pairing Token Claim (Zero-login)
        val tokenCard = makeCard()
        tokenCard.addView(sectionTitle("扫码 / 配对码免登录认领"))
        tokenInput = EditText(this).apply {
            hint = "粘贴 64 位配对码、CLI 命令或二维码链接"
            textSize = 13f
            minLines = 2
        }
        val tokenBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        val pasteBtn = Button(this).apply {
            text = "粘贴"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(4) }
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()
                if (!clip.isNullOrBlank()) tokenInput.setText(clip) else toast("剪贴板为空")
            }
        }
        val scanBtn = Button(this).apply {
            text = "扫码"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(4); marginEnd = dp(4) }
            setOnClickListener { launchExternalScanner() }
        }
        val claimBtn = Button(this).apply {
            text = "立即认领"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#16A34A", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f)
                .apply { marginStart = dp(4) }
            setOnClickListener { runClaimToken() }
        }
        tokenBtnRow.addView(pasteBtn)
        tokenBtnRow.addView(scanBtn)
        tokenBtnRow.addView(claimBtn)
        tokenResultView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(6), 0, 0)
        }
        tokenCard.addView(tokenInput)
        tokenCard.addView(tokenBtnRow)
        tokenCard.addView(tokenResultView)

        // Card 2: Gateway & Account Login
        val authCard = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        authCard.addView(sectionTitle("网关与账号登录"))
        gatewayInput = EditText(this).apply {
            hint = "网络区网关，如 https://<slug>.mynet.club"
            textSize = 13.5f
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        emailInput = EditText(this).apply {
            hint = "账号邮箱"
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            textSize = 13.5f
        }
        passwordInput = EditText(this).apply {
            hint = "密码"
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = PasswordTransformationMethod.getInstance()
            textSize = 13.5f
        }
        tenantInput = EditText(this).apply {
            hint = "网络区 ID（数字，选填）：通用/专属网关自动识别；自建网关或多网络区账号必填"
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 13.5f
        }
        val authBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        val saveGwBtn = Button(this).apply {
            text = "保存网关"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(4) }
            setOnClickListener { runSaveGateway() }
        }
        val loginBtn = Button(this).apply {
            text = "登录"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#1D4ED8", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f)
                .apply { marginStart = dp(4); marginEnd = dp(4) }
            setOnClickListener { runLogin() }
        }
        val logoutBtn = Button(this).apply {
            text = "登出"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f)
                .apply { marginStart = dp(4) }
            setOnClickListener { runLogout() }
        }
        authBtnRow.addView(saveGwBtn)
        authBtnRow.addView(loginBtn)
        authBtnRow.addView(logoutBtn)
        authResultView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(6), 0, 0)
        }
        authCard.addView(gatewayInput)
        authCard.addView(emailInput)
        authCard.addView(passwordInput)
        authCard.addView(tenantInput)
        authCard.addView(authBtnRow)
        authCard.addView(authResultView)

        // Card 3: Android VPN Policy (android_vpn.conf)
        val policyCard = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        policyCard.addView(sectionTitle("本地 VPN 策略 (android_vpn.conf)"))
        ipv6Check = CheckBox(this).apply {
            text = "启用 IPv6 隧道路由 (64:ff9b::/96，5G 下建议关闭)"
            textSize = 13f
        }
        dnsInput = EditText(this).apply {
            hint = "自定义 DNS（逗号分隔，留空 Rule 模式用系统 DNS）"
            textSize = 13f
            setSingleLine(true)
        }
        val savePolicyBtn = Button(this).apply {
            text = "保存策略到当前配置目录"
            isAllCaps = false
            setOnClickListener { saveAndroidVpnConf() }
        }
        policyCard.addView(ipv6Check)
        policyCard.addView(dnsInput)

        policyCard.addView(sectionTitle("分应用代理").apply {
            setPadding(0, dp(10), 0, 0)
        })
        val appModeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        appModeBtns = AppProxyMode.values().mapIndexed { idx, mode ->
            val label = when (mode) {
                AppProxyMode.ALL -> "全部应用"
                AppProxyMode.ALLOW -> "仅选中应用"
                AppProxyMode.DENY -> "排除选中应用"
            }
            Button(this).apply {
                text = label
                textSize = 12f
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply {
                        if (idx > 0) marginStart = dp(4)
                        if (idx < 2) marginEnd = dp(4)
                    }
                setOnClickListener {
                    appProxyMode = mode
                    updateAppModeButtons()
                }
            }.also { appModeRow.addView(it) }
        }
        policyCard.addView(appModeRow)
        appPickBtn = Button(this).apply {
            text = "选择应用"
            isAllCaps = false
            setOnClickListener { showAppPicker() }
        }
        policyCard.addView(appPickBtn)
        loadExistingVpnPolicy()
        updateAppModeButtons()

        policyCard.addView(savePolicyBtn)

        col.addView(tokenCard)
        col.addView(authCard)
        col.addView(policyCard)
        scroll.addView(col)
        return scroll
    }

    // ── Agent Actions ───────────────────────────────────────────

    private fun launchExternalScanner() {
        val intent = Intent("com.google.zxing.client.android.SCAN").apply {
            putExtra("SCAN_MODE", "QR_CODE_MODE")
        }
        runCatching {
            qrScanLauncher.launch(intent)
        }.onFailure {
            toast("未检测到兼容的扫码 App，请用系统相机扫码后复制链接/配对码粘贴")
        }
    }

    private fun runClaimToken() {
        val raw = tokenInput.text.toString().trim()
        if (raw.isEmpty()) {
            toast("请先输入或粘贴配对码")
            return
        }
        tokenResultView.text = "正在生成本地密钥并向网关认领节点..."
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
                    tokenResultView.text = "✓ 认领并同步成功！节点: $nid\n现在可以回到【连接】页一键连接。"
                    toast("节点 $nid 配置就绪")
                    refreshUi()
                } else {
                    tokenResultView.text = "✗ 认领失败: ${resp.optString("error")}"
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
                    authResultView.text = "✗ ${resp.optString("error")}"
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
            authResultView.text = "✗ 网络区 ID 须为纯数字（如 9007199254740991）；邀请码仅用于注册，不用于登录"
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
                    authResultView.text = "✓ 登录成功: ${resp.optString("email", email)} (租户 ${resp.optString("tenant_id", "-")})\n请切换到【节点与日志】页选择节点。"
                    toast("登录成功")
                    refreshUi()
                } else {
                    val errRaw = resp.optString("error")
                    val friendly = formatApiError(errRaw)
                    val hint = if (friendly.contains("租户") || friendly.contains("网络区") ||
                        errRaw.contains("tenant", true) || errRaw.contains("403")
                    ) {
                        "\n提示：通用网关（gw.mynet.club）一般会自动识别网络区；若仍失败，请在上方填入数字网络区 ID，" +
                            "或把网关改为专属网络区域名（https://<slug>.mynet.club）。"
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
        nodesStatusView.text = "正在向网关拉取最新配置包..."
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val resp = runCatching { JSONObject(MynetAgentNative.nativeSyncBundle(true)) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            uiHandler.post {
                if (resp.optBoolean("ok", false)) {
                    val nid = resp.optString("node_id")
                    val rev = resp.optLong("bundle_revision")
                    nodesStatusView.text = "✓ 配置已同步 (节点 $nid, rev=$rev)" +
                        if (GnbNative.nativeIsRunning()) "\n提示：如路由有变，请在【连接】页断开重连生效。" else ""
                    toast("配置同步完成")
                    refreshUi()
                } else {
                    nodesStatusView.text = "✗ 同步失败: ${resp.optString("error")}"
                }
            }
        }
    }

    private fun runFetchNodes() {
        nodesStatusView.text = "正在拉取云端节点列表..."
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val resp = runCatching { JSONObject(MynetAgentNative.nativeListNodes()) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            uiHandler.post {
                nodesListContainer.removeAllViews()
                if (!resp.optBoolean("ok", false)) {
                    nodesStatusView.text = "✗ 获取失败: ${resp.optString("error")}"
                    return@post
                }
                val arr = extractNodeArray(resp)
                if (arr == null || arr.length() == 0) {
                    nodesStatusView.text = "当前账号暂无节点（请先在【配置与账号】页登录，或在控制台创建节点）"
                    return@post
                }
                nodesStatusView.text = "共 ${arr.length()} 个云端节点，点击即可认领并下发配置："
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val nid = item.optString("node_id").ifBlank { item.optString("id") }
                    val name = item.optString("name").ifBlank { item.optString("node_name", nid) }
                    val vip = normalizeIp(item.optString("virtual_ip").ifBlank { item.optString("vpn_ip", "") })
                    val vpnType = normalizeVpnType(item.optString("vpn_type", "gnb"))
                    val btn = Button(this).apply {
                        text = "$name  ($nid)\nIP: ${vip.ifBlank { "-" }}  ·  $vpnType"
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
        if (s.isEmpty() || s.equals("null", true) || s.contains('.')) return ""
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
        nodesStatusView.text = "正在认领节点 $name ($nodeId) 并同步配置..."
        bgExec.execute {
            val resp = runCatching { JSONObject(MynetAgentNative.nativeClaimNode(nodeId)) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            uiHandler.post {
                if (resp.optBoolean("ok", false)) {
                    nodesStatusView.text = "✓ 已切换到节点 $name ($nodeId)，配置已就绪！"
                    toast("已切换到 $name")
                    refreshUi()
                } else {
                    nodesStatusView.text = "✗ 认领失败: ${resp.optString("error")}"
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
            toast("已写入 ${dir.name}/android_vpn.conf")
        }.onFailure {
            toast("写入失败: ${it.message}")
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
        if (action == GnbVpnService.ACTION_START) {
            intent.putExtra(GnbVpnService.EXTRA_MODE, selectedMode.wireValue)
        }
        if (action == GnbVpnService.ACTION_START && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        uiHandler.postDelayed({ refreshUi() }, 400)
    }

    private fun refreshUi() {
        val running = GnbNative.nativeIsRunning()
        val statusFile = GnbVpnService.getStatusFile(this)
        val rawStatus = if (statusFile.isFile) statusFile.readText().trim() else "STOPPED"
        val st = MynetAgentNative.getState()
        val effConf = GnbVpnService.resolveEffectiveConfDir(this)
        val hasConf = File(effConf, "node.conf").isFile

        if (running) {
            connectBadgeView.text = "● 已连接"
            connectBadgeView.setTextColor(Color.parseColor("#16A34A"))
            connectToggleBtn.text = "断开连接"
            connectToggleBtn.background = roundBg("#DC2626", 14)
        } else {
            val isErr = rawStatus.contains("ERROR")
            connectBadgeView.text = if (isErr) "● 启动失败" else "● 未连接"
            connectBadgeView.setTextColor(Color.parseColor(if (isErr) "#DC2626" else "#64748B"))
            connectToggleBtn.text = "一键连接"
            connectToggleBtn.background = roundBg("#16A34A", 14)
        }

        val nodeLabel = st.nodeId.ifBlank { if (hasConf) "本地手动配置" else "未配置" }
        val gwLabel = st.gateway.ifBlank { "未设置网关" }
        val acctLabel = if (st.loggedIn) st.email else "免登录/未登录"
        connectMetaView.text = "节点: $nodeLabel  ·  账号: $acctLabel\n网关: $gwLabel"

        val wsText = if (st.wsConnected) "WS 已连" else "WS 待连"
        val hbText = when {
            st.heartbeatOk && st.lastHeartbeatAt > 0 -> {
                val ago = ((System.currentTimeMillis() / 1000L) - st.lastHeartbeatAt).coerceAtLeast(0)
                "心跳正常 (${ago}s前)"
            }
            st.nodeId.isNotBlank() -> "心跳待上报"
            else -> "未认领节点"
        }
        val obs = if (st.observedIp.isNotBlank()) " · 出口 ${st.observedIp}" else ""
        heartbeatView.text = "控制面: $wsText · $hbText$obs" +
            if (st.lastError.isNotBlank()) "\n提示: ${st.lastError}" else ""

        metricsView.text = if (running) {
            rawStatus
        } else if (rawStatus.startsWith("RUNNING")) {
            "隧道未运行（上次状态已失效）"
        } else {
            rawStatus
        }
        confSourceView.text = "配置目录: ${effConf.absolutePath}" +
            if (hasConf) " (✓ node.conf)" else " (✗ 缺 node.conf，请去【配置与账号】认领)"

        if (activeTab == 1) {
            renderPeers()
            val logFile = File(GnbVpnService.getRunDir(this), "logs/std.log")
            logView.text = if (logFile.isFile) {
                runCatching { logFile.readLines().takeLast(60).joinToString("\n") }
                    .getOrElse { "读取日志失败: ${it.message}" }
            } else {
                "(暂无 std.log)"
            }
        }
    }

    private fun renderPeers() {
        if (!GnbNative.nativeIsRunning()) {
            peersView.text = "(隧道未运行)"
            return
        }
        val raw = runCatching { GnbNative.nativeGetPeersJson() }.getOrDefault("[]")
        val arr = runCatching { JSONArray(raw) }.getOrNull()
        if (arr == null || arr.length() == 0) {
            peersView.text = "(暂无 Peers)"
            return
        }
        val rows = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            .sortedWith(compareByDescending<org.json.JSONObject> { it.optBoolean("direct") }
                .thenBy { it.optLong("latency_ms", Long.MAX_VALUE) })
        peersView.text = rows.joinToString("\n") { p ->
            val ip = p.optString("ip").ifBlank { "-" }
            val path = if (p.optBoolean("direct")) "直连" else "中继"
            val lat = if (p.optLong("latency_ms", 0) > 0) "${p.optLong("latency_ms")}ms" else "-"
            "· $ip  $path  $lat  ↓${fmtBytes(p.optLong("rx"))} ↑${fmtBytes(p.optLong("tx"))}\n  node ${p.optString("id")}"
        }
    }

    private fun fmtBytes(v: Long): String = when {
        v >= 1024L * 1024 * 1024 -> String.format("%.2fG", v / 1024.0 / 1024 / 1024)
        v >= 1024L * 1024 -> String.format("%.1fM", v / 1024.0 / 1024)
        v >= 1024L -> String.format("%.1fK", v / 1024.0)
        else -> "${v}B"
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
                    appProxyMode = AppProxyMode.ALLOW
                    selectedAppPkgs.clear()
                    value.split(',', ' ').filter { it.isNotEmpty() }.forEach { selectedAppPkgs.add(it) }
                }
                "disallowed_apps" -> {
                    appProxyMode = AppProxyMode.DENY
                    selectedAppPkgs.clear()
                    value.split(',', ' ').filter { it.isNotEmpty() }.forEach { selectedAppPkgs.add(it) }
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
        textSize = 14f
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
