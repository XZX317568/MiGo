cmake_minimum_required(VERSION 3.22.1)

project("l2c_fcr_hook")
set(CMAKE_CXX_STANDARD 23)

# 16 KB 页大小支持：不设这个，PT_LOAD 段会按 4 KB 对齐（实测 0x1000），
# 在 16 KB 页的 Android 15+/16 设备上可能无法加载 .so。
# 这是 Google 对新应用/更新的硬性要求（16 KB page size），且对 4 KB 页设备完全向后兼容。
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,-z,max-page-size=16384")

add_library(bluetooth_socket SHARED
        bluetooth_socket.cpp
)

# Keep JNI_OnLoad visible; rest can be hidden
target_compile_options(bluetooth_socket PRIVATE
        -O2
        -fvisibility=hidden
)

# Do not strip bluetooth_socket completely — need JNI_OnLoad symbol
target_link_options(bluetooth_socket PRIVATE
        -Wl,--gc-sections
)

target_link_libraries(bluetooth_socket
        android
        log
)


set(XPOSED_SRC_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../xposed/cpp)

add_library(l2c_fcr_hook SHARED
        l2c_fcr_hook.cpp
        sdp_identity_state.cpp
        sdp_hook_runtime.cpp
        sdp_symbol_contract.cpp
        sdp_jni_callback.cpp
        a64_inline_hook.cpp

        xz/xz_crc32.c
        xz/xz_crc64.c
        xz/xz_sha256.c
        xz/xz_dec_stream.c
        xz/xz_dec_lzma2.c
        xz/xz_dec_bcj.c
)

target_include_directories(l2c_fcr_hook PRIVATE
        xz
)

target_compile_definitions(l2c_fcr_hook PRIVATE
        XZ_DEC_X86
        XZ_DEC_ARM
        XZ_DEC_ARMTHUMB
        XZ_DEC_ARM64
        XZ_DEC_ANY_CHECK
        XZ_USE_CRC64
        XZ_USE_SHA256
        XZ_DEC_CONCATENATED
)

# native_init must be exported for LSPosed
target_compile_options(l2c_fcr_hook PRIVATE
        -O2
)

target_link_libraries(l2c_fcr_hook
        android
        log
)

# Ensure native_init is not stripped
set_target_properties(l2c_fcr_hook PROPERTIES
        LINK_FLAGS "-Wl,--export-dynamic"
)

# The certified call bridge is process-local and loaded from the module APK by
# its Java host. It has no Bluetooth native_init entrypoint. Public builds set
# -DHP_INCLUDE_WECHAT_NATIVE=OFF so closed-source binary profiles are omitted.
option(HP_INCLUDE_WECHAT_NATIVE "Build WeChat native call bridge" ON)
if(ANDROID_ABI STREQUAL "arm64-v8a" AND HP_INCLUDE_WECHAT_NATIVE)
    add_subdirectory(wechat_owned)
endif()
