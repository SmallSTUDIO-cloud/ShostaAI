#!/usr/bin/env bash
# Build + run the host unit tests for the native Unicode layer
# (app/src/main/cpp/utf8_stream.h). Pure logic, no Android/llama deps, so it
# runs on any host with a C++17 compiler - including the CI runners and the
# dev sandbox. Also wired into .github/workflows/android.yml.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CXX="${CXX:-g++}"
OUT="${TMPDIR:-/tmp}/shosta-utf8-test"
mkdir -p "$OUT"
"$CXX" -std=c++17 -Wall -Wextra -Werror -O1 \
    -I "$ROOT/app/src/main/cpp" \
    "$ROOT/tests/native/utf8_stream_test.cpp" \
    -o "$OUT/utf8_stream_test"
"$OUT/utf8_stream_test"
