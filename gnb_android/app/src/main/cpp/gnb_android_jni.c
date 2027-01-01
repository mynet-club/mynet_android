/*
 * JNI bridge for MyNet GNB running inside Android VpnService (:vpn process)
 */

#ifdef MYNET_EMBED_UTCD
#include "mynet/utcd_embedded.h"
#endif
#include <errno.h>
#include <getopt.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

#include <jni.h>
#include <android/log.h>

#include "gnb.h"
#include "gnb_version.h"
#include "gnb_android.h"
#include "handoff_watch.h"
#include "mynet_smart_dns.h"
#include "gnb_core.h"
#include "gnb_extensions.h"
#if defined(MYNET_EMBED_UTCD) && !defined(GNB_NO_UTC)
#include "gnb_utc.h"
#endif
extern int agent_utc_prepare(const char *, const char *, int, char *, int, unsigned long long *, int *);
#ifdef MYNET_EMBED_UTCD
extern int agent_utc_tick(unsigned long long, int, int *);
extern void agent_utc_stop(unsigned long long);
static unsigned long long utc_active; /* generation protected by g_state_lock */
#endif
#include "gnb_conf_file.h"
#include "gnb_log.h"
#include "gnb_address.h"
#include "gnb_proxy.h"

#define LOG_TAG "GnbNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* Declared in upstream gnb_argv.c / gnb_drv_android.c */
extern gnb_conf_t *gnb_argv(int argc, char *argv[]);
extern gnb_pf_t *gnb_pf_mods[];

/* Required by upstream gnb_core.c (originally defined in src/cli/gnb.c) */
void log_out_description(gnb_log_ctx_t *log) {
    GNB_LOG1(log, GNB_LOG_ID_CORE, "%s\n", GNB_VERSION_STRING);
    GNB_LOG1(log, GNB_LOG_ID_CORE, "%s\n", GNB_COPYRIGHT_STRING);
    GNB_LOG1(log, GNB_LOG_ID_CORE, "Site: %s\n", GNB_URL_STRING);
    GNB_LOG1(log, GNB_LOG_ID_CORE, "%s\n", GNB_BUILD_STRING);
}

void show_description(void) {
    LOGI("%s", GNB_VERSION_STRING);
}

void setup_log_ctx(gnb_conf_t *conf, gnb_log_ctx_t *log) {
    log->output_type = GNB_LOG_OUTPUT_NONE;
    if ('\0' != conf->log_path[0]) {
        snprintf(log->log_file_path, PATH_MAX, "%s", conf->log_path);
        snprintf(log->log_file_name_std,   PATH_MAX + NAME_MAX, "%s/std.log",   conf->log_path);
        snprintf(log->log_file_name_debug, PATH_MAX + NAME_MAX, "%s/debug.log", conf->log_path);
        snprintf(log->log_file_name_error, PATH_MAX + NAME_MAX, "%s/error.log", conf->log_path);
        log->output_type |= GNB_LOG_OUTPUT_FILE;
    }

    if (GNB_LOG_LEVEL_UNSET == conf->console_log_level) {
        conf->console_log_level = GNB_LOG_LEVEL1;
    }
    if (GNB_LOG_LEVEL_UNSET == conf->file_log_level) {
        conf->file_log_level = GNB_LOG_LEVEL2;
    }
    if (GNB_LOG_LEVEL_UNSET == conf->udp_log_level) {
        conf->udp_log_level = GNB_LOG_LEVEL1;
    }

    const struct {
        int id;
        const char *name;
        uint8_t level;
    } table[] = {
        { GNB_LOG_ID_CORE,                  "CORE",          conf->core_log_level },
        { GNB_LOG_ID_PF,                    "PF",            conf->pf_log_level },
        { GNB_LOG_ID_MAIN_WORKER,           "MAIN",          conf->main_log_level },
        { GNB_LOG_ID_NODE_WORKER,           "NODE",          conf->node_log_level },
        { GNB_LOG_ID_INDEX_WORKER,          "INDEX",         conf->index_log_level },
        { GNB_LOG_ID_INDEX_SERVICE_WORKER,  "INDEX_SERVICE", conf->index_service_log_level },
        { GNB_LOG_ID_DETECT_WORKER,         "FULL_DETECT",   conf->detect_log_level },
    };

    for (size_t i = 0; i < sizeof(table) / sizeof(table[0]); i++) {
        int id = table[i].id;
        uint8_t lv = (GNB_LOG_LEVEL_UNSET != table[i].level) ? table[i].level : GNB_LOG_LEVEL1;
        snprintf(log->config_table[id].log_name, 20, "%s", table[i].name);
        log->config_table[id].console_level = lv;
        log->config_table[id].file_level    = (conf->file_log_level >= lv) ? lv : conf->file_log_level;
        log->config_table[id].udp_level     = GNB_LOG_LEVEL1;
    }

    log->log_udp_type = conf->log_udp_type;
    log->log_payload_type = GNB_PAYLOAD_TYPE_UDPLOG;
}

/* Global runtime state inside :vpn process */
static JavaVM *g_jvm = NULL;
static jclass g_bridge_cls = NULL;
static jmethodID g_protect_mid = NULL;

static pthread_mutex_t g_state_lock = PTHREAD_MUTEX_INITIALIZER;
static gnb_core_t *g_gnb_core = NULL;
static pthread_t g_loop_thread;
static int g_loop_started = 0;
static _Atomic int g_running = 0;
static _Atomic jlong stop_epoch;
static int bootstrapping;
static pthread_cond_t bootstrap_done = PTHREAD_COND_INITIALIZER;

