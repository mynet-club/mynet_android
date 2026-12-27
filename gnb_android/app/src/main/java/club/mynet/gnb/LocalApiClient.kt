package club.mynet.gnb

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Thin HTTP client for the in-process mynetd localapi (http://127.0.0.1:8096).
 *
 * Architectural rule: all page-level interactive operations (login, logout,
 * gateway config, zone-context, cloud node listing, peer name lookup, identity)
 * MUST go through localapi rather than invoking CLI commands directly via JNI,
 * ensuring identical behavior with mynet_gui (X-Original-Host auto-tenant,
 * token refresh, persistent node_names.json cache, and secret redaction).
 */
object LocalApiClient {

    private const val BASE_URL = "http://127.0.0.1:8096"

    data class ApiResult(
        val ok: Boolean,
        val httpCode: Int,
        val data: JSONObject?,
        val message: String,
        val needLogin: Boolean = false,
        val raw: JSONObject? = null
    )

    fun login(email: String, password: String): ApiResult {
        val body = JSONObject()
            .put("email", email)
            .put("password", password)
        return request("POST", "/api/v1/wizard/login", body)
    }

    fun logout(): ApiResult = request("POST", "/api/v1/wizard/logout", JSONObject())

    fun getGateway(): ApiResult = request("GET", "/api/v1/config/gateway", null)

    fun setGateway(hostOrUrl: String): ApiResult {
        val body = JSONObject().put("gateway", hostOrUrl)
        return request("PUT", "/api/v1/config/gateway", body)
    }

    fun getZoneContext(): ApiResult = request("GET", "/api/v1/wizard/zone-context", null)

    fun getIdentity(): ApiResult = request("GET", "/api/v1/config/identity", null)

    // Device picker and presence polling share a rotating account session.
    @Synchronized
    fun getCloudNodes(): ApiResult = request("GET", "/api/v1/config/cloud", null, readTimeoutMs = 25000)

    fun accelerationExits(node: String): ApiResult =
        request("GET", "/api/v1/acceleration/devices?include_offline=1&consumer_node_id=" +
            URLEncoder.encode(node, "UTF-8"), null)

    fun getProxyPolicy(): ApiResult = request("GET", "/api/v1/plugin/proxy", null)

    fun setProxyPolicy(
        enabled: Boolean,
        exitNodeId: String?,
        exitVia: String? = null,
        region: String = "domestic",
        consumer: String? = null
    ): ApiResult {
        val exitsArr = org.json.JSONArray()
        if (enabled && !exitNodeId.isNullOrBlank()) {
            val exitObj = JSONObject()
                .put("node_id", exitNodeId.trim())
                .put("weight", 100)
                .put("order", 1)
                .put("enabled", true)
            if (!exitVia.isNullOrBlank()) {
                exitObj.put("via", exitVia.trim())
            }
            exitsArr.put(exitObj)
        }
        val safeRegion = if (region == "international") "international" else "domestic"
        val policy = JSONObject()
            .put("enabled", enabled && exitsArr.length() > 0)
            .put("local_only", true)
            .put("role", "client")
            .put("region", safeRegion)
            .put("policy", "whitelist")
            .put("exits", exitsArr)
        val body = JSONObject().put("policy", policy)
        if (enabled && consumer != null) body.put("acceleration_consumer_node_id", consumer)
        return request("POST", "/api/v1/plugin/proxy", body)
    }

    fun getPeerNames(ids: Collection<String> = emptyList()): Map<String, String> {
        val query = if (ids.isEmpty()) "" else {
            "?ids=" + URLEncoder.encode(ids.joinToString(","), "UTF-8")
        }
        val res = request("GET", "/api/v1/peers/names$query", null)
        if (!res.ok) return emptyMap()
        val namesObj = res.data?.optJSONObject("names") ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = namesObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = namesObj.optString(k).trim()
            if (k.isNotBlank() && v.isNotBlank()) out[k] = v
        }
        return out
    }

    private fun request(
        method: String,
        path: String,
        body: JSONObject?,
        connectTimeoutMs: Int = 8000,
        readTimeoutMs: Int = 20000
    ): ApiResult {
        return runCatching {
            val conn = (URL(BASE_URL + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("Accept", "application/json")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
            if (body != null) {
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val rawText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            conn.disconnect()

            val obj = runCatching { JSONObject(rawText) }.getOrNull()
            if (obj == null) {
                return@runCatching ApiResult(
                    ok = code in 200..299,
                    httpCode = code,
                    data = null,
                    message = rawText.ifBlank { "HTTP $code" }
                )
            }
            val ok = obj.optBoolean("success", code in 200..299)
            val dataObj = obj.optJSONObject("data")
            val msg = obj.optString("message").ifBlank { obj.optString("error") }
            if (!ok) {
                android.util.Log.w("LocalApiClient", "$method $path -> HTTP $code: $msg")
            }
            val needLogin = obj.optBoolean("need_login", code == 401)
            ApiResult(
                ok = ok,
                httpCode = code,
                data = dataObj,
                message = msg.ifBlank { if (ok) "" else "HTTP $code" },
                needLogin = needLogin,
                raw = obj
            )
        }.getOrElse { e ->
            ApiResult(
                ok = false,
                httpCode = 0,
                data = null,
                message = e.message ?: "本地服务通信失败"
            )
        }
    }
}
