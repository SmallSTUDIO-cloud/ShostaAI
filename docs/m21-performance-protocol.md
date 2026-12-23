# Shosta AI — reproducible M21 performance protocol

Device: Samsung Galaxy M21 (6 GB RAM, Exynos 9611, arm64-v8a) — primary.
Never use the Galaxy M02s (display glitches/shutdowns). Record: build (versionName/
versionCode), commit SHA, app install state (fresh vs upgraded), battery level,
thermal state, RAM free before/after, llama.cpp pin, Gradle AOT/debug state of the APK.

## Rules
- Short monitored runs (≤10 min), screen-off timeout disabled only during a run,
  phone flat on a hard surface, ambient ~25 °C, no charger heat soak.
- Stop conditions: >43 °C skin temp, frame drops, screen artifacts, OOM warnings,
  unusual battery dip — end the run, record as ABORTED.
- No sustained loops back-to-back; 60 s cool-off between runs.

## Measurements (in order)
1. Cold load: force-stop → launch → "Ready" (stopwatch + Diagnostics log).
2. Warm load: app backgrounded >30 min → relaunch (process recreated) → time to Ready.
3. TTFT (first printable token): send a fixed 200-token prompt
   ("Summarize photosynthesis in four bullet points."); Diagnostics shows
   template time, tokenization time, prefill tok/s, first-token ms.
4. Prefill: 512, 1024, 2048-token prompts; tok/s and ms separately.
5. Decode: run ≥128 tokens; Diagnostics shows steady-state tok/s after warm-up.
6. Context reuse: same thread, 3 consecutive turns; record "Reused from context"
   tokens and prefix/KV position after every turn; confirm no whole-transcript
   re-prefill (reused ≈ prior prompt tokens modulo template delta).
7. Peak RSS: Diagnostics memory stats during a 512-token generation.
8. Memory pressure: leave 40% RAM-loaded scenario? NO — do not fill RAM on the
   user's phone; instead record free RAM at delivery and after 20 turns.
9. Generation stop: press Stop mid-decode ×3; confirm prompt cancellation <500 ms
   and no native hang.

## Pass/escalate gates
- TTFT P50 < 8 s (target) with reused prefix; decode ≥ 1.5 tok/s; reused-prefix
  ratio ≥ 70% of prior prompt on turn 2+; zero crashes; RSS < 2.2 GB; no reset
  without a reason code in Diagnostics.
- If TTFT > 20 s, stop optimizing — audit template variables (Chunk 2 finding:
  date/time-like variables in templates destroy prefix stability) and KV reset
  reasons before calling it slow.

## Recording template (paste into docs/perf-m21-YYYYMMDD.md)
device/build/SHA/threads/context/temp/battery: …
cold load / warm load / TTFT / prefill tok·s / decode tok·s / reused tokens /
prefix len / RSS peak / free RAM before-after / KV reset reasons / anomalies: …
