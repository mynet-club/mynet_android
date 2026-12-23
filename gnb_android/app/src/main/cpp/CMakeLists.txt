cmake_minimum_required(VERSION 3.22.1)
project(gnb_android C)

if(NOT MYNET_GNB_ROOT)
    get_filename_component(MYNET_GNB_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../../mynet_gnb" ABSOLUTE)
endif()
if(NOT EXISTS "${MYNET_GNB_ROOT}/mynet/CMakeLists.txt")
    message(FATAL_ERROR "Missing Android driver in MYNET_GNB_ROOT=${MYNET_GNB_ROOT}")
endif()
add_subdirectory("${MYNET_GNB_ROOT}/mynet" gnb_core)
add_library(gnb SHARED gnb_android_jni.c mynet_agent_jni.c mynet_smart_dns.c)

# Android 15+ 16KB page size compliance + section GC
target_link_options(gnb PRIVATE
    -Wl,--gc-sections
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
)

find_library(log-lib log)
target_link_libraries(gnb gnb_core gnb_android_platform ${log-lib} dl)
