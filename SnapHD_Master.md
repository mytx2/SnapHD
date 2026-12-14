# SnapHD Master Research & Development

> **Document status:** Living project record — v0.1 (initial takeover baseline)  
> **Project owner:** mytx2  
> **Technical lead:** ChatGPT (Rahaf)  
> **Repository:** https://github.com/mytx2/SnapHD  
> **Default branch:** `main`  
> **Baseline commit inspected:** `0ed4543e56a75ea4b7c5f073877928f99d4693fe`  
> **Baseline commit date:** 2026-12-13 17:51:55 UTC  
> **Last updated:** 2026-12-14  
>
> This document is the continuity source of truth across conversations. It deliberately distinguishes repository-verified facts, user-reported observations, historical context, hypotheses, and unknowns. Never silently promote a hypothesis into a fact.

---

## 0. Operating rules

1. Preserve the end-to-end outcome as the objective: quality and smoothness **received by the Snapchat recipient**, not merely the locally exported file.
2. Never modify the repository based only on a model's suggestion. First inspect the current code path, explain the expected effect, and define a controlled test.
3. Change one meaningful variable per experiment whenever practical.
4. Record every experiment: source asset characteristics, app/build/commit, settings, upload path, recipient-side result, measurement method, and conclusion.
5. Separate **implemented**, **discussed**, **planned**, **tested**, and **proven**.
6. Keep a known-good build and record its commit before risky changes.
7. Do not assume 60 fps, higher bitrate, a codec label, or more elaborate image processing automatically improves recipient-side quality.
8. Do not claim success from a local render alone. Snapchat may transform the upload downstream.
9. If information is missing, mark it unknown and request evidence; do not reconstruct it by guesswork.
10. No destructive or security-sensitive device/account action without the owner's explicit decision.

## 1. Mission and success criteria

### Primary mission
Build SnapHD as a pre-upload media optimization tool for Snapchat Streaks, prioritizing video while also improving still images. The desired output is the best practical combination of:
- High retained detail and clean texture.
- Smooth, temporally consistent motion with minimal judder, dropped frames, or micro-stutter.
- Natural, pleasing color; avoid exaggerated saturation, artificial skin, crushed shadows, and clipped highlights.
- A reliable Android workflow that delivers the optimized media to Snapchat.
- Good final appearance after Snapchat's own upload/transcode/delivery pipeline.

### Critical distinction
There are at least three separate quality stages:
1. Original camera/gallery asset.
2. SnapHD's locally encoded output.
3. The file/image actually delivered and displayed to the recipient after Snapchat processing.

Only stage 3 determines the real project outcome. Stage 2 is an intermediate artifact and must be measured separately.

### Owner preferences / constraints
- User prioritizes recipient-visible quality and smoothness, with video as the main focus and images still in scope.
- Wants technically grounded, specific engineering work rather than generic advice.
- Wants competing AI models used as specialist reviewers/researchers, with the project lead reconciling disagreements.
- Earlier operating preference was to avoid root, Knox risk, and Snapchat account-ban risk. Later the owner expressed interest in researching unconventional approaches too. Treat this as permission to investigate, **not** blanket authorization to perform risky actions. Evaluate risk and ask before any action affecting device security or account standing.
- Test device reported by owner: Samsung Galaxy S26 Ultra, Snapdragon 8 Elite Gen 5 / Adreno, Android 17 / One UI (reported by owner; confirm exact build when testing).

## 2. Repository baseline

### Repository facts
- Public repository: `mytx2/SnapHD`
- Main branch head at takeover: `0ed4543e56a75ea4b7c5f073877928f99d4693fe`
- Latest commit message: `Update PhotoOptimizer.kt`
- Branch is not protected according to the branch metadata retrieved at takeover.
- Root tree SHA at inspected commit: `49fdb7420253d6d76dd009d336084b80f1686b57`

