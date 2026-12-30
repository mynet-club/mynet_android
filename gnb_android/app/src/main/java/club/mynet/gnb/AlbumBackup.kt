package club.mynet.gnb

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ContentUris
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** The OS owns scheduling. Only a user-confirmed account and pinned destination can run. */
class AlbumBackupJob : JobService() {
    private var work: Thread? = null
    override fun onStartJob(params: JobParameters): Boolean {
        val thread = Thread {
            val retry = runCatching { AlbumBackup(applicationContext).scan() }.isFailure
            if (!Thread.currentThread().isInterrupted) jobFinished(params, retry)
        }
        work = thread
        thread.start()
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        work?.interrupt()
        return AlbumBackup(this).enabled()
    }
}

class AlbumBackup(private val context: Context) {
    companion object {
        private const val JOB = 195270
        private const val BASE = "http://127.0.0.1:8096/api/v1/xfer/"
        private val busy = AtomicBoolean()
        val permissions get() = if (Build.VERSION.SDK_INT >= 33)
            arrayOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO")
        else arrayOf("android.permission.READ_EXTERNAL_STORAGE")
    }
    private val prefs = context.getSharedPreferences("album-backup-v1", Context.MODE_PRIVATE)
    private val jobs = context.getSystemService(JobScheduler::class.java)
    private val cookies = java.net.CookieManager()
    private val home = MynetAgentNative.getMynetHomeDir(context)
    private fun digest(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    fun enabled() = prefs.contains("target")
    fun permitted() = permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    fun summary() = if (enabled()) prefs.getString("status", null) ?: "等待 Wi-Fi 和充电" else "已关闭 · 仅手动选择"
    private fun request(op: String, data: JSONObject? = null): Any {
        val url = URL(BASE + op)
        val conn = url.openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 4000
            conn.readTimeout = 60000
            if (data != null) {
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("X-MyNet-Xfer", "1")
                cookies.get(url.toURI(), emptyMap()).forEach { (k,v) -> conn.setRequestProperty(k,v.joinToString("; ")) }
                conn.doOutput = true
                conn.outputStream.use { it.write(data.toString().toByteArray()) }
            }
            val code = conn.responseCode
            if (op == "open") {
                check(code == 303)
                cookies.put(url.toURI(),conn.headerFields.filterKeys { it != null })
                return Unit
            }
            check(code == 200)
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).get("data")
        } finally { conn.disconnect() }
    }
    private fun receiver(): Pair<File,JSONObject> {
        request("open")
        val id = (request("identity",JSONObject()) as JSONObject).getString("storage_id")
        check(id.matches(Regex("[a-f0-9]{64}")))
        val root = File(home,"var/xfer/$id")
        val target = JSONObject(File(root,"last-photo-target.json").readText())
        check(target.getString("cert").matches(Regex("[a-f0-9]{64}")))
        return root to target
    }
    private fun key(pair: Pair<File,JSONObject>) = digest(pair.first.name + "/" + pair.second.getString("node") + "/" + pair.second.getString("cert"))
    fun preview(): Pair<String,String> {
        val dest = receiver()
        return key(dest) to dest.second.getString("node")
    }
    fun enable(pin: String) {
        check(permitted())
        check(prefs.edit().putString("target",pin).remove("status").commit())
        val scheduler = JobInfo.Builder(JOB,ComponentName(context,AlbumBackupJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setRequiresCharging(true)
            .setPeriodic(15 * 60 * 1000L).setPersisted(true).build()
        if (jobs.schedule(scheduler) != JobScheduler.RESULT_SUCCESS) { disable(); error("schedule") }
        jobs.schedule(JobInfo.Builder(JOB+1,ComponentName(context,AlbumBackupJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setRequiresCharging(true).build())
    }
    fun disable() {
        prefs.edit().remove("target").apply()
        jobs.cancel(JOB)
        jobs.cancel(JOB+1)
    }
    private fun allowed(pin:String) {
        check(!Thread.currentThread().isInterrupted && prefs.getString("target",null)==pin && permitted())
        check(!context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered)
    }
    fun scan() {
        val pin=prefs.getString("target",null) ?: return
        if (!busy.compareAndSet(false,true)) return
        try {
            allowed(pin)
            MynetAgentNative.ensureStarted(context)
            val dest=receiver()
            check(key(dest)==pin)
            val ledger=context.getSharedPreferences("album-ledger-$pin",Context.MODE_PRIVATE)
            var count=0
            val columns=arrayOf("_id","date_modified","_size","_display_name","mime_type")
            for (base in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
                val selection=if(Build.VERSION.SDK_INT>=29) "is_pending=0 AND _size>0" else "_size>0"
                val rows=checkNotNull(context.contentResolver.query(base,columns,selection,null,"_id ASC"))
                rows.use {
                    while (it.moveToNext()) {
                        allowed(pin)
                        val uri=ContentUris.withAppendedId(base,it.getLong(0))
                        val version=digest("$uri/${it.getLong(1)}/${it.getLong(2)}")
                        if (ledger.contains(version)) continue
                        val name=it.getString(3)?.substringAfterLast('/')?.takeIf { n-> n.length in 1..150 && n!="." && n!=".." } ?: version
                        val id=digest(UUID.randomUUID().toString())
                        val folder=File(dest.first,"out/$id")
                        check(folder.mkdir())
                        val staged=File(folder,name)
                        var submitted=false
                        try {
                            check(folder.usableSpace>it.getLong(2)+2147483648L)
                            checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                                staged.outputStream().use { output ->
                                    val buf=ByteArray(256*1024)
                                    while(true){allowed(pin);val n=input.read(buf);if(n<0)break;output.write(buf,0,n)}
                                }
                            }
                            check(staged.length()==it.getLong(2))
                            allowed(pin)
                            submitted=true
                            val session=request("photo-send",JSONObject(dest.second.toString()).put("files",JSONArray().put(id))) as String
                            while(true){
                                allowed(pin)
                                val status=request("photo-status",JSONObject().put("id",session)) as JSONObject
                                when(status.getString("state")){
                                    "completed" -> {check(status.getInt("committed_assets")+status.getInt("skipped_already_committed")==1);break}
                                    "failed","cancelled","paused" -> error("interrupted")
                                }
                                Thread.sleep(750)
                            }
                            submitted=false
                            check(ledger.edit().putBoolean(version,true).commit())
                            count++
                        } finally {
                            if(!submitted){staged.delete();folder.delete()}
                        }
                    }
                }
            }
            prefs.edit().putString("status","最近扫描完成 · 处理 $count 项").apply()
        } catch(e:Exception) {
            prefs.edit().putString("status","等待重试 · 请检查组网、接收端和相册权限").apply()
            throw e
        } finally { busy.set(false) }
    }
}
