package club.mynet.gnb

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File

data class AgentState(
    val started: Boolean = false,
    val gateway: String = "",
    val wsConnected: Boolean = false,
    val loggedIn: Boolean = false,
    val email: String = "",
    val tenantId: String = "",
    val nodeId: String = "",
    val confDir: String = "",
    val heartbeatOk: Boolean = false,
    val lastHeartbeatAt: Long = 0L,
    val observedIp: String = "",
    val generation: Long = 0L,
    val bundleRevision: Long = 0L,
    val lastError: String = ""
)

object MynetAgentNative {

    private const val DEFAULT_GATEWAY = "wss://gw.mynet.club/v1/node/connect"

    @Volatile
    private var started = false

    init {
        System.loadLibrary("gnb")
    }

    @JvmStatic external fun nativeStart(homeDir: String, defaultGateway: String, deviceName: String): String
    @JvmStatic external fun nativeStop()
    @JvmStatic external fun nativeSetGateway(gatewayUrl: String): String
    @JvmStatic external fun nativeLogin(email: String, password: String, tenantId: String): String
    @JvmStatic external fun nativeLogout(): String
    @JvmStatic external fun nativeListNodes(): String
    @JvmStatic external fun nativeClaimNode(nodeId: String): String
    @JvmStatic external fun nativeClaimToken(rawInput: String): String
    @JvmStatic external fun nativeClaimTokenReuse(rawInput: String): String
    @JvmStatic external fun nativeClaimTokenForce(rawInput: String): String
    @JvmStatic external fun nativeClaimProbe(rawInput: String): String
    @JvmStatic external fun nativeSyncBundle(force: Boolean): String
    @JvmStatic external fun nativeNetworkRebound(generation: Long)
    @JvmStatic external fun nativeUpdateVpnStats(
        generation: Long,
        running: Boolean,
        localIp: String,
        peersOnline: Int,
        peersTotal: Int,
        rxBytes: Long,
        txBytes: Long
    )
    @JvmStatic external fun nativeUtcSettings(request: String): String
    @JvmStatic external fun nativeGetState(): String
    @JvmStatic external fun nativeDnsReload(): String
    @JvmStatic external fun nativeDnsRefreshBaseline(): String

    fun getMynetHomeDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, "mynet")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    @Synchronized
    fun ensureStarted(context: Context): JSONObject {
        if (started) {
            return runCatching { JSONObject(nativeGetState()) }.getOrElse { JSONObject() }
        }
        val home = getMynetHomeDir(context).absolutePath
        val devName = "${Build.MANUFACTURER}-${Build.MODEL}".replace(" ", "_")
        val raw = nativeStart(home, DEFAULT_GATEWAY, devName)
        val obj = runCatching { JSONObject(raw) }.getOrElse { JSONObject().put("ok", false).put("error", raw) }
        if (obj.optBoolean("ok", false)) {
            started = true
        }
        return obj
    }

    fun getState(): AgentState {
        val raw = runCatching { nativeGetState() }.getOrNull() ?: return AgentState()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return AgentState()
        return AgentState(
            started = obj.optBoolean("started", false),
            gateway = obj.optString("gateway", ""),
            wsConnected = obj.optBoolean("ws_connected", false),
            loggedIn = obj.optBoolean("logged_in", false),
            email = obj.optString("email", ""),
            tenantId = obj.optString("tenant_id", ""),
            nodeId = obj.optString("node_id", ""),
            confDir = obj.optString("conf_dir", ""),
            heartbeatOk = obj.optBoolean("heartbeat_ok", false),
            lastHeartbeatAt = obj.optLong("last_heartbeat_at", 0L),
            observedIp = obj.optString("observed_ip", ""),
            generation = obj.optLong("generation", 0L),
            bundleRevision = obj.optLong("bundle_revision", 0L),
            lastError = obj.optString("last_error", "")
        )
    }
}