### Relevant tracked files (tree inspected)
- `app/src/main/java/com/example/snaphq/MainActivity.kt`
- `app/src/main/java/com/example/snaphq/PhotoOptimizer.kt`
- `app/src/main/java/com/example/snaphq/video/VideoOptimizer.kt`
- `app/src/main/java/com/example/snaphq/video/QualcommEncoderConfig.kt`
- `app/src/main/java/com/example/snaphq/video/PassGraph.kt`
- `app/src/main/java/com/example/snaphq/video/FboAliasPlan.kt`
- `app/src/main/java/com/example/snaphq/video/VoShaders.kt`
- `app/src/main/AndroidManifest.xml`
- `app/build.gradle.kts`
- `github/workflows/build-apk.yml`

Tree anomaly to inspect: both `.github/workflows/.github/workflows/build-apk.yml.` and `.github/workflows/main.yml` appeared in the tree, as well as a separate `github/workflows/build-apk.yml`. Do not assume which workflow is active until checked.

### Initial code observations — verified at baseline commit
**MainActivity.kt**
- Uses Android Activity Result picker; attempts Samsung Gallery package `com.sec.android.gallery3d`, then falls back to generic picker.
- Accepts ACTION_SEND, ACTION_SEND_MULTIPLE, and ACTION_VIEW incoming media intents.
- Handles multiple URIs and chooses image vs video using MIME type / extension.
- Calls `PhotoOptimizer.optimize(...)` for images and `VideoOptimizer.optimize(...)` for videos.
- Uses a single-thread executor for batch processing.
- Offers two UI presets: `NATURAL` and `SNAPHD_VIVID`; default selection is SNAPHD_VIVID.
- After processing, creates ACTION_SEND / ACTION_SEND_MULTIPLE with output URIs and targets package `com.snapchat.android`, falling back to chooser if unavailable.
- This proves the app's current handoff intent path; it does **not** prove how Snapchat subsequently ingests, encodes, or delivers the file.

**VideoOptimizer.kt**
- Contains a substantial custom video-processing implementation, including stream scanning, temporal probe logic, adaptive FPS selection, frame-grid mapping, FBO pooling/aliasing helpers, and GLSL shader strings.
- `StreamScan` reads sample timestamps and sizes using MediaExtractor; estimates median frame interval, source FPS, timestamp-grid cleanliness, and P-frame size percentile.
- `TemporalProbe` samples luma and inter-frame luma differences to estimate average luma and a motion proxy.
- `FpsAuto` includes a target bitrate constant of 5.8 Mbps and a model comparing estimated per-frame coding budgets for 30 vs 60 fps, including a motion/judder penalty. This is an internal heuristic, not proof that the selected FPS is optimal after Snapchat processing.
- `FrameGrid2to1` maps source frames onto a 2:1 temporal grid.
- Code includes a custom `V8FboAliasPlan` / `FboPool` implementation and extensive shaders.
- The visible shader source includes SDR transfer handling and HDR PQ/HLG conversion/tone mapping paths. This is evidence of code present, not yet proof that every path is reachable or correct on the target device.
- Exact active call graph, encoder configuration selection, muxer metadata, error handling, and lifecycle behavior remain to be audited.

**Color presets**
- Current repository enum observed in prior inspection: `ColorPreset { NATURAL, SNAPHD_VIVID }`.
- MainActivity exposes those same two options.
- Earlier concepts such as Samsung Log conversion / LOG_REC709 were discussed historically, but the current baseline enum does not expose a Log preset. Do not reintroduce Log without a fresh, explicit technical case.

### Important unresolved architecture question
The presence of `PassGraph.kt`, `FboAliasPlan.kt`, and other advanced components does not establish that they are connected to the active `VideoOptimizer.optimize()` execution path. Trace all call sites and object construction before treating those files as active processing stages.

## 3. Historical context and reported experiments

The following is a provisional historical record assembled from project conversations and owner reports. It is not a substitute for original test files, source commits, or Gemini's handover. Confirm details where possible.

