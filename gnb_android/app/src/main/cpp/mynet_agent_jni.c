#include <jni.h>
#include <dlfcn.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>
#include "mynet_smart_dns.h"

#define LOG_TAG "MynetAgentJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef void  (*fn_free_str)(char *);
typedef char* (*fn_start)(char *, char *, char *);
typedef void  (*fn_stop)(void);
typedef char* (*fn_str1)(char *);
typedef char* (*fn_str0)(void);
typedef char* (*fn_login)(char *, char *, char *);
typedef char* (*fn_sync)(int);
typedef void  (*fn_stats)(long long, int, char *, int, int, long long, long long);
typedef int   (*fn_dns_should_proxy)(const char *);
typedef int   (*fn_dns_query_dom)(const unsigned char *, int, unsigned char *, int);

static void *g_lib = NULL;
static fn_free_str p_free = NULL;
static fn_start    p_start = NULL;
static fn_stop     p_stop = NULL;
static fn_str1     p_set_gw = NULL;
static fn_login    p_login = NULL;
static fn_str0     p_logout = NULL;
static fn_str0     p_list_nodes = NULL;
static fn_str1     p_claim_node = NULL;
static fn_str1     p_claim_token = NULL;
static fn_str1     p_claim_probe = NULL;
static fn_str1     p_claim_reuse = NULL;
static fn_str1     p_claim_force = NULL;
static fn_sync     p_sync_bundle = NULL;
static void (*p_rebound)(long long);
static fn_stats    p_update_stats = NULL;
static fn_str0     p_get_state = NULL;
static fn_dns_should_proxy p_dns_should_proxy = NULL;
static fn_dns_query_dom    p_dns_query_dom = NULL;
static fn_str0             p_dns_reload = NULL;
static fn_str0             p_dns_refresh = NULL;

static int ensure_loaded(void) {
    if (g_lib != NULL) return 1;
    g_lib = dlopen("libmynet_agent.so", RTLD_NOW | RTLD_GLOBAL);
    if (!g_lib) {
        LOGE("dlopen libmynet_agent.so failed: %s", dlerror());
        return 0;
    }
    p_free         = (fn_free_str)dlsym(g_lib, "MynetFreeString");
    p_start        = (fn_start)dlsym(g_lib, "MynetAgentStart");
    p_stop         = (fn_stop)dlsym(g_lib, "MynetAgentStop");
    p_set_gw       = (fn_str1)dlsym(g_lib, "MynetAgentSetGateway");
    p_login        = (fn_login)dlsym(g_lib, "MynetAgentLogin");
    p_logout       = (fn_str0)dlsym(g_lib, "MynetAgentLogout");
    p_list_nodes   = (fn_str0)dlsym(g_lib, "MynetAgentListNodes");
    p_claim_node   = (fn_str1)dlsym(g_lib, "MynetAgentClaimNode");
    p_claim_token  = (fn_str1)dlsym(g_lib, "MynetAgentClaimToken");
    p_claim_probe  = (fn_str1)dlsym(g_lib, "MynetAgentClaimProbe");
    p_claim_reuse  = (fn_str1)dlsym(g_lib, "MynetAgentClaimTokenReuse");
    p_claim_force  = (fn_str1)dlsym(g_lib, "MynetAgentClaimTokenForce");
    p_sync_bundle  = (fn_sync)dlsym(g_lib, "MynetAgentSyncBundle");
    p_rebound = (void (*)(long long))dlsym(g_lib, "MynetAgentNetworkRebound");
    p_update_stats = (fn_stats)dlsym(g_lib, "MynetAgentUpdateVpnStatsV2");
    p_get_state    = (fn_str0)dlsym(g_lib, "MynetAgentGetState");
    p_dns_should_proxy = (fn_dns_should_proxy)dlsym(g_lib, "MynetDnsShouldProxy");
    p_dns_query_dom    = (fn_dns_query_dom)dlsym(g_lib, "MynetDnsQueryDomestic");
    p_dns_reload       = (fn_str0)dlsym(g_lib, "MynetDnsReload");
    p_dns_refresh      = (fn_str0)dlsym(g_lib, "MynetDnsRefreshBaseline");
    return (p_start != NULL && p_free != NULL && p_get_state != NULL);
}

int mynet_dns_should_proxy(const char *qname) {
    if (!ensure_loaded() || !p_dns_should_proxy || !qname) return 0;
    return p_dns_should_proxy(qname);
}

int mynet_dns_query_domestic(const unsigned char *req, int req_len, unsigned char *resp, int resp_cap) {
    if (!ensure_loaded() || !p_dns_query_dom) return -1;
    return p_dns_query_dom(req, req_len, resp, resp_cap);
}

