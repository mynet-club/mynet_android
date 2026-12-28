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

// Build 25 checks an empty path at four seconds and watches ongoing
// demand for forty seconds. Both checks share a single recovery allowance.
internal class CellularRecovery(private val start: Long) {
    private var previous = 0
    private var last = start
    private var firstUnanswered: Long? = null
    var finished = false
        private set

    fun sample(now: Long, requests: Int, emptyPath: Boolean = false): Boolean {
        if (finished || now - start !in 0L..40000L || requests < 0) {
            finished = true
            return false
        }
        val advancing = requests > previous && now > last && now - last <= 4500L
        previous = requests
        last = now
        if (!advancing) {
            firstUnanswered = null
            return false
        }
        val since = firstUnanswered ?: now
        firstUnanswered = since
        finished = requests >= 3 && ((emptyPath && now - start in 4000L..5500L) ||
            now - since >= 5000L)
        return finished
    }
}

internal fun emptyReboundPath(summary: String): Boolean =
    summary.startsWith("RUNNING |") && EMPTY_PATH.containsMatchIn(summary)

private val EMPTY_PATH = Regex("""peers=0/[1-9][0-9]* online \| rx=0B """)

internal data class PhysicalPath(val validated: Boolean, val wifi: Boolean)

// Keep an unvalidated path usable for local-only networks. Prefer the
// current bearer on ties so duplicate callbacks cannot restart the tunnel.
internal fun <N : Any> preferredNetwork(
    networks: Iterable<N>, current: N?, path: (N) -> PhysicalPath?
): N? {
    var best: N? = null
    var highest = -1
    for (network in networks) {
        val candidate = path(network) ?: continue
        val score = (if (candidate.validated) 4 else 0) +
            (if (candidate.wifi) 2 else 0) + (if (network == current) 1 else 0)
        if (score > highest) {
            best = network
            highest = score
        }
    }
    return best
}