JNIEXPORT jlong JNICALL
Java_club_mynet_gnb_GnbNative_nativeStopEpoch(JNIEnv *env, jclass clazz, jboolean cancel) {
    (void)env;
    (void)clazz;
    if (cancel) return atomic_fetch_add(&stop_epoch, 1) + 1;
    return atomic_load(&stop_epoch);
}
static pthread_cond_t g_loop_wake;
static pthread_once_t g_loop_wake_once = PTHREAD_ONCE_INIT;

static void init_loop_wake_cond(void) {
    pthread_condattr_t attr;
    pthread_condattr_init(&attr);
    pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
    pthread_cond_init(&g_loop_wake, &attr);
    pthread_condattr_destroy(&attr);
}

static int64_t monotonic_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000L);
}

// Ownership transfers from ParcelFileDescriptor.detachFd() only during nativeStop.
// close_tun runs synchronously after all packet workers have quiesced.
static _Thread_local int stopping_fd = -1;
static _Thread_local int64_t stop_begin_ms = 0;
static void release_stopping_fd(void) {
    if (stopping_fd >= 0) {
        close(stopping_fd);
        stopping_fd = -1;
        int64_t elapsed = stop_begin_ms > 0 ? (monotonic_now_ms() - stop_begin_ms) : 0;
        LOGI("TUN released in %lldms", (long long)elapsed);
    }
}

static void signal_alrm_handler(int signum) {
    (void)signum;
}

static handoff_window unanswered_requests;
static peer_watch stalled_peers;

unsigned mynet_android_peer_missed(uint32_t addr) {
    return peer_missed(&stalled_peers, addr, (uint32_t)(monotonic_now_ms() / 1000));
}
static _Atomic int64_t last_request_ms;
static int64_t watch_until_ms;

// Session counters only. Do not persist packet contents or host identifiers.
static atomic_uint raw_ip, invalid_udp, delivered_ip, wrong_source, bad_header;
static uint32_t local_tun_ip;
void mynet_rx_observe(int valid, int ipframe) {
    if (!valid) atomic_fetch_add(&invalid_udp, 1);
    if (ipframe) atomic_fetch_add(&raw_ip, 1);
}

static void inspect_ipv4(const unsigned char *p, size_t len) {
    if (len < 20 || p[0] >> 4 != 4) return;
    size_t h = (p[0] & 15) * 4;
    if (h < 20 || h > len) return;
    if (memcmp(p + 12, &local_tun_ip, 4)) atomic_fetch_add(&wrong_source, 1);
    unsigned sum = 0;
    for (size_t i = 0; i < h; i += 2) sum += ((unsigned)p[i] << 8) | p[i+1];
    while (sum >> 16) sum = (sum & 0xffff) + (sum >> 16);
    if (sum != 65535) atomic_fetch_add(&bad_header, 1);
}

static int observe_read(int fd, void *packet, size_t length) {
    if (mynet_smart_dns_consume(fd, packet, length)) return 1;
    inspect_ipv4(packet, length);
    if (mobile_expects_reply(packet, length)) {
        int64_t now = monotonic_now_ms();
        uint32_t dst;
        memcpy(&dst, (const uint8_t *)packet + 16, sizeof dst);
        peer_request(&stalled_peers, dst, (uint32_t)(now / 1000));
        if (atomic_load(&unanswered_requests.disarmed)) return 0;
        atomic_store(&last_request_ms, now);
        if (now > watch_until_ms) {
            atomic_store(&unanswered_requests.disarmed, 1);
            return 0;
        }
        window_request(&unanswered_requests, packet, length);
    }
    return 0;
}

static int observe_write(const void *packet, size_t length, void *tmp, size_t capacity) {
    if (length >= 20 && (*(const uint8_t *)packet >> 4) == 4) {
        uint32_t src;
        memcpy(&src, (const uint8_t *)packet + 12, sizeof src);
        peer_reply(&stalled_peers, src);
    }
    atomic_fetch_add(&delivered_ip, 1);
    window_delivery(&unanswered_requests, packet, length);
    return mynet_smart_dns_rewrite(packet, length, tmp, capacity);
}

JNIEXPORT jint JNICALL
Java_club_mynet_gnb_GnbNative_nativeUnansweredRequests(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (monotonic_now_ms() - atomic_load(&last_request_ms) > 4000) return 0;
    return window_unanswered(&unanswered_requests);
}

static int jni_protect_socket(int fd) {
    if (NULL == g_jvm || NULL == g_bridge_cls || NULL == g_protect_mid) {
        return 0;
    }
    JNIEnv *env = NULL;
    int need_detach = 0;
    jint rc = (*g_jvm)->GetEnv(g_jvm, (void **)&env, JNI_VERSION_1_6);
    if (rc == JNI_EDETACHED) {
        if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) != JNI_OK) {
            return 0;
        }
        need_detach = 1;
    } else if (rc != JNI_OK) {
        return 0;
    }

    jboolean ok = (*env)->CallStaticBooleanMethod(env, g_bridge_cls, g_protect_mid, (jint)fd);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        ok = JNI_FALSE;
    }

    if (need_detach) {
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
    return ok == JNI_TRUE ? 1 : 0;
}

#include "mobile_exit.h"
#include "mobile_handoff.h"
static mobile_handoff handoff;

static unsigned short exit_order[GNB_PROXY_MAX_EXITS];
static uint64_t session_start;
static mobile_exit_schedule paused_schedule;