### Snapchat workflow observations reported by owner
- Snapchat's in-app camera was perceived as flattering in color but less stable / more shaky.
- Stabilization was reported to reduce quality.
- Recording with the Samsung Camera app, then importing through Snapchat Memories, was previously the best observed workflow compared with Snapchat Director mode / in-app capture.
- User reported that Snapchat Android gallery uploads are often converted to 30 fps; Instagram, WhatsApp, and X appeared to preserve 60 fps more often in the user's comparisons.
- H.264/AVC was observed in some output files.
- These are user observations, not a verified universal description of Snapchat's server pipeline. Record app version, exact route, and recipient-side file evidence for future tests.

### Earlier encoder experiments reported in project history
- A Media3 Transformer baseline produced H.264 High@L4.1, 1080x1920, 30 fps, approximately 4.8–6 Mbps. Owner reported double-compression appearance and micro-stutter in the tested workflow, with VFR-to-CFR conversion / server re-encode considered possible contributors.
- A 1080x1920 60 fps H.264 output at approximately 14 Mbps with HDR-to-SDR handling and ACTION_SEND to Snapchat did not show a clear improvement in Chat/Memories in the owner's visual comparison. Snapchat re-compression was suspected.
- A custom pipeline was developed: hardware MediaCodec decoder -> SurfaceTexture -> EGL/OpenGL ES -> MediaCodec encoder -> MediaMuxer. A prior target around 20 Mbps was discussed, but is not an approved universal setting.
- Current repository heuristic has a 5.8 Mbps target constant in `FpsAuto`; this differs from earlier experiment settings. Do not conflate the historical target with the current code's selected encoder bitrate.

### Historical color-processing direction
- `NATURAL`: intended as a minimally altered / reference path.
- `SNAPHD_VIVID`: intended to improve muted tones and perceived clarity while protecting skin and avoiding excessive artificial color.
- Earlier conversation described smart vibrance, skin protection, a subtle S-curve / micro-contrast. Exact values in old discussions may not match the present repository. Current code must be inspected before quoting or changing shader constants.
- Samsung Log / Log-to-Rec.709 was explored as a possibility, then later explicitly dropped by the owner. It is not the current project direction.
- Current VideoOptimizer includes HDR PQ/HLG-to-SDR shader code. Validate actual input metadata, decoder output behavior, transfer functions, and encoder output signaling before modifying this path.

### Historical decoder issue
- Error text previously reported: `Pending dequeue output buffer request cancelled`.
- A past hypothesis linked it to an SDR transfer request on Samsung Log 10-bit HEVC. Since the Log route was subsequently dropped, this old hypothesis must not be treated as the current root cause. Reproduce and capture full logcat / MediaCodec state if it recurs.

## 4. Current known architecture (provisional)

High-level app flow inferred from MainActivity:
1. Receive or pick one or more media URIs.
2. Classify each item as image or video.
3. Process serially on a worker executor.
4. Image -> PhotoOptimizer; video -> VideoOptimizer.
5. Save outputs in app media locations (UI text reports Pictures/SnapHD and Movies/SnapHD).
6. Share resulting URI(s) to Snapchat using Android share intents.

Video internals are more complex and need a dedicated call-graph audit. The following technologies have been part of the custom pipeline/history: MediaExtractor, MediaCodec, SurfaceTexture, EGL14, OpenGL ES, MediaMuxer. Verify the exact current implementation and configuration before treating every item as active.

## 5. Open questions / required audit

