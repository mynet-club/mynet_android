/*
 * Android VpnService TUN driver for OpenGNB 1.6.9
 *
 * Replaces Linux /dev/net/tun + ioctl setup with a pre-configured tun_fd
 * created by Android VpnService.Builder.establish(), and hooks bind_socket_if()
 * to call VpnService.protect(fd) on all GNB UDP sockets to prevent routing loops.
 */

#include <errno.h>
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
#define GNB_DRV_LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, "GnbDrv", __VA_ARGS__)
#define GNB_DRV_LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "GnbDrv", __VA_ARGS__)
#define GNB_DRV_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "GnbDrv", __VA_ARGS__)
#else
#include <stdio.h>
#define GNB_DRV_LOGD(...) do { } while (0)
#define GNB_DRV_LOGI(...) do { printf(__VA_ARGS__); printf("\n"); } while (0)
#define GNB_DRV_LOGE(...) do { fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif

#include "gnb.h"
#include "gnb_tun_drv.h"

typedef int (*gnb_android_protect_fn)(int fd);

static int g_android_tun_fd = -1;
static pthread_mutex_t dns_lock = PTHREAD_MUTEX_INITIALIZER;
static uint64_t tunnel_generation;
extern void gnb_android_release_stopping_fd(void);
static gnb_android_protect_fn g_protect_cb = NULL;

extern int mynet_dns_should_proxy(const char *qname);
extern int mynet_dns_query_domestic(const unsigned char *req, int req_len, unsigned char *resp, int resp_cap);

static _Atomic int g_smart_dns_enabled = 0;
static _Atomic uint32_t g_virtual_dns_nbo = 0;
static _Atomic uint32_t g_overseas_dns_nbo = 0;

