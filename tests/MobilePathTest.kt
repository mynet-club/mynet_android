package club.mynet.gnb

fun main() {
    val lost = CellularRecovery(0)
    check(!lost.sample(4000, 1) && !lost.sample(8000, 3) && lost.sample(12000, 4))
    check(!lost.sample(16000, 5))
    for (middle in listOf(-1, 1)) {
        val idleOrReply = CellularRecovery(0)
        check(!idleOrReply.sample(4000, 1) && !idleOrReply.sample(8000, middle) && !idleOrReply.sample(12000, 3))
    }
    val late = CellularRecovery(0)
    check(!late.sample(4000, 2) && !late.sample(8000, 3) && !late.sample(21000, 4))
    val cell = CellularAddresses<Int>()
    check(!cell.changed(1, setOf("a")))
    check(!cell.changed(1, emptySet()))
    check(!cell.changed(1, setOf("a")))
    check(cell.changed(1, setOf("b")))
    check(!cell.changed(2, setOf("c")))
    cell.lost(1)
    check(!cell.changed(1, setOf("d")))
    val monitor = ExitMonitor()
    val a = ExitSample("a", 0, false, 100, 12)
    val b = ExitSample("b", 1, true, 100, 0)
    check(monitor.candidates(listOf(a, b), 110) == listOf(b))
    check(monitor.candidates(listOf(b, a.copy(ready = true)), 121).single().id == "a")
    check(monitor.candidates(listOf(b, a.copy(ready = true, order = 1)), 122).size == 2)
    check(monitor.candidates(listOf(a.copy(order = -1)), 124).isEmpty())
    monitor.candidates(listOf(a.copy(rx = 13)), 130)
    check("已有回包" in monitor.pending("a", 135))
    check("尚未确认" in monitor.pending("a", 82000))
    monitor.candidates(listOf(a.copy(session = 200, rx = 20)), 210)
    check("探测中" in monitor.pending("a", 215))
    println("PASS cellular address changes, exit tiers, RX evidence, expiry and restart")
}
