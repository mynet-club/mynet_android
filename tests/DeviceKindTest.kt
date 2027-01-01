package club.mynet.gnb

fun main() {
    System.getenv("MYNET_DEVICE_CASES")?.let { path ->
        val rows = java.io.File(path).readLines()
        check(rows.size >= 7)
        rows.forEach { row ->
            val (os, hints, expected) = row.split('\t')
            check(DeviceKind.resolve(os, hints).name.equals(expected, ignoreCase = true))
        }
        println("PASS shared device cases ${rows.size}")
    }
    check(deviceOnline("online", 1000, 1180))
    check(!deviceOnline("online", 1000, 1181))
    check(!deviceOnline("offline", 1000, 1000))
    check(!deviceOnline("unknown", 1000, 1000))
    check(!deviceOnline("online", 1001, 1000))
    check(DeviceKind.values().size == 31)
    check(DeviceKind.resolve("darwin", "Mac14,12") == DeviceKind.MACMINI)
    check(DeviceKind.resolve("macOS", "Mac 笔记本") == DeviceKind.LAPTOP)
    check(DeviceKind.resolve("linux", "OpenWrt") == DeviceKind.ROUTER)
    check(DeviceKind.resolve("linux", "群晖") == DeviceKind.NAS)
    check(DeviceKind.resolve("windows", "云服务器") == DeviceKind.CLOUDHOST)
    check(DeviceKind.resolve("android", "MacBook") == DeviceKind.ANDROID)
    check(DeviceKind.resolve("", "xiaomi_15s_pro") == DeviceKind.XIAOMI)
    check(DeviceKind.resolve("", "家庭") == DeviceKind.UNKNOWN)
    val sample = NodeSample(200, 8, 9)
    check(!sample.newHeartbeat(null, 200))
    check(!sample.newTraffic(null))
    check(!sample.newHeartbeat(sample, 200))
    check(!sample.newTraffic(sample))
    check(!sample.newTraffic(NodeSample(190, 9, 7)))
    check(sample.newTraffic(NodeSample(190, 8, 8)))
    check(sample.newHeartbeat(NodeSample(190, 8, 8), 201))
    check(!sample.newHeartbeat(NodeSample(190, 8, 8), 400))
    check(!sample.newHeartbeat(NodeSample(190, 8, 8), 191))
    println("Device classification and pulse tests passed")
}