Priority P0 — answer before code changes:
- Trace exact execution path from `MainActivity.startBatchOptimization` into `VideoOptimizer.optimize`, through decoder setup, EGL rendering, shader passes, encoder setup, muxer writes, and cleanup.
- Identify whether `PassGraph.kt` and `FboAliasPlan.kt` are used in the live path or are experimental/dead code.
- Inspect `QualcommEncoderConfig.kt`: device detection, codec selection, profile/level, color format, bitrate mode, keyframe interval, operating rate, vendor parameters, fallback behavior.
- Inspect MediaFormat keys copied from input, including rotation, frame rate, color standard/range/transfer, profile/level, CSD, HDR metadata, and any SDR transfer request.
- Verify timestamp policy end-to-end: source PTS, decoder output PTS, frame scheduling, encoder input PTS, monotonicity, gaps/duplicates, audio policy, muxer track metadata.
- Confirm output resolution, orientation, codec, profile, level, pixel format/chroma, bitrate, GOP/keyframe interval, color metadata, audio behavior.
- Determine which FPS modes can actually be emitted and under what source conditions.
- Inspect PhotoOptimizer separately; image path is in scope, but video is first priority.
- Run / inspect CI build workflow and establish a reproducible baseline APK.

Priority P1 — controlled recipient-side experiments:
- Establish one fixed source asset set (bright, low-light, high-motion, fine detail, skin tones, mixed lighting; include both constant and variable frame-rate sources).
- Compare original camera file vs SnapHD output vs recipient-delivered result.
- Test one upload route at a time: Snapchat Memories/gallery import, direct share intent, and any other legitimate in-app route that can be consistently repeated.
- Record sender and receiver device/app versions, upload route, time, duration, dimensions, codec, frame rate, bitrate, file size, and objective/visual assessment.
- Use frame-by-frame or decoded-frame analysis for temporal cadence and image quality where possible; do not rely on playback impression alone.

Priority P2 — research:
- Android MediaCodec / MediaMuxer behavior on the target Samsung firmware.
- Qualcomm encoder capability and vendor behavior, based on actual codec capability queries and controlled measurements.
- Snapchat Android import and transcode behavior, distinguishing public documentation, observed black-box results, and speculation.
- Image processing and platform recompression behavior.

## 6. Experiment ledger

No experiment should be added as "proven" without a reproducible record.

| ID | Change / question | Evidence currently available | Status |
|---|---|---|---|
| EXP-H01 | Media3 H.264 1080x1920 30fps ~4.8–6Mbps | Owner-reported visual result: double-compression appearance / micro-stutter | Historical negative observation; raw assets/logs needed |
| EXP-H02 | H.264 1080x1920 60fps ~14Mbps + HDR-to-SDR + ACTION_SEND | Owner-reported no clear recipient/chat/memories improvement | Inconclusive / no demonstrated win |
| EXP-H03 | Camera recording -> Snapchat Memories vs in-app/Director capture | Owner-reported best observed workflow | Best-known workflow by user observation; retest under controlled conditions |
| EXP-H04 | Custom MediaCodec + SurfaceTexture + EGL + GL + encoder pipeline | Architecture exists in project history and current source needs audit | Implemented historically; exact current health and active path to verify |
| EXP-H05 | Adaptive 30/60 FPS selection | Heuristic present in current VideoOptimizer source | Implemented heuristic; effectiveness unproven |
| EXP-H06 | NATURAL vs SNAPHD_VIVID | Both options present in current UI | Implemented; comparative recipient-side benefit unproven |

## 7. Decision log

| Decision | Current position | Rationale / caveat |
|---|---|---|
| Optimize for recipient-side result | Accepted | Local output quality alone is insufficient |
| Video is first priority; images remain in scope | Accepted | Owner's stated project emphasis |
| Do not assume 60fps is always better | Accepted | Cadence, bitrate budget, motion, and platform transcode interact |
| Do not assume higher bitrate is always better | Accepted | Server re-encode may erase gains; larger input may alter transcode decisions |
| Samsung Log route | Dropped for current direction | Owner explicitly cancelled it; only revisit with evidence and approval |
| NATURAL and SNAPHD_VIVID | Current visible presets | Current repository/UI confirms these names |
| One-variable experiments and known-good commits | Required process | Enables attribution and rollback |

## 8. Multi-model research workflow

