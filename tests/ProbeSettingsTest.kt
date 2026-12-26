package club.mynet.gnb

import java.io.File
import java.nio.file.Files

// JVM fixture for the active generation fields consumed by ProbeSettings.
internal data class AgentState(val nodeId: String, val confDir: String, val started: Boolean = true, val loggedIn: Boolean = true)

fun main() {
    val home = Files.createTempDirectory("probe-settings").toFile()
    try {
        val dir = File(home, "conf/online/42").apply { mkdirs() }
        val conf = File(dir, "node.conf").apply { writeText("safe-index off\n") }
        val state = AgentState("42", dir.path)
        check(ProbeSettings.current(home, state.copy(nodeId = "43")) == null)
        check(ProbeSettings.current(home, state.copy(loggedIn = false)) == null)
        check(ProbeSettings.current(home, state.copy(confDir = home.path)) == null)
        val s = checkNotNull(ProbeSettings.current(home, state))
        check(!s.enabled)
        val policy = File(dir, "probe.policy").apply { writeText("probe-v1 130 1\n") }
        s.set(true)
        check(!policy.exists())
        check(s.summary(true, 100).contains("普通索引"))
        conf.writeText("safe-index on\n")
        check(s.summary(true, 100) == "等待网关策略")
        for ((header, expected) in listOf("probe-v2 110 1" to "授权 1 对", "probe-v1 95 0" to "上次无配对任务",
            "probe-v2 99 1" to "策略已过期", "probe-v2 146 1" to "策略头无效", "probe-v2 130 1025" to "策略头无效")) {
            policy.writeText(header + "\n")
            s.set(true)
            check(s.summary(true, 100).startsWith(expected))
        }
        s.set(false)
        check(!s.enabled)
        println("PASS node scope, activation, idle, expiry and limits")
    } finally { home.deleteRecursively() }
}
