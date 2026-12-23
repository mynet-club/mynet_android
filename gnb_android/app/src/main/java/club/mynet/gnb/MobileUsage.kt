package club.mynet.gnb

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.net.ConnectivityManager
import android.os.Process
import android.os.SystemClock
import java.time.DayOfWeek
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.Locale

internal object MobileUsage {
    val labels = listOf("自应用启动", "今天", "本周", "本月")

    fun starts(now: ZonedDateTime, uptimeMs: Long): List<Long> {
        val date = now.toLocalDate()
        fun midnight(day: java.time.LocalDate) = day.atStartOfDay(now.zone).toInstant().toEpochMilli()
        return listOf(
            now.toInstant().toEpochMilli() - uptimeMs,
            midnight(date),
            midnight(date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))),
            midnight(date.withDayOfMonth(1))
        )
    }

    fun bytes(value: Long): String {
        var n = value.toDouble()
        for (unit in listOf("B", "KB", "MB", "GB", "TB")) {
            if (n < 1000 || unit == "TB") return if (unit == "B") "$value B"
                else String.format(Locale.CHINA, "%.2f %s", n, unit)
            n /= 1000
        }
        error("unreachable")
    }

    data class Totals(val rx: Long, val tx: Long)

    @Suppress("DEPRECATION")
    fun read(manager: NetworkStatsManager): List<Totals?> {
        val now = ZonedDateTime.now()
        val age = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()
        val uid = Process.myUid()
        return starts(now, age).map { start ->
            // A null subscriber matches all SIMs. Only count buckets attributed to this app.
            val stats = manager.querySummary(ConnectivityManager.TYPE_MOBILE, null,
                start, now.toInstant().toEpochMilli()) ?: return@map null
            stats.use {
                val bucket = NetworkStats.Bucket()
                var rx = 0L
                var tx = 0L
                while (it.getNextBucket(bucket)) {
                    if (bucket.uid != uid) continue
                    rx += bucket.rxBytes
                    tx += bucket.txBytes
                }
                Totals(rx, tx)
            }
        }
    }
}
