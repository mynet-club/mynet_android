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
        val kind: DeviceKind,
        val heartbeat: Long,
        val deviceStatus: String,
        val machineUnbound: Boolean,
        val isInUse: Boolean       // true if configured/online (1, 2, 99)
    )

    private val uiHandler = Handler(Looper.getMainLooper())
    private val bgExec = Executors.newFixedThreadPool(4)
    private val refreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private var lastBtnBgState: String = ""
    private val btnBgGreen by lazy { roundBg("#16A34A", 14) }
    private val btnBgRed by lazy { roundBg("#FFE8EB", 14) }
    private val btnBgGray by lazy { roundBg("#64748B", 14) }

    private var selectedMode: GnbRouteMode = GnbRouteMode.RULE
    private var activeTab = 0          // 0=连接, 1=节点, 2=设置
    private var settingsSubTab = 0     // 0=设备绑定, 1=账号网关, 2=网络分流, 3=诊断日志
    private var editingGateway = false
    private var accountScope = emptyList<String>()
    private var accountGeneration = 0
    private var expired = false
    private var presence = emptyMap<String, String>()
    private var activeUnbound = false
    private var nextCloudRead = 0L
    private var cloudBusy = false

    private fun scope(st: AgentState) = listOf(st.gateway, st.tenantId, st.email, st.nodeId, st.loggedIn.toString())

    private var cloudProfiles = emptyMap<String, CloudNodeItem>()
    private data class RateSample(val time: Long, val session: Long, val rx: Long, val tx: Long, val path: PeerPath)
    private val nodeSamples = mutableMapOf<String, RateSample>()
    private val rates = mutableMapOf<String, String>()
    private val rowUpdates = mutableMapOf<String, (JSONObject) -> Unit>()
    private val night get() = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
    private fun ink(light: String, dark: String) = if (night) dark else light
    private fun JSONObject.path() = PeerPath.resolve(optString("connection_status"), optBoolean("direct"), optString("transport"), optBoolean("lan_direct"))

    private fun samplePeer(p: JSONObject) {
        val id = p.optString("id")
        val next = RateSample(android.os.SystemClock.elapsedRealtime(), p.optLong("session"), p.optLong("rx", -1), p.optLong("tx", -1), p.path())
        val old = nodeSamples[id]
        if (old != null && next.time - old.time < 250 && next.session == old.session && next.path == old.path) return
        nodeSamples[id] = next
        rates.remove(id)
        if (old == null || old.session != next.session || next.session <= 0 || old.path != next.path || next.path == PeerPath.N ||
            old.rx < 0 || old.tx < 0 || next.rx < old.rx || next.tx < old.tx) return
        val elapsed = next.time - old.time
        if (elapsed !in 250L..10000L) return
        fun rate(delta: Long) = fmtBytes((delta * 1000.0 / elapsed).toLong()) + "/s"
        rates[id] = "↓" + rate(next.rx - old.rx) + "  ↑" + rate(next.tx - old.tx)
    }

    private fun resetAccount() {
        cloudProfiles = emptyMap()
        nodeSamples.clear()
        rates.clear()
        rowUpdates.clear()
        accountGeneration++
        expired = false
        presence = emptyMap()
        activeUnbound = false
        nextCloudRead = 0L
        cloudBusy = false
        lastPeersSnapshot = ""
    }

    private fun heartbeatOnline(id: String): Boolean {
        val item = cloudProfiles[id] ?: return false
        return deviceOnline(item.deviceStatus, item.heartbeat)
    }

    private fun deviceLabel(id: String) = when (presence[id]) {
        "online" -> if (heartbeatOnline(id)) "管理在线" else "管理未知"
        "offline" -> "管理离线"
        "unmanaged" -> "未托管"
        else -> "管理未知"
    }

    private fun updatePresence(st: AgentState) {
        if (accountScope != scope(st)) {
            resetAccount()
            accountScope = scope(st)
        }
        if (!st.loggedIn || expired || cloudBusy || android.os.SystemClock.elapsedRealtime() < nextCloudRead) return
        cloudBusy = true
        val generation = accountGeneration
        bgExec.execute {
            val res = LocalApiClient.getCloudNodes()
            val nodes = if (res.ok && res.raw != null) parseCloudNodes(res.raw) else emptyList()
            uiHandler.post {
                if (generation != accountGeneration || isDestroyed) return@post
                cloudBusy = false
                nextCloudRead = android.os.SystemClock.elapsedRealtime() + 60000L
                expired = res.needLogin
                cacheCloudNodeNames(nodes)
                activeUnbound = nodes.any { it.nodeId == st.nodeId && it.machineUnbound }
                cloudProfiles = nodes.associateBy { it.nodeId }
                presence = nodes.associate { it.nodeId to it.deviceStatus }
                lastPeersSnapshot = ""
                if (expired && ::authResultView.isInitialized) authResultView.text = "账号登录已失效，请重新登录。"
                refreshUi()
            }
        }
    }


    // Local cache: nodeId -> node_name (used for Home hero card & Peers cards)
    private val nodeNameCache = ConcurrentHashMap<String, String>()

    // Throughput delta state
    private var lastRxBytes: Long = -1L
    private var lastTxBytes: Long = -1L
    private var lastSampleMs: Long = 0L
    private var checkingConfig = false
    private var lastConnectedBundleRev: Long = 0L

    // Branded Title Area views
    private lateinit var topSubtitleView: TextView
    private lateinit var topIpPill: TextView

    // Main tab containers & bottom nav buttons (3 tabs: 连接 / 节点 / 设置)
    private lateinit var tabConnect: View
    private lateinit var tabNodes: View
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
    private lateinit var metaDomesticIpRow: LinearLayout
    private lateinit var metaDomesticIpLabel: TextView
    private lateinit var metaDomesticIpView: TextView
    private lateinit var metaProxyIpRow: LinearLayout
    private lateinit var metaProxyIpView: TextView
    private lateinit var metaHintView: TextView
    private lateinit var connectToggleBtn: Button
    private lateinit var metricsRow: LinearLayout
    private lateinit var metricUptimeVal: TextView
    private lateinit var metricPeersVal: TextView
    private lateinit var metricSpeedVal: TextView
    private lateinit var metricTotalView: TextView
    private lateinit var modeSummaryView: TextView
    private lateinit var proxyExitStatusView: TextView
    private var probeSummary: TextView? = null
    private lateinit var cleanDnsStatusView: TextView
    private lateinit var networkQualityView: TextView
    private lateinit var peersCountHeader: TextView
    // 本机 overlay IP（从 status.txt 解析），供互联设备列表里的「本机」行显示
    private var selfOverlayIp: String = ""
    // 离线设备默认折叠，避免几十个不可达节点把页面撑长
    private var offlineExpanded = false
    private var lastPeersSnapshot: String = ""
    @Volatile
    private var logReadInFlight = false
    private lateinit var peersContainer: LinearLayout

    private val regexIp = Regex("ip=([0-9.]+)")
    private val regexPeers = Regex("peers=(\\d+)/(\\d+)")
    private val regexRx = Regex("rx=(\\d+)B")
    private val regexTx = Regex("tx=(\\d+)B")

    private var currentProxyExitId: String = ""
    private val exitMonitor = ExitMonitor()
    private var displayedExit = ""
    private var currentProxyExitWanIp: String = ""
    // Tab 2 (Settings) grouped menu & detail sub-panels
    private lateinit var settingsMenuView: View
    private lateinit var settingsDetailHost: View
    private lateinit var settingsDetailTitle: TextView
    private lateinit var settingsMenuAuthSub: TextView
    private lateinit var settingsMenuBindSub: TextView
    private lateinit var settingsMenuGwSub: TextView
    private lateinit var settingsMenuDomainSub: TextView
    private lateinit var settingsMenuNetSub: TextView
    private lateinit var settingsSubPanels: List<View>
    private lateinit var tokenInput: EditText
    private lateinit var tokenResultView: TextView
    private lateinit var gatewayChipText: TextView
    private lateinit var gatewayToggleBtn: TextView
    private lateinit var gatewayEditBox: LinearLayout
    private lateinit var gatewayInput: EditText
    private lateinit var applyGwBtn: Button
    private lateinit var gatewayStatusView: TextView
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

    private val album by lazy { AlbumBackup(applicationContext) }
    private var albumPin: String? = null
    private var albumSubtitle: TextView? = null
    private val albumPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val pin=albumPin
        albumPin=null
        if (pin!=null && album.permitted()) {
            runCatching { album.enable(pin) }.onFailure { toast("无法安排后台备份") }
            albumSubtitle?.text=album.summary()
        } else toast("未授予完整访问，自动备份保持关闭")
    }
    private fun configureAlbum(){
        if(album.enabled()){
            AlertDialog.Builder(this).setTitle("相册自动备份").setMessage(album.summary())
                .setPositiveButton("关闭自动备份"){_,_->album.disable();albumSubtitle?.text=album.summary()}
                .setNegativeButton("保持开启",null).show()
            return
        }
        bgExec.execute {
            val dest=runCatching { album.preview() }.getOrNull()
            runOnUiThread {
                if(isFinishing||isDestroyed)return@runOnUiThread
                if(dest==null){toast("请先连接组网，并手动备份一张照片到自己的电脑");return@runOnUiThread}
                AlertDialog.Builder(this).setTitle("允许自动备份全部照片和视频？")
                    .setMessage("接收设备：${dest.second}。仅在充电、非计费网络和组网可用时扫描本机相册，首次备份全部，之后备份新增和变更。不会删除原件。")
                    .setPositiveButton("继续授权"){_,_->albumPin=dest.first;albumPermission.launch(AlbumBackup.permissions)}
                    .setNegativeButton("取消",null).show()
            }
        }
    }

    private var selectedTransferFiles: android.webkit.ValueCallback<Array<android.net.Uri>>? = null
    private val transferPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        selectedTransferFiles?.onReceiveValue(uris.filter { it.scheme == "content" }.toTypedArray())
        selectedTransferFiles = null
    }

    private var transferDownload: String? = null
    private val saveTransfer = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val source = transferDownload
        transferDownload = null
        if (source != null && uri != null && uri.scheme == "content") {
            val cookie = android.webkit.CookieManager.getInstance().getCookie(source) ?: return@registerForActivityResult
            bgExec.execute {
                val result = runCatching {
                    val conn = java.net.URL(source).openConnection() as java.net.HttpURLConnection
                    try {
                        conn.instanceFollowRedirects = false
                        conn.connectTimeout = 8000
                        conn.readTimeout = 30000
                        conn.setRequestProperty("Cookie", cookie)
                        check(conn.responseCode == 200)
                        conn.inputStream.use { input ->
                            checkNotNull(contentResolver.openOutputStream(uri)).use { output -> input.copyTo(output) }
                        }
                    } finally { conn.disconnect() }
                }
                runOnUiThread { toast(if (result.isSuccess) "文件已保存" else "保存失败，请重新下载") }
            }
        }
    }

    private fun openTransferPanel() {
        val base = "http://127.0.0.1:8096/api/v1/xfer/"
        val panel = android.webkit.WebView(this)
        panel.settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            javaScriptEnabled = true
        }
        panel.webViewClient = object : android.webkit.WebViewClient() {
            override fun shouldOverrideUrlLoading(view: android.webkit.WebView, request: android.webkit.WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (url.startsWith(base + "download?") && transferDownload == null) {
                    transferDownload = url
                    saveTransfer.launch(request.url.getQueryParameter("name")?.substringAfterLast('/') ?: "MyNet")
                }
                return url != base + "panel"
            }
        }
        panel.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onShowFileChooser(view: android.webkit.WebView, callback: android.webkit.ValueCallback<Array<android.net.Uri>>, params: FileChooserParams): Boolean {
                if (view.url != base + "panel" || selectedTransferFiles != null) return false
                selectedTransferFiles = callback
                val types = params.acceptTypes.flatMap { it.split(',') }.filter { it.isNotBlank() }
                transferPicker.launch(if (types.isEmpty()) arrayOf("*/*") else types.toTypedArray())
                return true
            }
        }
        val dialog = AlertDialog.Builder(this).setView(panel).setNegativeButton("关闭", null).create()
        dialog.setOnDismissListener {
            selectedTransferFiles?.onReceiveValue(null)
            selectedTransferFiles = null
            panel.destroy()
        }
        dialog.show()
        dialog.window?.setLayout(-1, -1)
        panel.loadUrl(base + "open")
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            sendVpnAction(GnbVpnService.ACTION_START)
        } else {
            toast("已取消 VPN 授权")
            refreshUi()
        }
    }

    private val qrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val raw = result.data?.getStringExtra(QrScanActivity.EXTRA_SCAN_RESULT) ?: ""
        if (raw.isNotBlank()) {
            switchTab(2)
            switchSettingsSubTab(1)
            tokenInput.setText(raw.trim())
            toast("扫码成功，已填入配对信息")
        }
    }

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshUi()
            val active = GnbNative.nativeIsRunning() ||
                GnbVpnService.isReconnecting ||
                GnbVpnService.pendingAction.isNotEmpty() ||
                checkingConfig
            uiHandler.postDelayed(this, if (active) 1000L else 3000L)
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
            intArrayOf(Color.parseColor("#112047"), Color.parseColor("#203F87"), Color.parseColor("#115977"))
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
        tabNodes = buildNodesTab()
        tabSettings = buildSettingsTab()
        contentHost.addView(tabConnect)
        contentHost.addView(tabNodes)
        contentHost.addView(tabSettings)

        // Minimalist 3-Tab Bottom Navigation: 连接 / 节点 / 设置
        val navDivider = View(this).apply {
            setBackgroundColor(Color.parseColor("#E2E8F0"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        }
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        val labels = listOf("连接", "节点", "设置")
        navBtns = labels.mapIndexed { idx, label ->
            Button(this).apply {
                text = label
                textSize = 12f
                setPadding(0, dp(5), 0, dp(5))
                val icon = listOf(R.drawable.ic_ui_power, R.drawable.ic_ui_nodes, R.drawable.ic_ui_settings)[idx]
                setCompoundDrawablesWithIntrinsicBounds(0, icon, 0, 0)
                compoundDrawablePadding = dp(2)
                isAllCaps = false
                stateListAnimator = null
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                setOnClickListener { switchTab(idx) }
            }.also { navBar.addView(it) }
        }

        root.addView(contentHost)
        root.addView(navDivider)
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
            uiHandler.post {
                if (isFinishing || isDestroyed || bgExec.isShutdown) return@post
                updateGatewayDisplay(gwHost, zoneLabel)
                if (st.email.isNotBlank() && emailInput.text.isBlank()) {
                    emailInput.setText(st.email)
                }
                refreshProxyExitStatus()
                if (!res.optBoolean("ok", true)) {
                    toast("服务初始化提示: ${res.optString("error")}")
                }
                refreshUi()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        GnbVpnService.isUiForeground = true
        uiHandler.removeCallbacks(refreshRunnable)
        uiHandler.post(refreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        GnbVpnService.isUiForeground = false
        uiHandler.removeCallbacks(refreshRunnable)
    }

    override fun onDestroy() {
        GnbVpnService.isUiForeground = false
        uiHandler.removeCallbacksAndMessages(null)
        bgExec.shutdownNow()
        super.onDestroy()
    }

    private fun switchTab(idx: Int) {
        if (idx != 1) nodeSamples.clear()
        val wasAlreadySettings = (activeTab == 2 && idx == 2)
        activeTab = idx
        tabConnect.visibility = if (idx == 0) View.VISIBLE else View.GONE
        tabNodes.visibility = if (idx == 1) View.VISIBLE else View.GONE
        tabSettings.visibility = if (idx == 2) View.VISIBLE else View.GONE
        if (idx == 2 && wasAlreadySettings) {
            showSettingsMenu()
        }
        navBtns.forEachIndexed { i, b ->
            b.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(
                Color.parseColor(if (i == idx) "#1D4ED8" else "#64748B")
            )
            if (i == idx) {
                b.background = roundBg("#EAF1FF", 16)
                b.setTextColor(Color.parseColor("#1D4ED8"))
                b.setTypeface(null, Typeface.BOLD)
            } else {
                b.setBackgroundColor(Color.TRANSPARENT)
                b.setTextColor(Color.parseColor("#64748B"))
                b.setTypeface(null, Typeface.NORMAL)
            }
        }
        refreshUi()
    }

    private fun showSettingsMenu() {
        if (!::settingsMenuView.isInitialized) return
        settingsMenuView.visibility = View.VISIBLE
        settingsDetailHost.visibility = View.GONE
        refreshSettingsMenuSummaries()
    }

    private fun switchSettingsSubTab(subIdx: Int) {
        settingsSubTab = subIdx
        if (::settingsMenuView.isInitialized) {
            settingsMenuView.visibility = View.GONE
            settingsDetailHost.visibility = View.VISIBLE
            val titles = listOf("帐号配置", "节点配置", "网关配置", "域名加速", "应用分流", "诊断", "日志", "关于", "移动流量")
            settingsDetailTitle.text = titles.getOrElse(subIdx) { "设置" }
        }
        settingsSubPanels.forEachIndexed { i, panel ->
            panel.visibility = if (i == subIdx) View.VISIBLE else View.GONE
        }
        if (subIdx == 8) refreshMobileUsage()
        if (subIdx == 0 || subIdx == 2 || subIdx == 5 || subIdx == 6) refreshUi()
    }

    private fun refreshSettingsMenuSummaries() {
        if (!::settingsMenuAuthSub.isInitialized) return
        val st = MynetAgentNative.getState()
        val gwHost = gatewayChipText.text.toString().ifBlank { DEFAULT_GATEWAY_HOST }
        settingsMenuAuthSub.text = if (st.loggedIn && !expired) st.email.ifBlank { "已登录" } else "未登录"
        settingsMenuBindSub.text = if (st.nodeId.isNotBlank()) "节点 ${displayNodeName(st.nodeId)} (${st.nodeId})" else "尚未绑定设备"
        settingsMenuGwSub.text = gwHost
        val customDns = readConfiguredDnsText()
        settingsMenuDomainSub.text = if (customDns.isNotBlank()) "DNS $customDns · 自定义域名" else "智能分流域名与出口 DNS"
        settingsMenuNetSub.text = when (appProxyMode) {
            AppProxyMode.ALL -> "全部应用"
            AppProxyMode.ALLOW -> "仅选中 ${selectedAppPkgs.size} 个应用"
            AppProxyMode.DENY -> "排除 ${selectedAppPkgs.size} 个应用"
        }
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
                switchTab(2)
                switchSettingsSubTab(0)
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
        val heroCard = makeCard().apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#E8F1FF"), Color.WHITE, Color.parseColor("#EDFBF8"))
            ).apply { cornerRadius = dp(20).toFloat() }
        }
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
        fun metaRowTriple(label: String): Triple<LinearLayout, TextView, TextView> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, 0)
            }
            val lbl = TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(Color.parseColor("#64748B"))
                layoutParams = LinearLayout.LayoutParams(dp(76), LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            row.addView(lbl)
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
            return Triple(row, lbl, value)
        }
        fun metaRow(label: String): TextView = metaRowTriple(label).third
        metaIdView = metaRow("节点 ID")
        metaAccountView = metaRow("账号")
        metaControlView = metaRow("控制面")
        metaHeartbeatView = metaRow("心跳")
        val (domRow, domLbl, domVal) = metaRowTriple("国内 IP")
        metaDomesticIpRow = domRow
        metaDomesticIpLabel = domLbl
        metaDomesticIpView = domVal.apply {
            setOnClickListener {
                val raw = text.toString().trim()
                if (raw.isNotEmpty() && raw != "—") copyToClipboard(metaDomesticIpLabel.text.toString(), raw)
            }
        }
        val (proxyRow, _, proxyVal) = metaRowTriple("加速出口 IP")
        metaProxyIpRow = proxyRow
        metaProxyIpView = proxyVal.apply {
            setOnClickListener {
                val ipToCopy = currentProxyExitWanIp.ifBlank { text.toString().trim() }
                if (ipToCopy.isNotEmpty() && ipToCopy != "—" && !ipToCopy.startsWith("未") && !ipToCopy.startsWith("获取中")) {
                    copyToClipboard("加速出口 IP", ipToCopy)
                }
            }
        }
        metaHintView = metaRow("提示")

        metricsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundBg("#E7F1FF", 12)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        metricUptimeVal = addMetricCell(metricsRow, "已连接", "00:00:00")
        metricPeersVal = addMetricCell(metricsRow, "已连接设备", "0 / 0")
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
                if (utcBusy) return@setOnClickListener
                if (GnbVpnService.pendingAction == GnbVpnService.ACTION_START && utcStarting()) {
                    sendVpnAction(GnbVpnService.ACTION_STOP)
                    return@setOnClickListener
                }
                if (GnbVpnService.pendingAction.isNotEmpty()) return@setOnClickListener
                if (GnbNative.nativeIsRunning() || GnbVpnService.isReconnecting) {
                    sendVpnAction(GnbVpnService.ACTION_STOP)
                } else {
                    checkingConfig = true
                    showPendingAction(GnbVpnService.ACTION_START)
                    bgExec.execute {
                        val hasConfig = runCatching {
                            val dir = GnbVpnService.resolveEffectiveConfDir(applicationContext)
                            File(dir, "node.conf").isFile
                        }.getOrNull()
                        uiHandler.post {
                            checkingConfig = false
                            if (isFinishing || isDestroyed) return@post
                            if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) ||
                                GnbVpnService.pendingAction.isNotEmpty() || GnbNative.nativeIsRunning()
                            ) return@post
                            when (hasConfig) {
                                true -> requestAndStartVpn()
                                false -> {
                                    toast("请先绑定设备后再连接")
                                    openDeviceSwitcherDialog()
                                }
                                null -> toast("无法读取连接配置，请重试")
                            }
                        }
                    }
                }
            }
        }
        col.addView(connectToggleBtn)

        // Network Policy Summary Card: each of the 3 settings is directly clickable; Network Quality sits at the bottom
        val modeCard = makeCard()
        modeCard.addView(sectionTitle("网络策略").apply {
            setPadding(dp(2), 0, dp(2), dp(8))
        })

        fun addPolicyDivider() {
            modeCard.addView(View(this).apply {
                setBackgroundColor(Color.parseColor("#F1F5F9"))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
            })
        }

        fun applyRipple(view: View) {
            val outValue = android.util.TypedValue()
            if (theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)) {
                view.setBackgroundResource(outValue.resourceId)
            }
        }

        fun makePolicyRow(
            label: String,
            initialValue: String,
            showChevron: Boolean,
            allowWrap: Boolean = false,
            bottomPadDp: Int = 11,
            onClick: () -> Unit
        ): TextView {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), dp(11), dp(2), dp(bottomPadDp))
                isClickable = true
                isFocusable = true
                applyRipple(this)
                setOnClickListener { onClick() }
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(Color.parseColor("#64748B"))
            })
            val valView = TextView(this).apply {
                text = initialValue
                textSize = 13f
                gravity = Gravity.END
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#0F172A"))
                if (allowWrap) {
                    isSingleLine = false
                    maxLines = 3
                } else {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                    marginEnd = if (showChevron) dp(6) else 0
                }
            }
            row.addView(valView)
            if (showChevron) {
                row.addView(TextView(this).apply {
                    text = "›"
                    textSize = 16f
                    setTextColor(Color.parseColor("#94A3B8"))
                })
            }
            modeCard.addView(row)
            return valView
        }

        addPolicyDivider()
        modeSummaryView = makePolicyRow("路由模式", "仅内网", showChevron = true) {
            openQuickModeDialog(prefs)
        }
        addPolicyDivider()
        if (utcSupported) {
            utcSummary = makePolicyRow("UTC 加速", "未启用", showChevron = true) { openUtcDialog() }
            addPolicyDivider()
        }
        proxyExitStatusView = makePolicyRow("代理出口", "加载中…", showChevron = true) {
            openProxyExitPicker()
        }
        addPolicyDivider()
        probeSummary = makePolicyRow("Probe 智能组网", "读取中…", showChevron = true) {
            val state = MynetAgentNative.getState()
            val home = MynetAgentNative.getMynetHomeDir(this)
            val settings = runCatching { ProbeSettings.current(home, state) }.getOrNull()
            fun busy() = GnbNative.nativeIsRunning() || GnbVpnService.isReconnecting ||
                GnbVpnService.pendingAction.isNotEmpty() || (utcSupported && !utcIdle())
            if (settings == null) {
                toast("请登录并选择有效节点")
            } else if (busy()) {
                toast("请先断开隧道")
            } else {
                val enable = !settings.enabled
                AlertDialog.Builder(this)
                    .setTitle(if (enable) "启用 Probe 智能组网？" else "关闭 Probe 智能组网？")
                    .setMessage(if (enable) "仅对当前节点生效。自动配对需要安全索引，未获网关授权时将暂停探测。" else "下次连接将使用默认探测。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确认") { _, _ ->
                        runCatching {
                            val fresh = MynetAgentNative.getState()
                            check(!busy() && scope(fresh) == scope(state) && fresh.generation == state.generation)
                            checkNotNull(ProbeSettings.current(home, fresh)).set(enable)
                        }.onSuccess { toast("下次连接生效") }.onFailure { toast("状态变化或保存失败，请重试") }
                        refreshUi()
                    }.show()
            }
        }
        addPolicyDivider()
        cleanDnsStatusView = makePolicyRow("智能 DNS", "1.1.1.1, 8.8.8.8", showChevron = true) {
            openCleanDnsPicker()
        }
        addPolicyDivider()
        networkQualityView = makePolicyRow("网络质量", "未连接", showChevron = false, allowWrap = true, bottomPadDp = 2) {
            refreshProxyExitStatus()
            refreshUi()
            toast("已刷新网络状态")
        }

        updateModeButtons()
        col.addView(modeCard)

        scroll.addView(col)
        return scroll
    }

    private val utcSupported by lazy { GnbNative.nativeUtcSupported() }
    private var utcSummary: TextView? = null

    private fun utcIdle() = utcSupported && GnbNative.nativeUtcState() == GnbNative.UTC_IDLE
    private fun utcStarting() = utcSupported && GnbNative.nativeUtcState() == GnbNative.UTC_STARTING

    private var utcBusy = false

    private fun openUtcDialog() {
        if (utcBusy) return
        if (GnbNative.nativeIsRunning() || !utcIdle()) {
            toast("请先断开组网，再调整 UTC 加速")
            return
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), 0)
        }
        content.addView(sectionTitle("UTC 加速"))
        val check = CheckBox(this).apply {
            text = "启用 UTC 加速"
            setTextColor(Color.parseColor("#162C49"))
            minHeight = dp(48)
            isEnabled = false
        }
        content.addView(check)
        val choices = android.widget.RadioGroup(this)
        content.addView(ScrollView(this).apply { addView(choices) },
            LinearLayout.LayoutParams(-1, dp(176)))
        val hint = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#536986"))
            text = "正在查询可用对端…"
            setPadding(0, dp(10), 0, dp(4))
        }
        content.addView(hint)
        val dialog = AlertDialog.Builder(this).setView(content)
            .setNegativeButton("取消", null).setPositiveButton("保存", null).show()
        dialog.polish()
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.isEnabled = false
        fun request(body: String, result: (JSONObject) -> Unit) {
            bgExec.execute {
                val reply = runCatching { JSONObject(MynetAgentNative.nativeUtcSettings(body)) }
                    .getOrElse { JSONObject().put("error", "无法访问本机服务") }
                uiHandler.post {
                    if (!isFinishing && !isDestroyed && dialog.isShowing) result(reply)
                }
            }
        }
        request("") { reply ->
            if (!reply.optBoolean("ok")) {
                hint.text = reply.optString("error")
                return@request
            }
            val settings = reply.getJSONObject("settings")
            val existing = settings.optString("Peer")
            val items = settings.optJSONArray("Targets") ?: JSONArray()
            val targets = mutableMapOf<Int, String>()
            fun addPeer(id: String, name: String) {
                val button = android.widget.RadioButton(this).apply {
                    this.id = View.generateViewId()
                    text = name.ifBlank { "节点" } + "  ·  " + id.takeLast(5)
                    setTextColor(Color.parseColor("#18365C"))
                    minHeight = dp(44)
                    isEnabled = existing.isBlank() || id == existing
                }
                targets[button.id] = id
                choices.addView(button)
                if (id == existing) choices.check(button.id)
            }
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                addPeer(item.getString("ID"), item.optString("Name"))
            }
            if (existing.isNotEmpty() && existing !in targets.values) addPeer(existing, "原对端（暂不可用）")
            check.isEnabled = targets.isNotEmpty()
            check.isChecked = settings.optBoolean("Enabled")
            fun update() {
                save.text = if (check.isChecked) "启用并连接" else "保存"
                save.isEnabled = if (check.isChecked) choices.checkedRadioButtonId in targets else settings.optBoolean("Enabled")
                hint.text = when {
                    targets.isEmpty() -> "暂无可用对端。请先在另一台设备上启用 UTC。"
                    !check.isChecked && existing.isNotEmpty() -> "暂停后保留配对，下次连接使用普通组网。符合条件的对端可使用 Probe。"
                    else -> "选择一个对端。保存后自动注册本机、申请配对、同步配置并连接组网。"
                }
            }
            choices.setOnCheckedChangeListener { _, _ -> update() }
            check.setOnCheckedChangeListener { _, _ -> update() }
            update()
            save.setOnClickListener {
                val selected = targets[choices.checkedRadioButtonId] ?: return@setOnClickListener
                if (GnbNative.nativeIsRunning() || !utcIdle()) {
                    hint.text = "请先断开组网"
                    return@setOnClickListener
                }
                val on = check.isChecked
                val action = JSONObject().put("node", reply.getString("node")).put("tenant", reply.getString("tenant"))
                    .put("account", reply.getString("account")).put("peer", selected).put("enabled", on)
                utcBusy = true
                save.isEnabled = false
                check.isEnabled = false
                choices.isEnabled = false
                for (i in 0 until choices.childCount) choices.getChildAt(i).isEnabled = false
                dialog.setCancelable(false)
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                hint.text = if (on) "正在注册身份、配对并同步配置…" else "正在暂停加速…"
                request(action.toString()) { response ->
                    utcBusy = false
                    dialog.setCancelable(true)
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                    if (response.optBoolean("ok")) {
                        dialog.dismiss()
                        refreshUi()
                        if (!on) {
                            toast("UTC 已暂停")
                        } else if (!isFinishing && !isDestroyed && !checkingConfig &&
                            !GnbNative.nativeIsRunning() && !GnbVpnService.isReconnecting &&
                            GnbVpnService.pendingAction.isEmpty() && utcIdle()) {
                            connectToggleBtn.performClick()
                        }
                    } else {
                        hint.text = response.optString("error")
                        save.text = "重试"
                        save.isEnabled = true
                    }
                }
            }
        }
    }

    private fun openQuickModeDialog(prefs: android.content.SharedPreferences) {
        val region = SplitRoutingHelper.detectRegion(this)
        val geoLabel = if (region == "international") "当地" else "国内"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F8FAFC"))
            setPadding(dp(16), dp(16), dp(16), dp(12))
        }
        root.addView(TextView(this).apply {
            text = "快速配置路由模式"
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_ui_nodes, 0, 0, 0)
            compoundDrawablePadding = dp(10)
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        })
        root.addView(TextView(this).apply {
            text = "选择模式后将自动重连使路由与 DNS 生效"
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, dp(12))
        })

        val dialog = AlertDialog.Builder(this)
            .setView(root)
            .setNegativeButton("取消", null)
            .create()

        val options = listOf(
            Triple(GnbRouteMode.RULE, "仅内网", "仅组网内网段走隧道，日常上网直连，延迟最低"),
            Triple(GnbRouteMode.BYPASS_LAN, "智能分流", "排除内网与${geoLabel} IP，国内直连 · 跨境与内网走出口"),
            Triple(GnbRouteMode.GLOBAL, "全局模式", "全部流量及出口 DNS 经选定的代理出口转发")
        )
        for ((mode, title, desc) in options) {
            root.addView(
                makeExitCardView(
                    title = title,
                    subtitle = desc,
                    badgeText = if (mode == GnbRouteMode.BYPASS_LAN) "推荐" else null,
                    badgeBg = "#DCFCE7",
                    badgeFg = "#15803D",
                    selected = selectedMode == mode
                ) {
                    dialog.dismiss()
                    if (selectedMode != mode) {
                        selectedMode = mode
                        prefs.edit().putString(KEY_ROUTE_MODE, selectedMode.wireValue).apply()
                        updateModeButtons()
                        if (GnbNative.nativeIsRunning()) {
                            sendVpnAction(GnbVpnService.ACTION_RECONNECT)
                            toast("已切换为「$title」，正在重连")
                        } else {
                            toast("已设为「$title」")
                        }
                    }
                }
            )
        }
        dialog.show()
        dialog.polish()
    }

    // ── Tab 1: Nodes (Mesh Peers) ───────────────────────────────

    private fun buildNodesTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(10))
        }
        peersCountHeader = sectionTitle("互联设备").apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val syncBtn = TextView(this).apply {
            text = "同步配置"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#2563EB"))
            background = roundBg("#EFF6FF", 10)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { runSyncBundle() }
        }
        headerRow.addView(peersCountHeader)
        headerRow.addView(syncBtn)
        col.addView(headerRow)

        scroll.setBackgroundColor(Color.parseColor(ink("#F1F5F9", "#0F172A")))
        peersCountHeader.setTextColor(Color.parseColor(ink("#122541", "#F1F5F9")))
        val peersCard = makeCard().apply {
            background = roundBg(ink("#FFFFFF", "#1E293B"), 16)
            setPadding(dp(9), dp(10), dp(9), dp(4))
        }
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
        if (::modeSummaryView.isInitialized) {
            modeSummaryView.text = when (selectedMode) {
                GnbRouteMode.RULE -> "仅内网"
                GnbRouteMode.BYPASS_LAN -> "智能分流"
                GnbRouteMode.GLOBAL -> "全局模式"
            }
        }
        refreshCleanDnsStatus()
    }

    private fun refreshProxyExitStatus() {
        if (isFinishing || isDestroyed || bgExec.isShutdown) return
        bgExec.execute {
            val res = LocalApiClient.getProxyPolicy()
            val eff = res.data?.optJSONObject("effective")
            val effPolicy = eff?.optJSONObject("policy") ?: eff
            val enabled = effPolicy?.optBoolean("enabled", false) == true &&
                effPolicy.optString("role", "client") in setOf("client", "both", "")
            val exits = effPolicy?.optJSONArray("exits") ?: res.data?.optJSONArray("plugin_exits")
            var firstExitId = ""
            if (exits != null) {
                for (i in 0 until exits.length()) {
                    val item = exits.optJSONObject(i) ?: continue
                    if (item.optBoolean("enabled", true)) {
                        firstExitId = item.optString("node_id", "")
                        if (firstExitId.isNotBlank()) break
                    }
                }
            }
            uiHandler.post {
                currentProxyExitId = if (enabled) firstExitId else ""
                updateLiveProxyExitDisplay()
            }
        }
    }

    private fun updateLiveProxyExitDisplay(peersArr: JSONArray? = null): String {
        if (!::proxyExitStatusView.isInitialized || !::networkQualityView.isInitialized) return ""
        currentProxyExitWanIp = ""
        val running = GnbNative.nativeIsRunning()
        val internalOnly = selectedMode == GnbRouteMode.RULE
        val muted = Color.parseColor("#64748B")
        displayedExit = currentProxyExitId.takeIf { it.isNotBlank() }?.let { displayNodeName(it) }.orEmpty()
        proxyExitStatusView.text = displayedExit.ifBlank { "未开启" }
        proxyExitStatusView.setTextColor(muted)
        networkQualityView.setTextColor(muted)
        if (!running || internalOnly) {
            exitMonitor.reset()
            networkQualityView.text = if (running) "仅内网模式" else "未连接"
            return ""
        }
        val arr = peersArr ?: runCatching { JSONArray(GnbNative.nativeGetPeersJson()) }.getOrNull()
        val peers = (0 until (arr?.length() ?: 0)).mapNotNull { arr?.optJSONObject(it) }
        val now = android.os.SystemClock.uptimeMillis()
        val tier = exitMonitor.candidates(peers.map {
            ExitSample(it.optString("id"), it.optInt("exit_order", -1), it.optBoolean("exit_ready"),
                it.optLong("session"), it.optLong("rx"))
        }, now)
        val candidate = tier.firstOrNull()
        if (candidate == null) {
            networkQualityView.text = if (peers.isEmpty()) "暂无链路数据" else "未启用默认出口"
            return ""
        }
        val found = peers.first { it.optString("id") == candidate.id }
        displayedExit = if (tier.size > 1) "${tier.size} 个同优先级候选" else displayNodeName(candidate.id)
        proxyExitStatusView.text = displayedExit
        proxyExitStatusView.setTextColor(Color.parseColor("#0F172A"))
        if (!candidate.ready) {
            networkQualityView.text = exitMonitor.pending(candidate.id, now)
            return ""
        }
        if (tier.size > 1) {
            networkQualityView.text = "同级可用 · ${tier.size} 个"
            networkQualityView.setTextColor(Color.parseColor("#15803D"))
            return ""
        }
        val wanIp = found.optString("wan_ip", "").trim()
        currentProxyExitWanIp = wanIp
        val direct = found.optBoolean("direct", false)
        val lat = found.optLong("latency_ms", 0L)
        when {
            found.optString("transport") == "utc_tcp" -> {
                networkQualityView.text = "UTC · TCP"
                networkQualityView.setTextColor(Color.parseColor("#1D4ED8"))
            }
            direct -> {
                networkQualityView.text = if (lat > 0) "直连 · ${lat}ms" else "直连"
                networkQualityView.setTextColor(Color.parseColor("#15803D"))
            }
            found.optString("connection_status") == "relay" -> {
                networkQualityView.text = "中继"
                networkQualityView.setTextColor(Color.parseColor("#1D4ED8"))
            }
            else -> {
                networkQualityView.text = "出口未连接"
                networkQualityView.setTextColor(Color.parseColor("#B45309"))
            }
        }
        return wanIp
    }

    private data class ExitCandidate(
        val nodeId: String,
        val vip: String,
        val online: Boolean,
        val direct: Boolean,
        val latencyMs: Long,
        val recommended: Boolean,
        val utc: Boolean = false
    )

    private fun makeExitCardView(
        title: String,
        subtitle: String,
        badgeText: String?,
        badgeBg: String,
        badgeFg: String,
        selected: Boolean,
        enabled: Boolean = true,
        onClick: (() -> Unit)? = null
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(
                    when {
                        !enabled -> Color.parseColor("#F1F5F9")
                        selected -> Color.parseColor("#EFF6FF")
                        else -> Color.WHITE
                    }
                )
                setStroke(
                    dp(if (selected) 2 else 1),
                    Color.parseColor(if (selected) "#2563EB" else "#E2E8F0")
                )
            }
            alpha = if (enabled) 1f else 0.65f
            if (enabled && onClick != null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(TextView(this).apply {
            text = title
            textSize = 14.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(if (enabled) "#0F172A" else "#64748B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (selected) {
            top.addView(TextView(this).apply {
                text = "✓ 当前"
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#1D4ED8"))
                background = roundBg("#DBEAFE", 8)
                setPadding(dp(8), dp(2), dp(8), dp(2))
            })
        } else if (!badgeText.isNullOrBlank()) {
            top.addView(TextView(this).apply {
                text = badgeText
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(badgeFg))
                background = roundBg(badgeBg, 8)
                setPadding(dp(8), dp(2), dp(8), dp(2))
            })
        }
        card.addView(top)
        card.addView(TextView(this).apply {
            text = subtitle
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, 0)
        })
        return card
    }

    private fun openProxyExitPicker() {
        val st = MynetAgentNative.getState()
        if (!st.loggedIn) {
            showExitPicker(st, null)
            return
        }
        toast("正在核验出口权限…")
        bgExec.execute {
            val result = if (st.nodeId.isBlank()) null else LocalApiClient.accelerationExits(st.nodeId)
            uiHandler.post {
                if (!isFinishing && !isDestroyed && scope(st) == scope(MynetAgentNative.getState()))
                    showExitPicker(st, result)
            }
        }
    }

    private fun allowedExits(result: LocalApiClient.ApiResult?): Map<String, JSONObject> {
        val data = result?.data ?: return emptyMap()
        if (!result.ok || data.optJSONObject("capability")?.optBoolean("effective_enabled") != true) return emptyMap()
        val rows = data.optJSONArray("devices") ?: return emptyMap()
        return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
            .filter { it.optString("node_id").isNotBlank() }
            .associateBy { it.optString("node_id") }
    }

    private fun JSONObject.canUseExit() = optBoolean("selectable") && optBoolean("bound", true)

    private fun showExitPicker(st: AgentState, result: LocalApiClient.ApiResult?) {
        val approved = allowedExits(result)
        val selfId = st.nodeId.trim()
        val vpnRunning = GnbNative.nativeIsRunning()
        val seenIds = HashSet<String>()
        val gatewayPeerIds = HashSet<String>()
        val candidates = mutableListOf<ExitCandidate>()

        val routeConf = File(GnbVpnService.resolveEffectiveConfDir(this), "route.conf")
        if (routeConf.isFile) {
            runCatching {
                routeConf.forEachLine { raw ->
                    val line = raw.substringBefore('#').trim()
                    if (line.isEmpty()) return@forEachLine
                    val fields = if (line.contains('|')) line.split('|') else line.split('/')
                    if (fields.size >= 2) {
                        val id = fields[0].trim()
                        val vip = fields[1].trim()
                        if (vip == "0.0.0.0" && id.isNotBlank()) gatewayPeerIds.add(id)
                    }
                }
            }
        }

        if (vpnRunning) {
            val arr = runCatching { JSONArray(GnbNative.nativeGetPeersJson()) }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    val id = p.optString("id", "").trim()
                    val vip = p.optString("ip", "").trim()
                    if (id.isBlank() || id == selfId || vip.isBlank() || vip.endsWith(".0") || !seenIds.add(id)) continue
                    val direct = p.optBoolean("direct", false)
                    val lat = p.optLong("latency_ms", 0L)
                    val online = direct || p.optString("connection_status") == "relay"
                    candidates.add(ExitCandidate(id, vip, online, direct, lat, id in gatewayPeerIds, p.optString("transport") == "utc_tcp"))
                }
            }
        }

        if (candidates.isEmpty() && routeConf.isFile) {
            runCatching {
                routeConf.forEachLine { raw ->
                    val line = raw.substringBefore('#').trim()
                    if (line.isEmpty()) return@forEachLine
                    val fields = if (line.contains('|')) line.split('|') else line.split('/')
                    if (fields.size >= 2) {
                        val id = fields[0].trim()
                        val vip = fields[1].trim()
                        if (id.isNotBlank() && id != selfId && vip.isNotBlank() && vip != "0.0.0.0" && !vip.endsWith(".0") && seenIds.add(id)) {
                            candidates.add(ExitCandidate(id, vip, online = true, direct = false, latencyMs = 0L, recommended = id in gatewayPeerIds))
                        }
                    }
                }
            }
        }

        if (st.loggedIn) {
            candidates.removeAll { it.nodeId !in approved }
            for (i in candidates.indices) {
                val c = candidates[i]
                candidates[i] = c.copy(online = c.online && approved[c.nodeId]?.canUseExit() == true)
            }
            for ((id, row) in approved) if (id !in seenIds && id != selfId) {
                candidates.add(ExitCandidate(id, row.optString("overlay_ip"), false, false, 0L, false))
            }
        }
        val excluded = result?.data?.optJSONArray("excluded")
        val usable = candidates.filter { it.online }.sortedWith(
            compareByDescending<ExitCandidate> { it.recommended }
                .thenByDescending { it.direct }
                .thenBy { if (it.latencyMs > 0) it.latencyMs else Long.MAX_VALUE }
        )
        val offline = candidates.filterNot { it.online }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F8FAFC"))
            setPadding(dp(16), dp(16), dp(16), dp(12))
        }
        root.addView(TextView(this).apply {
            text = "选择代理出口"
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_ui_globe, 0, 0, 0)
            compoundDrawablePadding = dp(10)
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        })
        root.addView(TextView(this).apply {
            text = when {
                !st.loggedIn -> "本地代理配置 · 未核验账号加速权限"
                result?.ok != true -> "无法核验出口权限，请检查登录状态后重试"
                approved.isEmpty() -> "暂无已授权的加速设备。普通节点可互访，但不能作为账号加速出口。"
                else -> "仅列出当前设备获准使用的出口。连接状态由本机检测。"
            }
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, dp(12))
        })

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(380)
            )
        }
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listBox)
        root.addView(scroll)

        val dialog = AlertDialog.Builder(this)
            .setView(root)
            .setNegativeButton("取消", null)
            .create()

        fun applyExit(enable: Boolean, nodeId: String?, vip: String?) {
            dialog.dismiss()
            val region = SplitRoutingHelper.detectRegion(this)
            bgExec.execute {
                if (enable && st.loggedIn && allowedExits(LocalApiClient.accelerationExits(selfId))[nodeId.orEmpty()]?.canUseExit() != true) {
                    uiHandler.post { toast("出口权限已变化，请重新选择") }
                    return@execute
                }
                if (scope(st) != scope(MynetAgentNative.getState())) return@execute
                val res = LocalApiClient.setProxyPolicy(enabled = enable, exitNodeId = nodeId, exitVia = vip, region = region,
                    consumer = if (st.loggedIn) selfId else null)
                uiHandler.post {
                    if (res.ok) {
                        refreshProxyExitStatus()
                        toast(if (!enable) "已关闭代理出口（直连）" else "代理出口已切换为 ${displayNodeName(nodeId ?: "")}")
                        if (GnbNative.nativeIsRunning() && enable && selectedMode == GnbRouteMode.RULE) {
                            toast("提示：当前为「仅内网」模式，如需公网走出口请切换「智能分流」或「全局模式」")
                        }
                    } else {
                        toast("设置出口失败: ${res.message}")
                    }
                }
            }
        }

        listBox.addView(
            makeExitCardView(
                title = "直连模式（关闭代理出口）",
                subtitle = "公网流量直接从本机发出，不经过出口节点",
                badgeText = "直连",
                badgeBg = "#E2E8F0",
                badgeFg = "#475569",
                selected = currentProxyExitId.isBlank()
            ) { applyExit(false, null, null) }
        )

        if (usable.isEmpty()) {
            listBox.addView(
                makeExitCardView(
                    title = "暂无在线可用出口节点",
                    subtitle = if (st.loggedIn) "请检查设备授权、绑定与连接状态" else if (vpnRunning) "当前没有在线可达的对端节点，请等待节点上线或检查网络" else "请先同步配置或连接组网",
                    badgeText = null,
                    badgeBg = "#E2E8F0",
                    badgeFg = "#64748B",
                    selected = false,
                    enabled = false
                )
            )
        } else {
            for (c in usable) {
                val badge = when {
                    c.utc -> "UTC · TCP"
                    c.recommended && vpnRunning -> "推荐 · ${if (c.direct) "直连" else "中继"}"
                    c.recommended -> "推荐出口"
                    vpnRunning && c.direct -> "直连"
                    vpnRunning -> "中继"
                    else -> "已配置"
                }
                val badgeBg = if (c.direct || c.recommended) "#DCFCE7" else "#DBEAFE"
                val badgeFg = if (c.direct || c.recommended) "#15803D" else "#1D4ED8"
                val latPart = if (c.latencyMs > 0) " · ${c.latencyMs} ms" else ""
                listBox.addView(
                    makeExitCardView(
                        title = approved[c.nodeId]?.optString("node_name")?.takeIf { it.isNotBlank() } ?: displayNodeName(c.nodeId),
                        subtitle = "${c.vip}$latPart · ID ${c.nodeId}",
                        badgeText = badge,
                        badgeBg = badgeBg,
                        badgeFg = badgeFg,
                        selected = c.nodeId == currentProxyExitId
                    ) { applyExit(true, c.nodeId, c.vip) }
                )
            }
        }

        if (st.loggedIn && result?.ok == true && excluded != null) {
            for (i in 0 until excluded.length()) {
                val row = excluded.optJSONObject(i) ?: continue
                listBox.addView(makeExitCardView(
                    title = row.optString("node_name"), subtitle = row.optString("reason"),
                    badgeText = "不可用", badgeBg = "#E2E8F0", badgeFg = "#64748B",
                    selected = false, enabled = false
                ))
            }
        }
        if (offline.isNotEmpty()) {
            val offlineHost = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            val toggleOffline = TextView(this).apply {
                text = "不可用出口 (${offline.size})  ▸ 展开"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(dp(4), dp(8), 0, dp(6))
            }
            toggleOffline.setOnClickListener {
                val show = offlineHost.visibility != View.VISIBLE
                offlineHost.visibility = if (show) View.VISIBLE else View.GONE
                toggleOffline.text = if (show) "不可用出口 (${offline.size})  ▾ 收起" else "不可用出口 (${offline.size})  ▸ 展开"
            }
            for (c in offline) {
                offlineHost.addView(
                    makeExitCardView(
                        title = approved[c.nodeId]?.optString("node_name")?.takeIf { it.isNotBlank() } ?: displayNodeName(c.nodeId),
                        subtitle = approved[c.nodeId]?.optString("unavailable_reason")?.takeIf { it.isNotBlank() && it != "null" } ?: "当前链路不可用",
                        badgeText = "不可用",
                        badgeBg = "#E2E8F0",
                        badgeFg = "#64748B",
                        selected = false,
                        enabled = false
                    )
                )
            }
            listBox.addView(toggleOffline)
            listBox.addView(offlineHost)
        }

        dialog.show()
        dialog.polish()
    }

    private fun readConfiguredDnsText(): String {
        val dir = GnbVpnService.resolveEffectiveConfDir(this)
        val f = File(dir, "android_vpn.conf")
        if (!f.isFile) return ""
        return runCatching {
            f.readLines()
                .map { it.substringBefore('#').trim() }
                .firstOrNull { it.startsWith("dns=", ignoreCase = true) }
                ?.substringAfter('=', "")
                ?.trim()
                .orEmpty()
        }.getOrDefault("")
    }

    private fun refreshCleanDnsStatus() {
        if (!::cleanDnsStatusView.isInitialized) return
        val custom = readConfiguredDnsText()
        cleanDnsStatusView.text = when {
            selectedMode == GnbRouteMode.RULE -> if (custom.isNotBlank()) custom else "跟随当前网络"
            selectedMode == GnbRouteMode.BYPASS_LAN -> {
                val overseas = custom.ifBlank { "1.1.1.1" }
                "国内直连 · 海外 $overseas"
            }
            custom.isNotBlank() -> custom
            else -> "1.1.1.1, 8.8.8.8"
        }
    }

    private fun writeCleanDnsToConf(dnsValue: String) {
        val dir = GnbVpnService.resolveEffectiveConfDir(this)
        dir.mkdirs()
        val confFile = File(dir, "android_vpn.conf")
        val existing = if (confFile.isFile) confFile.readLines() else emptyList()
        val kept = existing.filterNot { it.substringBefore('#').trim().startsWith("dns=", ignoreCase = true) }
            .toMutableList()
        if (kept.none { it.substringBefore('#').trim().startsWith("mode=", ignoreCase = true) }) {
            kept.add(0, "mode=${selectedMode.wireValue}")
        }
        val cleaned = dnsValue.trim()
        if (cleaned.isNotEmpty()) {
            kept.add("dns=$cleaned")
        }
        confFile.writeText(kept.joinToString("\n") + "\n")
        if (::dnsInput.isInitialized) {
            dnsInput.setText(cleaned)
        }
        refreshCleanDnsStatus()
    }

    private fun openCleanDnsPicker() {
        val current = readConfiguredDnsText()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F8FAFC"))
            setPadding(dp(16), dp(16), dp(16), dp(12))
        }
        root.addView(TextView(this).apply {
            text = "设置出口 DNS（防污染）"
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_ui_bolt, 0, 0, 0)
            compoundDrawablePadding = dp(10)
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        })
        root.addView(TextView(this).apply {
            text = "智能分流下：国内域名直连 223.5.5.5（保留国内 CDN），国际/代理域名走下方所选海外 DNS（经出口隧道）"
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, dp(12))
        })

        val input = EditText(this).apply {
            hint = "自定义 IPv4 DNS，多个用逗号分隔（如 1.1.1.1, 8.8.8.8）"
            textSize = 13f
            isSingleLine = true
            setText(current)
            styleField()
        }

        val presets = listOf(
            Triple("海外公共 DNS（默认）", "1.1.1.1, 8.8.8.8 · 走代理出口防污染", ""),
            Triple("Cloudflare + Quad9", "1.1.1.1, 9.9.9.9 · 走代理出口防污染", "1.1.1.1, 9.9.9.9"),
            Triple("国内干净递归 DNS", "221.216.138.69 · 仅用于国内自建/干净节点", "221.216.138.69")
        )

        val dialog = AlertDialog.Builder(this)
            .setView(root)
            .setPositiveButton("保存自定义", null)
            .setNegativeButton("取消", null)
            .create()

        fun applyDns(valToSave: String, label: String) {
            runCatching {
                writeCleanDnsToConf(valToSave)
                dialog.dismiss()
                if (GnbNative.nativeIsRunning()) {
                    sendVpnAction(GnbVpnService.ACTION_RECONNECT)
                    toast("已切换 DNS 为「$label」，正在重连生效")
                } else {
                    toast("已保存 DNS「$label」")
                }
            }.onFailure {
                toast("保存 DNS 失败: ${it.message}")
            }
        }

        for ((title, desc, value) in presets) {
            val isSelected = (value.isEmpty() && current.isBlank()) ||
                (value.isNotEmpty() && current.replace(" ", "") == value.replace(" ", ""))
            root.addView(
                makeExitCardView(
                    title = title,
                    subtitle = desc,
                    badgeText = if (value.isEmpty()) "默认" else "预设",
                    badgeBg = if (value.isEmpty()) "#DCFCE7" else "#E2E8F0",
                    badgeFg = if (value.isEmpty()) "#15803D" else "#475569",
                    selected = isSelected
                ) { applyDns(value, title) }
            )
        }

        root.addView(TextView(this).apply {
            text = "自定义 DNS"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#475569"))
            setPadding(dp(2), dp(6), 0, dp(6))
        })
        root.addView(input)

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) {
                    applyDns("", "默认干净 DNS")
                    return@setOnClickListener
                }
                val tokens = raw.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }
                val bad = tokens.filterNot { GnbConfigParser.isValidIpv4(it) }
                if (bad.isNotEmpty()) {
                    toast("DNS 格式无效: ${bad.joinToString(", ")}")
                    return@setOnClickListener
                }
                applyDns(tokens.joinToString(", "), tokens.joinToString(", "))
            }
        }
        dialog.show()
        dialog.polish()
    }

    // ── Safe Device Switcher Dialog (Available by default, Confirm Takeover) ──

    private fun openDeviceSwitcherDialog() {
        val st = MynetAgentNative.getState()
        if (!st.loggedIn || expired) {
            AlertDialog.Builder(this)
                .setTitle("切换 / 添加设备")
                .setMessage("当前未登录账号。你可以扫码绑定新设备，或先登录账号从云端选择空闲节点。")
                .setPositiveButton("扫码绑定") { _, _ -> launchBuiltInScanner() }
                .setNeutralButton("去登录账号") { _, _ ->
                    switchTab(2)
                    switchSettingsSubTab(0)
                }
                .setNegativeButton("取消", null)
                .show().apply { polish() }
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
        dialog.polish()

        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val res = LocalApiClient.getCloudNodes()
            val currentNodeId = MynetAgentNative.getState().nodeId
            val nodes = if (res.ok && res.raw != null) parseCloudNodes(res.raw) else emptyList()
            uiHandler.post {
                if (scope(st) != accountScope || !dialog.isShowing) return@post
                cacheCloudNodeNames(nodes)
                if (!res.ok) {
                    if (res.needLogin) {
                        resetAccount()
                        expired = true
                        refreshUi()
                    }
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
                row.addView(deviceTile(item.kind, !isCurrent && !deviceOnline(item.deviceStatus, item.heartbeat)))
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
            .show().apply { polish() }
    }

    // ── Tab 2: Settings (Minimalist Grouped List + Detail Panels) ──

    private fun makeSettingsMenuRow(
        title: String,
        subtitleInitial: String,
        onClick: () -> Unit
    ): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(12), dp(2), dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = title
            textSize = 14.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        })
        val subTv = TextView(this).apply {
            text = subtitleInitial
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(2), 0, 0)
        }
        textCol.addView(subTv)
        val (icon, tint) = when (title) {
            "帐号配置" -> R.drawable.ic_ui_user to "#245FE0"
            "节点配置" -> R.drawable.ic_ui_nodes to "#7551D7"
            "网关配置" -> R.drawable.ic_ui_globe to "#007F78"
            "域名加速" -> R.drawable.ic_ui_bolt to "#C56803"
            "应用分流" -> R.drawable.ic_ui_apps to "#5554C9"
            "移动流量" -> R.drawable.ic_ui_traffic to "#008573"
            "诊断" -> R.drawable.ic_ui_pulse to "#D74B65"
            "日志" -> R.drawable.ic_ui_log to "#2563DB"
            else -> R.drawable.ic_ui_info to "#536785"
        }
        row.addView(iconTile(icon, tint))
        row.addView(textCol)
        row.addView(TextView(this).apply {
            text = "›"
            textSize = 18f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(8), 0, dp(2), 0)
        })
        return row to subTv
    }

    private fun buildSettingsDivider(): View = View(this).apply {
        setBackgroundColor(Color.parseColor("#F1F5F9"))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun buildSettingsTab(): View {
        val wrapper = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // 1. Minimalist 4-Group Menu
        val menuScroll = ScrollView(this)
        val menuCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        // Group 1: 帐号配置 / 节点配置 / 网关配置
        val group1 = makeCard()
        val (authRow, authSub) = makeSettingsMenuRow("帐号配置", "未登录") { switchSettingsSubTab(0) }
        settingsMenuAuthSub = authSub
        val (bindRow, bindSub) = makeSettingsMenuRow("节点配置", "查看或绑定设备") { switchSettingsSubTab(1) }
        settingsMenuBindSub = bindSub
        val (gwRow, gwSub) = makeSettingsMenuRow("网关配置", DEFAULT_GATEWAY_HOST) { switchSettingsSubTab(2) }
        settingsMenuGwSub = gwSub
        group1.addView(authRow)
        group1.addView(buildSettingsDivider())
        group1.addView(bindRow)
        group1.addView(buildSettingsDivider())
        group1.addView(gwRow)
        group1.addView(buildSettingsDivider())
        val (transferRow, _) = makeSettingsMenuRow("文件快传与相册备份", "好友收发 · 备份所选照片和视频") {
            openTransferPanel()
        }
        group1.addView(transferRow)
        group1.addView(buildSettingsDivider())
        val (albumRow, albumSub)=makeSettingsMenuRow("相册自动备份",album.summary()){configureAlbum()}
        albumSubtitle=albumSub
        group1.addView(albumRow)
        menuCol.addView(group1)

        // Group 2: 域名加速 / 应用分流
        val group2 = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        val (domainRow, domainSub) = makeSettingsMenuRow("域名加速", "智能分流域名与出口 DNS") { switchSettingsSubTab(3) }
        settingsMenuDomainSub = domainSub
        val (appRow, appSub) = makeSettingsMenuRow("应用分流", "全部应用") { switchSettingsSubTab(4) }
        settingsMenuNetSub = appSub
        group2.addView(domainRow)
        group2.addView(buildSettingsDivider())
        group2.addView(appRow)
        menuCol.addView(group2)

        // Group 3: 诊断 / 日志 (+ debug 模式开关)
        val group3 = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        val (diagRow, _) = makeSettingsMenuRow("诊断", "运行状态与配置检查") { switchSettingsSubTab(5) }
        val (logRow, _) = makeSettingsMenuRow("日志", "查看 std.log 实时输出") { switchSettingsSubTab(6) }
        group3.addView(makeSettingsMenuRow("移动流量", "仅统计蜂窝数据") { switchSettingsSubTab(8) }.first)
        group3.addView(buildSettingsDivider())
        group3.addView(diagRow)
        group3.addView(buildSettingsDivider())
        group3.addView(logRow)

        val isDebuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (isDebuggable) {
            group3.addView(buildSettingsDivider())
            val (dbgRow, dbgSub) = makeSettingsMenuRow("Debug 调试开关", "仅 Debug 包可见") {
                toast("Debug 模式已开启（支持 adb 调试广播）")
            }
            group3.addView(dbgRow)
            dbgSub.setTextColor(Color.parseColor("#D97706"))
        }
        menuCol.addView(group3)

        // Group 4: 关于
        val group4 = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        val (aboutRow, _) = makeSettingsMenuRow("关于", getString(R.string.mynet_product_name)) { switchSettingsSubTab(7) }
        group4.addView(aboutRow)
        menuCol.addView(group4)

        menuScroll.addView(menuCol)
        settingsMenuView = menuScroll
        wrapper.addView(settingsMenuView)

        // 2. Detail Host (with clean ‹ 返回 header)
        val detailCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val detailHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        detailHeader.addView(TextView(this).apply {
            text = "‹  返回"
            gravity = Gravity.CENTER
            background = roundBg("#EAF2FF", 12)
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#2563EB"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { showSettingsMenu() }
        })
        settingsDetailTitle = TextView(this).apply {
            text = "设置"
            setPadding(dp(14), 0, 0, 0)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        }
        detailHeader.addView(settingsDetailTitle)
        detailCol.addView(detailHeader)
        detailCol.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#E2E8F0"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        })

        val panelHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        settingsSubPanels = listOf(
            buildSettingsAccountPanel(),
            buildSettingsBindPanel(),
            buildSettingsGatewayPanel(),
            buildSettingsDomainPanel(),
            buildSettingsAppProxyPanel(),
            buildSettingsDiagPanel(),
            buildSettingsLogPanel(),
            buildSettingsAboutPanel(),
            buildMobileUsagePanel()
        )
        settingsSubPanels.forEach { panelHost.addView(it) }
        detailCol.addView(panelHost)

        settingsDetailHost = detailCol
        wrapper.addView(settingsDetailHost)

        loadExistingVpnPolicy()
        refreshCleanDnsStatus()
        updateAppModeButtons()
        showSettingsMenu()

        return wrapper
    }

    private fun iconTile(icon: Int, tint: String) = ImageView(this).apply {
        val ink = Color.parseColor(tint)
        setImageResource(icon)
        setColorFilter(ink)
        background = GradientDrawable().apply {
            setColor(android.graphics.Color.argb(24, Color.red(ink), Color.green(ink), Color.blue(ink)))
            cornerRadius = dp(11).toFloat()
        }
        setPadding(dp(8), dp(8), dp(8), dp(8))
        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(12) }
    }

    private lateinit var usageRefresh: TextView
    private lateinit var showUsage: (List<MobileUsage.Totals?>) -> Unit

    private fun buildMobileUsagePanel(): View {
        fun label(size: Float, ink: String, title: String = "", bold: Boolean = false) =
            TextView(this).apply {
                text = title
                textSize = size
                setTextColor(Color.parseColor(ink))
                if (bold) setTypeface(null, Typeface.BOLD)
            }
        fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        fun weighted() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        val month = makeCard().apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
                Color.parseColor("#172D74"), Color.parseColor("#254FC9"), Color.parseColor("#007E9A")
            )).apply { cornerRadius = dp(22).toFloat() }
            setPadding(dp(20), dp(18), dp(20), dp(20))
        }
        val heading = row()
        heading.addView(label(15f, "#FFFFFF", "本月移动流量", true), weighted())
        heading.addView(label(12f, "#E7F4FF", "全部 SIM 卡"))
        month.addView(heading)
        val total = label(36f, "#FFFFFF", "—", true)
        total.setPadding(0, dp(6), 0, dp(16))
        month.addView(total)
        val ratio = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 10000
            progressDrawable = android.graphics.drawable.LayerDrawable(arrayOf(
                roundBg("#BBC9FF", 4),
                android.graphics.drawable.ClipDrawable(roundBg("#4DF2D3", 4), Gravity.LEFT,
                    android.graphics.drawable.ClipDrawable.HORIZONTAL)
            )).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        month.addView(ratio, LinearLayout.LayoutParams(-1, dp(7)))
        val legend = row().apply { setPadding(0, dp(12), 0, 0) }
        val down = label(14f, "#85FFE6")
        val up = label(14f, "#E2E7FF").apply { gravity = Gravity.END }
        legend.addView(down, weighted())
        legend.addView(up, weighted())
        month.addView(legend)
        col.addView(month)
        val header = row().apply { setPadding(dp(3), dp(10), 0, dp(4)) }
        header.addView(sectionTitle("分时统计"), weighted())
        usageRefresh = label(14f, "#225ADD", "↻  刷新", true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(46)
            minWidth = dp(72)
            setOnClickListener { refreshMobileUsage() }
        }
        header.addView(usageRefresh)
        col.addView(header)
        val periods = makeCard().apply { setPadding(dp(16), 0, dp(16), 0) }
        val icons = listOf(R.drawable.ic_ui_clock, R.drawable.ic_ui_day, R.drawable.ic_ui_week)
        val colors = listOf("#7551D7", "#007F78", "#255FE0")
        val rows = icons.mapIndexed { i, icon ->
            if (i > 0) periods.addView(buildSettingsDivider())
            val line = row().apply { setPadding(0, dp(16), 0, dp(16)) }
            line.addView(iconTile(icon, colors[i]))
            val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val top = row()
            top.addView(label(14f, "#172544", MobileUsage.labels[i], true), weighted())
            val amount = label(17f, "#172544", "—", true)
            top.addView(amount)
            body.addView(top)
            val detail = label(12f, "#536785").apply { setPadding(0, dp(4), 0, 0) }
            body.addView(detail)
            line.addView(body, weighted())
            periods.addView(line)
            amount to detail
        }
        col.addView(periods)
        col.addView(label(12f, "#596B86",
            "仅统计系统归入 MyNet 的移动数据，不含 Wi-Fi。每周一、每月 1 日零点起算。VPN 转发流量可能计入原应用，系统统计可能延迟。"
        ).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(4), dp(14), dp(4), 0)
        })
        showUsage = { values ->
            val m = values[3]
            val sum = m?.let { it.rx + it.tx } ?: 0L
            total.text = if (m == null) "暂无数据" else MobileUsage.bytes(sum)
            ratio.visibility = if (sum > 0) View.VISIBLE else View.GONE
            ratio.progress = if (m != null && sum > 0) (m.rx.toDouble() / sum * ratio.max).toInt() else 0
            down.text = m?.let { "↓ 下载  ${MobileUsage.bytes(it.rx)}" } ?: "请稍后刷新"
            up.text = m?.let { "↑ 上传  ${MobileUsage.bytes(it.tx)}" } ?: ""
            rows.forEachIndexed { i, (amount, detail) ->
                val v = values[i]
                amount.text = v?.let { MobileUsage.bytes(it.rx + it.tx) } ?: "—"
                detail.text = v?.let { "↓ 下载  ${MobileUsage.bytes(it.rx)}      ↑ 上传  ${MobileUsage.bytes(it.tx)}" }
                    ?: "暂时无法读取系统统计"
            }
        }
        return ScrollView(this).apply { addView(col) }
    }

    private fun refreshMobileUsage() {
        if (!usageRefresh.isEnabled) return
        usageRefresh.isEnabled = false
        usageRefresh.text = "读取中…"
        bgExec.execute {
            val values = try {
                MobileUsage.read(requireNotNull(getSystemService(android.app.usage.NetworkStatsManager::class.java)))
            } catch (_: Exception) {
                List(MobileUsage.labels.size) { null }
            }
            uiHandler.post {
                if (isDestroyed || isFinishing) return@post
                showUsage(values)
                usageRefresh.text = "↻  刷新"
                usageRefresh.isEnabled = true
            }
        }
    }

    private fun panelHeading(title: String, icon: Int, tint: String): LinearLayout =
        LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(12))
            addView(iconTile(icon, tint))
            addView(sectionTitle(title).apply { textSize = 16f })
        }

    private fun blueSurface(radius: Int = 14) = GradientDrawable(
        GradientDrawable.Orientation.LEFT_RIGHT,
        intArrayOf(Color.parseColor("#244AC9"), Color.parseColor("#116BB9"))
    ).apply { cornerRadius = dp(radius).toFloat() }

    private fun EditText.styleField() {
        fun fill(focused: Boolean) = roundBg(if (focused) "#F0F6FF" else "#F5F8FD", 12).apply {
            setStroke(dp(1), Color.parseColor(if (focused) "#477BEA" else "#DEE7F4"))
        }
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), fill(true))
            addState(intArrayOf(), fill(false))
        }
        setTextColor(Color.parseColor("#122743"))
        setHintTextColor(Color.parseColor("#61748F"))
        setPadding(dp(12), dp(12), dp(12), dp(12))
        minHeight = dp(48)
    }

    private fun AlertDialog.polish() {
        window?.apply {
            setBackgroundDrawable(android.graphics.drawable.InsetDrawable(roundBg("#FFFFFF", 22), dp(12)))
            decorView.clipToOutline = true
        }
        for (which in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
            getButton(which)?.apply {
                isAllCaps = false
                setTextColor(Color.parseColor(if (which == AlertDialog.BUTTON_NEGATIVE) "#596D85" else "#2259CF"))
            }
        }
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
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        guideCard.addView(TextView(this).apply {
            text = "配对码获取与本地密钥安全说明"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1E3A8A"))
        })
        guideCard.addView(TextView(this).apply {
            text = "在桌面端或控制台打开「我的设备」，选择节点并点击「签发装机令牌」。扫码或在 10 分钟内输入一次性配对码。\n\n" +
                "二维码和配对码不含私钥。新密钥在本机生成，绑定时只上传公钥。"
            textSize = 12f
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, dp(6), 0, 0)
        })


        val tokenCard = makeCard()
        tokenCard.addView(panelHeading("扫码或输入配对码", R.drawable.ic_ui_nodes, "#7551D7"))
        tokenInput = EditText(this).apply {
            hint = "粘贴 64 位配对码、绑定链接或认领命令"
            textSize = 13f
            minLines = 3
            maxLines = 5
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(8), dp(10), dp(8), dp(8))
            styleField()
        }
        tokenCard.addView(tokenInput)

        val tokenBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val pasteBtn = Button(this).apply {
            stateListAnimator = null
            text = "粘贴"
            textSize = 13f
            isAllCaps = false
            background = roundBg("#EAF1FF", 13)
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
            stateListAnimator = null
            text = "内置扫码"
            textSize = 13f
            isAllCaps = false
            background = blueSurface()
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { launchBuiltInScanner() }
        }
        val claimBtn = Button(this).apply {
            stateListAnimator = null
            text = "立即绑定"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundBg("#007E69", 13)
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
        col.addView(guideCard)
        scroll.addView(col)
        return scroll
    }

    private fun buildSettingsGatewayPanel(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val gwCard = makeCard()
        gwCard.addView(panelHeading("网关地址", R.drawable.ic_ui_globe, "#007F78"))
        gwCard.addView(TextView(this).apply {
            text = "按网关域名自动识别所属网络区，无需手动填写网络区 ID。"
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, dp(10))
        })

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
        gwCard.addView(gwChipRow)

        gatewayEditBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg("#F8FAFC", 10)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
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
            styleField()
        }
        applyGwBtn = Button(this).apply {
            stateListAnimator = null
            text = "应用"
            textSize = 12.5f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = blueSurface()
            setPadding(dp(12), dp(4), dp(12), dp(4))
            setOnClickListener { runSaveGateway() }
        }
        gatewayEditBox.addView(gatewayInput)
        gatewayEditBox.addView(applyGwBtn)
        gwCard.addView(gatewayEditBox)
        gatewayStatusView = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        gwCard.addView(gatewayStatusView)
        col.addView(gwCard)
        scroll.addView(col)
        return scroll
    }

    private fun buildSettingsAccountPanel(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val authCard = makeCard()
        authCard.addView(panelHeading("登录账号", R.drawable.ic_ui_user, "#245FE0"))

        // 已登录态：只显示账号与退出
        loggedInBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg("#F0FDF4", 12)
            setPadding(dp(14), dp(12), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10); bottomMargin = dp(10) }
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
            stateListAnimator = null
            text = "退出登录"
            textSize = 13f
            isAllCaps = false
            background = roundBg("#FFE9EC", 13)
            setTextColor(Color.parseColor("#B42342"))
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
            styleField()
        }
        passwordInput = EditText(this).apply {
            hint = "密码"
            textSize = 14f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = PasswordTransformationMethod.getInstance()
            styleField()
        }
        loginFormBox.addView(emailInput)
        loginFormBox.addView(passwordInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        val authBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val loginBtn = Button(this).apply {
            stateListAnimator = null
            text = "登录"
            textSize = 14f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = blueSurface()
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.6f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { runLogin() }
        }
        val logoutBtn = Button(this).apply {
            stateListAnimator = null
            text = "退出登录"
            textSize = 13f
            isAllCaps = false
            background = roundBg("#FFE9EC", 13)
            setTextColor(Color.parseColor("#B42342"))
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

    private fun buildSettingsAppProxyPanel(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val appCard = makeCard()
        appCard.addView(panelHeading("应用分流", R.drawable.ic_ui_apps, "#5554C9"))
        appCard.addView(TextView(this).apply {
            text = "选择哪些应用通过 MyNet 加密隧道访问网络。"
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, dp(2))
        })
        val appModeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(8))
        }
        val appModeLabels = listOf("全部应用", "仅选中应用", "排除选中应用")
        appModeBtns = appModeLabels.mapIndexed { idx, lbl ->
            Button(this).apply {
                stateListAnimator = null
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
            stateListAnimator = null
            textSize = 13f
            isAllCaps = false
            background = roundBg("#EAF1FF", 13)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { showAppPicker() }
        }
        appCard.addView(appPickBtn)

        val savePolicyBtn = Button(this).apply {
            stateListAnimator = null
            text = "保存应用分流策略"
            textSize = 13.5f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = blueSurface()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            setOnClickListener { saveAndroidVpnConf() }
        }
        appCard.addView(savePolicyBtn)
        col.addView(appCard)

        scroll.addView(col)
        return scroll
    }

    private fun buildSettingsDomainPanel(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val advCard = makeCard()
        advCard.addView(panelHeading("出口 DNS（海外/全局）", R.drawable.ic_ui_globe, "#1177BF"))
        dnsInput = EditText(this).apply {
            hint = "自定义 DNS（逗号分隔；默认 1.1.1.1, 8.8.8.8）"
            textSize = 13f
            isSingleLine = true
            styleField()
        }
        val saveDnsBtn = Button(this).apply {
            stateListAnimator = null
            text = "保存 DNS 设置"
            textSize = 13.5f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = blueSurface()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnClickListener { saveAndroidVpnConf() }
        }
        advCard.addView(dnsInput)
        advCard.addView(saveDnsBtn)
        col.addView(advCard)

        val domCard = makeCard().apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }
        domCard.addView(panelHeading("智能 DNS 域名分流", R.drawable.ic_ui_bolt, "#BC6704"))
        domCard.addView(TextView(this).apply {
            text = "每行填写一个域名，自动包含子域名。直连例外优先，其次是指定出口，最后使用云端规则。"
            textSize = 11.5f
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, dp(8))
        })

        val localDir = File(MynetAgentNative.getMynetHomeDir(this), "conf/local")
        val proxyDomFile = File(localDir, "custom_proxy_domains.txt")
        val directDomFile = File(localDir, "custom_direct_domains.txt")

        val customProxyInput = EditText(this).apply {
            hint = "强制走出口域名（如 internal.example.com）"
            textSize = 12.5f
            minLines = 3
            maxLines = 5
            gravity = Gravity.TOP or Gravity.START
            background = roundBg("#F8FAFC", 8)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            if (proxyDomFile.isFile) {
                setText(runCatching { proxyDomFile.readText() }.getOrDefault(""))
            }
            styleField()
        }
        val customDirectInput = EditText(this).apply {
            hint = "强制直连例外域名（如 mycompany.com）"
            textSize = 12.5f
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP or Gravity.START
            background = roundBg("#F8FAFC", 8)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            if (directDomFile.isFile) {
                setText(runCatching { directDomFile.readText() }.getOrDefault(""))
            }
            styleField()
        }

        val domBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val saveDomBtn = Button(this).apply {
            stateListAnimator = null
            text = "保存域名规则"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = blueSurface()
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                bgExec.execute {
                    runCatching {
                        localDir.mkdirs()
                        proxyDomFile.writeText(customProxyInput.text.toString().trim() + "\n")
                        directDomFile.writeText(customDirectInput.text.toString().trim() + "\n")
                        MynetAgentNative.ensureStarted(applicationContext)
                        val resp = runCatching { JSONObject(MynetAgentNative.nativeDnsReload()) }.getOrNull()
                        val cp = resp?.optInt("custom_proxy", 0) ?: 0
                        val cd = resp?.optInt("custom_direct", 0) ?: 0
                        val bl = resp?.optInt("baseline", 0) ?: 0
                        uiHandler.post { toast("域名规则已热生效：出口 $cp 条 / 直连 $cd 条 / 基线 $bl 条") }
                    }.onFailure {
                        uiHandler.post { toast("保存失败: ${it.message}") }
                    }
                }
            }
        }
        val refreshDomBtn = Button(this).apply {
            stateListAnimator = null
            text = "刷新云端规则"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.parseColor("#1E293B"))
            background = roundBg("#EAF1FF", 13)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
            setOnClickListener {
                toast("正在从 ctl.mynet.club 拉取最新域名库…")
                bgExec.execute {
                    MynetAgentNative.ensureStarted(applicationContext)
                    val resp = runCatching { JSONObject(MynetAgentNative.nativeDnsRefreshBaseline()) }.getOrNull()
                    uiHandler.post {
                        if (resp?.optBoolean("ok", false) == true) {
                            toast("云端域名库已更新，共 ${resp.optInt("baseline", 0)} 条")
                        } else {
                            toast("刷新失败: ${resp?.optString("error") ?: "未知错误"}")
                        }
                    }
                }
            }
        }
        domBtnRow.addView(saveDomBtn)
        domBtnRow.addView(refreshDomBtn)
        domCard.addView(sectionTitle("指定出口"))
        domCard.addView(customProxyInput)
        domCard.addView(sectionTitle("直连例外").apply { setPadding(0, dp(12), 0, 0) })
        domCard.addView(customDirectInput)
        domCard.addView(domBtnRow)
        col.addView(domCard)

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
        diagCard.addView(panelHeading("运行诊断", R.drawable.ic_ui_pulse, "#D74B65"))
        confSourceView = TextView(this).apply {
            text = "加载中…"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#334155"))
            background = roundBg("#EFF5FF", 12)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val copyDiagBtn = Button(this).apply {
            stateListAnimator = null
            text = "复制诊断信息"
            textSize = 13f
            isAllCaps = false
            background = blueSurface()
            setTextColor(Color.WHITE)
            setOnClickListener { copyToClipboard("MyNet 运行诊断", confSourceView.text.toString()) }
        }
        diagCard.addView(confSourceView)
        diagCard.addView(copyDiagBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        col.addView(diagCard)
        scroll.addView(col)
        return scroll
    }

    private fun buildSettingsLogPanel(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val logCard = makeCard()
        logCard.addView(panelHeading("运行日志 (std.log)", R.drawable.ic_ui_log, "#2563DB"))
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val refreshLogBtn = Button(this).apply {
            stateListAnimator = null
            text = "刷新日志"
            textSize = 12.5f
            isAllCaps = false
            background = roundBg("#EAF1FF", 13)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { refreshUi(); toast("日志已刷新") }
        }
        val copyLogBtn = Button(this).apply {
            stateListAnimator = null
            text = "复制日志"
            textSize = 12.5f
            isAllCaps = false
            background = blueSurface()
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
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(Color.parseColor("#C5EDF7"))
            background = roundBg("#122442", 14)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        logCard.addView(btnRow)
        logCard.addView(logView)
        col.addView(logCard)
        scroll.addView(col)
        return scroll
    }

    private fun buildSettingsAboutPanel(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val aboutCard = makeCard()

        val pkgInfo = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
        val verName = pkgInfo?.versionName ?: "1.0"
        @Suppress("DEPRECATION")
        val verCode = pkgInfo?.let {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.longVersionCode else it.versionCode.toLong()
        }
        val region = SplitRoutingHelper.detectRegion(this)
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = blueSurface(22)
            setPadding(dp(20), dp(24), dp(20), dp(24))
            addView(ImageView(this@MainActivity).apply { setImageResource(R.drawable.ic_mynet_brand) }, dp(56), dp(56))
            addView(sectionTitle(getString(R.string.mynet_product_name)).apply {
                setTextColor(Color.WHITE)
                textSize = 24f
                setPadding(0, dp(8), 0, dp(4))
            })
            addView(TextView(this@MainActivity).apply {
                text = "MyNet · ${BuildConfig.RELEASE_BUILD}\nv$verName" + (verCode?.let { "  (构建号 $it)" } ?: "")
                setTextColor(Color.parseColor("#DFEDFF"))
            })
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
        listOf(
            "本机服务 Agent" to getString(R.string.mynet_version_agent),
            "组网内核 GNB" to getString(R.string.mynet_version_gnb),
            "组网协议" to getString(R.string.mynet_version_gnb_protocol),
            "加速引擎 UTC" to getString(R.string.mynet_version_utc),
            "升级方式" to "内嵌组件随应用更新。请从原安装渠道获取新版，并按系统提示确认安装。",
            "当前区域" to if (region == "international") "海外 (international)" else "中国大陆 (domestic)",
            "智能 DNS" to "198.18.0.53 · 国内直连 / 海外走出口"
        ).forEachIndexed { i, (name, value) ->
            if (i > 0) aboutCard.addView(buildSettingsDivider())
            aboutCard.addView(TextView(this).apply {
                text = name
                textSize = 12f
                setTextColor(Color.parseColor("#536987"))
                setPadding(0, dp(10), 0, dp(3))
            })
            aboutCard.addView(sectionTitle(value).apply { setPadding(0, 0, 0, dp(10)) })
        }
        col.addView(aboutCard)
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
            uiHandler.post {
                if (probe == null || !probe.optBoolean("ok") || probe.opt("has_local_key") !is Boolean) {
                    val reason = probe?.optString("error").orEmpty().ifBlank { "无法检查本机设备，请重试" }
                    tokenResultView.text = "绑定预检失败：$reason"
                    return@post
                }
                if (probe.getBoolean("has_local_key")) {
                    chooseClaimKeys(raw, probe.optString("node_id"))
                } else {
                    startClaimToken(raw, ClaimMode.NEW)
                }
            }
        }
    }

    private enum class ClaimMode { NEW, REUSE, REBUILD }

    private fun chooseClaimKeys(raw: String, nodeId: String) {
        tokenResultView.text = "该设备已有密钥，请选择绑定方式"
        AlertDialog.Builder(this)
            .setTitle("选择绑定方式")
            .apply {
                if (nodeId.isNotBlank()) {
                    // Keep both choices visible on narrow screens and at large font sizes.
                    setTitle("绑定设备 ${displayNodeName(nodeId)}")
                    setItems(arrayOf("使用原密钥绑定", "重建密钥")) { _, index ->
                        when (index) {
                            0 -> startClaimToken(raw, ClaimMode.REUSE)
                            1 -> confirmRebuildKeys(raw, nodeId)
                        }
                    }
                } else {
                    setMessage("该设备已有密钥。要使用原密钥，请取消并扫描含目标节点的二维码。")
                    setNeutralButton("重建密钥") { _, _ -> confirmRebuildKeys(raw, nodeId) }
                }
            }
            .setNegativeButton("取消") { _, _ -> tokenResultView.text = "已取消绑定" }
            .setOnCancelListener { tokenResultView.text = "已取消绑定" }
            .show().apply { polish() }
    }

    private fun confirmRebuildKeys(raw: String, nodeId: String) {
        val who = if (nodeId.isBlank()) "该设备" else displayNodeName(nodeId)
        AlertDialog.Builder(this)
            .setTitle("确认重建密钥？")
            .setMessage("将替换「$who」的原密钥。使用旧密钥的设备将失联，对端需要重新同步公钥。")
            .setNegativeButton("取消") { _, _ -> tokenResultView.text = "已取消重建，原密钥保持不变" }
            .setOnCancelListener { tokenResultView.text = "已取消重建，原密钥保持不变" }
            .setPositiveButton("重建并绑定") { _, _ -> startClaimToken(raw, ClaimMode.REBUILD) }
            .show().apply { polish() }
    }

    private fun startClaimToken(raw: String, mode: ClaimMode) {
        tokenResultView.text = when (mode) {
            ClaimMode.REUSE -> "正在使用原密钥绑定…"
            ClaimMode.REBUILD -> "正在重建密钥并绑定…"
            ClaimMode.NEW -> "正在生成密钥并绑定…"
        }
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val resp = runCatching {
                JSONObject(
                    when (mode) {
                        ClaimMode.REUSE -> MynetAgentNative.nativeClaimTokenReuse(raw)
                        ClaimMode.REBUILD -> MynetAgentNative.nativeClaimTokenForce(raw)
                        ClaimMode.NEW -> MynetAgentNative.nativeClaimToken(raw)
                    }
                )
            }.getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            val nid = resp.optString("node_id")
            if (nid.isNotBlank()) readNodeNameFromBundle(nid)
            uiHandler.post {
                when {
                    resp.optBoolean("needs_confirm") && mode == ClaimMode.REUSE -> {
                        tokenResultView.text = "绑定未完成：云端公钥与本机原密钥不一致。原密钥已保留，请核对设备。"
                    }
                    resp.optBoolean("needs_confirm") && mode == ClaimMode.NEW -> {
                        chooseClaimKeys(raw, nid)
                    }
                    resp.optBoolean("ok", false) -> {
                        resetAccount()
                        tokenResultView.text = "✓ 绑定成功（设备 ${displayNodeName(nid)}），正在跳转连接页..."
                        toast(when (mode) {
                            ClaimMode.REUSE -> "已使用原密钥绑定"
                            ClaimMode.REBUILD -> "已重建密钥并绑定"
                            ClaimMode.NEW -> "设备绑定完成"
                        })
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
        applyGwBtn.isEnabled = false
        applyGwBtn.text = "应用中..."
        gatewayStatusView.visibility = View.VISIBLE
        gatewayStatusView.setTextColor(Color.parseColor("#64748B"))
        gatewayStatusView.text = "正在切换网关..."
        bgExec.execute {
            MynetAgentNative.ensureStarted(applicationContext)
            val res = LocalApiClient.setGateway(gw)
            if (res.ok) {
                // Keep embedded WS supervisor aligned with the updated gateway
                runCatching { MynetAgentNative.nativeSetGateway(gw) }
            }
            val host = res.data?.optString("host")?.ifBlank { extractHost(gw) } ?: extractHost(gw)
            uiHandler.post {
                applyGwBtn.isEnabled = true
                applyGwBtn.text = "应用"
                if (res.ok) {
                    updateGatewayDisplay(host, "")
                    editingGateway = false
                    gatewayEditBox.visibility = View.GONE
                    gatewayToggleBtn.text = "修改"
                    gatewayStatusView.setTextColor(Color.parseColor("#15803D"))
                    gatewayStatusView.text = "✓ 已切换到网关: $host"
                    toast("已切换到网关: $host")
                } else {
                    gatewayStatusView.setTextColor(Color.parseColor("#DC2626"))
                    gatewayStatusView.text = "✗ ${formatApiError(res.message)}"
                    toast("切换失败: ${formatApiError(res.message)}")
                }
                refreshUi()
            }
            if (res.ok) {
                val zoneLabel = fetchZoneLabelFromLocalApi()
                if (zoneLabel.isNotBlank()) {
                    uiHandler.post { updateGatewayDisplay(host, zoneLabel) }
                }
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
                    resetAccount()
                    passwordInput.setText("")
                    val loggedEmail = res.data?.optString("user_email")?.ifBlank { email } ?: email
                    authResultView.text = "✓ 登录成功: $loggedEmail"
                    toast("登录成功")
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
                if (res.ok) resetAccount()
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

    private fun cacheCloudNodeNames(nodes: List<CloudNodeItem>) {
        for (n in nodes) {
            if (nodeNameCache[n.nodeId] != n.name) saveNodeName(n.nodeId, n.name)
        }
    }

    private val cloudKernel = Regex("-(cloud(-[a-z0-9]+)?|aws|azure|gcp|oracle-cloud|aliyun)([-.+]|$)", RegexOption.IGNORE_CASE)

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
                1 -> "已配置"
                2 -> "使用中"
                99 -> "维护中"
                else -> "已配置"
            }
            val isAvailable = statusCode == -1
            val isInUse = statusCode == 1 || statusCode == 2 || statusCode == 99
            val info = item.optJSONObject("device_presence")
            val os = listOf("os_type", "os_name", "os", "platform")
                .map { item.optString(it, "") }.firstOrNull { it.isNotBlank() }.orEmpty()
            val hints = listOf("manufacturer", "brand", "hardware_model", "device_model", "device_type", "device_name", "hostname", "machine_name", "virtualization", "os_name", "hardware", "model")
                .joinToString(" ") { item.optString(it, "") } + " $name wifi_capable=" + item.optString("wifi_capable", "") +
                if (item.optString("cloud_provider", "").isNotBlank() ||
                    cloudKernel.containsMatchIn(item.optString("kernel_version", ""))) " cloud host" else ""
            val stamp = listOf(info?.optLong("last_heartbeat_at") ?: 0L, item.optLong("last_heartbeat_ts"),
                item.optLong("last_heartbeat_at"), item.optLong("last_seen")).firstOrNull { it > 0 } ?: 0L
            result.add(
                CloudNodeItem(
                    nodeId = nid,
                    name = name,
                    virtualIp = vip,
                    vpnType = vpnType,
                    statusCode = statusCode,
                    statusLabel = statusLabel,
                    isAvailable = isAvailable,
                    kind = DeviceKind.resolve(os, hints),
                    heartbeat = if (stamp > 100000000000L) stamp / 1000 else stamp,
                    deviceStatus = info?.optString("device_status").orEmpty().ifBlank { item.optString("device_status") },
                    machineUnbound = item.opt("machine_bound") == false && item.opt("legacy_binding") == false,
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
        if (dns.isNotEmpty()) {
            val badDns = dns.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() && !GnbConfigParser.isValidIpv4(it) }
            if (badDns.isNotEmpty()) {
                toast("DNS 格式无效: ${badDns.joinToString(", ")}")
                return
            }
            lines.add("dns=$dns")
        }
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
            refreshCleanDnsStatus()
            toast("策略已保存，重连后生效")
        }.onFailure {
            toast("保存失败: ${it.message}")
        }
    }

    // ── VPN Control & Live UI Refresh ───────────────────────────

    private fun showPendingAction(action: String) {
        val label = when (action) {
            GnbVpnService.ACTION_STOP -> "正在断开"
            GnbVpnService.ACTION_RECONNECT -> "正在重连"
            else -> "正在连接"
        }
        connectToggleBtn.isEnabled = false
        connectToggleBtn.text = "$label…"
        if (lastBtnBgState != "PENDING") {
            connectToggleBtn.setTextColor(Color.WHITE)
            connectToggleBtn.background = btnBgGray
            lastBtnBgState = "PENDING"
        }
        connectBadgeView.text = "● $label"
        connectBadgeView.setTextColor(Color.parseColor("#D97706"))
    }

    private fun requestAndStartVpn() = try {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            sendVpnAction(GnbVpnService.ACTION_START)
        }
    } catch (e: Exception) {
        toast("无法申请 VPN 授权，请检查系统设置")
        refreshUi()
    }

    private fun sendVpnAction(action: String) {
        val intent = Intent(this, GnbVpnService::class.java)
            .putExtra(GnbVpnService.EXTRA_ACTION, action)
        if (action == GnbVpnService.ACTION_START || action == GnbVpnService.ACTION_RECONNECT) {
            intent.putExtra(GnbVpnService.EXTRA_MODE, selectedMode.wireValue)
        }
        if (::connectToggleBtn.isInitialized) showPendingAction(action)
        try {
            val service = if (action != GnbVpnService.ACTION_STOP && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            checkNotNull(service)
        } catch (e: Exception) {
            android.util.Log.e("GnbVpn", "dispatch failed: ${e.javaClass.simpleName}")
            toast("VPN 服务请求失败，请重试")
            refreshUi()
            return
        }
        if (action == GnbVpnService.ACTION_START || action == GnbVpnService.ACTION_RECONNECT) {
            lastConnectedBundleRev = 0L
        }
        uiHandler.postDelayed({ refreshUi() }, 150)
        uiHandler.postDelayed({ refreshUi() }, 500)
    }

    private data class UiSnapshot(
        val running: Boolean,
        val reconnecting: Boolean,
        val rawStatus: String,
        val st: AgentState,
        val effConf: File,
        val hasConf: Boolean,
        val rawPeersJson: String,
        val peersArr: JSONArray?,
        val region: String,
        val utcLabel: String,
        val probeLabel: String
    )

    // 账号面板：已登录 = 只展示账号 + 退出；未登录 = 展示登录表单。
    // 之前不管登录与否都把表单摆在最上面，刷新后看起来像"登录态丢了"。
    private fun applyAccountState(st: AgentState) {
        if (!::loggedInBox.isInitialized) return
        loggedInBox.visibility = if (st.loggedIn && !expired) View.VISIBLE else View.GONE
        loginFormBox.visibility = if (st.loggedIn && !expired) View.GONE else View.VISIBLE
        if (st.loggedIn && !expired) {
            accountEmailView.text = st.email.ifBlank { "—" }
        }
    }

    private fun refreshUi() {
        if (isFinishing || isDestroyed || bgExec.isShutdown) return
        if (!refreshInFlight.compareAndSet(false, true)) return
        val appCtx = applicationContext
        try {
            bgExec.execute {
                val snap = try {
                    val running = GnbNative.nativeIsRunning()
                    val reconnecting = GnbVpnService.isReconnecting
                    val memStatus = GnbVpnService.lastStatusSummary
                    val rawStatus = if (memStatus.isNotBlank()) {
                        memStatus
                    } else {
                        val statusFile = GnbVpnService.getStatusFile(appCtx)
                        if (statusFile.isFile) statusFile.readText().trim() else "STOPPED"
                    }
                    val st = MynetAgentNative.getState()
                    val effConf = GnbVpnService.resolveEffectiveConfDir(appCtx, st)
                    val hasConf = File(effConf, "node.conf").isFile
                    val rawPeersJson = if (running) {
                        runCatching { GnbNative.nativeGetPeersJson() }.getOrDefault("[]")
                    } else "[]"
                    val peersArr = if (running) runCatching { JSONArray(rawPeersJson) }.getOrNull() else null
                    val region = SplitRoutingHelper.detectRegion(appCtx)
                    val utc = if (!utcSupported) "" else when (GnbNative.nativeUtcState()) {
                        GnbNative.UTC_STARTING -> "等待租约与策略确认"
                        GnbNative.UTC_RUNNING -> "已生效"
                        GnbNative.UTC_STOPPED -> "承载已停止"
                        GnbNative.UTC_BUSY -> "正在更新状态"
                        GnbNative.UTC_IDLE -> {
                            val local = runCatching { JSONObject(MynetAgentNative.nativeUtcSettings("local_status")) }.getOrNull()
                            when {
                                local == null || !local.optBoolean("ok") || local.optString("node") != st.nodeId -> "暂无节点状态"
                                local.optString("status") == "paused" -> "已暂停"
                                GnbVpnService.utcFailed(st.nodeId) -> "连接失败，请检查配对、额度与证书"
                                local.optString("status") == "disabled" -> "未启用"
                                local.optString("status") == "configured" -> "已配置 · 等待连接"
                                else -> "配置不可用"
                            }
                        }
                        else -> "未启用"
                    }
                    val probe = runCatching {
                        ProbeSettings.current(MynetAgentNative.getMynetHomeDir(appCtx), st)
                            ?.summary(running, System.currentTimeMillis() / 1000) ?: "未选择节点"
                    }.getOrDefault("配置读取失败")
                    UiSnapshot(running, reconnecting, rawStatus, st, effConf, hasConf, rawPeersJson, peersArr, region, utc, probe)
                } catch (_: Exception) {
                    null
                }
                uiHandler.post {
                    refreshInFlight.set(false)
                    if (snap != null && !isFinishing && !isDestroyed) {
                        applyUiSnapshot(snap)
                    }
                }
            }
        } catch (_: Exception) {
            refreshInFlight.set(false)
        }
    }

    private fun applyUiSnapshot(snap: UiSnapshot) {
        probeSummary?.text = snap.probeLabel
        utcSummary?.text = if (utcBusy) "正在同步…" else snap.utcLabel
        val running = snap.running
        val reconnecting = snap.reconnecting
        val rawStatus = snap.rawStatus
        val st = snap.st
        updatePresence(st)
        val effConf = snap.effConf
        val hasConf = snap.hasConf
        val rawPeersJson = snap.rawPeersJson
        val peersArr = snap.peersArr
        val region = snap.region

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

        val ip = regexIp.find(rawStatus)?.groupValues?.getOrNull(1)
            ?: GnbVpnService.currentVirtualIp
        selfOverlayIp = ip
        val peersMatch = regexPeers.find(rawStatus)
        val peersOnline = peersMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val peersTotal = peersMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
        val rx = regexRx.find(rawStatus)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val tx = regexTx.find(rawStatus)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L

        val pendingAction = if (checkingConfig) GnbVpnService.ACTION_START else GnbVpnService.pendingAction
        connectToggleBtn.isEnabled = pendingAction.isEmpty()
        if (pendingAction.isNotEmpty()) {
            showPendingAction(pendingAction)
            if (pendingAction == GnbVpnService.ACTION_START && utcStarting()) {
                connectToggleBtn.text = "取消连接"
                connectToggleBtn.isEnabled = true
            }
        } else if (reconnecting) {
            connectBadgeView.text = "● 正在重连..."
            connectBadgeView.setTextColor(Color.parseColor("#D97706"))
            connectToggleBtn.text = "断开连接"
            if (lastBtnBgState != "RED") {
                connectToggleBtn.setTextColor(Color.parseColor("#B42342"))
                connectToggleBtn.background = btnBgRed
                lastBtnBgState = "RED"
            }
        } else if (running) {
            val waiting = GnbNative.nativeUnansweredRequests() >= 3
            connectBadgeView.text = if (waiting) "● 目标暂未回包" else "● 隧道已连接"
            connectBadgeView.setTextColor(Color.parseColor(if (waiting) "#D97706" else "#16A34A"))
            connectToggleBtn.text = "断开连接"
            if (lastBtnBgState != "RED") {
                connectToggleBtn.setTextColor(Color.parseColor("#B42342"))
                connectToggleBtn.background = btnBgRed
                lastBtnBgState = "RED"
            }
        } else {
            val isErr = rawStatus.contains("ERROR")
            connectBadgeView.text = if (isErr) "● 连接失败" else "● 未连接"
            connectBadgeView.setTextColor(Color.parseColor(if (isErr) "#DC2626" else "#64748B"))
            connectToggleBtn.text = "一键连接"
            if (lastBtnBgState != "GREEN") {
                connectToggleBtn.setTextColor(Color.WHITE)
                connectToggleBtn.background = btnBgGreen
                lastBtnBgState = "GREEN"
            }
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
        metaAccountView.text = if (st.loggedIn && !expired) st.email.ifBlank { "—" } else if (expired) "请重新登录" else "免登录设备"
        metaControlView.text = if (st.wsConnected) "WS 已连" else "WS 未连"
        metaHeartbeatView.text = when {
            st.heartbeatOk && st.lastHeartbeatAt > 0 -> {
                val ago = ((System.currentTimeMillis() / 1000L) - st.lastHeartbeatAt).coerceAtLeast(0)
                "正常 · ${ago}s 前"
            }
            isUnboundError(st.lastError, activeUnbound) -> "已解绑"
            st.lastError.startsWith("heartbeat HTTP 401:") -> "节点认证失败"
            st.lastError.startsWith("heartbeat ") -> "上报失败"
            st.nodeId.isNotBlank() -> "待上报"
            st.lastError.isNotBlank() -> "失败"
            else -> "—"
        }
        val exitWanIp = updateLiveProxyExitDisplay(peersArr)

        val domesticIpText = st.observedIp.ifBlank { "—" }
        when (selectedMode) {
            GnbRouteMode.BYPASS_LAN -> {
                metaDomesticIpRow.visibility = View.VISIBLE
                metaDomesticIpLabel.text = if (region == "international") "直连 IP" else "国内 IP"
                metaDomesticIpView.text = domesticIpText
                metaDomesticIpView.setTextColor(Color.parseColor(if (domesticIpText == "—") "#94A3B8" else "#0F172A"))

                metaProxyIpRow.visibility = View.VISIBLE
                if (displayedExit.isBlank()) {
                    metaProxyIpView.text = "未选择"
                    metaProxyIpView.setTextColor(Color.parseColor("#94A3B8"))
                } else {
                    val exitName = displayedExit
                    when {
                        !running -> {
                            metaProxyIpView.text = "未连接 ($exitName)"
                            metaProxyIpView.setTextColor(Color.parseColor("#94A3B8"))
                        }
                        exitWanIp.isNotBlank() -> {
                            metaProxyIpView.text = "$exitWanIp ($exitName)"
                            metaProxyIpView.setTextColor(Color.parseColor("#0F172A"))
                        }
                        else -> {
                            metaProxyIpView.text = "暂无 IP ($exitName)"
                            metaProxyIpView.setTextColor(Color.parseColor("#64748B"))
                        }
                    }
                }
            }
            GnbRouteMode.GLOBAL -> {
                metaDomesticIpRow.visibility = View.GONE
                metaProxyIpRow.visibility = View.VISIBLE
                if (displayedExit.isBlank()) {
                    metaProxyIpView.text = "未选择"
                    metaProxyIpView.setTextColor(Color.parseColor("#94A3B8"))
                } else {
                    val exitName = displayedExit
                    when {
                        !running -> {
                            metaProxyIpView.text = "未连接 ($exitName)"
                            metaProxyIpView.setTextColor(Color.parseColor("#94A3B8"))
                        }
                        exitWanIp.isNotBlank() -> {
                            metaProxyIpView.text = "$exitWanIp ($exitName)"
                            metaProxyIpView.setTextColor(Color.parseColor("#0F172A"))
                        }
                        else -> {
                            metaProxyIpView.text = "暂无 IP ($exitName)"
                            metaProxyIpView.setTextColor(Color.parseColor("#64748B"))
                        }
                    }
                }
            }
            GnbRouteMode.RULE -> {
                metaDomesticIpRow.visibility = View.VISIBLE
                metaDomesticIpLabel.text = "出口 IP"
                metaDomesticIpView.text = domesticIpText
                metaDomesticIpView.setTextColor(Color.parseColor(if (domesticIpText == "—") "#94A3B8" else "#0F172A"))
                metaProxyIpRow.visibility = View.GONE
            }
        }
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

        if (activeTab == 1) {
            renderPeersCards(peersArr, rawPeersJson)
        }

        if (activeTab == 2) {
            refreshSettingsMenuSummaries()
        }
        if (activeTab == 2 && settingsSubTab == 5) {
            val wsText = if (st.wsConnected) "wss 已连接" else "wss 未连接"
            val hbText = when {
                st.heartbeatOk -> "正常"
                isUnboundError(st.lastError, activeUnbound) -> UNBOUND_HINT
                st.lastError.isNotBlank() -> "失败"
                else -> "未上报"
            }
            confSourceView.text = "配置目录: ${effConf.absolutePath}" +
                if (hasConf) " (✓ node.conf)" else " (✗ 缺 node.conf，请去【设置 → 节点配置 / 帐号配置】认领)" +
                "\n网关: $wsText · 心跳: $hbText" +
                if (st.lastError.isNotBlank()) "\n最近错误: ${formatApiError(st.lastError)}" else ""
        }
        if (activeTab == 2 && settingsSubTab == 6 && !logReadInFlight) {
            logReadInFlight = true
            val logFile = File(GnbVpnService.getRunDir(this), "logs/std.log")
            bgExec.execute {
                val text = if (logFile.isFile) {
                    runCatching { logFile.readLines().takeLast(80).joinToString("\n") }
                        .getOrElse { "读取日志失败: ${it.message}" }
                } else {
                    "(暂无 std.log 诊断日志)"
                }
                uiHandler.post {
                    logReadInFlight = false
                    if (activeTab == 2 && settingsSubTab == 6) {
                        logView.text = text
                    }
                }
            }
        }
    }

    private fun renderPeersCards(cachedArr: JSONArray? = null, cachedRaw: String? = null) {
        val running = GnbNative.nativeIsRunning()
        val raw = if (running) {
            cachedRaw ?: runCatching { GnbNative.nativeGetPeersJson() }.getOrDefault("[]")
        } else "__STOPPED__"
        fun resetRows() {
            rowUpdates.clear()
            peersContainer.removeAllViews()
        }
        if (!running) {
            resetRows()
            lastPeersSnapshot = ""
            nodeSamples.clear()
            rates.clear()
            peersCountHeader.text = "互联设备"
            peersContainer.addView(TextView(this).apply {
                text = "连接后可查看实时互联设备、直连/中继状态与延迟。"
                textSize = 13f
                setTextColor(Color.parseColor("#64748B"))
                setPadding(0, dp(6), 0, dp(4))
            })
            return
        }
        val arr = cachedArr ?: runCatching { JSONArray(raw) }.getOrNull()
        val selfId = MynetAgentNative.getState().nodeId
        val rows = (0 until (arr?.length() ?: 0)).mapNotNull { arr?.optJSONObject(it) }
            .filter { it.optString("id") != selfId }
        // Discovery belongs to the network session. A newly registered
        // peer can still be waiting for its first measured transport.
        val (discovered, others) = rows.partition { it.optBoolean("lan_discovered") }
        val (online, offline) = others.partition { it.path() != PeerPath.N }
        val connected = rows.count { it.path() != PeerPath.N }
        val ids = rows.map { it.optString("id") }.toSet()
        nodeSamples.keys.retainAll(ids)
        rates.keys.retainAll(ids)
        rows.forEach(::samplePeer)
        // Preserve the existing views and scroll position for counter / RTT changes.
        val snapKey = "$accountGeneration|$selfId|$offlineExpanded|$selfOverlayIp|" + rows.joinToString {
            val id = it.optString("id")
            "$id/${it.optString("ip")}/${it.path() != PeerPath.N}/${it.optBoolean("lan_discovered")}/${deviceLabel(id)}/${displayNodeName(id)}"
        }
        if (snapKey == lastPeersSnapshot && peersContainer.childCount > 0) {
            rows.forEach { rowUpdates[it.optString("id")]?.invoke(it) }
            return
        }
        lastPeersSnapshot = snapKey
        resetRows()
        peersCountHeader.text = "互联设备（已连接 $connected · 未连接 ${rows.size - connected}）"
        if (rows.isEmpty()) peersContainer.addView(peerGroupLabel("暂无链路数据，连接状态未知", "#94A3B8"))
        if (selfId.isNotBlank()) {
            val selfObj = JSONObject()
                .put("id", selfId)
                .put("ip", selfOverlayIp)
                .put("direct", true)
                .put("latency_ms", 0)
                .put("rx", 0)
                .put("tx", 0)
            peersContainer.addView(peerRowCard(selfObj, selfId))
        }
        if (discovered.isNotEmpty()) {
            peersContainer.addView(peerGroupLabel("本次局域网发现 ${discovered.size} 台", ink("#2563EB", "#60A5FA")))
            discovered.forEach { peersContainer.addView(peerRowCard(it, selfId)) }
        }
        if (online.isNotEmpty()) {
            val title = if (discovered.isEmpty()) "已连接" else "其他已连接设备"
            peersContainer.addView(peerGroupLabel("$title ${online.size}", "#15803D"))
            online.forEach { peersContainer.addView(peerRowCard(it, selfId)) }
        }
        if (offline.isNotEmpty()) {
            val label = TextView(this).apply {
                text = if (offlineExpanded) "未连接 ${offline.size}  ▾ 收起" else "未连接 ${offline.size}  ▸ 展开"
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
                offline.forEach { peersContainer.addView(peerRowCard(it, selfId)) }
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

    private fun deviceTile(kind: DeviceKind, offline: Boolean = false): ImageView {
        val icon = when (kind) {
            DeviceKind.XIAOMI -> R.drawable.ic_device_xiaomi
            DeviceKind.OPPO -> R.drawable.ic_device_oppo
            DeviceKind.VIVO -> R.drawable.ic_device_vivo
            DeviceKind.HUAWEI -> R.drawable.ic_device_huawei
            DeviceKind.SAMSUNG -> R.drawable.ic_device_samsung
            DeviceKind.GOOGLE -> R.drawable.ic_device_google
            DeviceKind.LG -> R.drawable.ic_device_lg
            DeviceKind.ONEPLUS -> R.drawable.ic_device_oneplus
            DeviceKind.HONOR -> R.drawable.ic_device_honor
            DeviceKind.MOTOROLA -> R.drawable.ic_device_motorola
            DeviceKind.SONY -> R.drawable.ic_device_sony
            DeviceKind.REALME -> R.drawable.ic_device_realme
            DeviceKind.ASUS -> R.drawable.ic_device_asus
            DeviceKind.NOTHING -> R.drawable.ic_device_nothing
            DeviceKind.WIRED -> R.drawable.ic_device_wired
            DeviceKind.WIRELESS -> R.drawable.ic_device_wireless
            DeviceKind.ROUTER -> R.drawable.ic_device_router
            DeviceKind.MACMINI -> R.drawable.ic_device_macmini
            DeviceKind.LAPTOP -> R.drawable.ic_device_laptop
            DeviceKind.IMAC -> R.drawable.ic_device_imac
            DeviceKind.TABLET -> R.drawable.ic_device_tablet
            DeviceKind.PHONE -> R.drawable.ic_device_phone
            DeviceKind.ANDROID -> R.drawable.ic_device_android
            DeviceKind.NAS -> R.drawable.ic_device_nas
            DeviceKind.CLOUDHOST -> R.drawable.ic_device_cloudhost
            DeviceKind.MAC -> R.drawable.ic_device_mac
            DeviceKind.WINDOWS -> R.drawable.ic_device_windows
            DeviceKind.LINUX -> R.drawable.ic_device_linux
            DeviceKind.SERVER -> R.drawable.ic_device_server
            DeviceKind.MOBILE -> R.drawable.ic_device_mobile
            DeviceKind.UNKNOWN -> R.drawable.ic_device_unknown
        }
        return iconTile(icon, if (offline) ink("#687990", "#B3C2D7") else kind.tint).apply {
            contentDescription = kind.label
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
    }

    private fun peerRowCard(p: JSONObject, selfId: String): LinearLayout {
        val id = p.optString("id")
        val local = id.isNotBlank() && id == selfId
        val name = displayNodeName(id)
        val kind = if (local) DeviceKind.resolve("android", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL) else cloudProfiles[id]?.kind ?: DeviceKind.resolve("", name)
        val surface = ink("#FFFFFF", "#1E293B")
        val online = local || heartbeatOnline(id)
        var current = p
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(72)
            setPadding(dp(8), dp(8), dp(4), dp(8))
            if (local) background = roundBg(ink("#EFF6FF", "#172F59"), 12)
            else background = android.graphics.drawable.LayerDrawable(arrayOf(
                roundBg(ink("#E2E8F0", "#334155"), 0), roundBg(surface, 0)
            )).apply { setLayerInset(1, 0, 0, 0, dp(1)) }
            setOnClickListener { showPeerDetail(current, local) }
        }
        row.addView(FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) }
            addView(deviceTile(kind, !online).apply {
                if (name == id) importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(dp(40), dp(40)))
            if (!local) addView(View(this@MainActivity).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                background = roundBg(if (online) "#22C55E" else "#94A3B8", 7).apply {
                    setStroke(dp(2), Color.parseColor(surface))
                }
            }, FrameLayout.LayoutParams(dp(13), dp(13), Gravity.BOTTOM or Gravity.END))
        })
        val announcement = TextView(this).apply {
            text = "已收到局域网公告"
            textSize = 11f
            setTextColor(Color.parseColor(ink("#475569", "#CBD5E1")))
            visibility = View.GONE
        }
        row.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(this@MainActivity).apply {
                text = if (name == id) kind.label else name
                textSize = 15f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Color.parseColor(ink("#122541", "#F1F5F9")))
            })
            addView(TextView(this@MainActivity).apply {
                text = p.optString("ip").ifBlank { "—" }
                textSize = 13f
                fontFeatureSettings = "tnum"
                setTextColor(Color.parseColor(ink("#64748B", "#CBD5E1")))
                setSingleLine()
                androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    this, 9, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            })
            addView(announcement)
        })
        val badge = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setSingleLine()
            maxLines = 1
            minWidth = dp(if (local) 48 else 28)
            minHeight = dp(22)
            setPadding(dp(if (local) 8 else 6), dp(2), dp(if (local) 8 else 6), dp(2))
        }
        val delay = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
            setSingleLine()
            maxLines = 1
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        row.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            // Reserve the four-digit RTT even when the current path has no measurement.
            val columnWidth = maxOf(dp(66), kotlin.math.ceil(delay.paint.measureText("8888ms")).toInt() + dp(4),
                if (local) kotlin.math.ceil(badge.paint.measureText("本机")).toInt() + dp(20) else 0)
            layoutParams = LinearLayout.LayoutParams(columnWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(8) }
            addView(badge, LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            if (!local) addView(delay, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) })
        })
        val update: (JSONObject) -> Unit = { next ->
            current = next
            val path = if (local) PeerPath.L else next.path()
            val discovery = when {
                local -> null
                next.optBoolean("lan_discovered") -> if (path == PeerPath.N) "已发现 · 尚未连接" else "本次入网已发现"
                next.optBoolean("lan_notice") -> "已收到局域网公告"
                next.optBoolean("local_reply") -> "已验证局域网应答"
                else -> null
            }
            announcement.visibility = if (discovery != null) View.VISIBLE else View.GONE
            if (discovery != null && announcement.text != discovery) announcement.text = discovery
            val ms = if (local) null else path.rtt(next.optLong("latency_ms"))
            if (badge.tag != path) {
                badge.tag = path
                val (fg, bg) = ink(path.light, path.dark).split(" ")
                badge.text = if (local) "本机" else path.name
                badge.setTextColor(Color.parseColor(fg))
                badge.background = roundBg(bg, 6)
            }
            val value = ms?.let { "${it}ms" }.orEmpty()
            val pathLabel = if (path == PeerPath.T && next.optString("connection_status") == "relay") {
                "TCP 连接（UTC · TCP，中继）"
            } else path.label
            badge.contentDescription = if (local) "本机" else listOfNotNull(
                deviceLabel(id),
                "${path.name}，$pathLabel",
                ms?.let { "${it}毫秒" },
                if (path == PeerPath.L) "LAN2 当前端点已验证" else null
            ).joinToString("，")
            if (delay.text.toString() != value) {
                delay.text = value
                delay.setTextColor(Color.parseColor(when {
                    ms == null || ms <= 150 -> ink("#15803D", "#4ADE80")
                    ms <= 400 -> ink("#D97706", "#FBBF24")
                    else -> ink("#DC2626", "#F87171")
                }))
            }
        }
        update(p)
        if (!local) rowUpdates[id] = update
        return row
    }

    private fun showPeerDetail(p: JSONObject, isSelf: Boolean) {
        val ip = p.optString("ip").ifBlank { "-" }
        val nodeId = p.optString("id")
        val peerName = displayNodeName(nodeId)
        val latMs = p.optLong("latency_ms", 0)
        val rx = p.optLong("rx", 0)
        val tx = p.optLong("tx", 0)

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

        val kind = if (isSelf) DeviceKind.resolve("android", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL) else cloudProfiles[nodeId]?.kind ?: DeviceKind.resolve("", peerName)
        val heading = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg("#EEF4FF", 14)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            addView(deviceTile(kind, !isSelf && !heartbeatOnline(nodeId)))
            addView(TextView(this@MainActivity).apply {
                text = "${if (peerName != nodeId) peerName else "未命名设备"}\n${kind.label}"
                textSize = 15f
                setTextColor(Color.parseColor("#16366C"))
                setTypeface(null, Typeface.BOLD)
            })
        }
        col.addView(heading)
        detailRow("节点 ID", nodeId.ifBlank { "-" })
        detailRow("虚拟 IP", ip)
        detailRow("设备管理", deviceLabel(nodeId))
        if (!isSelf) {
            val path = p.path()
            if (p.optBoolean("lan_discovered")) detailRow("局域网发现", "本次入网已发现")
            detailRow("本机到此设备", "${path.name} · ${path.label}")
            if (path == PeerPath.T) detailRow("底层链路", p.optString("connection_status"))
            if (path == PeerPath.L) detailRow("LAN2", "当前端点已验证")
            path.rtt(latMs)?.let { detailRow("延迟", "${it}ms") }
            if (path != PeerPath.N) rates[nodeId]?.let { detailRow("速率", it) }
        }
        detailRow("收 / 发", "↓${fmtBytes(rx)}  ↑${fmtBytes(tx)}")

        // 自己的设备给详细信息；朋友的只给基础信息
        if (isSelf) {
            val running = GnbNative.nativeIsRunning()
            detailRow("隧道", if (running) "运行中 · tun0" else "未运行")
            val modeText = when (selectedMode) {
                GnbRouteMode.RULE -> "仅内网"
                GnbRouteMode.BYPASS_LAN -> "智能分流"
                GnbRouteMode.GLOBAL -> "全局模式"
            }
            detailRow("路由模式", modeText)
            detailRow("网关", st.gateway.ifBlank { "-" })
            detailRow("心跳上报", when {
                st.heartbeatOk -> "正常" + if (st.lastHeartbeatAt > 0) " · ${fmtAgo(st.lastHeartbeatAt)}" else ""
                isUnboundError(st.lastError, activeUnbound) -> UNBOUND_HINT
                st.lastError.isNotBlank() -> "失败"
                else -> "尚未上报"
            })
            if (st.observedIp.isNotBlank()) detailRow("公网出口", st.observedIp)
            if (st.bundleRevision > 0) detailRow("配置版本", "rev ${st.bundleRevision}")
            if (st.email.isNotBlank()) detailRow("账号", st.email)
        }

        AlertDialog.Builder(this)
            .setTitle(if (isSelf) "本机设备详情" else "互联设备详情")
            .setView(ScrollView(this).apply { addView(col) })
            .setPositiveButton("关闭", null)
            .show().apply { polish() }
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
            b.background = if (active) blueSurface(12) else roundBg("#EFF3FB", 12)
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
                styleField()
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
                .show().apply { polish() }
        }
    }

    // ── UI Helpers ──────────────────────────────────────────────

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(Color.WHITE)
            setStroke(dp(1), Color.parseColor("#E2E8F0"))
        }
        elevation = 0f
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
        if (isUnboundError(raw, activeUnbound)) return UNBOUND_HINT
        if (raw.startsWith("heartbeat HTTP 401:")) {
            return when {
                raw.contains("TIMESTAMP_SKEW") -> "节点心跳被拒绝，请检查手机系统时间"
                else -> "节点心跳认证失败（401），请核对设备绑定状态"
            }
        }
        if (raw.contains("fetch bundle HTTP 401:"))
            return "节点配置同步认证失败（401），请核对设备绑定状态"
        if (raw.contains("unauthenticated", true) || raw.contains("unauthorized", true))
            return "身份验证失败，请检查账号登录或设备绑定状态"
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
