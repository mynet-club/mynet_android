package club.mynet.gnb

fun main() {
    check(DeviceKind.resolve("darwin", "Mac14,12") == DeviceKind.MACMINI)
    check(DeviceKind.resolve("macOS", "Mac 笔记本") == DeviceKind.LAPTOP)
    check(DeviceKind.resolve("linux", "OpenWrt") == DeviceKind.ROUTER)
    check(DeviceKind.resolve("linux", "群晖") == DeviceKind.NAS)
    check(DeviceKind.resolve("windows", "云服务器") == DeviceKind.CLOUDHOST)
    check(DeviceKind.resolve("android", "MacBook") == DeviceKind.ANDROID)
    check(DeviceKind.resolve("", "xiaomi_15s_pro") == DeviceKind.ANDROID)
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