static jstring consume_cstr(JNIEnv *env, char *cstr) {
    if (!cstr) {
        return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"null native response\"}");
    }
    jstring jres = (*env)->NewStringUTF(env, cstr);
    if (p_free) p_free(cstr);
    return jres;
}

static jstring err_not_loaded(JNIEnv *env) {
    return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"libmynet_agent.so failed to load\"}");
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeStart(JNIEnv *env, jclass cls, jstring jHome, jstring jGw, jstring jDev) {
    (void)cls;
    if (!ensure_loaded() || !p_start) return err_not_loaded(env);
    const char *home = jHome ? (*env)->GetStringUTFChars(env, jHome, NULL) : "";
    const char *gw   = jGw   ? (*env)->GetStringUTFChars(env, jGw, NULL)   : "";
    const char *dev  = jDev  ? (*env)->GetStringUTFChars(env, jDev, NULL)  : "";
    char *res = p_start((char *)home, (char *)gw, (char *)dev);
    if (jHome) (*env)->ReleaseStringUTFChars(env, jHome, home);
    if (jGw)   (*env)->ReleaseStringUTFChars(env, jGw, gw);
    if (jDev)  (*env)->ReleaseStringUTFChars(env, jDev, dev);
    return consume_cstr(env, res);
}

JNIEXPORT void JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeStop(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    if (ensure_loaded() && p_stop) p_stop();
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeSetGateway(JNIEnv *env, jclass cls, jstring jGw) {
    (void)cls;
    if (!ensure_loaded() || !p_set_gw) return err_not_loaded(env);
    const char *gw = jGw ? (*env)->GetStringUTFChars(env, jGw, NULL) : "";
    char *res = p_set_gw((char *)gw);
    if (jGw) (*env)->ReleaseStringUTFChars(env, jGw, gw);
    return consume_cstr(env, res);
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeLogin(JNIEnv *env, jclass cls, jstring jEmail, jstring jPass, jstring jTenant) {
    (void)cls;
    if (!ensure_loaded() || !p_login) return err_not_loaded(env);
    const char *email  = jEmail  ? (*env)->GetStringUTFChars(env, jEmail, NULL)  : "";
    const char *pass   = jPass   ? (*env)->GetStringUTFChars(env, jPass, NULL)   : "";
    const char *tenant = jTenant ? (*env)->GetStringUTFChars(env, jTenant, NULL) : "";
    char *res = p_login((char *)email, (char *)pass, (char *)tenant);
    if (jEmail)  (*env)->ReleaseStringUTFChars(env, jEmail, email);
    if (jPass)   (*env)->ReleaseStringUTFChars(env, jPass, pass);
    if (jTenant) (*env)->ReleaseStringUTFChars(env, jTenant, tenant);
    return consume_cstr(env, res);
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeLogout(JNIEnv *env, jclass cls) {
    (void)cls;
    if (!ensure_loaded() || !p_logout) return err_not_loaded(env);
    return consume_cstr(env, p_logout());
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeListNodes(JNIEnv *env, jclass cls) {
    (void)cls;
    if (!ensure_loaded() || !p_list_nodes) return err_not_loaded(env);
    return consume_cstr(env, p_list_nodes());
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeClaimNode(JNIEnv *env, jclass cls, jstring jNodeId) {
    (void)cls;
    if (!ensure_loaded() || !p_claim_node) return err_not_loaded(env);
    const char *nid = jNodeId ? (*env)->GetStringUTFChars(env, jNodeId, NULL) : "";
    char *res = p_claim_node((char *)nid);
    if (jNodeId) (*env)->ReleaseStringUTFChars(env, jNodeId, nid);
    return consume_cstr(env, res);
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeClaimToken(JNIEnv *env, jclass cls, jstring jRaw) {
    (void)cls;
    if (!ensure_loaded() || !p_claim_token) return err_not_loaded(env);
    const char *raw = jRaw ? (*env)->GetStringUTFChars(env, jRaw, NULL) : "";
    if (!raw) return NULL;
    char *res = p_claim_token((char *)raw);
    if (jRaw) (*env)->ReleaseStringUTFChars(env, jRaw, raw);
    return consume_cstr(env, res);
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeClaimProbe(JNIEnv *env, jclass cls, jstring jRaw) {
    (void)cls;
    if (!ensure_loaded() || !p_claim_probe) return err_not_loaded(env);
    const char *raw = jRaw ? (*env)->GetStringUTFChars(env, jRaw, NULL) : "";
    if (!raw) return NULL;
    char *res = p_claim_probe((char *)raw);
    if (jRaw) (*env)->ReleaseStringUTFChars(env, jRaw, raw);
    return consume_cstr(env, res);
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeClaimTokenReuse(JNIEnv *env, jclass cls, jstring jRaw) {
    (void)cls;
    if (!ensure_loaded() || !p_claim_reuse) return err_not_loaded(env);
    const char *raw = jRaw ? (*env)->GetStringUTFChars(env, jRaw, NULL) : "";
    if (!raw) return NULL;
    char *res = p_claim_reuse((char *)raw);
    if (jRaw) (*env)->ReleaseStringUTFChars(env, jRaw, raw);
    return consume_cstr(env, res);
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeClaimTokenForce(JNIEnv *env, jclass cls, jstring jRaw) {
    (void)cls;
    if (!ensure_loaded() || !p_claim_force) return err_not_loaded(env);
    const char *raw = jRaw ? (*env)->GetStringUTFChars(env, jRaw, NULL) : "";
    if (!raw) return NULL;
    char *res = p_claim_force((char *)raw);
    if (jRaw) (*env)->ReleaseStringUTFChars(env, jRaw, raw);
    return consume_cstr(env, res);
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeSyncBundle(JNIEnv *env, jclass cls, jboolean force) {
    (void)cls;
    if (!ensure_loaded() || !p_sync_bundle) return err_not_loaded(env);
    return consume_cstr(env, p_sync_bundle(force ? 1 : 0));
}

JNIEXPORT void JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeUpdateVpnStats(
    JNIEnv *env, jclass cls,
    jlong generation, jboolean running, jstring jIp, jint peersOnline, jint peersTotal, jlong rxBytes, jlong txBytes
) {
    (void)cls;
    if (!ensure_loaded() || !p_update_stats) return;
    const char *ip = jIp ? (*env)->GetStringUTFChars(env, jIp, NULL) : "";
    p_update_stats((long long)generation, running ? 1 : 0, (char *)ip, (int)peersOnline, (int)peersTotal, (long long)rxBytes, (long long)txBytes);
    if (jIp) (*env)->ReleaseStringUTFChars(env, jIp, ip);
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeGetState(JNIEnv *env, jclass cls) {
    (void)cls;
    if (!ensure_loaded() || !p_get_state) return err_not_loaded(env);
    return consume_cstr(env, p_get_state());
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeDnsReload(JNIEnv *env, jclass cls) {
    (void)cls;
    if (!ensure_loaded() || !p_dns_reload) return err_not_loaded(env);
    return consume_cstr(env, p_dns_reload());
}

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeDnsRefreshBaseline(JNIEnv *env, jclass cls) {
    (void)cls;
    if (!ensure_loaded() || !p_dns_refresh) return err_not_loaded(env);
    return consume_cstr(env, p_dns_refresh());
}

/* The ordinary build must also enforce persistent launcher history. */
int agent_utc_prepare(const char *dir, const char *boot, int managed,
                      char *path, int capacity, unsigned long long *gen, int *history) {
    if (!ensure_loaded()) return -1;
    int (*prepare)(const char *, const char *, int, int, char *, int, unsigned long long *, int *)
        = dlsym(g_lib, "MynetUTCPrepareV2");
    if (!prepare) return -1;
    int capable = 0;
#ifdef MYNET_EMBED_UTCD
    capable = dlsym(g_lib, "MynetUTCTickV2") && dlsym(g_lib, "MynetUTCStopV2");
#endif
    return prepare(dir, boot, managed, capable, path, capacity, gen, history);
}

#ifdef MYNET_EMBED_UTCD
int agent_utc_tick(unsigned long long gen, int running, int *stage) {
    int (*tick)(unsigned long long, int, int *) = dlsym(g_lib, "MynetUTCTickV2");
    return tick ? tick(gen, running, stage) : -1;
}

void agent_utc_stop(unsigned long long gen) {
    void (*stop)(unsigned long long) = dlsym(g_lib, "MynetUTCStopV2");
    if (stop) stop(gen);
}
#endif

JNIEXPORT jstring JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeUtcSettings(JNIEnv *env, jclass cls, jstring input) {
    (void)cls;
    if (!ensure_loaded()) return err_not_loaded(env);
    fn_str1 settings = dlsym(g_lib, "MynetUTCSettings");
    if (!settings) return err_not_loaded(env);
    const char *arg = (*env)->GetStringUTFChars(env, input, NULL);
    if (!arg) return NULL;
    char *result = settings((char *)arg);
    (*env)->ReleaseStringUTFChars(env, input, arg);
    return consume_cstr(env, result);
}

JNIEXPORT void JNICALL
Java_club_mynet_gnb_MynetAgentNative_nativeNetworkRebound(JNIEnv *env, jclass cls, jlong generation) {
    (void)env;
    (void)cls;
    if (ensure_loaded() && p_rebound) p_rebound((long long)generation);
}
