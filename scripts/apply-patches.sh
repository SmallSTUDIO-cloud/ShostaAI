#!/usr/bin/env bash
# Idempotently applies every patch under patches/llama.cpp/ to the pinned
# third_party/llama.cpp submodule. Safe to run repeatedly (CI + local).
#
# Current patches:
#   0001-armv7a-neon-fp16-guard.patch
#     Upstream PR ggml-org/llama.cpp#25119 (open, unmerged at the pinned
#     revision). Without it, ggml/src/ggml-cpu/llamafile/sgemm.cpp uses
#     fp16 vector intrinsics (vld1q_f16 / vld1_f16) under a plain __ARM_NEON
#     guard, which does not compile for 32-bit ARMv7 targets without
#     hardware fp16 arithmetic (e.g. Cortex-A53 / NDK armeabi-v7a, and our
#     zig arm-linux-musleabihf proof build). The patch guards those intrinsics
#     behind __ARM_FEATURE_FP16_VECTOR_ARITHMETIC and provides a portable
#     fallback. Ideally upstream this patch; re-check after any submodule bump.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SUB="$ROOT/third_party/llama.cpp"

if [ ! -f "$SUB/CMakeLists.txt" ]; then
    echo "error: llama.cpp submodule not checked out." >&2
    echo "       run: git submodule update --init --recursive" >&2
    exit 1
fi

shopt -s nullglob
patches=("$ROOT"/patches/llama.cpp/*.patch)
if [ ${#patches[@]} -eq 0 ]; then
    echo "no patches found under patches/llama.cpp/ - nothing to do"
    exit 0
fi

status=0
for p in "${patches[@]}"; do
    name="$(basename "$p")"
    if git -C "$SUB" apply --check "$p" 2>/dev/null; then
        git -C "$SUB" apply "$p"
        echo "applied:      $name"
    elif git -C "$SUB" apply --check -R "$p" 2>/dev/null; then
        echo "already applied: $name"
    else
        echo "error: $name neither applies cleanly nor is already applied." >&2
        echo "       the submodule revision may have changed - inspect manually:" >&2
        echo "       git -C third_party/llama.cpp apply --check $p" >&2
        status=1
    fi
done
exit $status