# ADR-0009: Offline voice implementation — sherpa-onnx + GitHub-release voice packs

**Date**: 2026-12-23
**Status**: accepted (implementation), device verification pending (M21)
**Deciders**: Shosta AI team (Chunk 6)

## Context

ADR-0006 makes offline Bangla + English STT/TTS first-release requirements.
This ADR records what was actually integrated, what was evaluated and rejected,
what integrity guarantees exist, and what remains unverified.

## Decision

Engine: **sherpa-onnx v2.0.4** (k2-fsa, Apache-2.0) for both STT and TTS.
Android bindings are vendored under `app/src/main/java/com/k2fsa/sherpa/onnx/`
(verbatim copies of the `SherpaOnnxAar` module from the v2.0.4 tag; see its
NOTICE.md). Native libraries are NOT committed; CI fetches
`sherpa-onnx-v2.0.4-android.tar.bz2` (53 MB) via `scripts/fetch-sherpa-onnx.sh`
and drops `libsherpa-onnx-jni.so` + `libonnxruntime.so` into
`app/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/` for the two shipped ABIs.

Models ship as **runtime downloads** (like the on-device brain), not in the APK.
They live in `Android/data/ai.shosta.app/files/voice/<pack>/`:

| Pack | Asset (GitHub release `asr-models`/`tts-models`) | Bytes |
|---|---|---|
| Bengali STT | `sherpa-onnx-streaming-zipformer-bn-vosk-2026-02-09.tar.bz2` | 87,289,525 |
| English STT | `sherpa-onnx-streaming-zipformer-en-20M-2023-02-17.tar.bz2` | 127,887,156 |
| Bengali TTS | `vits-coqui-bn-custom_female.tar.bz2` (character frontend) | 108,053,596 |
| English TTS | `vits-piper-en_US-ljspeech-medium-int8.tar.bz2` | 21,090,429 |
| EN lexicon | `lexicon-en-us.txt` (raw file, shared en-US frontend) | 6,305,773 |

Total = **350,626,479 B ≈ 334 MiB**. Both STT models are streaming transducers decoded by
`OnlineRecognizer` in one pass over the recorded clip (record → stop →
transcribe → insert into the input field); no live-caption mode yet.
`modelType`: `zipformer2` (BN) / `zipformer` (EN, per the AAR's own
`getModelConfig(10)`).

### TTS text frontends (important — sherpa-onnx v2 dropped espeak-ng)

Since sherpa-onnx v2.0.0, the VITS `data_dir` (espeak-ng) option is **ignored**
(verified in the v2.0.4 sources: `offline-tts-vits-model-config.h`,
`offline-tts-impl.h`); a VITS model without a `lexicon` and without a
built-in frontend cannot synthesize text at all — it fails with
"phoneme_codepoints is empty, no lexicon, and no frontend available".

Chosen models carry a working frontend out of the box:

- **Bengali — `vits-coqui-bn-custom_female`**: a coqui character-level VITS
  (`frontend = "characters"` metadata; the upstream `apk-tts` generator lists
  it under the character models). Raw Unicode text works with zero extra
  files. This replaced the earlier Mimic3 pick, which requires an external
  phonemizer in v2.
- **English — `vits-piper-en_US-ljspeech-medium-int8`** with the shared
  `lexicon-en-us.txt` (plain VITS lexicon frontend; the file is downloaded
  as a raw file, not an archive).

A phonemizer (e.g. piper-phonemize from JitPack) was rejected: it adds a
build-time dependency on a third-party CI artifact and embeds espeak-ng data
(GPL-family). Neither is needed anymore.

UI: mic button in the input bar (permission requested on tap), a per-assistant-
message speaker button, a Settings → Voice section (language বাংলা/English,
"Speak replies aloud", download/cancel/remove, progress, honest error states),
and a dismissible error banner when voice fails. Voice language defaults to
Bangla (`voice_language` pref); speaking/reading respect it.

Integrity: GitHub publishes **no digest** for these assets (checked via the
release API on 2026-12-23: `digest=MISSING`), so downloads are verified by
(a) exact byte size against pinned constants, (b) post-extract layout checks
(`isInstalled`), (c) successful native engine construction. This is weaker than
SHA-256 and is documented as such; the brain keeps its SHA-256 pin unchanged.

## Alternatives Considered

