/*
   Copyright (C) gnbdev

   This program is free software; you can redistribute it and/or modify
   it under the terms of the GNU General Public License as published by
   the Free Software Foundation; either version 3 of the License, or
   (at your option) any later version.

   This program is distributed in the hope that it will be useful,
   but WITHOUT ANY WARRANTY; without even the implied warranty of
   MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
   GNU General Public License for more details.

   You should have received a copy of the GNU General Public License
   along with this program.  If not, see <http://www.gnu.org/licenses/>.
*/

#include <string.h>
#include <stdint.h>
#include <time.h>
#ifdef __ANDROID__
#include <pthread.h>
#include <unistd.h>
#include <android/log.h>
#endif
#include <sys/time.h>

#include "gnb.h"
#include "gnb_worker.h"
#include "gnb_worker_queue_data.h"

/*
每个 worker 都是一个独立线程，设计上允许多个线程并发处理payload，但对于处理 node 的数据来说不是很必要。
如果把 pf 也设计为 worker 的形式，对于加密运算比较重的分组，可以发挥多核的特性
*/
extern gnb_worker_t gnb_primary_worker_mod;
extern gnb_worker_t gnb_node_worker_mod;
extern gnb_worker_t gnb_index_worker_mod;
extern gnb_worker_t gnb_secure_index_worker_mod;
extern gnb_worker_t gnb_detect_worker_mod;
extern gnb_worker_t gnb_index_service_worker_mod;
extern gnb_worker_t gnb_secure_index_service_worker_mod;
extern gnb_worker_t gnb_pf_worker_mod;

static gnb_worker_t *gnb_worker_array[] = {
    &gnb_primary_worker_mod,
    &gnb_index_worker_mod,
    &gnb_secure_index_worker_mod,
    &gnb_index_service_worker_mod,
    &gnb_secure_index_service_worker_mod,
    &gnb_detect_worker_mod,
    &gnb_node_worker_mod,
    &gnb_pf_worker_mod,
    NULL,
};

static gnb_worker_t* find_worker_mod_by_name(const char *name) {
    int num =  sizeof(gnb_worker_array)/sizeof(gnb_worker_t *);
    int i;
    for ( i=0; i<num; i++ ) {
        if ( NULL==gnb_worker_array[i] ) {
            break;
        }
        if ( 0 == strncmp(gnb_worker_array[i]->name,name,128) ) {
            return gnb_worker_array[i];
        }
    }
    return NULL;
}

gnb_worker_t *gnb_worker_init(const char *name, gnb_core_t *gnb_core) {
    gnb_worker_t *gnb_worker_mod = find_worker_mod_by_name(name);
    if ( NULL==gnb_worker_mod ) {
        printf("find_worker_by_name name[%s] is NULL\n",name);
        return NULL;
    }
    gnb_worker_t *gnb_worker = (gnb_worker_t *)gnb_heap_alloc(gnb_core->heap,sizeof(gnb_worker_t));
    *gnb_worker = *gnb_worker_mod;
    gnb_worker->thread_worker_flag = 0;
    gnb_worker->thread_worker_run_flag = 0;
#ifdef __ANDROID__
    pthread_mutex_init(&gnb_worker->wake_lock, NULL);
    pthread_condattr_t cond_attr;
    pthread_condattr_init(&cond_attr);
    pthread_condattr_setclock(&cond_attr, CLOCK_MONOTONIC);
    pthread_cond_init(&gnb_worker->wake_cond, &cond_attr);
    pthread_condattr_destroy(&cond_attr);
    gnb_worker->wake_pending = 0;
    gnb_worker->wake_initialized = 1;
#endif
    gnb_worker->init(gnb_worker, gnb_core);
    return gnb_worker;
}

#ifdef __ANDROID__
void gnb_android_worker_wake(gnb_worker_t *worker) {
    if (NULL == worker || !worker->wake_initialized) {
        return;
    }
    pthread_mutex_lock(&worker->wake_lock);
    worker->wake_pending = 1;
    pthread_cond_signal(&worker->wake_cond);
    pthread_mutex_unlock(&worker->wake_lock);
}