Use models as specialists, not authorities:
1. **Code auditor:** inspect exact repository commit and trace live call graph; no edits unless specifically authorized.
2. **Research specialist:** gather primary sources (Android/AOSP docs, codec standards, Qualcomm documentation, relevant technical papers); cite claims and dates.
3. **Snapchat black-box analyst:** design controlled upload/recipient tests; separate observations from inferred server behavior.
4. **Adversarial reviewer:** challenge proposed changes, identify hidden assumptions, timing/color/codec failure modes, and cheaper falsification tests.

The project lead consolidates outputs, resolves contradictions against source code and measurements, and chooses experiments. Keep each model's raw report linked or appended in a dated section.

## 9. Session handover template

At the end of every substantial work session, append:
- Date and active repository commit:
- Files inspected:
- Files changed (if any):
- What was actually implemented:
- Build/test result:
- Experiments run and raw evidence locations:
- Confirmed findings:
- Rejected hypotheses:
- Open questions / blockers:
- Next exact action:
- Rollback / known-good commit:

For the next conversation, begin by reading this document and checking the repository head. Never assume the branch is unchanged.

## 10. Immediate next actions

1. Complete a source-level call-graph audit of MainActivity, VideoOptimizer, QualcommEncoderConfig, PassGraph, FboAliasPlan, VoShaders, and PhotoOptimizer.
2. Record the exact active video processing stages and identify unused/experimental code.
3. Inspect the latest commit history and CI configuration; establish whether the current branch builds reproducibly.
4. Receive Gemini's historical technical handover and reconcile it against this repository baseline.
5. Produce a baseline report before making any code modifications.

---

## 11. Evidence labels

Use these labels consistently in future entries:
- **[CODE-VERIFIED]** directly confirmed in a specified repository commit/file.
- **[USER-OBSERVED]** reported by the owner from an actual device/app test.
- **[MEASURED]** supported by reproducible measurements and retained raw data.
- **[PRIMARY-SOURCE]** supported by an authoritative specification or official technical source.
- **[HYPOTHESIS]** plausible explanation not yet proven.
- **[PLANNED]** proposed but not implemented.
- **[UNKNOWN]** insufficient evidence.

**This v0.1 document is an initial continuity baseline, not a claim that the full project history or code audit is complete.**


---

## 12. Takeover audit — active video path findings (2026-12-14)

**Scope:** source inspection at baseline commit `0ed4543e56a75ea4b7c5f073877928f99d4693fe`. This is a static code audit, not a runtime/build validation.

### [CODE-VERIFIED] Active entry point and orchestration
- `MainActivity.startBatchOptimization()` calls `VideoOptimizer.optimize(...)` for video inputs.
- `VideoOptimizer.optimize()` constructs `TranscodeSession(...).execute()`.
- `TranscodeSession.execute()` order is:
  1. `openSource()`
  2. `setupEglContextOnly()`
  3. `setupDecoderSurface()`
  4. `createDecoder()`
  5. `resolveAdaptiveFps()`
  6. `prepareAudio()`
  7. `createOutput()`
  8. `createEncoder()`
  9. `attachEncoderEglSurface()`
  10. `setupGlProgramsAndPool()`
  11. `runDecodeLoop()`
  12. `finishOutput()`
  13. `releaseAll()` in finally; failed outputs are discarded.

### [CODE-VERIFIED] Significant architectural finding: two parallel video architectures
- The live `VideoOptimizer.kt` contains its own encoder setup, EGL renderer, FBO pool, shader programs, audio muxing, and decoder loop.
- The live file does not import or reference `QualcommEncoderConfig`, `PassGraph`, or the separate `FboAliasPlan` / `VoShaders` implementation by their class/object names.
- `PassGraph.kt` itself describes its code as not directly integrated with VideoOptimizer (comment near its class declaration).
- Therefore, these files must currently be treated as a separate / experimental architecture, not as active stages in the production `VideoOptimizer.optimize()` path. This is a high-priority integration/dead-code question, not an assumption that the newer architecture is superior.

