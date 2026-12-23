# Shosta AI 2.0 — Consolidated build plan (approved Stage A + corrections)

Status: **Stage A approved with corrections (2026-12-23).**This document is the
working plan for Chunks 0–8. The master build prompt
(`Shosta_AI_Arena_Master_Build_Prompt_FINAL.md`) remains authoritative where
this file is silent. Verified facts re-checkable against the tree at HEAD.

## 1. Authoritative inputs (all verified present)

| Input | File (in `/tmp/arena-coding-uploads/`) | Use |
|---|---|---|
| Master build prompt | `Shosta_AI_Arena_Master_Build_Prompt_FINAL.md` | requirements source of truth |
| Brand board (logo/mark/wordmark/tagline) | `file_00000000389c82118f5beb2161572f46.png` (1426×927) | exact brand asset; source for launcher icon (crop the icon tile; never redraw) |
| Paper sketch 1 — Chat demo | `20261220_153737.jpg` | chat UI, streaming “Words … fade in”, blinking “Thinking”, soft-blue glow, bubbles |
| Paper sketch 2 — Download/onboarding | `20261220_153823.jpg` | 100-ball download states, “Download completed” → “Setting up your AI” neuron animation → “New Chat” |
| Paper sketch 3 — First-time load | `20261220_153916.jpg` | 3-step onboarding: splash → privacy → name + language; bottom row = **user must provide a brain** area (see §2) |
| History-drawer reference | `Screenshot_20261220-194719_ChatGPT.jpg` (2026-12-20) | drawer design language: black bg, header + search circle, icon rows, divider, selected charcoal row + pencil, “See all…”, bottom blue Chat pill + circular avatar |
| Download-card/orb reference | `shosta_100_orb_download_animation.gif` (720×1600, 113 f) | DOWNLOADING AI BRAIN card: 100 orbs, “N / 100 connections”, "One pair connected per 1%", Pause/Cancel; 100% → DOWNLOAD COMPLETE + Start → “Your AI brain is ready.” |
| Prior plan (historical) | `SHOSTA_AI_MASTER_ENGINEERING_PLAN_004.md` | background only (shipped as 0.2.0/0.2.1); not authoritative |
| Crash screenshots ×2 | `Screenshot_20261214-003312/003459_Shosta AI.jpg` | historical evidence (proto8 declaration-order crash, fixed; do not regress) |

## 2. Contradictions resolved (this overrides everything older)

1. **Sketch 3 "Pick your AI brain" A/B/C/D** (Lite 0.8B / Max / device-reco /
   previously-downloaded) vs **§0 one-brain rule** → **§0 wins.** No model UI.
   Onboarding: Name → Language (Bangla/English) → readiness check → ONE primary
   action **"Download Shosta AI"** → verifying → ready. "Find previously
   downloaded brain" stays as a secondary *recovery* action only. "Recommend
   analyzing user's device" dropped with the picker.
2. **Sketch 1 add-document: Camera / Photos** vs **§0.5 vision disabled** →
   Photos/Camera rows hidden (or disabled "Coming when verified"), never a
   working image-attach into a non-vision model. "Add files" limited to plain
   text/markdown/code attachments implemented and tested in Chunk 4/7; PDF
   attach deferred (no parser bundled) — marked NOT SUPPORTED, not faked.
3. **GIF mock orb grid (10×10)** vs **§2.2 organic network + exactly one
   cumulative line per 1%, spanning-tree sequence** → **§2.2 wins.** Card
   chrome, copy and transitions are taken from the GIF/screenshot; node
   placement is organic, non-grid, deterministic seed per install.
