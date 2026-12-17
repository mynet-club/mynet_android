cmake_minimum_required(VERSION 3.22.1)
project(gnb_android C)

set(GNB_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../third_party/opengnb")

set(GNB_ZLIB_SRCS
    ${GNB_ROOT}/libs/zlib/adler32.c
    ${GNB_ROOT}/libs/zlib/deflate.c
    ${GNB_ROOT}/libs/zlib/inffast.c
    ${GNB_ROOT}/libs/zlib/inflate.c
    ${GNB_ROOT}/libs/zlib/inftrees.c
    ${GNB_ROOT}/libs/zlib/trees.c
    ${GNB_ROOT}/libs/zlib/zutil.c
)

set(GNB_CRYPTO_SRCS
    ${GNB_ROOT}/libs/ed25519/add_scalar.c
    ${GNB_ROOT}/libs/ed25519/fe.c
    ${GNB_ROOT}/libs/ed25519/ge.c
    ${GNB_ROOT}/libs/ed25519/key_exchange.c
    ${GNB_ROOT}/libs/ed25519/keypair.c
    ${GNB_ROOT}/libs/ed25519/sc.c
    ${GNB_ROOT}/libs/ed25519/seed.c
    ${GNB_ROOT}/libs/ed25519/sha512.c
    ${GNB_ROOT}/libs/ed25519/sign.c
    ${GNB_ROOT}/libs/ed25519/verify.c
    ${GNB_ROOT}/src/gnb_binary.c
    ${GNB_ROOT}/src/crypto/arc4/arc4.c
    ${GNB_ROOT}/src/crypto/xor/xor.c
    ${GNB_ROOT}/src/crypto/random/gnb_random.c
)

set(GNB_CORE_SRCS
    ${GNB_ROOT}/src/gnb_core.c
    ${GNB_ROOT}/src/gnb_proxy.c
    ${GNB_ROOT}/src/gnb_argv.c
    ${GNB_ROOT}/src/gnb_daemon.c
    ${GNB_ROOT}/src/gnb_worker.c
    ${GNB_ROOT}/src/gnb_ctl_block.c
    ${GNB_ROOT}/src/gnb_address.c
    ${GNB_ROOT}/src/gnb_primary_worker.c
    ${GNB_ROOT}/src/gnb_pf_worker.c
    ${GNB_ROOT}/src/gnb_node_worker.c
    ${GNB_ROOT}/src/gnb_index_worker.c
    ${GNB_ROOT}/src/gnb_index_service_worker.c
    ${GNB_ROOT}/src/gnb_secure_index_worker.c
    ${GNB_ROOT}/src/gnb_secure_index_service_worker.c
    ${GNB_ROOT}/src/gnb_detect_worker.c
    ${GNB_ROOT}/src/gnb_conf.c
    ${GNB_ROOT}/src/gnb_conf_file.c
    ${GNB_ROOT}/src/gnb_config_lite.c
    ${GNB_ROOT}/src/gnb_node.c
    ${GNB_ROOT}/src/gnb_udp.c
    ${GNB_ROOT}/src/gnb_payload16.c
    ${GNB_ROOT}/src/gnb_ring_buffer_fixed.c
    ${GNB_ROOT}/src/gnb_time.c
    ${GNB_ROOT}/src/gnb_lru32.c
    ${GNB_ROOT}/src/gnb_fixed_pool.c
    ${GNB_ROOT}/src/gnb_doubly_linked_list.c
    ${GNB_ROOT}/src/gnb_alloc.c
    ${GNB_ROOT}/src/gnb_mmap.c
    ${GNB_ROOT}/src/gnb_realpath.c
    ${GNB_ROOT}/src/gnb_arg_list.c
    ${GNB_ROOT}/src/gnb_log.c
    ${GNB_ROOT}/src/gnb_hash32.c
    ${GNB_ROOT}/src/gnb_keys.c
    ${GNB_ROOT}/src/gnb_nodeid.c
    ${GNB_ROOT}/src/gnb_mod_register.c
    ${GNB_ROOT}/src/unix/unix_platform.c
    ${GNB_ROOT}/libs/hash/murmurhash.c
)

set(GNB_PF_SRCS
    ${GNB_ROOT}/src/gnb_pf.c
    ${GNB_ROOT}/src/gnb_unified_forwarding.c
    ${GNB_ROOT}/src/packet_filter/gnb_pf_route.c
    ${GNB_ROOT}/src/packet_filter/gnb_pf_crypto_xor.c
    ${GNB_ROOT}/src/packet_filter/gnb_pf_crypto_arc4.c
    ${GNB_ROOT}/src/packet_filter/gnb_pf_zip.c
    ${GNB_ROOT}/src/packet_filter/gnb_pf_dump.c
)

add_library(gnb SHARED
    ${CMAKE_CURRENT_SOURCE_DIR}/gnb_drv_android.c
    ${CMAKE_CURRENT_SOURCE_DIR}/gnb_android_jni.c
    ${CMAKE_CURRENT_SOURCE_DIR}/mynet_agent_jni.c
    ${GNB_CORE_SRCS}
    ${GNB_PF_SRCS}
    ${GNB_CRYPTO_SRCS}
    ${GNB_ZLIB_SRCS}
)

target_include_directories(gnb PRIVATE
    ${GNB_ROOT}/src
    ${GNB_ROOT}/libs
    ${GNB_ROOT}/libs/zlib
)

target_compile_definitions(gnb PRIVATE
    GNB_ANDROID_BUILD=1
    NO_GZIP=1
)

target_compile_options(gnb PRIVATE
    -O2
    -ffunction-sections
    -fdata-sections
    -Wno-unused-result
    -Wno-format
)

# Android 15+ 16KB page size compliance + section GC
target_link_options(gnb PRIVATE
    -Wl,--gc-sections
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
)

find_library(log-lib log)
target_link_libraries(gnb ${log-lib} dl)
