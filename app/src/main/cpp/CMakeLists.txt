cmake_minimum_required(VERSION 3.22.1)
project(shosta_ai_native LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# ---------------------------------------------------------------------------
# Locate the pinned llama.cpp submodule (third_party/llama.cpp).
# Required setup (also performed by scripts/apply-patches.sh + CI):
#   git submodule update --init --recursive
#   bash scripts/apply-patches.sh
# ---------------------------------------------------------------------------
get_filename_component(LLAMA_ROOT ${CMAKE_CURRENT_LIST_DIR}/../../../../third_party/llama.cpp ABSOLUTE)

if(NOT EXISTS ${LLAMA_ROOT}/CMakeLists.txt)
    message(FATAL_ERROR
        "llama.cpp submodule not found at ${LLAMA_ROOT}.\n"
        "Run:  git submodule update --init --recursive\n"
        "Then: bash scripts/apply-patches.sh")
endif()

if(ANDROID)
    message(STATUS "Shosta AI native build -> ABI=${ANDROID_ABI} platform=${ANDROID_PLATFORM}")
    if(NOT ANDROID_ABI MATCHES "^(armeabi-v7a|arm64-v8a)$")
        message(FATAL_ERROR
            "Shosta AI packages armeabi-v7a and arm64-v8a only (got '${ANDROID_ABI}').\n"
            "32-bit ARM support is a core product requirement - do not drop it.")
    endif()
endif()

# ---------------------------------------------------------------------------
# ARMv7 NEON (Master Optimization 002, P1): for armeabi-v7a the NDK defaults
# to -mfpu=vfpv3-d16, so __ARM_NEON is UNDEFINED and ggml's hand-written NEON
# Q4_K/Q6_K dequantization + sgemm kernels (arch/arm/quants.c, llamafile)
# compile to the scalar fallback - the single biggest known CPU-side gap for
# the 32-bit build. Enable NEON explicitly. arm64-v8a has NEON at baseline
# and is unaffected. The vendored ARMv7 fp16 guard patch remains applied:
# ARMv7 NEON has no fp16 arithmetic, which is exactly the case it guards.
# ---------------------------------------------------------------------------
if(ANDROID AND ANDROID_ABI STREQUAL "armeabi-v7a")
    add_compile_options(-march=armv7-a -mfpu=neon -mfloat-abi=softfp)
endif()

# ---------------------------------------------------------------------------
# llama.cpp / ggml build options.
# This is the single source of truth: the Gradle build passes the same
# values, and the CI feasibility jobs invoke CMake directly against this file.
#
# Rationale for the important ones:
#   GGML_NATIVE=OFF            we always cross-compile; never trust host flags
#   GGML_OPENMP=OFF            llama.cpp has its own thread pool; avoids
#                              shipping libomp.so alongside the app
#   GGML_BACKEND_DL=OFF        one self-contained libshosta_ai.so per ABI
#   GGML_CPU_ALL_VARIANTS=OFF  runtime-dispatched variants are an arm64-only
#                              upstream feature; keep both ABIs on the plain
#                              CPU backend for the prototype (phase 7 will
#                              revisit arm64 variants for speed)
#   GGML_CPU_KLEIDIAI=OFF      Arm's KleidiAI kernels target armv8.2+; the
#                              prototype must first prove generic correctness
#   LLAMA_BUILD_COMMON=ON      needed for the jinja chat-template engine
#                              (common/chat.h) used by the native engine
# ---------------------------------------------------------------------------
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
set(GGML_CPU_KLEIDIAI OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON ON CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)

add_subdirectory(${LLAMA_ROOT} llama.cpp-build EXCLUDE_FROM_ALL)

# ---------------------------------------------------------------------------
# libshosta_ai.so - JNI bridge + inference engine, statically containing
# libllama.a / libggml*.a so the APK ships exactly one native library per ABI.
# ---------------------------------------------------------------------------
add_library(shosta_ai SHARED
        shosta_engine.cpp
        shosta_jni.cpp)

target_include_directories(shosta_ai PRIVATE
        ${LLAMA_ROOT}/include
        ${LLAMA_ROOT}/ggml/include
        ${LLAMA_ROOT}/common)

target_link_libraries(shosta_ai PRIVATE
        llama
        llama-common
        log)

target_compile_options(shosta_ai PRIVATE -Wall -Wextra -Wno-unused-parameter)