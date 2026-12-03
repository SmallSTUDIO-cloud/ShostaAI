#!/usr/bin/env bash
# Phase-1 native feasibility proof, automated for CI (and runnable locally).
#
# Cross-compiles the pinned llama.cpp revision for one 32-bit ARM or AArch64
# target with the zig toolchain (no Android NDK required), builds
# `llama` + `llama-common` shared libraries, and verifies the ELF machine
# types. This proves the exact source revision - including the vendored
# ARMv7 fp16 patch - compiles and links for both required ABIs.
#
# Usage: scripts/native-proof/build-and-verify.sh <armv7|aarch64> [jobs]
#
# Requirements: python3, curl (installs ziglang/cmake/ninja into a local venv).
set -euo pipefail

ARCH="${1:?usage: build-and-verify.sh <armv7|aarch64> [jobs]}"
JOBS="${2:-3}"

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
LLAMA="$ROOT/third_party/llama.cpp"
WORK="$ROOT/.native-proof/$ARCH"
VENV="$ROOT/.native-proof/venv"

[ -f "$LLAMA/CMakeLists.txt" ] || {
    echo "error: llama.cpp submodule missing. Run: git submodule update --init --recursive" >&2
    exit 2
}

# Self-contained: make sure the vendored patches (ARMv7 fp16 guard) are
# applied to the submodule working tree before configuring. Idempotent.
bash "$ROOT/scripts/apply-patches.sh"

case "$ARCH" in
    armv7)
        TRIPLE="arm-linux-musleabihf"; CPU="arm"
        ;;
    aarch64)
        TRIPLE="aarch64-linux-musl"; CPU="aarch64"
        ;;
    *)
        echo "unknown arch '$ARCH' (want armv7|aarch64)" >&2
        exit 2
        ;;
esac

mkdir -p "$WORK"
export PATH="$VENV/bin:$PATH"

if [ ! -x "$VENV/bin/zig" ] || [ ! -x "$VENV/bin/cmake" ]; then
    echo "--- creating toolchain venv (ziglang + cmake + ninja)"
    python3 -m venv "$VENV"
    "$VENV/bin/pip" install --quiet --disable-pip-version-check \
        "ziglang==0.17.1" "cmake==4.5.1" "ninja==1.13.2"
fi

# zig cc/cxx wrappers targeting the cross triple.
# NOTE: invoke zig via the venv's absolute python path (`python -m ziglang`),
# never a bare `zig` on PATH - CMake may run compilers in a sanitized env.
cat > "$WORK/zig-cc" <<WRAP
#!/bin/sh
exec "$VENV/bin/python" -m ziglang cc -target ${TRIPLE} "\$@"
WRAP
cat > "$WORK/zig-cxx" <<WRAP
#!/bin/sh
exec "$VENV/bin/python" -m ziglang c++ -target ${TRIPLE} "\$@"
WRAP
chmod +x "$WORK/zig-cc" "$WORK/zig-cxx"

# CMake toolchain file.
# TRY_COMPILE_TARGET_TYPE=STATIC_LIBRARY is required: the host cannot run
# ARM binaries, so compiler checks must not link (still less run) executables.
cat > "$WORK/toolchain.cmake" <<TOOLCHAIN
set(CMAKE_SYSTEM_NAME Linux)
set(CMAKE_SYSTEM_PROCESSOR ${CPU})
set(CMAKE_SYSTEM_VERSION 1)
set(CMAKE_C_COMPILER ${WORK}/zig-cc)
set(CMAKE_CXX_COMPILER ${WORK}/zig-cxx)
set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE ONLY)
set(CMAKE_TRY_COMPILE_TARGET_TYPE STATIC_LIBRARY)
TOOLCHAIN

echo "--- configuring llama.cpp for $ARCH ($TRIPLE)"
rm -rf "$WORK/build"
cmake -G Ninja -S "$LLAMA" -B "$WORK/build" \
    -DCMAKE_MAKE_PROGRAM="$(command -v ninja)" \
    -DCMAKE_TOOLCHAIN_FILE="$WORK/toolchain.cmake" \
    -DCMAKE_BUILD_TYPE=Release \
    -DBUILD_SHARED_LIBS=ON \
    -DGGML_NATIVE=OFF \
    -DGGML_OPENMP=OFF \
    -DGGML_CPU_ALL_VARIANTS=OFF \
    -DLLAMA_BUILD_TESTS=OFF \
    -DLLAMA_BUILD_EXAMPLES=OFF \
    -DLLAMA_BUILD_TOOLS=OFF \
    -DLLAMA_BUILD_COMMON=ON \
    -DLLAMA_CURL=OFF \
    2>&1 | tail -5

echo "--- building llama + llama-common (-j$JOBS)"
ninja -C "$WORK/build" -j"$JOBS" llama llama-common

echo "--- ELF verification"
python3 "$ROOT/scripts/native-proof/check_elf.py" "$ARCH" "$WORK/build/bin"

ls -la "$WORK/build/bin"/libllama.so.* "$WORK/build/bin"/libllama-common.so.* 2>/dev/null || true
echo "NATIVE PROOF OK: $ARCH"