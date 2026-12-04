cmake_minimum_required(VERSION 3.22.1)
project("softetherclient")

set(CMAKE_C_STANDARD 11)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Find required libraries
find_library(log-lib log)
find_library(android-lib android)
find_library(z-lib z)

set(USE_PREBUILT_OPENSSL TRUE)
set(OPENSSL_LIBRARIES "${CHAQUOPY_SSL_DIR}/libssl_python.so" "${CHAQUOPY_SSL_DIR}/libcrypto_python.so")
include_directories(softether-core/include "${OPENSSL_INCLUDE_DIR}")
add_link_options(-Wl,--no-undefined)
# Source files for main library
set(SOFTETHER_SOURCES
    jni/softether_jni.c
    softether-core/src/proto/softether_protocol.c
    softether-core/src/proto/softether_pack.c
    softether-core/src/proto/softether_nat_t.c
    softether-core/src/proto/rudp_transport.c
    softether-core/src/proto/softether_rudp.c
    softether-core/src/crypto/aes_wrapper.c
    softether-core/src/crypto/compress.c
    softether-core/src/socket/tcp_socket.c
    softether-core/src/packet/packet_handler.c
    softether-core/src/net/dhcp_client.c
)

# Create main shared library
add_library(softether SHARED ${SOFTETHER_SOURCES})

# Link libraries for main library
target_link_libraries(softether
    ${log-lib}
    ${android-lib}
    ${z-lib}
)

# Link prebuilt OpenSSL if available
if(USE_PREBUILT_OPENSSL)
    target_link_libraries(softether ${OPENSSL_LIBRARIES})
else()
    # Fallback to system OpenSSL
    target_link_libraries(softether ssl crypto)
endif()

# Compiler flags
target_compile_options(softether PRIVATE
    -Wall
    -Wno-unused-parameter
    -Wno-unused-variable
    -fPIC
)

# Phase 13A: per-packet data-path trace logging. Off by default — a formatted
# logd write per packet dominates mobile throughput. Enable for data-path
# debugging (e.g. -DSE_TRACE_PACKETS=ON via externalNativeBuild arguments).
option(SE_TRACE_PACKETS "Enable per-packet trace logging" OFF)
if(SE_TRACE_PACKETS)
    add_compile_definitions(SE_TRACE_PACKETS=1)
endif()

# Debug/Release specific flags
if(CMAKE_BUILD_TYPE STREQUAL "Debug")
    target_compile_options(softether PRIVATE -g -O0)
else()
    target_compile_options(softether PRIVATE -O2)
endif()

