cmake_minimum_required(VERSION 3.18)
project(sftp_documents_provider LANGUAGES C CXX)

if(NOT ANDROID)
    message(FATAL_ERROR "The native SFTP libraries must be built with the Android NDK.")
endif()

if(NOT CMAKE_ANDROID_NDK)
    message(FATAL_ERROR "CMake did not receive the Android NDK path.")
endif()

if(NOT ANDROID_ABI)
    message(FATAL_ERROR "CMake did not receive an Android ABI.")
endif()

set(NATIVE_API_LEVEL "${CMAKE_SYSTEM_VERSION}")
if(ANDROID_PLATFORM MATCHES "^android-([0-9]+)$")
    set(NATIVE_API_LEVEL "${CMAKE_MATCH_1}")
endif()

if(NOT NATIVE_API_LEVEL MATCHES "^[0-9]+$" OR NATIVE_API_LEVEL LESS 21)
    message(FATAL_ERROR "The Android API level must be 21 or higher.")
endif()

set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(NATIVE_DEPENDENCIES_DIR "${CMAKE_BINARY_DIR}/native-dependencies")
set(NATIVE_DEPENDENCIES_PREFIX "${NATIVE_DEPENDENCIES_DIR}/install")
set(CROSS_COMPILE_SCRIPT "${CMAKE_CURRENT_SOURCE_DIR}/cross-compile.sh")

execute_process(
    COMMAND bash "${CROSS_COMPILE_SCRIPT}"
        --ndk "${CMAKE_ANDROID_NDK}"
        --abi "${ANDROID_ABI}"
        --api "${NATIVE_API_LEVEL}"
        --build-dir "${NATIVE_DEPENDENCIES_DIR}"
    RESULT_VARIABLE CROSS_COMPILE_RESULT
)

if(NOT CROSS_COMPILE_RESULT EQUAL 0)
    message(FATAL_ERROR "Cross-compiling libgcrypt dependencies failed.")
endif()

set(LIBGCRYPT_INCLUDE_DIR "${NATIVE_DEPENDENCIES_PREFIX}/include"
    CACHE PATH "Cross-compiled libgcrypt headers" FORCE)
set(LIBGCRYPT_LIBRARY "${NATIVE_DEPENDENCIES_PREFIX}/lib/libgcrypt.a"
    CACHE FILEPATH "Cross-compiled libgcrypt library" FORCE)

set(CRYPTO_BACKEND "Libgcrypt" CACHE STRING "" FORCE)
set(BUILD_STATIC_LIBS OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LIBSSH2_BUILD_DOCS OFF CACHE BOOL "" FORCE)
set(LIBSSH2_DISABLE_INSTALL ON CACHE BOOL "" FORCE)
set(LIBSSH2_USE_PKGCONFIG OFF CACHE BOOL "" FORCE)
set(LIBSSH2_USE_CMAKECONFIG OFF CACHE BOOL "" FORCE)
set(ENABLE_ZLIB_COMPRESSION OFF CACHE BOOL "" FORCE)

add_subdirectory(libssh2-src)

target_link_libraries(libssh2_shared PRIVATE
    "${NATIVE_DEPENDENCIES_PREFIX}/lib/libgpg-error.a"
    dl
    m
)

add_library(ssh2_bindings SHARED libssh2_bindings.cpp)
target_link_libraries(ssh2_bindings PRIVATE libssh2_shared log)
