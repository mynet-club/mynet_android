package club.mynet.gnb

/** Keep the last usable set across transient empty LinkProperties updates. */
internal class CellularAddresses<N> {
    private val previous = mutableMapOf<N, Set<String>>()
    fun changed(network: N, addresses: Set<String>): Boolean {
        if (addresses.isEmpty()) return false
        val old = previous.put(network, addresses)
        return old != null && old != addresses
    }
    fun lost(network: N) { previous.remove(network) }
}

internal data class ExitSample(
    val id: String, val order: Int, val ready: Boolean, val session: Long, val rx: Long
)

internal class ExitMonitor {
    private var session = 0L
    private val bytes = mutableMapOf<String, Long>()
    private val received = mutableMapOf<String, Long>()

    fun reset() {
        bytes.clear()
        received.clear()
        session = 0L
    }

    // Report a candidate tier, never imply which exit an existing flow uses.
    fun candidates(samples: List<ExitSample>, now: Long): List<ExitSample> {
        val start = samples.firstOrNull()?.session ?: return emptyList()
        if (session != start) {
            reset()
            session = start
        }
        val current = samples.filter { it.session == start && it.order >= 0 }
        for (sample in current) {
            val old = bytes.put(sample.id, sample.rx) ?: continue
            if (sample.rx > old) received[sample.id] = now
            if (sample.rx < old) received.remove(sample.id)
        }
        val ready = current.filter { it.ready }
        val pool = ready.ifEmpty { current }
        val order = pool.minOfOrNull { it.order }
        return pool.filter { it.order == order }
    }

    fun pending(id: String, now: Long): String = when {
        received[id]?.let { now - it in 0L..37000L } == true -> "出口已有回包，链路待确认"
        session > 0 && now - session < 75000 -> "出口探测中…"
        else -> "尚未确认出口链路"
    }
}

// Three consecutive samples only. A matching delivery resets the count for
// this tunnel. Slow callbacks after sleep cannot trigger a late rebind.
internal class CellularRecovery(private val start: Long) {
    private var previous = 0
    private var consecutive = 0
    private var finished = false
    fun sample(now: Long, requests: Int): Boolean {
        if (finished || now - start !in 0L..18000L || requests < 0) {
            finished = true
            return false
        }
        consecutive = if (requests > previous) consecutive + 1 else 0
        previous = requests
        finished = consecutive == 3
        return finished
    }
}
