#include <errno.h>
#include <time.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <pthread.h>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <netinet/ip.h>
#include <netinet/udp.h>

#if defined(__ANDROID__)
#include <android/log.h>
#define DNS_LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, "MyNetDNS", __VA_ARGS__)
#define DNS_LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "MyNetDNS", __VA_ARGS__)
#define DNS_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MyNetDNS", __VA_ARGS__)
#else
#include <stdio.h>
#define DNS_LOGD(...) do { } while (0)
#define DNS_LOGI(...) do { printf(__VA_ARGS__); printf("\n"); } while (0)
#define DNS_LOGE(...) do { fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif

#include "mynet_smart_dns.h"

static int active_tun_fd = -1;
static pthread_mutex_t dns_lock = PTHREAD_MUTEX_INITIALIZER;
static uint64_t tunnel_generation;
static _Atomic int g_smart_dns_enabled = 0;
static _Atomic uint32_t g_virtual_dns_nbo = 0;
static _Atomic uint32_t g_overseas_dns_nbo = 0;

// Only restore the virtual source for a matching virtual query. Apps may
// independently query the same resolver. No domain names are retained.
static uint32_t secondary_dns;
typedef struct {
    uint32_t client, upstream;
    uint16_t port, id;
    uint64_t started;
} dns_pending;
static dns_pending pending[256];
static unsigned cursor;

static uint64_t monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

void mynet_smart_dns_configure(int enabled, const char *servers) {
    char list[2 * INET_ADDRSTRLEN] = {0};
    if (servers && strlen(servers) < sizeof list) strcpy(list, servers);
    char *second = strchr(list, ',');
    if (second) *second++ = 0;
    struct in_addr primary, backup;
    if (!inet_aton(list, &primary)) inet_aton("1.1.1.1", &primary);
    pthread_mutex_lock(&dns_lock);
    memset(pending, 0, sizeof pending);
    secondary_dns = second && inet_aton(second, &backup) ? backup.s_addr : 0;
    atomic_store(&g_virtual_dns_nbo, inet_addr("198.18.0.53"));
    atomic_store(&g_overseas_dns_nbo, primary.s_addr);
    atomic_store(&g_smart_dns_enabled, enabled != 0);
    pthread_mutex_unlock(&dns_lock);
    DNS_LOGI("smart_dns=%d virtual=198.18.0.53", enabled != 0);
}

static uint32_t remember_query(uint32_t client, uint16_t port, const uint8_t *dns) {
    uint16_t id;
    memcpy(&id, dns, sizeof id);
    uint64_t now = monotonic_ms();
    pthread_mutex_lock(&dns_lock);
    uint32_t dst = atomic_load(&g_overseas_dns_nbo);
    for (unsigned i = 0; i < 256; ++i) {
        dns_pending *q = &pending[i];
        if (q->upstream && q->client == client && q->port == port && q->id == id &&
            now - q->started >= 800 && now - q->started < 10000 && secondary_dns) {
            dst = secondary_dns;
            break;
        }
    }
    pending[cursor++ % 256] = (dns_pending){client, dst, port, id, now};
    pthread_mutex_unlock(&dns_lock);
    return dst;
}

static int virtual_reply(uint32_t client, uint32_t src, uint16_t port, const uint8_t *dns) {
    uint16_t id;
    memcpy(&id, dns, sizeof id);
    if (!(dns[2] & 0x80)) return 0;
    uint64_t now = monotonic_ms();
    int found = 0;
    pthread_mutex_lock(&dns_lock);
    for (unsigned i = 0; i < 256; ++i) {
        dns_pending *q = &pending[i];
        if (q->upstream && q->client == client && q->upstream == src && q->port == port &&
            q->id == id && now - q->started < 10000) {
            q->upstream = 0;
            found = 1;
            break;
        }
    }
    pthread_mutex_unlock(&dns_lock);
    return found;
}

