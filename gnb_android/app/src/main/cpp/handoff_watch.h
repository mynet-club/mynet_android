#pragma once
#include <stdatomic.h>
#include <string.h>
#include "mobile_traffic.h"

// Network-order IPv4 address and unanswered count form one atomic snapshot.
// A reply from a previous destination cannot clear a new destination's run.
typedef _Atomic uint64_t handoff_watch;

static inline void handoff_request(handoff_watch *watch, const void *packet, size_t length) {
    if (!mobile_expects_reply(packet, length)) return;
    uint32_t dst;
    memcpy(&dst, (const uint8_t *)packet + 16, sizeof(dst));
    uint64_t prev = atomic_load(watch);
    uint32_t count = (prev >> 32) == dst ? (uint32_t)prev : 0;
    if (count < INT32_MAX)
        atomic_compare_exchange_strong(watch, &prev, ((uint64_t)dst << 32) | (count + 1));
}

static inline void handoff_delivery(handoff_watch *watch, const void *packet, size_t length) {
    uint64_t prev = atomic_load(watch);
    if (!prev || length < 20 || *(const uint8_t *)packet >> 4 != 4) return;
    uint32_t src;
    memcpy(&src, (const uint8_t *)packet + 12, sizeof(src));
    if ((prev >> 32) == src) atomic_compare_exchange_strong(watch, &prev, 0);
}