### Shruti Bengali STT (`udgamlabs/shruti-bengali`) — NOT selected
- Pros: 29.7 MB, purpose-built for Bangla+English mixed speech, WER published.
- Cons: no Android packaging verification available to us (the vendor states the
  Android app was not run); delivery is via Hugging Face, whose assets we cannot
  hash-pin from this environment (see below); sherpa-onnx wrapping exists
  (`shruti-onnx` on PyPI) but we cannot validate an on-device AAR path today.
- Why not now: contradicts "verified on target hardware" less than it contradicts
  "reproducible, traceable integration". Kept as the benchmark for the Chunk 7/8
  voice evaluation; swap is data-only (one URL + size constants) if approved.

### Whisper-class STT (any) — rejected
- 988 MB-class; RTF unusable on 4 GB-class CPUs; EN language auto-detect flaky
  for Bangla utterances (see 2026 field reports). Fails 4 GB target.

### English STT: `sherpa-onnx-streaming-zipformer-en-2023-06-26` (310 MB)
- Higher accuracy; rejected for size on the 4 GB profile. The 20M int8 model
  (128 MB) is the deliberate trade; accuracy vs size revisit on M21 data.

### English TTS: `vits-coqui-en-ljspeech`, `kitten-nano-en-v0_1-fp16` — rejected/deferred
- Kitten (26 MB) is promising but its sherpa-onnx frontend config could not be
  verified offline from this environment; the Piper LJSpeech int8 model
  (21 MB) uses the most documented VITS lexicon path in sherpa-onnx
  (shared en-US lexicon, `lexicon-en-us.txt`). Revisit once device QA exists.

### Bengali TTS: `vits-mimic3-bn-multi_low` — REPLACED by `vits-coqui-bn-custom_female`
- Mimic3 (79,886,227 B) is the higher-quality Bengali voice, but under
  sherpa-onnx v2.0.x it has no usable text frontend: Piper/Mimic3-class VITS
  models carry no frontend metadata, and `data_dir` (espeak-ng) is ignored.
  Running it on-device requires an external phonemizer producing
  `phoneme_codepoints` (piper-phonemize, JitPack, espeak-ng data) — a
  build-time third-party AAR with GPL-family embedded data, which this
  project does not take lightly (see Risks). Rather than ship a broken
  configuration, Chunk 6 ships the coqui character-level Bengali voice,
  which needs no external frontend at all (108,053,596 B).
- If the owner prefers Mimic3 quality over the clean frontend story, the swap
  is data-only (URL + size + `minFiles`) **after** piper-phonemize is
  evaluated and approved; do not wire it blindly — it will not synthesize
  text at all otherwise.

### Android system SpeechRecognizer / TextToSpeech — rejected for default
- OEM-dependent Bangla offline availability; not verifiable; kept out entirely
  (no code path) rather than as a silent fallback.

## Consequences

### Positive
- Both languages, both directions, fully offline; runtime download keeps the
  APK small; one engine family; deterministic layout checks; CI builds the same
  path the user exercises.

### Negative
- ~334 MiB additional download; first-use friction; APK gains ~2 native libs
  per ABI; vendored Kotlin bindings must be kept in sync with the .so version.

### Risks
- **Licenses**: the English LJSpeech Piper voice is trained on the LJSpeech
  dataset (CC-BY-4.0; attribution required — kept in
  `docs/third-party-attribution.md`). The Bengali coqui voice is community
  content (coqui-ai TTS is MPL-2.0; the model card does not state its own
  license). **Neither is confirmed for commercial Play distribution.**
  **Owner action required before any public release**: confirm acceptable
  voice licenses or approve swapping the two TTS URLs (data-only change).
  STT models are Apache-2.0 and unproblematic. The previously flagged
  Piper Kristin (personal-use designation) and Mimic3 Bengali flags are
  resolved by this replacement, but the replacement carries its own flags.
- **Device verification: NOT DONE.** All voice behavior (mic capture, engine
  RTF, memory at 4 GB, Bangla accuracy, TTS intelligibility) requires the M21;
  nothing in this ADR claims it works on hardware. CI validates compile,
  packaging and unit-tested logic only.
- **No SHA-256** for pack integrity (see Decision); truncation is caught by
  size check, semantic corruption only by engine-load failure.
- 60 s recording cap; transcription is batch (not streaming) — acceptable for
  chat turns.
- `lexicon-en-us.txt` is required by the English Piper voice only; deleting
  it in Settings removes the English voice (handled by `uninstallAll`).
  The Bengali voice is independent of it.