static uint16_t inet_csum16(const void *data, size_t len, uint32_t init) {
    const uint16_t *p = (const uint16_t *)data;
    uint32_t sum = init;
    while (len > 1) {
        sum += *p++;
        len -= 2;
    }
    if (len == 1) {
        sum += *(const uint8_t *)p;
    }
    while (sum >> 16) {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    return (uint16_t)(~sum);
}

static void fix_ipv4_udp_checksums(uint8_t *pkt, size_t pkt_len) {
    struct iphdr *ip = (struct iphdr *)pkt;
    size_t ihl = (size_t)ip->ihl * 4;
    if (ihl < sizeof(struct iphdr) || pkt_len < ihl + sizeof(struct udphdr)) return;
    ip->check = 0;
    ip->check = inet_csum16(ip, ihl, 0);

    struct udphdr *udp = (struct udphdr *)(pkt + ihl);
    udp->check = 0;
}

static int parse_dns_qname(const uint8_t *dns, size_t dns_len, char *out, size_t out_cap) {
    if (dns_len <= 12 || out_cap < 4) return 0;
    size_t pos = 12;
    size_t w = 0;
    while (pos < dns_len) {
        uint8_t lbl = dns[pos++];
        if (lbl == 0) break;
        if (lbl >= 64 || pos + lbl > dns_len) return 0;
        if (w > 0) {
            if (w + 1 >= out_cap) return 0;
            out[w++] = '.';
        }
        if (w + lbl >= out_cap) return 0;
        memcpy(out + w, dns + pos, lbl);
        w += lbl;
        pos += lbl;
    }
    out[w] = '\0';
    return w > 0 ? 1 : 0;
}

/*
 * 有界国内 DNS 线程池：
 * 替代每次 DNS 请求 pthread_create + malloc，消除高频线程创建销毁开销，
 * 并通过 tunnel_generation 隔离旧隧道请求，防止快速重连时响应污染或 FD 复用错写。
 */
#define DOM_DNS_WORKERS   4
#define DOM_DNS_QUEUE_CAP 32

typedef struct {
    int tun_fd;
    uint64_t generation;
    uint32_t client_ip_nbo;
    uint16_t client_port_nbo;
    uint32_t virtual_dns_nbo;
    int req_len;
    uint8_t req[1500];
} dom_dns_task_t;

static dom_dns_task_t g_dom_dns_queue[DOM_DNS_QUEUE_CAP];
static int g_dom_dns_head = 0;
static int g_dom_dns_tail = 0;
static int g_dom_dns_count = 0;
static int g_dom_dns_pool_started = 0;
static pthread_cond_t g_dom_dns_cond = PTHREAD_COND_INITIALIZER;

static void *domestic_dns_pool_worker(void *arg) {
    (void)arg;
#if defined(__ANDROID__)
    pthread_setname_np(pthread_self(), "gnb_dom_dns");
#endif
    dom_dns_task_t task;
    uint8_t pkt[2048];
    uint8_t *dns_out = pkt + sizeof(struct iphdr) + sizeof(struct udphdr);
    int cap = (int)(sizeof(pkt) - sizeof(struct iphdr) - sizeof(struct udphdr));

    for (;;) {
        pthread_mutex_lock(&dns_lock);
        while (g_dom_dns_count == 0) {
            pthread_cond_wait(&g_dom_dns_cond, &dns_lock);
        }
        task = g_dom_dns_queue[g_dom_dns_head];
        g_dom_dns_head = (g_dom_dns_head + 1) % DOM_DNS_QUEUE_CAP;
        g_dom_dns_count--;
        int stale = (task.generation != tunnel_generation || task.tun_fd != active_tun_fd || task.tun_fd < 0);
        pthread_mutex_unlock(&dns_lock);

        if (stale) {
            continue;
        }

        int rlen = mynet_dns_query_domestic(task.req, task.req_len, dns_out, cap);
        if (rlen > 0 && rlen <= cap) {
            size_t total = sizeof(struct iphdr) + sizeof(struct udphdr) + (size_t)rlen;
            struct iphdr *ip = (struct iphdr *)pkt;
            memset(ip, 0, sizeof(struct iphdr));
            ip->version = 4;
            ip->ihl = 5;
            ip->ttl = 64;
            ip->protocol = IPPROTO_UDP;
            ip->tot_len = htons((uint16_t)total);
            ip->saddr = task.virtual_dns_nbo;
            ip->daddr = task.client_ip_nbo;

            struct udphdr *udp = (struct udphdr *)(pkt + sizeof(struct iphdr));
            udp->source = htons(53);
            udp->dest = task.client_port_nbo;
            udp->len = htons((uint16_t)(sizeof(struct udphdr) + (size_t)rlen));
            udp->check = 0;

            fix_ipv4_udp_checksums(pkt, total);
            // 写回前在锁内校验 generation 与 tun_fd，防止断开后 FD 复用误写
            pthread_mutex_lock(&dns_lock);
            if (task.generation == tunnel_generation && task.tun_fd == active_tun_fd && task.tun_fd >= 0) {
                (void)write(task.tun_fd, pkt, total);
            }
            pthread_mutex_unlock(&dns_lock);
        }
    }
    return NULL;
}

static void ensure_dom_dns_pool_locked(void) {
    if (g_dom_dns_pool_started) return;
    int created = 0;
    for (int i = 0; i < DOM_DNS_WORKERS; i++) {
        pthread_t tid;
        if (pthread_create(&tid, NULL, domestic_dns_pool_worker, NULL) == 0) {
            pthread_detach(tid);
            created++;
        }
    }
    if (created > 0) {
        g_dom_dns_pool_started = 1;
        DNS_LOGI("domestic DNS worker pool started (%d threads)", created);
    }
}

void mynet_smart_dns_tun_changed(int tun_fd) {
    pthread_mutex_lock(&dns_lock);
    ++tunnel_generation;
    memset(pending, 0, sizeof pending);
    active_tun_fd = tun_fd;
    // 清空旧代未执行的排队请求，防止重连后处理过期 DNS
    g_dom_dns_head = 0;
    g_dom_dns_tail = 0;
    g_dom_dns_count = 0;
    pthread_mutex_unlock(&dns_lock);
}

int mynet_smart_dns_consume(int fd, void *buf, size_t len) {
    if (!atomic_load(&g_smart_dns_enabled) || len < sizeof(struct iphdr) + sizeof(struct udphdr) + 12) {
        return 0;
    }
    uint32_t vdns_nbo = atomic_load(&g_virtual_dns_nbo);
    uint8_t *pkt = (uint8_t *)buf;
    struct iphdr *ip = (struct iphdr *)pkt;
    if (ip->version != 4 || ip->protocol != IPPROTO_UDP) {
        return 0;
    }
    size_t ihl = (size_t)ip->ihl * 4;
    if (ihl < sizeof(struct iphdr) || len < ihl + sizeof(struct udphdr) + 12) {
        return 0;
    }
    if (ip->daddr != vdns_nbo) {
        return 0;
    }
    struct udphdr *udp = (struct udphdr *)(pkt + ihl);
    if (udp->dest != htons(53)) {
        return 0;
    }
    uint8_t *dns = pkt + ihl + sizeof(struct udphdr);
    size_t dns_len = len - ihl - sizeof(struct udphdr);
    char qname[256];
    if (!parse_dns_qname(dns, dns_len, qname, sizeof(qname))) {
        /* Fallback: rewrite to overseas DNS */
        ip->daddr = remember_query(ip->saddr, udp->source, dns);
        fix_ipv4_udp_checksums(pkt, len);
        return 0;
    }
    if (mynet_dns_should_proxy(qname)) {
        /* Proxy domain: rewrite dst -> overseas clean DNS and send into GNB tunnel */
        DNS_LOGD("smart_dns PROXY");
        ip->daddr = remember_query(ip->saddr, udp->source, dns);
        fix_ipv4_udp_checksums(pkt, len);
        return 0;
    }
    DNS_LOGD("smart_dns DIRECT");
    /* Domestic domain: enqueue into bounded worker pool (backpressure -> overseas fallback) */
    int queued = 0;
    if (dns_len <= 1500) {
        pthread_mutex_lock(&dns_lock);
        ensure_dom_dns_pool_locked();
        if (g_dom_dns_pool_started && active_tun_fd == fd && g_dom_dns_count < DOM_DNS_QUEUE_CAP) {
            dom_dns_task_t *slot = &g_dom_dns_queue[g_dom_dns_tail];
            slot->generation = tunnel_generation;
            slot->tun_fd = fd;
            slot->client_ip_nbo = ip->saddr;
            slot->client_port_nbo = udp->source;
            slot->virtual_dns_nbo = vdns_nbo;
            slot->req_len = (int)dns_len;
            memcpy(slot->req, dns, dns_len);
            g_dom_dns_tail = (g_dom_dns_tail + 1) % DOM_DNS_QUEUE_CAP;
            g_dom_dns_count++;
            pthread_cond_signal(&g_dom_dns_cond);
            queued = 1;
        }
        pthread_mutex_unlock(&dns_lock);
    }
    if (queued) {
        return 1;
    }
    /* Fallback if worker queue is saturated */
    ip->daddr = remember_query(ip->saddr, udp->source, dns);
    fix_ipv4_udp_checksums(pkt, len);
    return 0;
}

int mynet_smart_dns_rewrite(const void *buf, size_t buf_size, void *tmp, size_t capacity) {
    if (atomic_load(&g_smart_dns_enabled) && buf_size >= sizeof(struct iphdr) + sizeof(struct udphdr) && buf_size <= capacity) {
        const struct iphdr *ip = (const struct iphdr *)buf;
        if (ip->version == 4 && ip->protocol == IPPROTO_UDP) {
            size_t ihl = (size_t)ip->ihl * 4;
            if (ihl >= sizeof(struct iphdr) && buf_size >= ihl + sizeof(struct udphdr)) {
                const struct udphdr *udp = (const struct udphdr *)((const uint8_t *)buf + ihl);
                if (udp->source == htons(53) && buf_size >= ihl + sizeof(*udp) + 12 &&
                    virtual_reply(ip->daddr, ip->saddr, udp->dest, (const uint8_t *)(udp + 1))) {
                    memcpy(tmp, buf, buf_size);
                    ((struct iphdr *)tmp)->saddr = atomic_load(&g_virtual_dns_nbo);
                    fix_ipv4_udp_checksums(tmp, buf_size);
                    DNS_LOGD("smart_dns REPLY from overseas -> 198.18.0.53 len=%zu", buf_size);
                    return 1;
                }
            }
        }
    }
    return 0;
}
