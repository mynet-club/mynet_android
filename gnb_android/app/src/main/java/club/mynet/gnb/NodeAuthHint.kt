package club.mynet.gnb

internal const val UNBOUND_HINT = "设备已解绑，请重新绑定"

internal fun isUnboundError(raw: String, unbound: Boolean): Boolean =
    unbound && !raw.contains("TIMESTAMP_SKEW") &&
        (raw.startsWith("heartbeat HTTP 401:") || raw.contains("fetch bundle HTTP 401:"))