4. **ChatGPT drawer visuals** vs **§2.4 + spec-only structural elements** →
   reference supplies *design language only*; structure = header SHOSTA AI +
   search; shortcut rows → **AI Brain, Memory, Settings** (from the approved
   Shosta mock, not ChatGPT's Images/Library/Projects/Remote/Scheduled/Explore);
   recent chats grouped **Today / Yesterday / Previous days** with selected-row
   charcoal highlight + trailing edit/pencil affordance; “See all chats”;
   bottom footer = blue **New chat** pill + circular avatar; bottom-anchored
   **download card** while a download is active (never a global banner).
5. **Light/white theme** from sketches vs **AMOLED-first + no-purple brand** →
   Settings exposes **System / Dark (AMOLED, default) / Light**. Light = white
   surfaces, blue accents, blue-tinted user bubbles (per sketch), never the
   placeholder indigo. Dark = `#050505` bg, charcoal `#1C1C1E` surfaces, blue
   `#2563EB` primary/progress/focus only.
6. **“Bot Mode” annotation** — not a feature; ignored. Response **styles
   (Professional/Friendly/Gen Z/General)** and **task modes (Teacher/Coder/
   General Chat/Health/Plan/Writing)** are implemented per §0.6 as prompt-config
   presets on the one brain; General default; persisted; visible pill/button in
   top bar + Settings; cache invalidated only for the suffix when changed.
7. **"Words Aim … fade in"** (sketch) vs §2.3 progressive streaming → words/chunks
   fade in ≤150 ms (opacity+translateY), reduced-motion = no fade. Pre-first-token
   shows blinking **Thinking** per spec; real tokens only, never simulated.
8. **Voice (scratch/sketch circle animation, mic/speaker/close)** → Chunk 6
   speaks to it; states: listening/transcribing/thinking/speaking/
   paused/permission-denied/unavailable/failure; never blocks stop/cancel.
   STT candidate: **Shruti Bengali** (`udgamlabs/shruti-bengali`, 29.7 MB,
   Apache-2.0, Bengali+English mixed) via needle/sherpa-onnx after verification;
   TTS candidate decided in Chunk 6 ADR (Android offline voice data / Piper).
   English STT evaluated separately (Shruti EN or whisper.cpp-class offline
   engine). No network audio ever.
9. **Signing** → never reuse the committed `signing/shosta-ci.p12` (public by
   design → treat as compromised). Production signing = fresh identity via
   **GitHub Actions Secrets** (user is owner; agent will not generate/export
   key material without user action on their side; Chunk 8 defines exact flow
   with the user). Until then CI/artifacts remain prototype-signed and clearly
   labeled; never claim production signature.
10. **MASTER_ENGINEERING_PLAN_004.md** — historical; its fixes shipped in
    0.2.0/0.2.1. Not re-executed.

## 3. Brand & design tokens (Chunk 1 output, used by Chunk 4)

- Surfaces: `bg #050505` (true black), `surface #111112`/`#161618`/`#1F1F21`,
  hairline border `#26262A`, selected-row charcoal `#2A2A2E` (reference-derived),
  text primary `#F5F5F7`, secondary `#A1A1A6`, disabled `#5A5A60`.
- Accent: electric blue `#2D6DF6`-family (primary `#2563EB`), focus ring blue,
  success `#22C55E` (unused semantics only), warning `#D97706`, error `#EF4444`.
  **No purple, no teal, no indigo.** StatusColors repainted accordingly.
- Typography: system sans (Roboto/Droid fallback stack); display 28/600,
  headline 22/600, body 16/400, label 13/500 tracking +0.02em for the tagline;
  Bangla text via system Bengali fonts — verify rendering early (Chunk 7).
- Shape/elevation: 14/18/28 dp radii; flat + 1dp hairlines; soft ambient glow
  ONLY via static gradients/scrims; no BackdropFilter stacks on low-end.
- Motion: 120/180/240/320 ms, ease `EmphasizedDecelerate`-style curves;
  ≤90 ms press feedback; ≤16 dp drawer slide; reduced-motion → instant/opacity-only.
- Touch: 48 dp minimum; content insets 16/24 dp; drawer width 88% max 420 dp.

## 4. Screen & state freeze (Section 1/2 compliance)

For every screen: idle/loading/empty/error/success/permission-denied/offline
states defined; TalkBack labels; reduced-motion variants. Key state machines:

- Onboarding: Splash → Privacy → Name+Language → DeviceReadiness →
  Download → Verifying → Loading → **Chat** (instant, per sketch).
- Download card: DOWNLOADING (pause/cancel) → VERIFYING (spec §2.1.7/2.2;
  animation may settle, no new edges) → LOADING ("Setting up your AI") →
  READY → card dismisses, routes to chat. Failure: RETRY/KEEP-PART.
- Chat: streaming w/ real tokens, `Thinking…` blink pre-first token,
  fade-in words, stop/regenerate/copy(+TTS/share) per message, directional
  scroll anchor = generator tail; process-death-safe (SQLite archive).
- History drawer: as §2.4 + grouped list; bottom download card; See-all route.
- Voice: as §1 (voice screen states list); TalkBack + focus order audited.
- Styles/modes: pill in top bar (e.g. “Coder”), overflow to full picker;
  Teacher/Health boundaries enforced in prompt presets, not in code branches.
- Settings: Theme (System/AMOLED/Light) · Language · Response style · Task mode
  · AI Brain (info/reverify/delete) · Memory (inspect/edit/disable/clear)
  · Diagnostics (KV/reuse/reset reasons/context) · Privacy · About.
- Diagnostics export includes task/brain identity, **no keystore secrets**.

## 5. Chunk execution order (gates from master prompt §5/§9)

0 Revalidate (this SHA) → 1 Freeze (this plan + ADRs + screen specs) →
2 Native/runtime correctness + performance baseline → 3 Memory & context
hardening → 4 Design system + UI rebuild → 5 Download + 100-orb network +
storage → 6 Voice (STT/TTS mandatory) → 7 Privacy/a11y/reliability audit →
8 Whole-diff audit, traceability matrix, CI, signing gate, release notes.
Non-negotiable order; trunk stays green at every boundary; commits are
task-scoped; **no direct pushes to main, no merges, no PRs until Chunk 8**.

## 6. Device test matrix

- Samsung Galaxy M21 (SM-G? — exact model code to be read from `getprop` on
  device; 6 GB, Exynos 9611, arm64) — primary, short monitored tests.
- 4 GB-class target proof — either M02s (ad hoc smoke only, no sustained
  loops) or document as NOT VERIFIED if unavailable.
- Every perf claim names device/build/settings/thread count/context size;
  else labeled CI-validated only.

## 7. Signing (production) — phone-friendly, Chunk 8 gate

Plan: user creates ONE keystore on any device (instructions shipped in the
Chunk 8 report): base64 the `.jks/.p12` + store/key passwords → **GitHub
Actions Secrets** (e.g., `UPLOAD_KEY_B64`, `UPLOAD_KEYSTORE_PASSWORD`,
`UPLOAD_KEY_ALIAS`, `UPLOAD_KEY_PASSWORD`) → `android.yml`-adjacent **release
build job** (dispatch-only, `contents: read` + `id-token`-free) decodes to the
runner temp dir, signs APK+AAB, uploads artifacts, deletes the decoded twin.
Nothing secret ever enters the repo; the committed prototype keystore is never
touched or reused. APK output is labeled **signed with Shosta AI upload key**.
If any step needs exposure → STOP and report; never proceed.

## 8. Contradiction/gap register status

All earlier gap lists verified against source and now owned by chunks above
(theme, icon, onboarding, drawer, 100-orb, styles/modes, Spanish the language
copy Bangla-first, duplicate diagnostics KV line, `ShowModelPicker*` remnants
— none exist in code). Docs drift items logged for Chunk 8 doc sweep.

## 9. Explicit non-deliverables / not verified until evidence

- On-device perf on M21/M02s: NOT VERIFIED (no device in sandbox).
- Voice: NOT VERIFIED until Chunk 6 on real hardware (EN + BN separately).
- 100-orb visual: code+unit tests only unless a device/emulator render test
  runs in CI; otherwise labeled NOT VERIFIED visually.
- Release signature: NOT produced until Chunk 8 secrets provisioned.
