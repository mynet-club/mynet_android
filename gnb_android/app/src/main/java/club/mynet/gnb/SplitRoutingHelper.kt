package club.mynet.gnb

import android.content.Context
import android.telephony.TelephonyManager
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.TimeZone
import java.util.concurrent.Executors

object SplitRoutingHelper {
    private const val TAG = "SplitRoutingHelper"
    private const val BASE_URL = "https://ctl.mynet.club/d/plugins/mp"
    private const val REFRESH_INTERVAL_MS = 24L * 3600L * 1000L
    // Android Binder 单次 IPC 限制 1MB，8000+ RouteInfo 会触发 TransactionTooLargeException；
    // 按前缀升序取前 2500 条最宽网段（chinaip /10../21 覆盖 98.93% 国内 IPv4 地址空间），安全在 ~350KB 以内。
    private const val MAX_EXCLUDE_CIDRS = 2500

    private val CHINA_TIMEZONES = setOf(
        "Asia/Shanghai",
        "Asia/Urumqi",
        "Asia/Chongqing",
        "Asia/Harbin",
        "Asia/Kashgar"
    )

    private val bgRefreshExec = Executors.newSingleThreadExecutor()
    private const val REGION_CACHE_TTL_MS = 60_000L

    @Volatile private var cachedRegion: String = ""
    @Volatile private var cachedRegionAtMs: Long = 0L

    private val cidrCacheLock = Any()
    private var cachedCidrKey: String = ""
    private var cachedCidrs: List<Pair<InetAddress, Int>> = emptyList()

    /**
     * 自动判断当前手机所处区域（带 60s 内存缓存，避免 UI 定时刷新高频查询 TelephonyManager）：
     * - 在中国大陆 -> "domestic"（智能分流时排除 chinaip.txt）
     * - 在海外 -> "international"（智能分流时排除 interip.txt）
     */
    fun detectRegion(context: Context): String {
        val now = android.os.SystemClock.elapsedRealtime()
        val prev = cachedRegion
        if (prev.isNotEmpty() && (now - cachedRegionAtMs) < REGION_CACHE_TTL_MS) {
            return prev
        }
        val tm = runCatching {
            context.applicationContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        }.getOrNull()

        val result = run {
            val netIso = tm?.networkCountryIso?.trim()?.lowercase().orEmpty()
            if (netIso == "cn") return@run "domestic"
            if (netIso.length == 2 && netIso != "cn") return@run "international"

            val simIso = tm?.simCountryIso?.trim()?.lowercase().orEmpty()
            if (simIso == "cn") return@run "domestic"

            val tz = TimeZone.getDefault().id
            if (tz in CHINA_TIMEZONES) "domestic" else "international"
        }
        cachedRegion = result
        cachedRegionAtMs = now
        return result
    }

    /**
     * 加载需要排除的地区 IP 段（带内存缓存，避免每次重连重复解析 8000+ 行与排序；
     * 优先读本地缓存，缺失时读 APK 内置 assets 兜底，并按 24h 周期后台刷新）。
     */
    fun loadBypassCidrs(context: Context, region: String): List<Pair<InetAddress, Int>> {
        val fileName = if (region == "international") "interip.txt" else "chinaip.txt"
        val cacheDir = File(context.applicationContext.filesDir, "mynet/var/proxy")
        val cacheFile = File(cacheDir, fileName)

        scheduleBackgroundRefreshIfStale(cacheFile, fileName)

        val fileKey = if (cacheFile.isFile && cacheFile.length() > 1024) {
            "file:$fileName:${cacheFile.lastModified()}:${cacheFile.length()}"
        } else {
            "asset:$fileName"
        }
        synchronized(cidrCacheLock) {
            if (fileKey == cachedCidrKey && cachedCidrs.isNotEmpty()) {
                return cachedCidrs
            }
        }

        val parsed = if (cacheFile.isFile && cacheFile.length() > 1024) {
            runCatching { cacheFile.bufferedReader().use { parseCidrStream(it.readLines()) } }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
        } else null

        val result = parsed ?: runCatching {
            context.applicationContext.assets.open(fileName).bufferedReader().use {
                parseCidrStream(it.readLines())
            }
        }.onFailure {
            Log.e(TAG, "Failed to load asset $fileName: ${it.message}")
        }.getOrDefault(emptyList())

        if (result.isNotEmpty()) {
            synchronized(cidrCacheLock) {
                cachedCidrKey = fileKey
                cachedCidrs = result
            }
        }
        return result
    }

    private fun scheduleBackgroundRefreshIfStale(cacheFile: File, fileName: String) {
        val now = System.currentTimeMillis()
        if (cacheFile.isFile && (now - cacheFile.lastModified()) < REFRESH_INTERVAL_MS) {
            return
        }
        bgRefreshExec.execute {
            runCatching {
                val conn = (URL("$BASE_URL/$fileName").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 15000
                    requestMethod = "GET"
                }
                if (conn.responseCode in 200..299) {
                    val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val parsed = parseCidrStream(text.lineSequence().toList())
                    if (parsed.size >= 1000) {
                        cacheFile.parentFile?.mkdirs()
                        val tmp = File(cacheFile.parentFile, "$fileName.tmp")
                        tmp.writeText(text)
                        if (!tmp.renameTo(cacheFile)) {
                            cacheFile.writeText(text)
                            tmp.delete()
                        }
                        Log.i(TAG, "Refreshed $fileName (${parsed.size} CIDRs)")
                    }
                }
                conn.disconnect()
            }.onFailure {
                Log.w(TAG, "Background refresh $fileName skipped: ${it.message}")
            }
        }
    }

    fun parseIpv4Address(ip: String): InetAddress? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        return InetAddress.getByAddress(bytes)
    }

    private fun parseCidrStream(lines: List<String>): List<Pair<InetAddress, Int>> {
        val out = ArrayList<Pair<InetAddress, Int>>(lines.size)
        for (raw in lines) {
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val slash = line.indexOf('/')
            if (slash <= 0 || slash >= line.length - 1) continue
            val ip = line.substring(0, slash).trim()
            val prefix = line.substring(slash + 1).trim().toIntOrNull() ?: continue
            if (prefix !in 1..32) continue
            val addr = parseIpv4Address(ip) ?: continue
            out.add(addr to prefix)
        }
        out.sortBy { it.second }
        return if (out.size > MAX_EXCLUDE_CIDRS) out.subList(0, MAX_EXCLUDE_CIDRS) else out
    }
}