// Run on the node worker, after the normal ticket and path checks. With UTC
// paused there is no policy table to signal. Never install a synthetic one.
gnb_node_t *mynet_android_confirm(gnb_core_t *core) {
    gnb_node_t *native = gnb_ext_probe_confirm(core);
    if (native || core->utc_policy || !g_exits.count || !core->local_node ||
        !core->conf->direct_forwarding || core->conf->lite_mode ||
        (core->local_node->type & GNB_NODE_TYPE_SLIENCE) ||
        core->ctl_block->core_zone->gnb_core_flag != GNB_CORE_FLAG_START) return native;
    uint64_t elapsed = (monotonic_now_ms() - session_start) / 1000;
    if (!elapsed || elapsed >= EXIT_STARTUP_SECONDS || !gnb_proxy_is_client()) return NULL;
    for (size_t j = 0; j < g_exits.count; ++j) {
        if (paused_schedule.attempts[j] >= 2 || elapsed < paused_schedule.next[j]) continue;
        paused_schedule.next[j] = elapsed + 1;
        uint64_t id = g_exits.ids[j];
        gnb_node_t *peer = GNB_HASH32_UINT64_GET_PTR(core->uuid_node_map, id);
        if (!peer || id == core->local_node->uuid64 ||
            !mynet_mobile_exit_due(peer, core->now_time_sec) ||
            gnb_utc_action(core, id) != GNB_UTC_NATIVE || !gnb_ext_probe_discovery(core, id) ||
            gnb_ext_probe_ticket(core, core->local_node->uuid64, id) ||
            !gnb_ext_probe_consume_budget(core, id)) continue;
        paused_schedule.attempts[j]++;
        paused_schedule.next[j] = elapsed + 6;
        return peer;
    }
    return NULL;
}

static void prepare_default_exits(int enabled) {
    uint64_t ids[GNB_PROXY_MAX_EXITS];
    size_t count = 0;
    // Snapshot before the first worker starts. Never retain config pointers.
    const gnb_proxy_cfg_t *cfg = enabled && gnb_proxy_is_client() ? gnb_proxy_cfg_active() : NULL;
    for (int i = 0; cfg && i < cfg->group_count; ++i) {
        const gnb_proxy_group_t *group = &cfg->groups[i];
        if (!group->is_default) continue;
        for (int j = 0; j < group->n_exits && count < GNB_PROXY_MAX_EXITS; ++j) {
            if (!group->exits[j].uuid64) continue;
            ids[count] = group->exits[j].uuid64;
            exit_order[count++] = group->exits[j].order;
        }
        break;
    }
    mobile_exit_begin(ids, count);
    memset(&paused_schedule, 0, sizeof(paused_schedule));
    session_start = monotonic_now_ms();
}

static void *android_primary_loop(void *arg) {
    pthread_setname_np(pthread_self(), "gnb_loop");
    gnb_core_t *core = (gnb_core_t *)arg;
    pthread_once(&g_loop_wake_once, init_loop_wake_cond);
    LOGI("android_primary_loop started");
    mobile_exit_schedule schedule = {0};
    unsigned tick = 0;
    int last_path[GNB_PROXY_MAX_EXITS] = {0};
    uint64_t last_tx[GNB_PROXY_MAX_EXITS] = {0}, last_rx[GNB_PROXY_MAX_EXITS] = {0};
    while (atomic_load(&g_running) && NULL != core &&
           GNB_CORE_FLAG_START == core->ctl_block->core_zone->gnb_core_flag) {
        if (0 == gettimeofday(&core->now_timeval, NULL)) {
            core->now_time_sec  = (uint64_t)core->now_timeval.tv_sec;
            core->now_time_usec = (uint64_t)core->now_timeval.tv_sec * 1000000ULL +
                                  (uint64_t)core->now_timeval.tv_usec;
            core->ctl_block->status_zone->keep_alive_ts_sec = core->now_time_sec;
        }
        gnb_log_file_open_rotate(core->log, 0);
        mobile_exit_tick(core, &schedule, tick);
        if (tick <= 300 && tick % 3 == 0 && g_exits.count) {
            LOGI("rxstats t=%u frames=%u invalid=%u tun=%u wrong_src=%u bad_header=%u", tick,
                 atomic_load(&raw_ip), atomic_load(&invalid_udp), atomic_load(&delivered_ip),
                 atomic_load(&wrong_source), atomic_load(&bad_header));
        }
        for (size_t j = 0; j < g_exits.count && tick <= 300; ++j) {
            gnb_node_t *peer = GNB_HASH32_UINT64_GET_PTR(core->uuid_node_map, g_exits.ids[j]);
            if (!peer) continue;
            if (tick % 3 == 0 && (peer->in_bytes != last_tx[j] || peer->out_bytes != last_rx[j])) {
                last_tx[j] = peer->in_bytes;
                last_rx[j] = peer->out_bytes;
                LOGI("exit[%zu] t=%u tx=%llu rx=%llu ingress_known=%d closed=%d stale=%d", j, tick,
                     (unsigned long long)last_tx[j], (unsigned long long)last_rx[j],
                     !!(peer->udp_addr_status & GNB_NODE_INGRESS_KNOWN),
                     !!(peer->udp_addr_status & GNB_NODE_INGRESS_CLOSED),
                     !!GNB_NODE_PROXY_STALE(peer->udp_addr_status));
            }
            int path = mynet_mobile_relay_active(peer, core->now_time_sec) ? 1 :
                       mynet_mobile_measured_family(peer, core->now_time_sec);
            if (path != last_path[j]) {
                LOGI("exit[%zu] t=%u path=%s", j, tick,
                     path == 1 ? "relay" : path == 4 ? "ipv4" : path == 6 ? "ipv6" : "unconfirmed");
                last_path[j] = path;
            }
        }
        unsigned steps = tick && tick < EXIT_STARTUP_SECONDS && g_exits.count ? 10 : 1;
        struct timespec deadline;
        clock_gettime(CLOCK_MONOTONIC, &deadline);
        for (unsigned i = 0; i < steps && atomic_load(&g_running); ++i) {
            if (steps > 1 && i < g_exits.count) retry_exit_probe(core, i, tick);
            deadline.tv_nsec += 1000000000L / steps;
            if (deadline.tv_nsec >= 1000000000L) {
                deadline.tv_nsec -= 1000000000L;
                deadline.tv_sec++;
            }
            pthread_mutex_lock(&g_state_lock);
            if (atomic_load(&g_running)) pthread_cond_timedwait(&g_loop_wake, &g_state_lock, &deadline);
            pthread_mutex_unlock(&g_state_lock);
        }
        ++tick;
    }
    LOGI("android_primary_loop exited");
    return NULL;
}

