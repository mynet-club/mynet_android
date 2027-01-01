cmake_minimum_required(VERSION 3.22.1)
project(gnb_android C)

if(NOT MYNET_GNB_ROOT)
    execute_process(COMMAND sh "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../scripts/pinned_gnb.sh"
        OUTPUT_VARIABLE MYNET_GNB_ROOT OUTPUT_STRIP_TRAILING_WHITESPACE
        COMMAND_ERROR_IS_FATAL ANY)
endif()
if(NOT EXISTS "${MYNET_GNB_ROOT}/mynet/CMakeLists.txt")
    message(FATAL_ERROR "Missing Android driver in MYNET_GNB_ROOT=${MYNET_GNB_ROOT}")
endif()
add_subdirectory("${MYNET_GNB_ROOT}/mynet" gnb_core)
# Bind the same endpoint filters as the iOS host, for both worker types.
target_compile_definitions(gnb_core PRIVATE MYNET_ANDROID_RX_STATS=1)
target_sources(gnb_core PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../../mynet_agent/shared/mobilegnb/endpoint.c")
set_property(SOURCE
    "${MYNET_GNB_ROOT}/src/gnb_primary_worker.c"
    "${MYNET_GNB_ROOT}/src/gnb_pf_worker.c"
    TARGET_DIRECTORY gnb_core APPEND PROPERTY COMPILE_DEFINITIONS
    gnb_pf_core_conf=mynet_mobile_pf_configure
    gnb_pf_inet=mynet_mobile_pf_receive)
set_property(SOURCE
    "${MYNET_GNB_ROOT}/src/gnb_index_worker.c"
    "${MYNET_GNB_ROOT}/src/gnb_secure_index_worker.c"
    TARGET_DIRECTORY gnb_core APPEND PROPERTY COMPILE_DEFINITIONS
    gnb_send_to_address_through_all_sockets=mynet_mobile_index_send
    gnb_send_detect_probe=mynet_mobile_detect_send)
set_property(SOURCE "${MYNET_GNB_ROOT}/src/gnb_index_worker.c"
    TARGET_DIRECTORY gnb_core APPEND PROPERTY COMPILE_DEFINITIONS
    gnb_send_address_list_through_all_sockets=mynet_mobile_index_list_send)
set_property(SOURCE "${MYNET_GNB_ROOT}/src/gnb_node_worker.c"
    TARGET_DIRECTORY gnb_core APPEND PROPERTY COMPILE_DEFINITIONS
    gnb_ext_probe_confirm=mynet_android_confirm)
add_library(gnb SHARED gnb_android_jni.c mynet_agent_jni.c mynet_smart_dns.c)
target_include_directories(gnb PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../../mynet_agent/shared/mobilegnb")
# A paused managed session must fail closed on older snapshots that cannot
# retire the UTC policy. Ordinary and managed sessions remain supported.
file(STRINGS "${MYNET_GNB_ROOT}/mynet/integration/gnb_extensions.h" UTC_PAUSE_API
    REGEX "int gnb_extensions_utc_pause[(]")
if(UTC_PAUSE_API)
    target_compile_definitions(gnb PRIVATE MYNET_HAS_UTC_PAUSE=1)
endif()

# Android 15+ 16KB page size compliance + section GC
target_link_options(gnb PRIVATE
    -Wl,--gc-sections
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
)

find_library(log-lib log)
target_link_libraries(gnb gnb_core gnb_android_platform ${log-lib} dl)

# P5 is opt-in. Imported library is packaged by AGP only for this build.
if(MYNET_UTC_ROOT)
    add_library(utcd SHARED IMPORTED)
    set_target_properties(utcd PROPERTIES IMPORTED_LOCATION "${MYNET_UTC_ROOT}/lib/android/libutcd.so")
    target_include_directories(gnb PRIVATE "${MYNET_UTC_ROOT}/include")
    target_compile_definitions(gnb PRIVATE MYNET_EMBED_UTCD=1)
    target_link_libraries(gnb utcd)
endif()