### [CODE-VERIFIED] Active encoder path in VideoOptimizer
- `TranscodeSession.createEncoder()` enumerates hardware encoder codecs and tries AVC first, then HEVC.
- Candidates whose names match Qualcomm hints are sorted first; this is a preference heuristic inside VideoOptimizer, not use of `QualcommEncoderConfig`.
- For each candidate, it tries an advanced configuration, then a less advanced configuration.
- Advanced configuration requests VBR, surface input, output FPS, I-frame interval 1 second, BT.709 limited-range SDR metadata, no B-frames where supported, no frame dropping where supported, and profile/level where reported supported. AVC requests High profile and level 4.2 at >=60fps or 4.1 below; HEVC requests Main profile / Main Tier 4.1.
- If enumerated candidates fail, it falls back to `MediaCodec.createEncoderByType(AVC)`.
- Actual codec name and selected format are logged. Runtime logs are required to know which codec path was selected on the target phone.
- The current `TranscodeSession` fields initialize output to 1080x1920, 60fps, and 9.5 Mbps, but adaptive logic may alter output FPS / bitrate later. Do not report these initial field values as guaranteed final output settings.

### [CODE-VERIFIED] Audio and output
- The active session detects a source audio track and prepares an audio source.
- `createOutput()` creates an MP4 MediaMuxer in cache.
- `startMuxer()` adds the encoder's video output format and, if present, the prepared audio format.
- `finishOutput()` signals encoder EOS, drains video, writes remaining audio, stops/releases muxer, then publishes the file to Movies/SnapHD through MediaStore (or legacy public Movies path).
- Need further audit of audio passthrough/transcode selection, timestamp alignment, and error cases.

### [CODE-VERIFIED] Decoder path
- `createDecoder()` builds a cleaned decoder MediaFormat from the source format and configures the chosen hardware decoder against the decoder Surface.
- Hardware decoders are enumerated and Qualcomm-like names are preferred; capability support is checked with `isFormatSupported` where possible.
- If no enumerated hardware decoder succeeds, a type-based non-software fallback is attempted; otherwise the session fails.
- Exact transfer/color metadata propagation and decoder output timestamp handling still need line-by-line review.

### Updated immediate priorities
1. Audit `resolveAdaptiveFps()` and frame scheduling in `runDecodeLoop()` together; verify source timestamps, frame dropping/blending, encoder presentation timestamps, and monotonicity.
2. Audit all shader setup / draw passes in the active `TranscodeSession`; compare them with the separate PassGraph architecture to determine duplication, intended migration status, and whether either is incomplete.
3. Inspect `QualcommEncoderConfig.kt` independently. It contains its own encoder plan, vendor-parameter probing, ROI/frame-control logic, EGL surface emitter, and output drain/muxer sink. Do not merge it into the live path until a design review and controlled benchmark show a concrete advantage.
4. Verify the selected codec and negotiated output format from actual device logs and MediaExtractor inspection of exported MP4 files.
5. Do not change codec order, output FPS, bitrate, or shader stages until the baseline output is captured and recipient-side comparison is repeatable.


## 13. Salvage assessment — advanced video components (2026-12-14)

**Purpose:** Preserve advanced work and identify the lowest-risk route to reuse it. No application code was changed during this assessment.

### 13.1 Important correction: what is and is not active
- The app's active video path is still `VideoOptimizer.TranscodeSession`.
- It already has an ES3 EGL context, an OES decoder texture, an internal V8 FBO alias/pool, and an active Vivid processing chain (Wiener -> Gaussian pyramid -> Laplacian/reconstruction -> clarity -> temporal SSIM -> blit).
- The separate `FboAliasPlan.kt` + `PassGraph.kt` + `VoShaders.kt` form a distinct proposed v2 graph. They are not called by the active `VideoOptimizer` at the inspected baseline.
- `VideoOptimizer.kt` does have its own in-file `V8FboAliasPlan` / `FboPool`; do not confuse that with the separate `FboAliasPlan.kt`.
- This means the separate graph is not a completely disconnected pile of shaders: its PassGraph comments explicitly describe a staged integration contract. It expects the active path to render PRE_SDR + Wiener into its G0W target, then invokes passes 3–20 and returns CP for final output. That contract is useful for a future migration.