static void install_signals(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = signal_alrm_handler;
    sigemptyset(&sa.sa_mask);
    /* Do NOT set SA_RESTART so SIGALRM wakes select() cleanly */
    sa.sa_flags = 0;
    sigaction(SIGALRM, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_jvm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT jint JNICALL
Java_club_mynet_gnb_GnbNative_nativeStart(
        JNIEnv *env,
        jclass clazz,
        jstring jConfDir,
        jstring jRunDir,
        jint tunFd, jlong epoch, jboolean useExits) {
    pthread_once(&g_loop_wake_once, init_loop_wake_cond);
    int64_t start_ms = monotonic_now_ms();
    pthread_mutex_lock(&g_state_lock);
    if (bootstrapping || epoch != atomic_load(&stop_epoch) || atomic_load(&g_running) || NULL != g_gnb_core) {
        LOGW("nativeStart ignored: already running");
        pthread_mutex_unlock(&g_state_lock);
        return -1;
    }

    if (NULL == g_bridge_cls) {
        g_bridge_cls = (jclass)(*env)->NewGlobalRef(env, clazz);
        g_protect_mid = (*env)->GetStaticMethodID(env, g_bridge_cls, "protectSocketFromNative", "(I)Z");
    }

    const char *conf_dir = (*env)->GetStringUTFChars(env, jConfDir, NULL);
    const char *run_dir  = (*env)->GetStringUTFChars(env, jRunDir, NULL);
    if (NULL == conf_dir || NULL == run_dir) {
        if (conf_dir) (*env)->ReleaseStringUTFChars(env, jConfDir, conf_dir);
        if (run_dir)  (*env)->ReleaseStringUTFChars(env, jRunDir, run_dir);
        pthread_mutex_unlock(&g_state_lock);
        return -2;
    }

    char map_file[PATH_MAX];
    char pid_file[PATH_MAX];
    char log_dir[PATH_MAX];
    char cache_file[PATH_MAX];
    snprintf(map_file,   sizeof(map_file),   "%s/gnb.map",      run_dir);
    snprintf(pid_file,   sizeof(pid_file),   "%s/gnb.pid",      run_dir);
    snprintf(log_dir,    sizeof(log_dir),    "%s/logs",         run_dir);
    snprintf(cache_file, sizeof(cache_file), "%s/node_cache.dump", run_dir);
    mkdir(run_dir, 0700);
    mkdir(log_dir, 0700);

    LOGI("Starting " GNB_VERSION_STRING ": conf=%s run=%s tunFd=%d", conf_dir, run_dir, (int)tunFd);

    install_signals();
    const gnb_android_ops_t ops = {
        .protect_socket = jni_protect_socket,
        .tun_changed = mynet_smart_dns_tun_changed,
        .tun_closed = release_stopping_fd,
        .consume_read = observe_read,
        .rewrite_write = observe_write,
    };
    window_reset(&unanswered_requests);
    for (size_t i = 0; i < 32; ++i) atomic_store(&stalled_peers.slot[i], 0);
    atomic_store(&last_request_ms, 0);
    gnb_android_set_ops(&ops);
    gnb_android_set_tun_fd((int)tunFd);

    /* Reset getopt_long global state for repeated start/stop cycles */
    optind = 1;
    opterr = 0;

    char *argv_buf[] = {
        "gnb",
        "-c", (char *)conf_dir,
        "-b", map_file,
        "--pid-file", pid_file,
        "--log-file-path", log_dir,
        "--node-cache-file", cache_file,
        "--file-log-level=2",
        NULL
    };
    int argc_cnt = (int)(sizeof(argv_buf) / sizeof(argv_buf[0])) - 1;

    gnb_conf_t *conf = gnb_argv(argc_cnt, argv_buf);
    (*env)->ReleaseStringUTFChars(env, jConfDir, conf_dir);
    (*env)->ReleaseStringUTFChars(env, jRunDir, run_dir);

    if (NULL == conf) {
        LOGE("gnb_argv failed");
        gnb_android_set_tun_fd(-1);
        pthread_mutex_unlock(&g_state_lock);
        return -3;
    }

    conf->daemon = 0;
    conf->restore = GNB_CORE_NEW;
    if (0 == conf->lite_mode) {
        local_node_file_config(conf);
    }

    gnb_core_t *core = gnb_core_create(conf);
    free(conf);

    if (NULL == core) {
        LOGE("gnb_core_create returned NULL");
        gnb_android_set_tun_fd(-1);
        pthread_mutex_unlock(&g_state_lock);
        return -4;
    }

    /* Only the Agent may select ordinary mode or supply a daemon path. */
    gnb_utc_startup_t startup = {0};
    char path[4096] = {0};
    unsigned long long generation = 0;
    int history = -1;
    int launch = gnb_extensions_utc_startup(core, 0, &startup) ? -1 :
        agent_utc_prepare(startup.directory, startup.boot_id, startup.managed,
                          path, sizeof(path), &generation, &history);
    int utc_rc = launch == 0 && !history && !startup.managed ? 0 : EACCES;
    LOGI("UTC launch=%d history=%d", launch, history);
#ifdef MYNET_EMBED_UTCD
#if defined(MYNET_HAS_UTC_PAUSE) && !defined(GNB_NO_UTC)
    if (launch == 2 && !generation && !*path && !gnb_extensions_utc_pause(core))
        utc_rc = 0;
#endif
    if (launch == 1 && generation) {
        utc_active = generation;
        if (*path && !gnb_extensions_utc_startup(core, 1, &startup)) {
            bootstrapping = 1;
            pthread_mutex_unlock(&g_state_lock);
            utc_rc = mn_utcd_start(path, jni_protect_socket);
            if (!utc_rc) {
                utc_rc = ETIMEDOUT;
                int last = -100, last_stage = -1;
                int64_t deadline = monotonic_now_ms() + 30000;
                while (epoch == atomic_load(&stop_epoch) && mn_utcd_running() && monotonic_now_ms() < deadline) {
                    /* No GNB workers yet. Transfer polling to primary only on ACK. */
                    gnb_extensions_tick(core);
                    if (gnb_extensions_utc_startup(core, 0, &startup)) break;
                    int stage = 0;
                    int tick = agent_utc_tick(generation, mn_utcd_running(), &stage);
                    if (tick != last || stage != last_stage) {
                        LOGI("UTC tick=%d stage=%d policy=%s", tick, stage, startup.reason);
                        last = tick;
                        last_stage = stage;
                    }
                    if (tick != 0 && tick != 1) { utc_rc = EACCES; break; }
                    if (tick == 1 && startup.applied && mn_utcd_running()) {
                        utc_rc = 0;
                        break;
                    }
                    usleep(200000);
                }
            }
            pthread_mutex_lock(&g_state_lock);
            bootstrapping = 0;
            pthread_cond_broadcast(&bootstrap_done);
        }
    }
#endif
    if (epoch != atomic_load(&stop_epoch)) utc_rc = ECANCELED;
    if (utc_rc) {
#ifdef MYNET_EMBED_UTCD
        if (utc_active) { mn_utcd_stop(); agent_utc_stop(utc_active); utc_active = 0; }
#endif
        LOGE("managed UTC initialization failed rc=%d history=%d", utc_rc, history);
        gnb_core_release(core);
        gnb_android_set_tun_fd(-1);
        pthread_mutex_unlock(&g_state_lock);
        return -6;
    }
    LOGI("UTC startup=%s", launch == 1 ? "applied" : launch == 2 ? "paused-native" : "ordinary");
    gettimeofday(&core->now_timeval, NULL);
    core->now_time_sec  = (uint64_t)core->now_timeval.tv_sec;
    core->now_time_usec = (uint64_t)core->now_timeval.tv_sec * 1000000ULL +
                          (uint64_t)core->now_timeval.tv_usec;
    core->ctl_block->core_zone->gnb_core_flag = GNB_CORE_FLAG_START;

    watch_until_ms = monotonic_now_ms() + 40000;
    prepare_default_exits(useExits);
    local_tun_ip = core->local_node->tun_addr4.s_addr;
    atomic_store(&raw_ip, 0);
    atomic_store(&invalid_udp, 0);
    atomic_store(&delivered_ip, 0);
    atomic_store(&wrong_source, 0);
    atomic_store(&bad_header, 0);
    size_t saved = handoff.count;
    size_t restored = mobile_restore_hops(&handoff, core);
    LOGI("handoff relay entries restored=%zu saved=%zu", restored, saved);
#ifdef GNB_CORE_START_RETURNS_STATUS
    if (gnb_core_start(core) != 0) {
        /* TUN failed before the workers started. Never publish this core. */
        core->ctl_block->core_zone->gnb_core_flag = GNB_CORE_FLAG_STOP;
#ifdef MYNET_EMBED_UTCD
        if (utc_active) { mn_utcd_stop(); agent_utc_stop(utc_active); utc_active = 0; }
#endif
        watch_until_ms = 0;
        gnb_core_release(core);
        gnb_android_set_tun_fd(-1);
        pthread_mutex_unlock(&g_state_lock);
        return -5;
    }
#else
    /* Historical mobile pins expose a void startup API. */
    gnb_core_start(core);
#endif

    g_gnb_core = core;
    atomic_store(&g_running, 1);
    if (0 != pthread_create(&g_loop_thread, NULL, android_primary_loop, core)) {
        LOGE("failed to start android_primary_loop thread");
        atomic_store(&g_running, 0);
        g_loop_started = 0;
        gnb_core_stop(core);
        gnb_core_release(core);
        g_gnb_core = NULL;
        gnb_android_set_tun_fd(-1);
#ifdef MYNET_EMBED_UTCD
        if (utc_active) { mn_utcd_stop(); agent_utc_stop(utc_active); utc_active = 0; }
#endif
        pthread_mutex_unlock(&g_state_lock);
        return -5;
    }
    g_loop_started = 1;

    LOGI("OpenGNB started in %lldms: local_uuid=%llu proxy_enabled=%d proxy_client=%d groups=%d",
         (long long)(monotonic_now_ms() - start_ms),
         (unsigned long long)core->local_node->uuid64,
         gnb_proxy_enabled(), gnb_proxy_is_client(),
         gnb_proxy_cfg_active() ? gnb_proxy_cfg_active()->group_count : 0);
    pthread_mutex_unlock(&g_state_lock);
    return 0;
}

JNIEXPORT void JNICALL
Java_club_mynet_gnb_GnbNative_nativeStop(JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    pthread_once(&g_loop_wake_once, init_loop_wake_cond);
    atomic_fetch_add(&stop_epoch, 1);
    pthread_mutex_lock(&g_state_lock);
    while (bootstrapping) pthread_cond_wait(&bootstrap_done, &g_state_lock);
    stop_begin_ms = monotonic_now_ms();
    handoff.count = 0;
    stopping_fd = fd;
    gnb_android_set_tun_fd(-1);
    if (!atomic_load(&g_running) && NULL == g_gnb_core) {
        release_stopping_fd();
        stop_begin_ms = 0;
        pthread_mutex_unlock(&g_state_lock);
        return;
    }
    LOGI("Stopping OpenGNB...");
    atomic_store(&g_running, 0);
    if (NULL != g_gnb_core && NULL != g_gnb_core->ctl_block && NULL != g_gnb_core->ctl_block->core_zone) {
        g_gnb_core->ctl_block->core_zone->gnb_core_flag = GNB_CORE_FLAG_STOP;
    }
    pthread_cond_signal(&g_loop_wake);
    gnb_core_t *core = g_gnb_core;
    int should_join = g_loop_started;
    g_loop_started = 0;
    pthread_mutex_unlock(&g_state_lock);

    if (should_join) {
        pthread_join(g_loop_thread, NULL);
    }

    pthread_mutex_lock(&g_state_lock);
    if (NULL != core) {
        gnb_core_stop(core);
        if (fd < 0) mobile_save_hops(&handoff, core);
        gnb_core_release(core);
    }
    g_gnb_core = NULL;
#ifdef MYNET_EMBED_UTCD
    if (utc_active) { mn_utcd_stop(); agent_utc_stop(utc_active); utc_active = 0; }
#endif
    release_stopping_fd();
    LOGI("OpenGNB stopped cleanly in %lldms", (long long)(monotonic_now_ms() - stop_begin_ms));
    stop_begin_ms = 0;
    pthread_mutex_unlock(&g_state_lock);
}

JNIEXPORT jboolean JNICALL
Java_club_mynet_gnb_GnbNative_nativeIsRunning(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return atomic_load(&g_running) ? JNI_TRUE : JNI_FALSE;
}

#include "peer_link.h"
#include "mobile_path_display.h"

static peer_link_t node_link(const gnb_node_t *n, uint64_t now) {
    int family = mynet_mobile_measured_family(n, now);
    return peer_link(now,
        family == 4 ? n->addr4_update_ts_sec : 0,
        family == 6 ? n->addr6_update_ts_sec : 0,
        n->last_relay_nodeid ? n->last_relay_node_ts_sec : 0, n->relay_receive_ts_sec);
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_GnbNative_nativeGetStatusSummary(JNIEnv *env, jclass clazz) {
    (void)clazz;
    char buf[1024];
    buf[0] = '\0';

    if (pthread_mutex_trylock(&g_state_lock) != 0) {
        return (*env)->NewStringUTF(env, "STOPPED");
    }
    if (!g_running || NULL == g_gnb_core || NULL == g_gnb_core->ctl_block) {
        snprintf(buf, sizeof(buf), "STOPPED");
    } else {
        gnb_ctl_block_t *ctl = g_gnb_core->ctl_block;
        uint64_t node_num = ctl->node_zone ? ctl->node_zone->node_num : 0;
        uint64_t online = 0;
        uint64_t in_bytes = 0;
        uint64_t out_bytes = 0;
        for (uint64_t i = 0; i < node_num; i++) {
            gnb_node_t *n = &ctl->node_zone->node[i];
            if (n->uuid64 == g_gnb_core->local_node->uuid64) {
                continue;
            }
            if (node_link(n, time(NULL)) != LINK_DOWN) {
                online++;
            }
            // The native per-peer counters describe traffic at the peer.
            in_bytes  += n->out_bytes;
            out_bytes += n->in_bytes;
        }
        char ip4[GNB_IP6_PORT_STRING_SIZE];
        gnb_in4_addr_str(&g_gnb_core->local_node->tun_addr4, ip4, 0);
        snprintf(buf, sizeof(buf),
                 "RUNNING | uuid=%llu | ip=%s | peers=%llu/%llu online | rx=%lluB tx=%lluB",
                 (unsigned long long)g_gnb_core->local_node->uuid64,
                 ip4,
                 (unsigned long long)online,
                 (unsigned long long)(node_num > 0 ? node_num - 1 : 0),
                 (unsigned long long)in_bytes,
                 (unsigned long long)out_bytes);
    }
    pthread_mutex_unlock(&g_state_lock);
    return (*env)->NewStringUTF(env, buf);
}

static int is_public_ipv4(uint32_t addr_nbo) {
    uint32_t h = ntohl(addr_nbo);
    uint8_t a = (uint8_t)(h >> 24);
    uint8_t b = (uint8_t)((h >> 16) & 0xFF);
    if (a == 0 || a == 10 || a == 127) return 0;
    if (a == 100 && (b >= 64 && b <= 127)) return 0;
    if (a == 169 && b == 254) return 0;
    if (a == 172 && (b >= 16 && b <= 31)) return 0;
    if (a == 192 && b == 168) return 0;
    if (a >= 224) return 0;
    return 1;
}

JNIEXPORT void JNICALL
Java_club_mynet_gnb_GnbNative_nativeLanContext(JNIEnv *env, jclass clazz, jint localV4, jint gatewayV4, jlong networkHandle) {
    (void)env; (void)clazz;
#ifdef GNB_ANDROID_WIFI_CONTEXT
    if (pthread_mutex_trylock(&g_state_lock) != 0) return;
    if (g_running && g_gnb_core)
        gnb_android_wifi_context(g_gnb_core,(uint32_t)localV4,(uint32_t)gatewayV4
#if GNB_ANDROID_WIFI_CONTEXT >= 2
            ,(uint64_t)networkHandle
#endif
        );
    pthread_mutex_unlock(&g_state_lock);
#else
    (void)localV4; (void)gatewayV4;
#endif
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_GnbNative_nativePeerSnapshot(JNIEnv *env, jclass clazz, jint localV4, jint gatewayV4, jlong networkHandle) {
    (void)clazz;
    char buf[16384];
    size_t off = 0;

    if (pthread_mutex_trylock(&g_state_lock) != 0) {
        return (*env)->NewStringUTF(env, "[]");
    }
    if (!g_running || NULL == g_gnb_core || NULL == g_gnb_core->ctl_block ||
        NULL == g_gnb_core->ctl_block->node_zone) {
        pthread_mutex_unlock(&g_state_lock);
        return (*env)->NewStringUTF(env, "[]");
    }

#ifdef GNB_ANDROID_WIFI_CONTEXT
    gnb_android_wifi_context(g_gnb_core,(uint32_t)localV4,(uint32_t)gatewayV4
#if GNB_ANDROID_WIFI_CONTEXT >= 2
            ,(uint64_t)networkHandle
#endif
        );
#endif
    gnb_ctl_block_t *ctl = g_gnb_core->ctl_block;
    uint64_t node_num = ctl->node_zone->node_num;
    uint64_t local_uuid = g_gnb_core->local_node->uuid64;

    off += (size_t)snprintf(buf + off, sizeof(buf) - off, "[");
    struct ifaddrs *interfaces = NULL;
    if (getifaddrs(&interfaces) != 0) interfaces = NULL;
    int first = 1;
    for (uint64_t i = 0; i < node_num && off + 400 < sizeof(buf); i++) {
        gnb_node_t *n = &ctl->node_zone->node[i];
        if (n->uuid64 == local_uuid) {
            continue;
        }
        char ip4[GNB_IP6_PORT_STRING_SIZE];
        gnb_in4_addr_str(&n->tun_addr4, ip4, 0);
        char wan_ip4[GNB_IP6_PORT_STRING_SIZE];
        wan_ip4[0] = '\0';
        if (n->udp_sockaddr4.sin_addr.s_addr != 0 && is_public_ipv4(n->udp_sockaddr4.sin_addr.s_addr)) {
            gnb_in4_addr_str(&n->udp_sockaddr4.sin_addr, wan_ip4, 0);
        } else if (n->detect_addr4.s_addr != 0 && is_public_ipv4(n->detect_addr4.s_addr)) {
            gnb_in4_addr_str(&n->detect_addr4, wan_ip4, 0);
        } else {
            const gnb_address_list_t *lists[3] = {
                (const gnb_address_list_t *)n->dynamic_address_block,
                (const gnb_address_list_t *)n->static_address_block,
                (const gnb_address_list_t *)n->resolv_address_block
            };
            for (int li = 0; li < 3 && wan_ip4[0] == '\0'; li++) {
                const gnb_address_list_t *al = lists[li];
                if (al != NULL && al->num > 0) {
                    for (size_t ai = 0; ai < al->num; ai++) {
                        if (al->array[ai].type == AF_INET) {
                            struct in_addr a4;
                            memcpy(&a4, al->array[ai].m_address4, sizeof(a4));
                            if (a4.s_addr != 0 && is_public_ipv4(a4.s_addr)) {
                                gnb_in4_addr_str(&a4, wan_ip4, 0);
                                break;
                            }
                        }
                    }
                }
            }
        }
        peer_link_t link = node_link(n, time(NULL));
        int direct = link == LINK_V4 || link == LINK_V6;
        const char *transport = "";
#if defined(MYNET_EMBED_UTCD) && !defined(GNB_NO_UTC)
        if ((direct || link == LINK_RELAY) && utc_active && mn_utcd_running() &&
            gnb_utc_action(g_gnb_core, n->uuid64) == GNB_UTC_FORWARD)
            transport = "utc_tcp";
#endif
        int order = -1;
        for (size_t j = 0; j < g_exits.count; ++j)
            if (g_exits.ids[j] == n->uuid64) order = exit_order[j];
        uint64_t now = time(NULL);
        uint64_t seen = link == LINK_V6 ? n->addr6_update_ts_sec : link == LINK_V4 ? n->addr4_update_ts_sec : 0;
        if (link == LINK_RELAY) {
            seen = fresh_rx(now, n->relay_receive_ts_sec);
            uint64_t routed = n->last_relay_nodeid ? fresh_rx(now, n->last_relay_node_ts_sec) : 0;
            if (routed > seen) seen = routed;
        }
#ifdef GNB_PROXY_EXIT_READY_API
        int eligible = order >= 0 && gnb_proxy_exit_ready(g_gnb_core, n->uuid64);
#else
        int eligible = order >= 0 && n->tun_addr4.s_addr && gnb_proxy_is_client() &&
            ((direct && now >= seen && now - seen <= GNB_PROXY_PONG_TTL_SEC &&
              (!n->addr4_update_ts_sec || now - n->addr4_update_ts_sec <= GNB_PROXY_PONG_TTL_SEC)) ||
             (link == LINK_RELAY && gnb_extensions_allow_relay(g_gnb_core, n->uuid64)));
#endif
        long long latency_ms = (link == LINK_V4 ? n->addr4_ping_latency_usec :
                                link == LINK_V6 ? n->addr6_ping_latency_usec : 0) / 1000;
        if (latency_ms < 0) {
            latency_ms = 0;
        }
        /* A NAT hairpin also has an on-link endpoint. Old cores without
         * per-peer signed evidence must fall back to the ordinary label. */
        int local_reply = 0;
#ifdef GNB_ANDROID_LOCAL_REPLY
        local_reply = gnb_android_local_reply(g_gnb_core,i,(uint32_t)localV4,(uint32_t)gatewayV4);
#endif
        int discovered = 0;
#if GNB_ANDROID_WIFI_CONTEXT >= 2
        discovered = gnb_android_lan_discovered(g_gnb_core,i,link != LINK_DOWN);
#endif
        int notice = 0;
#ifdef GNB_ANDROID_LAN_NOTICE
        notice = gnb_android_lan_notice(g_gnb_core,i,(uint32_t)localV4);
#endif
        int lan = 0;
#ifdef GNB_ANDROID_WIFI_PROOF
        lan = link == LINK_V4 && !transport[0] &&
            !(n->node_relay_mode & GNB_NODE_RELAY_FORCE) &&
            gnb_utc_action(g_gnb_core, n->uuid64) == GNB_UTC_NATIVE &&
            mobile_wifi_endpoint(interfaces, n->udp_sockaddr4) &&
            gnb_android_wifi_proven(g_gnb_core, i, (uint32_t)localV4, (uint32_t)gatewayV4,
                ntohl(n->udp_sockaddr4.sin_addr.s_addr), ntohs(n->udp_sockaddr4.sin_port));
#else
        (void)localV4;
        (void)gatewayV4;
#endif
#ifdef GNB_WIFI_LABEL_DIAG
        /* Bounded, local test diagnostics. Never used for admission. */
        static uint64_t reported[256];
        static unsigned samples;
        unsigned tail=ntohl(n->tun_addr4.s_addr)&255;
        if (samples<600 && ((tail>=181 && tail<=184) || tail==189 || tail==194) && now>=reported[tail]+5) {
            ++samples;
            reported[tail]=now;
            const char *reason=link!=LINK_V4?"no-direct-v4":transport[0]?"transport":
                (!localV4 || !gatewayV4)?"wifi-unknown":
                ntohl(n->udp_sockaddr4.sin_addr.s_addr)==(uint32_t)gatewayV4?"gateway":
                !mobile_wifi_endpoint(interfaces,n->udp_sockaddr4)?"off-link":
                lan?"verified":"on-link-unverified";
            __android_log_print(ANDROID_LOG_INFO,"WifiProof","peer=%u path=%s lan=%d notice=%d local_reply=%d discovered=%d",tail,reason,lan,notice,local_reply,discovered);
        }
#endif
        off += (size_t)snprintf(buf + off, sizeof(buf) - off,
                 "%s{\"id\":\"%llu\",\"ip\":\"%s\",\"wan_ip\":\"%s\",\"transport\":\"%s\",\"connection_status\":\"%s\",\"direct\":%s,\"lan_direct\":%s,\"lan_notice\":%s,\"local_reply\":%s,\"lan_discovered\":%s,\"latency_ms\":%lld,"
                 "\"rx\":%llu,\"tx\":%llu,\"last_seen\":%llu,\"exit_order\":%d,\"exit_ready\":%s,\"session\":%llu}",
                 first ? "" : ",",
                 (unsigned long long)n->uuid64,
                 ip4,
                 wan_ip4,
                 transport,
                 direct ? "direct" : link == LINK_RELAY ? "relay" : "disconnected",
                 direct ? "true" : "false", lan ? "true" : "false", notice ? "true" : "false",
                 local_reply ? "true" : "false", discovered ? "true" : "false", latency_ms,
                 (unsigned long long)n->out_bytes,
                 (unsigned long long)n->in_bytes,
                 (unsigned long long)seen, order, eligible ? "true" : "false",
                 (unsigned long long)session_start);
        first = 0;
    }
    if (interfaces) freeifaddrs(interfaces);
    snprintf(buf + off, sizeof(buf) - off, "]");
    pthread_mutex_unlock(&g_state_lock);
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT void JNICALL
Java_club_mynet_gnb_GnbNative_nativeSetSmartDns(JNIEnv *env, jclass clazz, jboolean enabled, jstring jOverseasDns) {
    (void)clazz;
    const char *dns_ip = NULL;
    if (jOverseasDns != NULL) {
        dns_ip = (*env)->GetStringUTFChars(env, jOverseasDns, NULL);
    }
    mynet_smart_dns_configure(enabled ? 1 : 0, dns_ip);
    if (dns_ip != NULL) {
        (*env)->ReleaseStringUTFChars(env, jOverseasDns, dns_ip);
    }
}

JNIEXPORT jboolean JNICALL
Java_club_mynet_gnb_GnbNative_nativeUtcHealthy(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
#ifdef MYNET_EMBED_UTCD
    pthread_mutex_lock(&g_state_lock);
    int healthy = !bootstrapping;
    if (healthy && utc_active) {
        int running = mn_utcd_running();
        int stage = 0;
        int tick = agent_utc_tick(utc_active, running, &stage);
        healthy = running && (tick == 0 || tick == 1);
        if (!healthy) LOGI("UTC runtime unavailable running=%d tick=%d stage=%d", running, tick, stage);
    }
    if (healthy && utc_active && g_gnb_core && atomic_load(&g_running)) {
        uint64_t tx, rx;
        if (!gnb_extensions_utc_usage(g_gnb_core, &tx, &rx))
            LOGI("UTC export bytes tx=%llu rx=%llu", (unsigned long long)tx, (unsigned long long)rx);
    }
    pthread_mutex_unlock(&g_state_lock);
    return healthy ? JNI_TRUE : JNI_FALSE;
#else
    return JNI_TRUE;
#endif
}

JNIEXPORT jboolean JNICALL
Java_club_mynet_gnb_GnbNative_nativeUtcSupported(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
#ifdef MYNET_EMBED_UTCD
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

JNIEXPORT jint JNICALL
Java_club_mynet_gnb_GnbNative_nativeUtcState(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
#ifdef MYNET_EMBED_UTCD
    if (pthread_mutex_trylock(&g_state_lock)) return 4;
    int state = !utc_active ? 0 : bootstrapping ? 1 :
        (atomic_load(&g_running) && mn_utcd_running() ? 2 : 3);
    pthread_mutex_unlock(&g_state_lock);
    return state;
#else
    return -1;
#endif
}