void gnb_android_worker_sleep_ms(gnb_worker_t *worker, int ms) {
    if (ms <= 0 || NULL == worker || 0 == worker->thread_worker_flag) {
        return;
    }
    if (!worker->wake_initialized) {
        usleep((useconds_t)ms * 1000u);
        return;
    }
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    ts.tv_sec  += ms / 1000;
    ts.tv_nsec += (long)(ms % 1000) * 1000000L;
    if (ts.tv_nsec >= 1000000000L) {
        ts.tv_sec  += 1;
        ts.tv_nsec -= 1000000000L;
    }
    pthread_mutex_lock(&worker->wake_lock);
    if (worker->thread_worker_flag && !worker->wake_pending) {
        pthread_cond_timedwait(&worker->wake_cond, &worker->wake_lock, &ts);
    }
    worker->wake_pending = 0;
    pthread_mutex_unlock(&worker->wake_lock);
}
#endif

void gnb_worker_wait_primary_worker_started(gnb_core_t *gnb_core) {
    do {
        if ( 1==gnb_core->primary_worker->thread_worker_run_flag ) {
            break;
        }
#ifdef __ANDROID__
        if ( NULL != gnb_core->ctl_block && NULL != gnb_core->ctl_block->core_zone &&
             GNB_CORE_FLAG_STOP == gnb_core->ctl_block->core_zone->gnb_core_flag ) {
            break;
        }
        usleep(1000);
#endif
    } while(1);
}

void gnb_worker_wait_worker_started(gnb_core_t *gnb_core, gnb_worker_t *worker) {
    GNB_LOG1(gnb_core->log, GNB_LOG_ID_CORE, "WAIT worker [%s] started...\n", worker->name);
    do {
        if ( 1 == worker->thread_worker_run_flag ) {
            break;
        }
#ifdef __ANDROID__
        usleep(1000);
#endif
    } while(1);
    GNB_LOG1(gnb_core->log, GNB_LOG_ID_CORE, "WORKER [%s] is started!\n", worker->name);
}

void gnb_worker_wait_worker_stoped(gnb_core_t *gnb_core, gnb_worker_t *worker) {
    GNB_LOG1(gnb_core->log, GNB_LOG_ID_CORE, "WAIT worker [%s] stoped...\n", worker->name);
#ifdef __ANDROID__
    struct timespec start_ts, now_ts;
    clock_gettime(CLOCK_MONOTONIC, &start_ts);
    int waited_iters = 0;
    int warned = 0;
#endif
    do {
        if ( 0 == worker->thread_worker_run_flag ) {
            break;
        }
#ifdef __ANDROID__
        if ((waited_iters % 20) == 0) {
            gnb_android_worker_wake(worker);
        }
        waited_iters++;
        if (!warned && (waited_iters % 500) == 0) {
            clock_gettime(CLOCK_MONOTONIC, &now_ts);
            long elapsed_ms = (now_ts.tv_sec - start_ts.tv_sec) * 1000L +
                              (now_ts.tv_nsec - start_ts.tv_nsec) / 1000000L;
            if (elapsed_ms >= 2000L) {
                __android_log_print(ANDROID_LOG_WARN, "GnbNative",
                    "Still waiting worker [%s] stop after %ldms", worker->name, elapsed_ms);
                warned = 1;
            }
        }
        // Other workers can be sleeping between ticks. Avoid spinning a CPU until they exit.
        usleep(1000);
#endif
    } while(1);
    GNB_LOG1(gnb_core->log, GNB_LOG_ID_CORE, "WORKER [%s] is stoped!\n", worker->name);
}

void gnb_worker_sync_time(uint64_t *now_time_sec_ptr, uint64_t *now_time_usec_ptr) {
    struct timeval now_timeval;
    gettimeofday(&now_timeval, NULL);
    *now_time_sec_ptr  = (uint64_t)now_timeval.tv_sec;
    *now_time_usec_ptr = (uint64_t)now_timeval.tv_sec *1000000 + now_timeval.tv_usec;
}

void gnb_worker_release(gnb_worker_t *gnb_worker, gnb_core_t *gnb_core) {
    gnb_worker->release(gnb_worker);
#ifdef __ANDROID__
    if (gnb_worker->wake_initialized) {
        pthread_cond_destroy(&gnb_worker->wake_cond);
        pthread_mutex_destroy(&gnb_worker->wake_lock);
        gnb_worker->wake_initialized = 0;
    }
#endif
    gnb_heap_free(gnb_core->heap, gnb_worker);
    return;
}