### 13.2 PassGraph / FboAliasPlan / VoShaders — salvage value
**[CODE-VERIFIED]**
- `PassGraph.kt` implements a staged GLES 3.0 post-processing graph: Gaussian pyramid, coarse-to-fine forward/backward Lucas–Kanade optical flow, saliency, Laplacian bands, saliency-modulated reconstruction, JND-bounded background smoothing, clarity grade, motion-compensated temporal SSIM/MCTF, and 4:2:0 chroma pre-compensation.
- Tunables are centralized in `V2Tuning`, including pyramid gains, flow iterations/displacement, saliency prior, background smoothing, clarity/skin protection, temporal trust/reject, and chroma pre-compensation.
- `FboAliasPlan.kt` has an explicit pass schedule (0–21), inclusive resource live ranges, transient texture interval coloring, persistent double-buffered history textures, RGBA16F targets, history clearing, and an allocation/memory description.
- `VoShaders.kt` contains the shader implementation set referenced by PassGraph.
- The separate graph's intended boundary is clear: active caller owns PRE_SDR and Wiener; PassGraph owns passes 3–20; final BLIT/OETF/dither remains in caller.
- It requires an ES3 context and GLES30. The active VideoOptimizer already requests an ES3 EGL config/context, so there is no immediate context-version mismatch apparent from static inspection. Runtime FBO/precision/performance still need validation.
- FboAliasPlan uses RGBA16F textures. Its own `describe()` estimates memory; capture that estimate at target output dimensions and measure actual GPU memory/performance before enabling it at full resolution.
- `PassGraph.run(hasHistory)` assumes the caller has advanced the plan for the frame, rendered G0W into the graph's G0W target, and invalidated history on first frame / scene cut / timestamp gap. This caller contract must be implemented explicitly.
- Flow targets and persistent histories are consumed by later passes. The integration must not skip plan parity advancement, history clearing, or correct target binding.

**Assessment:** Preserve this as a promising, substantial alternative post-processing graph. Do not copy shader code into VideoOptimizer or discard the current V8 path. Best route is a feature-flagged, isolated integration branch after a written interface map. First integrate the graph in a way that allows deterministic A/B against current SNAPHD_VIVID, then measure quality, GPU time, memory, dropped frames, thermal behavior, and recipient-side result.

### 13.3 QualcommEncoderConfig.kt — salvage value
**[CODE-VERIFIED]**
- `QualcommEncoderConfig` is more than a bitrate helper. It contains:
  - An adaptive `Plan` generator using dimensions, FPS, source P-frame bit cost percentile, correlation/rho, luma, motion, and a downstream bitrate assumption.
  - QTI vendor-parameter discovery through `MediaCodec.supportedVendorParameters`.
  - Optional ROI, LTR, and initial I/P QP controls with runtime rejection fallback.
  - Encoder MediaFormat construction with capability-based bitrate clamping, bitrate mode, surface input, frame rate, I-frame interval, BT.709 limited-range SDR tags, AVC High profile/level selection, and optional QP/vendor keys.
  - Encoder creation with optional settings first and a reduced fallback configuration.
  - A background `EncoderOutputDrain` with bounded in-flight frame permits, pending-PTS tracking, EOS handling, and output-sample delivery.
  - `SharedAvMuxerSink` for video/audio sample coordination.
  - `SurfaceFrameEmitter` for single-thread EGL frame submission, monotonic CFR timestamps, per-frame QTI controls, and encoder backpressure.
