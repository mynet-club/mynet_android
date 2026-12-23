#pragma once
#include <stddef.h>

void mynet_smart_dns_configure(int enabled, const char *overseas_dns_ip);
void mynet_smart_dns_tun_changed(int fd);
int mynet_smart_dns_consume(int fd, void *packet, size_t len);
int mynet_smart_dns_rewrite(const void *packet, size_t len, void *scratch, size_t capacity);

/* Go bridge callbacks, only the app links them. */
int mynet_dns_should_proxy(const char *qname);
int mynet_dns_query_domestic(const unsigned char *req, int req_len, unsigned char *resp, int resp_cap);
