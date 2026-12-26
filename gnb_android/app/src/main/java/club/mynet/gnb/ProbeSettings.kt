package club.mynet.gnb

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Settings belong only to the active online node. Native GNB checks all grants. */
internal class ProbeSettings private constructor(private val dir: File) {
    companion object {
        fun current(home: File, state: AgentState): ProbeSettings? {
            if (!state.started || !state.loggedIn || state.nodeId.toLongOrNull()?.let { it > 0 && it.toString() == state.nodeId } != true) return null
            val expected = File(home.canonicalFile, "conf/online/${state.nodeId}")
            if (File(state.confDir).canonicalFile != expected || !File(expected, "node.conf").isFile) return null
            return ProbeSettings(expected)
        }
    }

    private val marker = File(dir, "probe.enabled")
    val enabled get() = marker.isFile

    fun set(value: Boolean) {
        if (enabled == value) return
        if (!value) {
            Files.delete(marker.toPath())
            return
        }
        for (name in listOf("probe.policy", "probe.need", "probe.need.udp", "probe.need.read")) {
            Files.deleteIfExists(File(dir, name).toPath())
        }
        val temp = File.createTempFile("probe-", ".tmp", dir)
        try {
            temp.writeText("probe-v1+native\n")
            Files.move(temp.toPath(), marker.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally { temp.delete() }
    }

    fun summary(running: Boolean, now: Long): String {
        if (!enabled) return "未启用"
        if (!running) return "已启用 · 下次连接生效"
        val safe = File(dir, "node.conf").useLines { lines ->
            lines.filter { it.startsWith("safe-index ") }.lastOrNull()?.substringAfter(' ')?.trim() == "on"
        }
        if (!safe) return "普通索引，无法自动配对"
        val policy = File(dir, "probe.policy")
        if (!policy.isFile) return "等待网关策略"
        val bytes = ByteArray(80)
        val n = policy.inputStream().use { it.read(bytes) }
        val end = bytes.indexOf(10.toByte())
        if (end !in 1 until n) return "策略头无效"
        val fields = String(bytes, 0, end, Charsets.US_ASCII).split(' ')
        if (fields.size != 3 || fields[0] !in listOf("probe-v1", "probe-v2")) return "策略头无效"
        val until = fields[1].toLongOrNull() ?: return "策略头无效"
        val pairs = fields[2].toIntOrNull() ?: return "策略头无效"
        return when {
            pairs !in 0..1024 || until > now + 45 -> "策略头无效"
            pairs == 0 && until >= now - 45 -> "上次无配对任务"
            until <= now -> "策略已过期"
            else -> "授权 $pairs 对 · 剩余 ${until - now} 秒"
        }
    }
}