void gnb_android_set_smart_dns(int enabled, const char *overseas_dns_ip) {
    struct in_addr vaddr, oaddr;
    inet_aton("198.18.0.53", &vaddr);
    atomic_store(&g_virtual_dns_nbo, (uint32_t)vaddr.s_addr);
    if (overseas_dns_ip && inet_aton(overseas_dns_ip, &oaddr)) {
        atomic_store(&g_overseas_dns_nbo, (uint32_t)oaddr.s_addr);
    } else {
        inet_aton("1.1.1.1", &oaddr);
        atomic_store(&g_overseas_dns_nbo, (uint32_t)oaddr.s_addr);
    }
    atomic_store(&g_smart_dns_enabled, enabled ? 1 : 0);
    GNB_DRV_LOGI("smart_dns=%d virtual=198.18.0.53 overseas=%s", enabled ? 1 : 0,
                 (overseas_dns_ip && *overseas_dns_ip) ? overseas_dns_ip : "1.1.1.1");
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
        int stale = (task.generation != tunnel_generation || task.tun_fd != g_android_tun_fd || task.tun_fd < 0);
        pthread_mutex_unlock(&dns_lock);

        if (stale) {
            continue;
        }

        int rlen = mynet_dns_query_domestic(task.req, task.req_len, dns_out, cap);
        if (rlen > 0) {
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
            if (task.generation == tunnel_generation && task.tun_fd == g_android_tun_fd && task.tun_fd >= 0) {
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
        GNB_DRV_LOGI("domestic DNS worker pool started (%d threads)", created);
    }
}

void gnb_android_set_tun_fd(int tun_fd) {
    pthread_mutex_lock(&dns_lock);
    ++tunnel_generation;
    g_android_tun_fd = tun_fd;
    // 清空旧代未执行的排队请求，防止重连后处理过期 DNS
    g_dom_dns_head = 0;
    g_dom_dns_tail = 0;
    g_dom_dns_count = 0;
    pthread_mutex_unlock(&dns_lock);
}

void gnb_android_set_protect_callback(gnb_android_protect_fn cb) {
    g_protect_cb = cb;
}

/*
 * Called by gnb_core_create() right after all UDPv4/UDPv6 sockets are created
 * and bound. On Android we protect every socket via VpnService.protect(fd) so
 * GNB transport packets bypass the TUN interface even under 0.0.0.0/0 routes.
 */
void bind_socket_if(gnb_core_t *gnb_core) {
    int i;
    if (NULL == gnb_core || NULL == gnb_core->conf) {
        return;
    }
    if (NULL == g_protect_cb) {
        GNB_DRV_LOGE("protect callback is not registered; sockets will NOT be protected");
        return;
    }
    if (gnb_core->conf->udp_socket_type & GNB_ADDR_TYPE_IPV6) {
        for (i = 0; i < gnb_core->conf->udp6_socket_num; i++) {
            int fd = gnb_core->udp_ipv6_sockets[i];
            if (fd >= 0) {
                int ok = g_protect_cb(fd);
                GNB_DRV_LOGI("protect udp6 socket[%d] fd=%d -> %s", i, fd, ok ? "ok" : "FAIL");
            }
        }
    }
    if (gnb_core->conf->udp_socket_type & GNB_ADDR_TYPE_IPV4) {
        for (i = 0; i < gnb_core->conf->udp4_socket_num; i++) {
            int fd = gnb_core->udp_ipv4_sockets[i];
            if (fd >= 0) {
                int ok = g_protect_cb(fd);
                GNB_DRV_LOGI("protect udp4 socket[%d] fd=%d -> %s", i, fd, ok ? "ok" : "FAIL");
            }
        }
    }
}

static int init_tun_android(gnb_core_t *gnb_core) {
    gnb_core->tun_fd = -1;
    return 0;
}

static int open_tun_android(gnb_core_t *gnb_core) {
    int fd = g_android_tun_fd;
    if (fd < 0) {
        GNB_DRV_LOGE("open_tun_android failed: invalid tun_fd=%d", fd);
        return -2;
    }
    if (-1 != gnb_core->tun_fd) {
        return -1;
    }
    gnb_core->tun_fd = fd;
    GNB_DRV_LOGI("open_tun_android attached tun_fd=%d", fd);
    return 0;
}

static int read_tun_android(gnb_core_t *gnb_core, void *buf, size_t buf_size) {
    ssize_t rlen;
    if (gnb_core->tun_fd < 0) {
        return -1;
    }
    for (;;) {
        rlen = read(gnb_core->tun_fd, buf, buf_size);
        if (rlen <= 0 || !atomic_load(&g_smart_dns_enabled) || (size_t)rlen < sizeof(struct iphdr) + sizeof(struct udphdr) + 12) {
            return (int)rlen;
        }
        uint32_t vdns_nbo = atomic_load(&g_virtual_dns_nbo);
        uint32_t odns_nbo = atomic_load(&g_overseas_dns_nbo);
        uint8_t *pkt = (uint8_t *)buf;
        struct iphdr *ip = (struct iphdr *)pkt;
        if (ip->version != 4 || ip->protocol != IPPROTO_UDP) {
            return (int)rlen;
        }
        size_t ihl = (size_t)ip->ihl * 4;
        if (ihl < sizeof(struct iphdr) || (size_t)rlen < ihl + sizeof(struct udphdr) + 12) {
            return (int)rlen;
        }
        if (ip->daddr != vdns_nbo) {
            return (int)rlen;
        }
        struct udphdr *udp = (struct udphdr *)(pkt + ihl);
        if (udp->dest != htons(53)) {
            return (int)rlen;
        }
        uint8_t *dns = pkt + ihl + sizeof(struct udphdr);
        size_t dns_len = (size_t)rlen - ihl - sizeof(struct udphdr);
        char qname[256];
        if (!parse_dns_qname(dns, dns_len, qname, sizeof(qname))) {
            /* Fallback: rewrite to overseas DNS */
            ip->daddr = odns_nbo;
            fix_ipv4_udp_checksums(pkt, (size_t)rlen);
            return (int)rlen;
        }
        if (mynet_dns_should_proxy(qname)) {
            /* Proxy domain: rewrite dst -> overseas clean DNS and send into GNB tunnel */
            GNB_DRV_LOGD("smart_dns PROXY qname=%s -> overseas", qname);
            ip->daddr = odns_nbo;
            fix_ipv4_udp_checksums(pkt, (size_t)rlen);
            return (int)rlen;
        }
        GNB_DRV_LOGD("smart_dns DIRECT qname=%s -> 223.5.5.5", qname);
        /* Domestic domain: enqueue into bounded worker pool (backpressure -> overseas fallback) */
        int queued = 0;
        if (dns_len <= 1500) {
            pthread_mutex_lock(&dns_lock);
            ensure_dom_dns_pool_locked();
            if (g_dom_dns_pool_started && g_android_tun_fd == gnb_core->tun_fd && g_dom_dns_count < DOM_DNS_QUEUE_CAP) {
                dom_dns_task_t *slot = &g_dom_dns_queue[g_dom_dns_tail];
                slot->generation = tunnel_generation;
                slot->tun_fd = gnb_core->tun_fd;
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
            continue;
        }
        /* Fallback if worker queue is saturated */
        ip->daddr = odns_nbo;
        fix_ipv4_udp_checksums(pkt, (size_t)rlen);
        return (int)rlen;
    }
}

static int write_tun_android(gnb_core_t *gnb_core, void *buf, size_t buf_size) {
    ssize_t wlen;
    if (gnb_core->tun_fd < 0) {
        return -1;
    }
    if (atomic_load(&g_smart_dns_enabled) && buf_size >= sizeof(struct iphdr) + sizeof(struct udphdr) && buf_size <= 2048) {
        uint32_t odns_nbo = atomic_load(&g_overseas_dns_nbo);
        const struct iphdr *ip = (const struct iphdr *)buf;
        if (ip->version == 4 && ip->protocol == IPPROTO_UDP && ip->saddr == odns_nbo) {
            size_t ihl = (size_t)ip->ihl * 4;
            if (ihl >= sizeof(struct iphdr) && buf_size >= ihl + sizeof(struct udphdr)) {
                const struct udphdr *udp = (const struct udphdr *)((const uint8_t *)buf + ihl);
                if (udp->source == htons(53)) {
                    uint8_t tmp[2048];
                    memcpy(tmp, buf, buf_size);
                    ((struct iphdr *)tmp)->saddr = atomic_load(&g_virtual_dns_nbo);
                    fix_ipv4_udp_checksums(tmp, buf_size);
                    GNB_DRV_LOGD("smart_dns REPLY from overseas -> 198.18.0.53 len=%zu", buf_size);
                    wlen = write(gnb_core->tun_fd, tmp, buf_size);
                    return (int)wlen;
                }
            }
        }
    }
    wlen = write(gnb_core->tun_fd, buf, buf_size);
    return (int)wlen;
}

static int close_tun_android(gnb_core_t *gnb_core) {
    gnb_android_release_stopping_fd();
    GNB_DRV_LOGI("close_tun_android detached tun_fd=%d", gnb_core->tun_fd);
    gnb_core->tun_fd = -1;
    return 0;
}

static int release_tun_android(gnb_core_t *gnb_core) {
    (void)gnb_core;
    return 0;
}

gnb_tun_drv_t gnb_tun_drv_android = {
    init_tun_android,
    open_tun_android,
    read_tun_android,
    write_tun_android,
    close_tun_android,
    release_tun_android
};
