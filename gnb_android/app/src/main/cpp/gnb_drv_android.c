/*
 * Android VpnService TUN driver for OpenGNB 1.6.9
 *
 * Replaces Linux /dev/net/tun + ioctl setup with a pre-configured tun_fd
 * created by Android VpnService.Builder.establish(), and hooks bind_socket_if()
 * to call VpnService.protect(fd) on all GNB UDP sockets to prevent routing loops.
 */

#include <errno.h>
#include <stdint.h>
#include <unistd.h>

#if defined(__ANDROID__)
#include <android/log.h>
#define GNB_DRV_LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "GnbDrv", __VA_ARGS__)
#define GNB_DRV_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "GnbDrv", __VA_ARGS__)
#else
#include <stdio.h>
#define GNB_DRV_LOGI(...) do { printf(__VA_ARGS__); printf("\n"); } while (0)
#define GNB_DRV_LOGE(...) do { fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif

#include "gnb.h"
#include "gnb_tun_drv.h"

typedef int (*gnb_android_protect_fn)(int fd);

static volatile int g_android_tun_fd = -1;
static gnb_android_protect_fn g_protect_cb = NULL;

void gnb_android_set_tun_fd(int tun_fd) {
    g_android_tun_fd = tun_fd;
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
    rlen = read(gnb_core->tun_fd, buf, buf_size);
    return (int)rlen;
}

static int write_tun_android(gnb_core_t *gnb_core, void *buf, size_t buf_size) {
    ssize_t wlen;
    if (gnb_core->tun_fd < 0) {
        return -1;
    }
    wlen = write(gnb_core->tun_fd, buf, buf_size);
    return (int)wlen;
}

/*
 * Do NOT close tun_fd here: Kotlin VpnService owns the ParcelFileDescriptor
 * and closes it cleanly after nativeStop() returns.
 */
static int close_tun_android(gnb_core_t *gnb_core) {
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
