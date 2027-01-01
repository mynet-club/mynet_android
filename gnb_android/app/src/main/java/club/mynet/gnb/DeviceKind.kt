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
    XIAOMI("小米", "#078757", "(?!)"),
    OPPO("OPPO", "#078757", "(?!)"),
    VIVO("vivo", "#078757", "(?!)"),
    HUAWEI("华为", "#078757", "(?!)"),
    SAMSUNG("Samsung", "#078757", "(?!)"),
    GOOGLE("Google", "#078757", "(?!)"),
    LG("LG", "#078757", "(?!)"),
    ONEPLUS("OnePlus", "#078757", "(?!)"),
    HONOR("荣耀", "#078757", "(?!)"),
    MOTOROLA("Motorola", "#078757", "(?!)"),
    SONY("Sony", "#078757", "(?!)"),
    REALME("realme", "#078757", "(?!)"),
    ASUS("ASUS", "#078757", "(?!)"),
    NOTHING("Nothing", "#078757", "(?!)"),
    WIRED("有线路由器", "#008795", "(?!)"),
    WIRELESS("无线路由器", "#008795", "(?!)"),
    UNKNOWN("设备类型未知", "#2875B9", "(?!)");

    private val matcher = Regex(pattern, RegexOption.IGNORE_CASE)

    companion object {
        private fun classify(text: String) = values().firstOrNull { it.matcher.containsMatchIn(text) } ?: UNKNOWN

        private val brands = listOf(
            XIAOMI to Regex("xiaomi|redmi|poco|小米|红米", RegexOption.IGNORE_CASE),
            OPPO to Regex("oppo|opple", RegexOption.IGNORE_CASE),
            VIVO to Regex("vivo|iqoo", RegexOption.IGNORE_CASE),
            HUAWEI to Regex("huawei|华为|鸿蒙|harmonyos", RegexOption.IGNORE_CASE),
            SAMSUNG to Regex("samsung|sansung|galaxy|三星|sm-[agfs][0-9]", RegexOption.IGNORE_CASE),
            GOOGLE to Regex("pixel|google", RegexOption.IGNORE_CASE),
            LG to Regex("(^|[^a-z])lg([^a-z]|$)", RegexOption.IGNORE_CASE),
            ONEPLUS to Regex("oneplus|一加", RegexOption.IGNORE_CASE),
            HONOR to Regex("honor|荣耀", RegexOption.IGNORE_CASE),
            MOTOROLA to Regex("motorola|摩托罗拉|moto[ _-]", RegexOption.IGNORE_CASE),
            SONY to Regex("sony|xperia|索尼", RegexOption.IGNORE_CASE),
            REALME to Regex("realme|真我", RegexOption.IGNORE_CASE),
            ASUS to Regex("asus|zenfone|rog phone|华硕", RegexOption.IGNORE_CASE),
            NOTHING to Regex("nothing phone", RegexOption.IGNORE_CASE)
        )
        fun resolve(platform: String, hints: String): DeviceKind {
            val base = classifyBase(platform, hints)
            val text = "$platform $hints"
            if (base == ROUTER) return when {
                "wifi_capable=true" in text -> WIRELESS
                "wifi_capable=false" in text -> WIRED
                text.contains("无线路由") -> WIRELESS
                text.contains("有线路由") || text.contains("EdgeRouter", true) -> WIRED
                else -> ROUTER
            }
            if (base == ANDROID || base == MOBILE || (base == UNKNOWN && text.contains("HarmonyOS", true)))
                return brands.firstOrNull { it.second.containsMatchIn(text) }?.first ?: base
            return base
        }

        private fun classifyBase(platform: String, hints: String): DeviceKind {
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
