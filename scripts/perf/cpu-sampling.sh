#!/usr/bin/env bash
# =============================================================================
# Shosta AI - Performance Investigation 001: CPU sampler.
#
# Samples per-core frequency, scheduler context switches, and major page
# faults for a fixed window, so a generation run can be classified as:
#   - memory-bound   (freq high, ctx switches low, majflt growing slowly)
#   - throttled      (cur freq collapses below nominal max)
#   - fault-storm    (majflt growing very fast -> mmap/eviction problem)
#
# Usage: bash scripts/perf/cpu-sampling.sh [seconds=30] [serial]
# Output: perf-out/<ts>/cpusample.txt
# =============================================================================
set -euo pipefail

SECS="${1:-30}"
SERIAL_ARGS=()
if [ $# -ge 2 ]; then SERIAL_ARGS=(-s "$2"); fi
ADB() { adb "${SERIAL_ARGS[@]}" "$@"; }

OUT="perf-out/$(date +%Y%m%d-%H%M%S)-cpusample"
mkdir -p "$OUT"
ADB wait-for-device

echo "sampling for ${SECS}s -> $OUT/cpusample.txt"
echo "start generation in the app NOW" >&2

NOMINAL=$(ADB shell "cat /sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq" 2>/dev/null | tr -d '\r' || echo "?")
echo "nominal max freq (cpu0): $NOMINAL kHz" | tee "$OUT/cpusample.txt"

deadline=$(( $(date +%s) + SECS ))
first=1
while [ "$(date +%s)" -lt "$deadline" ]; do
    ts=$(date +%H:%M:%S)
    {
        echo "--- $ts"
        ADB shell 'for c in /sys/devices/system/cpu/cpu*/cpufreq/scaling_cur_freq; do echo "$(basename $(dirname $(dirname $c))) $(cat $c)"; done' 2>/dev/null | tr -d '\r'
        echo "ctx-switches: $(ADB shell awk '/sched_context_switches/{s+=$2} END{print s}' /proc/stat 2>/dev/null | tr -d '\r')"
        echo "majflt: $(ADB shell awk '/pgmajfault/{print $2}' /proc/stat 2>/dev/null | tr -d '\r') $(ADB shell grep -H pgmajfault /proc/self/stat 2>/dev/null | tr -d '\r' || true)"
    } >> "$OUT/cpusample.txt"
    if [ "$first" -eq 1 ]; then
        # also grab the app's own fault counters if the process exists
        PID=$(ADB shell pidof ai.shosta.app 2>/dev/null | tr -d '\r' || true)
        if [ -n "$PID" ]; then
            ADB shell "cat /proc/$PID/stat 2>/dev/null | awk '{print \"app-minflt\",\$10,\"app-majflt\",\$12}'" >> "$OUT/cpusample.txt" 2>/dev/null || true
        fi
        first=0
    fi
    sleep 2
done

echo
echo "done. inspect $OUT/cpusample.txt:"
echo "  - scaling_cur_freq near nominal => CPU not throttled (memory-bound expected)"
echo "  - freq far below nominal        => thermal/governor limit in play"
echo "  - app-majflt growing by 1000s/s => page-fault storm from the mmap"