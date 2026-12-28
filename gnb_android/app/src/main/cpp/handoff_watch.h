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

static inline int handoff_delivery(handoff_watch *watch, const void *packet, size_t length) {
    uint64_t prev = atomic_load(watch);
    if (!prev || length < 20 || *(const uint8_t *)packet >> 4 != 4) return 0;
    uint32_t src;
    memcpy(&src, (const uint8_t *)packet + 12, sizeof(src));
    if ((prev >> 32) != src) return 0;
    atomic_compare_exchange_strong(watch, &prev, 0);
    return 1;
}

// A single TUN reader records up to eight distinct destinations. Overflow
// disarms recovery: a reply to an untracked peer would otherwise be missed.
enum { HANDOFF_PEERS = 8 };
typedef struct {
    handoff_watch peers[HANDOFF_PEERS];
    _Atomic int disarmed;
} handoff_window;

static inline void window_reset(handoff_window *w) {
    for (int i = 0; i < HANDOFF_PEERS; ++i) atomic_store(&w->peers[i], 0);
    atomic_store(&w->disarmed, 0);
}

static inline void window_request(handoff_window *w, const void *packet, size_t length) {
    if (atomic_load(&w->disarmed) || !mobile_expects_reply(packet, length)) return;
    uint32_t dst;
    memcpy(&dst, (const uint8_t *)packet + 16, sizeof(dst));
    for (int i = 0; i < HANDOFF_PEERS; ++i) {
        uint64_t entry = atomic_load(&w->peers[i]);
        if (entry && (entry >> 32) != dst) continue;
        handoff_request(&w->peers[i], packet, length);
        return;
    }
    atomic_store(&w->disarmed, 1);
}

static inline void window_delivery(handoff_window *w, const void *packet, size_t length) {
    if (atomic_load(&w->disarmed)) return;
    for (int i = 0; i < HANDOFF_PEERS; ++i) {
        if (!handoff_delivery(&w->peers[i], packet, length)) continue;
        atomic_store(&w->disarmed, 1);
        return;
    }
}

static inline int window_unanswered(handoff_window *w) {
    uint32_t peak = 0;
    for (int i = 0; i < HANDOFF_PEERS; ++i) {
        uint32_t n = (uint32_t)atomic_load(&w->peers[i]);
        if (n > peak) peak = n;
    }
    return atomic_load(&w->disarmed) ? -1 : (int)peak;
}

// Local path fallback remains independent of the one-shot tunnel restart.
// Use a bounded table and match the full IPv4 address on every lookup.
// Collisions evict history, never transfer a loss run to another peer.
typedef struct { _Atomic uint64_t slot[32]; } peer_watch;
static inline unsigned peer_bucket(uint32_t addr) {
    return (addr ^ (addr >> 8) ^ (addr >> 16) ^ (addr >> 24)) & 31;
}

static inline void peer_request(peer_watch *w, uint32_t addr, uint32_t now) {
    _Atomic uint64_t *slot = &w->slot[peer_bucket(addr)];
    uint64_t old = atomic_load(slot);
    uint32_t elapsed = (now - ((uint32_t)old >> 8)) & 0xffffffu;
    unsigned n = (old >> 32) == addr && elapsed <= 4 ? old & 255u : 0;
    // Count once per second even if many TCP SYNs arrive together.
    if (n && !elapsed) return;
    if (n >= 252) n = 4;
    uint64_t next = ((uint64_t)addr << 32) | ((now & 0xffffffu) << 8) | (n + 1);
    atomic_compare_exchange_strong(slot, &old, next);
}

static inline void peer_reply(peer_watch *w, uint32_t addr) {
    _Atomic uint64_t *slot = &w->slot[peer_bucket(addr)];
    uint64_t old = atomic_load(slot);
    if ((old >> 32) == addr) atomic_compare_exchange_strong(slot, &old, 0);
}

static inline unsigned peer_missed(peer_watch *w, uint32_t addr, uint32_t now) {
    uint64_t entry = atomic_load(&w->slot[peer_bucket(addr)]);
    uint32_t elapsed = (now - ((uint32_t)entry >> 8)) & 0xffffffu;
    return (entry >> 32) == addr && elapsed <= 3 ? entry & 255u : 0;
}
