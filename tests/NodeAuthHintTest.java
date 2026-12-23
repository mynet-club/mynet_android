import static club.mynet.gnb.NodeAuthHintKt.*;

class NodeAuthHintTest {
    public static void main(String[] args) {
        String heartbeat = "heartbeat HTTP 401: Unauthorized";
        assert UNBOUND_HINT.equals("设备已解绑，请重新绑定");
        assert isUnboundError(heartbeat, true);
        assert isUnboundError("fetch bundle HTTP 401: Unauthorized", true);
        assert !isUnboundError(heartbeat, false);
        assert !isUnboundError(heartbeat + " TIMESTAMP_SKEW", true);
        assert !isUnboundError("HTTP 401: Unauthenticated", true);
        assert !isUnboundError("heartbeat HTTP 503: unavailable", true);
    }
}
