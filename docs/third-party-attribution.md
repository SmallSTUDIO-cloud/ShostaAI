# Third-party attribution (Shosta AI)

Everything below ships with or is downloaded by Shosta AI. Licenses noted as
verified from the upstream projects on 2026-12-23; voice model usage rights
are flagged — see ADR-0009 «Risks» before any public distribution.

## On-device brain
- **Qwen3.5-2B Q4_K_M** (GGUF), downloaded at runtime from the
  Qwen3.5-2B-GGUF repository on Hugging Face. Apache-2.0 (Qwen3.5 model
  license terms apply at redistribution). SHA-256 pinned in-app.
- **llama.cpp** (pinned submodule, ARMv7/ARM64 CPU+NEON build), MIT.
  ARMv7 fp16 guard patch: `patches/` (Shosta AI).

## Voice (runtime-downloaded, ADR-0009)
- **sherpa-onnx v2.0.4** (k2-fsa), Apache-2.0 — engine + Android bindings
  (vendored verbatim; `app/src/main/java/com/k2fsa/sherpa/onnx/NOTICE.md`).
  Native libraries fetched from the official v2.0.4 release at build time.
- **sherpa-onnx-streaming-zipformer-bn-vosk-2026-02-09** (Vosk Bengali
  streaming Zipformer2, converted to ONNX) — Apache-2.0 (Vosk model).
- **sherpa-onnx-streaming-zipformer-en-20M-2023-02-17** (icefall 20M
  English streaming Zipformer, int8) — Apache-2.0 (icefall).
- **vits-piper-en_US-ljspeech-medium-int8** (Piper, en_US LJSpeech voice,
  int8) — trained on the LJ Speech dataset (CC-BY-4.0; attribution to Keith
  Ito required — keep this notice in the store listing / about screen).
  **FLAG: owner to confirm model terms before public release.**
- **vits-coqui-bn-custom_female** (coqui-ai Bengali custom voice) — coqui
  TTS is MPL-2.0; the model card does not state the voice's own license.
  **FLAG: owner confirmation required before public release.**
- **lexicon-en-us.txt** (sherpa-onnx shared en-US pronunciation lexicon,
  downloaded as a raw file) — sherpa-onnx release data, Apache-2.0.

(No espeak-ng anywhere: sherpa-onnx v2.0.x ignores the VITS `data_dir`
espeak path entirely; the two TTS packs carry their own frontends. See
ADR-0009.)

## Android / Jetpack
- AndroidX, Jetpack Compose, Material 3 — Apache-2.0.
- org.apache.commons:commons-compress — Apache-2.0.

## Brand
- Shosta AI logo/mark: supplied brand asset (exact use only).
