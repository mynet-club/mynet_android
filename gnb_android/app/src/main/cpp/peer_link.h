#pragma once
#include <stdint.h>

typedef enum { LINK_DOWN, LINK_V4, LINK_V6, LINK_RELAY } peer_link_t;

static inline uint64_t fresh_rx(uint64_t now, uint64_t ts) {
    return ts && ts <= now && now - ts <= 75 ? ts : 0;
}

static inline peer_link_t peer_link(uint64_t now, uint64_t v4, uint64_t v6,
                                    uint64_t routed_rx, uint64_t forwarded_rx) {
    v4 = fresh_rx(now, v4);
    v6 = fresh_rx(now, v6);
    uint64_t direct = v4 >= v6 ? v4 : v6;
    if (fresh_rx(now, routed_rx) > direct || fresh_rx(now, forwarded_rx) > direct)
        return LINK_RELAY;
    if (!direct) return LINK_DOWN;
    return v4 >= v6 ? LINK_V4 : LINK_V6;
}
