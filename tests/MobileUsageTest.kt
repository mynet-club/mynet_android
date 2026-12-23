package club.mynet.gnb

import java.time.ZonedDateTime

fun main() {
    val now = ZonedDateTime.parse("2026-03-01T00:01:00+08:00")
    check(MobileUsage.starts(now, 120000) == listOf(
        "2026-02-28T23:59+08:00", "2026-03-01T00:00+08:00",
        "2026-02-23T00:00+08:00", "2026-03-01T00:00+08:00"
    ).map { ZonedDateTime.parse(it).toInstant().toEpochMilli() })
    val monday = ZonedDateTime.parse("2026-06-01T00:00:00+08:00")
    check(MobileUsage.starts(monday, 0).distinct().size == 1)
    val dst = ZonedDateTime.parse("2026-03-08T12:00-04:00[America/New_York]")
    check(dst.toInstant().toEpochMilli() - MobileUsage.starts(dst, 0)[1] == 11 * 3600000L)
    check(MobileUsage.bytes(0) == "0 B")
    check(MobileUsage.bytes(1250000000) == "1.25 GB")
    println("MobileUsage tests passed")
}
