package club.mynet.gnb

internal enum class PeerPath(val label: String, val light: String, val dark: String) {
    L("局域网直连", "#2563EB #DBEAFE", "#60A5FA #172F59"),
    D("普通直连", "#15803D #DCFCE7", "#4ADE80 #123D32"),
    T("TCP 连接（UTC · TCP）", "#7C3AED #EDE9FE", "#C4B5FD #35245F"),
    R("中继", "#B45309 #FEF3C7", "#FBBF24 #503415"),
    N("未连接", "#64748B #E2E8F0", "#94A3B8 #334155");

    // JNI latency_ms currently measures direct UDP pongs only.
    fun rtt(ms: Long) = ms.takeIf { it > 0 && (this == L || this == D) }

    companion object {
        fun resolve(status: String, direct: Boolean, transport: String, verified: Boolean): PeerPath {
            if (status != "relay" && !(direct && (status == "direct" || status.isEmpty()))) return N
            if (transport == "utc_tcp") return T
            if (status == "relay") return R
            return if (verified && transport.isEmpty()) L else D
        }
    }
}
