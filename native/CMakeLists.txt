cmake_minimum_required(VERSION 3.28)
project(selfhook_native LANGUAGES C)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

get_filename_component(SELFHOOK_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/.." ABSOLUTE)
set(XZ_SOURCE "${SELFHOOK_ROOT}/third_party/xz-embedded")
if(NOT EXISTS "${XZ_SOURCE}/linux/lib/xz/xz_dec_stream.c")
    message(FATAL_ERROR "Missing XZ sources; run git submodule update --init --recursive")
endif()

# Compile XZ into the library; Android liblzma does not expose XZ Utils APIs.
add_library(selfhook_xz STATIC
    "${XZ_SOURCE}/linux/lib/xz/xz_crc32.c"
    "${XZ_SOURCE}/linux/lib/xz/xz_crc64.c"
    "${XZ_SOURCE}/linux/lib/xz/xz_sha256.c"
    "${XZ_SOURCE}/linux/lib/xz/xz_dec_lzma2.c"
    "${XZ_SOURCE}/linux/lib/xz/xz_dec_stream.c"
    "${XZ_SOURCE}/linux/lib/xz/xz_dec_bcj.c")
target_include_directories(selfhook_xz PRIVATE
    "${XZ_SOURCE}/linux/include/linux" "${XZ_SOURCE}/userspace")
target_compile_definitions(selfhook_xz PRIVATE
    XZ_DEC_SINGLE XZ_USE_CRC64 XZ_USE_SHA256 XZ_DEC_ARM64)
target_compile_options(selfhook_xz PRIVATE -Wall -Wextra -Werror)
set_target_properties(selfhook_xz PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED ON)
install(FILES $<TARGET_FILE:selfhook_xz> DESTINATION lib)

# Host tests need XZ, but neither Android nor LSPlant.
if(NOT ANDROID)
    return()
endif()
if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "SelfHook currently supports Android arm64-v8a only")
endif()
enable_language(CXX)

set(LSPLANT_SOURCE "${SELFHOOK_ROOT}/third_party/lsplant/lsplant/src/main/jni")
if(NOT EXISTS "${LSPLANT_SOURCE}/external/dex_builder/external/parallel_hashmap/CMakeLists.txt")
    message(FATAL_ERROR "Missing LSPlant/DexBuilder sources; run git submodule update --init --recursive")
endif()

set(LSPLANT_BUILD_SHARED OFF CACHE BOOL "" FORCE)
set(LSPLANT_STANDALONE OFF CACHE BOOL "" FORCE)
add_subdirectory("${LSPLANT_SOURCE}" lsplant EXCLUDE_FROM_ALL)

add_library(selfhook_bridge STATIC cpp/hook_bridge.cpp)
target_link_libraries(selfhook_bridge PRIVATE lsplant_static phmap)
target_compile_options(selfhook_bridge PRIVATE -Wall -Wextra -Werror -fexceptions)

# Cargo supplies Rust's builtins, while LSPlant also emits Clang's __clear_cache.
# Copy the matching compiler-rt archive rather than adding a generic NDK -L path.
execute_process(
    COMMAND "${CMAKE_CXX_COMPILER}" --target=aarch64-linux-android --print-libgcc-file-name
    OUTPUT_VARIABLE SELFHOOK_COMPILER_RT
    OUTPUT_STRIP_TRAILING_WHITESPACE
    COMMAND_ERROR_IS_FATAL ANY)
if(NOT EXISTS "${SELFHOOK_COMPILER_RT}")
    message(FATAL_ERROR "Android compiler runtime not found: ${SELFHOOK_COMPILER_RT}")
endif()

install(FILES
    $<TARGET_FILE:selfhook_bridge>
    $<TARGET_FILE:lsplant_static>
    $<TARGET_FILE:dex_builder_static>
    "${CMAKE_SYSROOT}/usr/lib/aarch64-linux-android/libc++_static.a"
    "${CMAKE_SYSROOT}/usr/lib/aarch64-linux-android/libc++abi.a"
    DESTINATION lib)
install(FILES "${SELFHOOK_COMPILER_RT}" DESTINATION lib RENAME libselfhook_compiler_rt.a)
