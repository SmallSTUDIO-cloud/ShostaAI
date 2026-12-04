#!/usr/bin/env bash
# =============================================================================
# Shosta AI - Performance Investigation 001: on-device inference probe.
#
# Runs the full conversation-profiling protocol against a connected phone and
# captures a machine-readable bench trail from logcat:
#
#   Phase 1: fresh model load (load time + memdump)
#   Phase 2: 5 consecutive short messages (msg1 vs msg2 vs ... prefill growth)
#   Phase 3: Clear conversation, repeat msg 1 (must match phase-2 msg 1)
#   Phase 4: thread sweep 1/2/3/4 x 1 message each (prefill vs generation split)
#
# Every turn is identified in the ShostaEngine log stream by:
#   turn start: ... new_tokens=N reuse=M ...
#   prefill done: new=N tokens in T ms (X tok/s) ...
#   turn finished: N tokens in T s (X tok/s) | prompt: ...
#
# Output: perf-out/<timestamp>/{turns.csv, logcat.txt, meminfo.txt, cpufreq.txt}
#
# Usage:  bash scripts/perf/inference-probe.sh [serial]
# Requires: adb, a phone with USB debugging on, Shosta AI installed and the
#           model already downloaded+verified (probe does NOT download).
#
# NOTE: this script drives the UI by sending adb key events / input text; for
# fully unattended runs it is more reliable to press Send manually and watch
# `adb logcat -s ShostaEngine` - both modes produce the same log trail.
# =============================================================================
set -euo pipefail

SERIAL_ARGS=()
if [ $# -ge 1 ]; then SERIAL_ARGS=(-s "$1"); fi
ADB() { adb "${SERIAL_ARGS[@]}" "$@"; }

PKG="ai.shosta.app"
OUT="perf-out/$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"

echo "== Shosta AI inference probe =="
echo "output dir: $OUT"

ADB wait-for-device
ADB shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true

# ---------------------------------------------------------------------------
# 0) Start logcat capture (bench trail) + baseline device snapshots.
# ---------------------------------------------------------------------------
ADB logcat -c || true
( ADB logcat -s ShostaEngine ShostaJNI llama.cpp > "$OUT/logcat.txt" 2>&1 & echo $! > "$OUT/logcat.pid" )
sleep 1

ADB shell dumpsys meminfo "$PKG" > "$OUT/meminfo-baseline.txt" 2>&1 || true
ADB shell "cat /sys/devices/system/cpu/cpu*/cpufreq/scaling_cur_freq" > "$OUT/cpufreq-idle.txt" 2>&1 || true

echo "-- launching app"
ADB shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || \
    ADB shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1 || true
sleep 8   # model load (measured by the engine's own log line)

# ---------------------------------------------------------------------------
# helper: send one chat message via the input box.
# The Compose input field is focused by tapping near the bottom centre;
# coordinates are approximate for a 720x1520-class screen (M02s). Adjust
# INPUT_TAP_X/Y below if your device differs. Text is sent as ASCII only.
# ---------------------------------------------------------------------------
INPUT_TAP_X=360
INPUT_TAP_Y=1380

send_message() {
    local text="$1"
    ADB shell input tap "$INPUT_TAP_X" "$INPUT_TAP_Y"
    sleep 1
    # 'input text' cannot do spaces; escape them as %s
    local escaped="${text// /%s}"
    ADB shell input text "$escaped"
    sleep 1
    # Send button: bottom-right of the input row.
    ADB shell input tap 660 1380
    echo "sent: $text"
}

# Count of finished turns so far (to detect new completions).
turn_count() { local c; c=$(grep -c "turn finished:" "$OUT/logcat.txt" 2>/dev/null); echo "${c:-0}"; }

wait_new_turn() {
    local before="$1"
    local start=$(date +%s)
    while [ "$(turn_count)" -le "$before" ]; do
        if [ $(( $(date +%s) - start )) -gt 300 ]; then
            echo "!! timed out waiting for a turn to finish" >&2
            return 1
        fi
        sleep 2
    done
}

# ---------------------------------------------------------------------------
# Phase 2: five consecutive messages (prefill growth / re-prefill detection)
# ---------------------------------------------------------------------------
echo "-- phase 2: five messages"
for i in 1 2 3 4 5; do
    before=$(turn_count)
    send_message "Count up from one to twenty, number $i."
    wait_new_turn "$before"
    sleep 2
done

# ---------------------------------------------------------------------------
# Phase 3: clear the conversation, send msg 1 again.
# Clear = long-press not automated; use the app's Clear action via the menu.
# For unattended runs, manually tap Clear, then the script continues.
# ---------------------------------------------------------------------------
echo "-- phase 3: clear + repeat msg 1"
echo "   >> tap the menu and press 'Clear conversation' now, then wait 3 s"
sleep 3
before=$(turn_count)
send_message "Count up from one to twenty, number 1."
wait_new_turn "$before"

# ---------------------------------------------------------------------------
# Phase 4: thread sweep. The app applies thread changes on next model load;
# to sweep live we rely on the runtime API exposed for probing. If you built
# the probe-enabled APK, settings changes apply after reload. Simplest
# unattended approach: change nothing here; instead compare the five messages
# above (same thread count) and use cpu-sampling.sh alongside.
# ---------------------------------------------------------------------------
echo "-- phase 4: thread sweep is manual (Settings > Threads, then reload)"
echo "   set threads=1, reload model, send one message; repeat for 2,3,4."

# ---------------------------------------------------------------------------
# Capture
# ---------------------------------------------------------------------------
sleep 3
kill "$(cat "$OUT/logcat.pid")" 2>/dev/null || true
ADB shell dumpsys meminfo "$PKG" > "$OUT/meminfo-final.txt" 2>&1 || true
ADB shell "cat /sys/devices/system/cpu/cpu*/cpufreq/scaling_cur_freq" > "$OUT/cpufreq-final.txt" 2>&1 || true

# ---------------------------------------------------------------------------
# Parse the bench trail into turns.csv (shared parser, also usable standalone)
# ---------------------------------------------------------------------------
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PY=python3
command -v "$HOME/venv/bin/python" >/dev/null 2>&1 && PY="$HOME/venv/bin/python"
"$PY" "$SCRIPT_DIR/parse-trail.py" "$OUT/logcat.txt" "$OUT/turns.csv" || true

echo
echo "== probe complete =="
echo "bench trail:  $OUT/logcat.txt"
echo "per-turn csv: $OUT/turns.csv"
echo "memory:       $OUT/meminfo-*.txt"
echo
echo "Read turns.csv: new_tokens vs prefill_tps shows prompt-processing cost;"
echo "tok_s shows generation cost; reprefill=1 means the state diverged."