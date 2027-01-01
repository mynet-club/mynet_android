package club.mynet.gnb

// Display hints only. Keep precedence aligned with mynet_gui/src/pages/extreme/deviceKind.ts.
internal enum class DeviceKind(val label: String, val tint: String, pattern: String) {
    ROUTER("路由器", "#008795", "openwrt|immortalwrt|istoreos|lede\\b|router|路由器"),
    MACMINI("Mac mini", "#2869C1", "mac[ _-]*mini|mac14,(3|12)\\b|mac16,(10|11)\\b"),
    LAPTOP("MacBook", "#2869C1", "mac[ _-]*book|mac\\s*笔记本"),
    IMAC("iMac", "#2869C1", "imac"),
    TABLET("平板电脑", "#6366CA", "ipad|tablet|平板"),
    PHONE("iPhone", "#5264CC", "iphone|\\bios\\b"),
    ANDROID("Android", "#078757", "android|安卓|(xiaomi|redmi|pixel|小米|红米)[ _-]*[0-9]"),
    NAS("NAS", "#5873BC", "synology|diskstation|qnap|truenas|群晖|威联通|\\bnas\\b"),
    CLOUDHOST("云服务器", "#6851C9", "\\b(vps|ec2|lightsail|aws|gcp|azure|aliyun|digitalocean)\\b|cloud[ _-]*(server|host|vm)|云主机|云服务器|阿里云|腾讯云"),
    MAC("Mac", "#2869C1", "darwin|macos|mac os|\\bmac\\b"),
    WINDOWS("Windows", "#1174CD", "windows|\\bwin(32|64|10|11)?\\b"),
    LINUX("Linux", "#087F99", "linux|ubuntu|debian|centos|fedora|alpine|rocky|red hat|archlinux"),
    SERVER("服务器", "#B46219", "server|服务器"),
    MOBILE("手机", "#5467BC", "手机|smartphone"),
    UNKNOWN("设备类型未知", "#2875B9", "(?!)");

    private val matcher = Regex(pattern, RegexOption.IGNORE_CASE)

    companion object {
        private fun classify(text: String) = values().firstOrNull { it.matcher.containsMatchIn(text) } ?: UNKNOWN

        fun resolve(platform: String, hints: String): DeviceKind {
            val os = classify(platform)
            val hint = classify(hints)
            return when {
                os == UNKNOWN -> hint
                os == MAC && hint in listOf(MACMINI, LAPTOP, IMAC) -> hint
                os == LINUX && hint in listOf(ROUTER, NAS, ANDROID) -> hint
                hint == CLOUDHOST && os in listOf(LINUX, SERVER, WINDOWS) -> hint
                else -> os
            }
        }
    }
}

internal fun deviceOnline(status: String, heartbeat: Long, now: Long = System.currentTimeMillis() / 1000) =
    status == "online" && heartbeat > 0 && now - heartbeat in 0L..180L

internal data class NodeSample(val heartbeat: Long, val rx: Long, val tx: Long) {
    fun newHeartbeat(old: NodeSample?, now: Long) = old != null && old.heartbeat > 0 &&
        heartbeat > old.heartbeat && heartbeat in (now - 180)..(now + 5)

    fun newTraffic(old: NodeSample?) = old != null && old.rx >= 0 && old.tx >= 0 &&
        rx >= old.rx && tx >= old.tx && (rx > old.rx || tx > old.tx)
}
