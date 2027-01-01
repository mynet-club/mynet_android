/* No resolver or Android runtime is used. Simulate reusing the same TUN fd. */
#include "mynet_smart_dns.h"
#include <arpa/inet.h>
#include <assert.h>
#include <netinet/ip.h>
#include <netinet/udp.h>
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t ready = PTHREAD_COND_INITIALIZER;
static int pending, release_old;

int mynet_dns_should_proxy(const char *qname) { return strcmp(qname, "a") == 0; }
int mynet_dns_query_domestic(const unsigned char *req, int len, unsigned char *resp, int cap) {
    assert(len > 12 && len <= cap);
    pthread_mutex_lock(&lock);
    if (req[0] == 1) {
        pending = 1;
        pthread_cond_broadcast(&ready);
        while (!release_old) pthread_cond_wait(&ready, &lock);
    }
    pthread_mutex_unlock(&lock);
    memcpy(resp, req, len);
    return len;
}

int main(void) {
    int fds[2];
    assert(!socketpair(AF_UNIX, SOCK_DGRAM, 0, fds));
    alarm(5);
    enum { HEADER = sizeof(struct iphdr) + sizeof(struct udphdr) };
    _Alignas(uint32_t) unsigned char packet[HEADER + 19] = {0}, reply[sizeof(packet)];
    struct iphdr *ip = (void *)packet;
    struct udphdr *udp = (void *)(ip + 1);
    unsigned char *dns = packet + HEADER;
    const uint32_t virtual_ip = inet_addr("198.18.0.53"), resolver = inet_addr("192.0.2.7");
    ip->version = 4; ip->ihl = 5; ip->protocol = IPPROTO_UDP;
    ip->tot_len = htons(sizeof(packet)); ip->daddr = virtual_ip;
    udp->dest = htons(53); udp->source = htons(3000); udp->len = htons(sizeof(packet) - sizeof(*ip));
    dns[5] = 1; dns[12] = 1; dns[13] = 'a'; dns[16] = dns[18] = 1;
    mynet_smart_dns_tun_changed(fds[0]);
    assert(!mynet_smart_dns_consume(fds[0], packet, sizeof(packet)) && ip->daddr == virtual_ip);
    mynet_smart_dns_configure(1, "192.0.2.7");
    assert(!mynet_smart_dns_consume(fds[0], packet, sizeof(packet)) && ip->daddr == resolver);
    ip->saddr = resolver; ip->daddr = 0; udp->source = htons(53); dns[2] = 0x80;
    assert(!mynet_smart_dns_rewrite(packet, sizeof(packet), reply, sizeof(reply)));
    udp->dest = htons(3000);
    dns[1] = 1;
    assert(!mynet_smart_dns_rewrite(packet, sizeof(packet), reply, sizeof(reply)));
    dns[1] = 0;
    assert(!mynet_smart_dns_rewrite(packet, sizeof(packet), reply, sizeof(reply)-1));
    assert(mynet_smart_dns_rewrite(packet, sizeof(packet), reply, sizeof(reply)));
    assert(((struct iphdr *)reply)->saddr == virtual_ip && ip->saddr == resolver);

    assert(!mynet_smart_dns_rewrite(packet, sizeof(packet), reply, sizeof(reply)));
    dns[2] = 0; udp->dest = htons(53);
    ip->daddr = virtual_ip; udp->source = htons(3000); dns[13] = 'b'; dns[0] = 1;
    assert(mynet_smart_dns_consume(fds[0], packet, sizeof(packet)));
    pthread_mutex_lock(&lock);
    while (!pending) pthread_cond_wait(&ready, &lock);
    mynet_smart_dns_tun_changed(-1);
    mynet_smart_dns_tun_changed(fds[0]);
    release_old = 1;
    pthread_cond_broadcast(&ready);
    pthread_mutex_unlock(&lock);
    dns[0] = 2;
    assert(mynet_smart_dns_consume(fds[0], packet, sizeof(packet)));
    assert(read(fds[1], reply, sizeof(reply)) == sizeof(reply));
    assert(reply[HEADER] == 2 && ((struct iphdr *)reply)->saddr == virtual_ip);
    struct pollfd pfd = {.fd = fds[1], .events = POLLIN};
    assert(poll(&pfd, 1, 200) == 0);
    mynet_smart_dns_tun_changed(-1);
    close(fds[0]); close(fds[1]);
    puts("PASS smart DNS: disabled, rewrite, async reply, stale generation dropped");
}