- This is a reusable encoder subsystem, but it is not wired into the current active VideoOptimizer path.
- The adaptive bitrate model's `downstreamBps` default (5.25 Mbps) and multipliers are heuristics. They are not measured Snapchat server limits and must not be treated as facts.
- QTI vendor extensions are device/codec-specific. Only parameters actually advertised by the selected codec are attempted, but their semantic support and ROI payload format still need authoritative validation and device logs.
- The current plan prefers CBR when supported, then VBR; active VideoOptimizer currently follows a different configuration path. This difference must be deliberate and benchmarked, not silently merged.
- `SurfaceFrameEmitter` generates CFR timestamps from frame index and FPS starting at zero. Integrating it requires aligning video/audio start time and ensuring the current frame-selection logic's PTS semantics are preserved.
- `EncoderOutputDrain` enforces a strict output-PTS match to submitted PTS with a 1 microsecond tolerance (including a near-match check). This is a potential compatibility risk until tested on the exact target encoder; do not weaken or retain the assertion without measured behavior.
- `SharedAvMuxerSink` starts muxing when encoder output format arrives and interleaves audio writes up to each video PTS. Audio sync, muxer lifecycle, and EOS behavior require end-to-end tests.
- `ConfiguredEncoder.close()` and drain shutdown lifecycle need stress testing for all success/failure paths before production adoption.

**Assessment:** Keep this module. It is a credible candidate for a modular encoder backend, particularly because it already contains bounded backpressure and explicit per-frame PTS accounting. Do not assume QTI ROI/LTR or its bitrate plan improves delivered quality. Start by testing the plain encoder/drain/emitter path with all vendor extensions disabled; then enable one advertised extension at a time only if logs and recipient-side results justify it.

### 13.4 Recommended preservation / integration strategy
1. **Freeze the current baseline:** retain the inspected commit and capture current output samples / logs before changes.
2. **Do not merge the two subsystems together in one change.** Separate post-processing graph integration from encoder backend integration.
3. **Create an adapter boundary for PassGraph:** caller supplies G0W input, frame/history lifecycle, output CP texture, and final output conversion. Reuse the graph's own FboAliasPlan rather than trying to alias its targets into the existing V8 pool without proof.
4. **Create an encoder backend interface:** keep current encoder as baseline backend; add the Qualcomm module behind a selectable experimental backend. Preserve frame selection and PTS policy as an explicit contract between renderer and encoder.
5. **Use feature flags / separate branches:** no default behavior change until tests pass.
6. **Validate in stages:** compile -> shader compile/link -> FBO completeness -> short clip -> long clip -> mixed source formats -> performance/thermal -> file metadata -> recipient-side A/B.
7. **Keep each stage reversible.** Do not simultaneously replace the renderer graph, frame scheduler, codec configuration, and muxer.

### 13.5 New open questions
- Does PassGraph's optical flow and temporal history reset correctly on variable frame intervals, frame drops, scene cuts, and the current 30fps drop/blend mode?
- Are all shader inputs/outputs in a consistent linear-light or display-referred domain, especially around PRE_SDR, clarity, and final OETF/dither?
- Does PassGraph's CP pre-compensation actually survive the selected encoder's 4:2:0 chroma sampling and Snapchat's later transcode, or does it create ringing/overshoot?
- What is the measured RGBA16F allocation and GPU time at 1080x1920 on the S26 Ultra?
- Which encoder name/MIME is actually selected on the target device? Which QTI parameters are advertised?
- Does the QTI ROI payload syntax match the selected codec implementation?
- Does the encoder preserve exact submitted PTS, or does it quantize/offset timestamps beyond the current drain's 1us tolerance?
- Is the separate Qualcomm drain robust if the encoder outputs config buffers, zero-sized EOS, reordered output, or an output PTS that differs slightly from submitted PTS?
- Does the encoder backend's CBR preference produce a better or worse result than current VBR after Snapchat processing?

### 13.6 Current preservation decision
**Decision:** No advanced file is to be deleted or considered wasted. Preserve `PassGraph.kt`, `FboAliasPlan.kt`, `VoShaders.kt`, and `QualcommEncoderConfig.kt` as experimental subsystems with distinct responsibilities. The next engineering task is interface and runtime validation, not a wholesale merge.
