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

---

## 14. Previous-lead handover reconciliation + current-source corrections (2026-12-14)

**Handover received:** Full engineering handover from previous lead (Gemini), supplied by project owner. Retain it as historical context and claims to reconcile, not as current source truth.

### 14.1 Project intent and operating constraints reaffirmed
- Primary outcome remains actual Snapchat recipient-side result for Streaks; video is the priority, still images remain in scope.
- Desired visual order: artifact-free output first; natural but lively color; clean micro-detail; stable temporal cadence; file size is secondary to delivered quality and compatibility.
- Target device: Samsung Galaxy S26 Ultra. Owner has no PC; editing/build/release must be possible from phone using GitHub Actions.
- Do not root the phone or modify Snapchat. Research unusual approaches if useful, but do not perform account/security-risk actions.
- Owner explicitly grants the technical lead authority to drive the project and make ordinary project/code/repository decisions without routine approval. This does not authorize destructive device/account actions or override no-root/no-Snapchat-modification constraints.
- Simple app UX remains one media picker, multi-select, two presets (NATURAL, SNAPHD_VIVID), then handoff/share.

### 14.2 Historical handover claims — preserve but do not overstate
- Previous lead reports early modified-client / bypass ideas were abandoned due to account risk and expected server-side processing.
- Previous lead reports 4K output was visually worse than pre-scaled 1080-class output; Samsung Log and warm cinematic looks were rejected as artificial; C++/JNI was abandoned in favor of Kotlin + GLSL.
- Previous lead reports a PSNR/SSIM-oriented flatter v9 look was visually rejected and a more perceptual v10 direction was preferred.
- Five still-image pairs reportedly exposed severe artifacts in an earlier PhotoOptimizer version: blue/cyan night-sky shift, yellow/green neutral objects, dark halos, clipped highlights, and crunchy foliage. Owner-reported visual observation; original image pairs and outputs are still needed to reproduce.
- Proposed image architecture included explicit linear-light color management, scene-adaptive luminance statistics, edge-aware detail enhancement, Ultra HDR gainmap handling, and lower peak memory for 50MP input.
- Previous lead says GPT stage-1 math/research was ready and DeepSeek stage-2 review was pending, with Claude intended as final code integrator. Raw GPT/DeepSeek reports are not present in this conversation/repository audit; do not claim to have reviewed them. Reconcile them if supplied later.

### 14.3 Claims that remain hypotheses, not project facts
- Snapchat's supposed Streak/Memories ceiling of approximately 720p60, ~6 Mbps, and 0.5-second GOP is an engineering estimate from prior work, not an official specification or reproducible measurement retained in the repo.
- The claimed image size threshold of 1.8–2.4 MB that supposedly avoids additional resizing/compression is unproven.
- VFR causes Snapchat stutter and CFR fixes it is too broad as a universal claim. CFR may improve predictability, but cadence conversion can itself drop/duplicate frames; only recipient-side A/B establishes benefit.
- All uploads are re-encoded server-side is a plausible prior understanding, but exact behavior may vary by route/media type/app version. Actual recipient-side file remains ground truth.
- Do not carry forward historical 22 Mbps / OKLab 0.34 / micro-contrast 0.36 settings as current code values without checking the source commit.

### 14.4 Current repository and CI state — verified 2026-12-14
- Current main HEAD: 15bef17209015700546949a8c79228b35a6441d4 (docs: assess advanced video components for reuse).
- Code itself was last changed at 0ed4543e56a75ea4b7c5f073877928f99d4693fe (Update PhotoOptimizer.kt, 2026-12-13 17:51:55 UTC); commits after it are documentation-only.
- Active workflow path is .github/workflows/main.yml. It uses JDK 17, Gradle 8.7, runs gradle assembleDebug --no-daemon, and uploads artifact SnapHD-v3.1.
- Expected .github/workflows/build-apk.yml path is not present on current main (fetch returned 404). Do not confuse it with similarly named files outside .github/workflows.
- Latest run 107, ID 49261383727, on current HEAD 15bef172: completed success. Job build and all steps succeeded, including Build Debug APK and Upload APK.
- Artifact SnapHD-v3.1 exists for that run, size 2,172,160 bytes, SHA-256 8497e644f9ca997d7f427b15fbf5e3d880d61fd162d08b3ad235c65690f116d9, expires 2027-03-14.
- Earlier failure run 102 (49127611623) was a Kotlin compile failure in PhotoOptimizer.kt:108: unresolved reference isHighDynamicRange. This is historical and subsequently resolved: runs 103/104 and current 107 succeeded. Current branch is not build-broken.
- Non-blocking CI warning: Android Gradle Plugin 8.5.2 was tested up to compileSdk 34 while project compileSdk is 35. This warning did not cause the old failure.
- Current CI proves compilation/packaging and artifact upload, not device runtime, shader correctness, photo quality, or Snapchat recipient quality.

### 14.5 PhotoOptimizer — current source audit at HEAD
File: app/src/main/java/com/example/snaphq/PhotoOptimizer.kt, blob fa6a3f94eb59bd299af98836d6643b9ef83c38eb, 979 lines.

**[CODE-VERIFIED]**
- ImageDecoder decodes to software ARGB_8888; P3 detection compares info.colorSpace with ColorSpace.get(DISPLAY_P3). Non-P3 input is requested in sRGB.
- Target dimensions are bounded by 1080 short edge / 1920 long edge (without upscaling); a 6120x8160 4:3 50MP image becomes approximately 1080x1440, not 1080x1920.
- The source bitmap is recycled in optimize() finally only after PhotoGlSession.execute() returns. It remains live through all GPU passes, not just texture upload.
- execute() uploads the source, then allocates a temporary horizontal-resize FBO at dstW x srcH, followed by full-resolution work FBOs. For 6120x8160 -> 1080x1440, the first temporary RGBA16F surface is 1080x8160 (about 70.5 MB decimal before driver overhead). The decoded ARGB_8888 bitmap is about 199 MB decimal. Peak memory pressure deserves a dedicated 50MP test and redesign.
- Current Vivid still path uses a 3-level luminance pyramid and reconstructs b0, b1, and b2; the coarse b2 contribution is still present. Shader has luminance masks and bounded detail deltas, but no explicit edge-stopping term in remapBand() proving the previous halo mechanism has been eliminated.
- Current code does not access Bitmap.getGainmap() or otherwise explicitly process Android Ultra HDR gainmaps. Ultra HDR gainmap support is not implemented in this file.
- allocFbo() silently replaces an incomplete RGBA16F texture with RGBA8, without a second completeness check or explicit mode flag. This may silently reduce precision / alter shader assumptions. Needs runtime validation and a deliberate fallback contract.
- JPEG quality is attempted at 95, 93, 91, 89. The function returns the last encoded bytes even if they still exceed the 2.4 MB soft budget; that budget is not guaranteed.
- Validate channel ordering, color-space tagging, and output metadata with fixtures; successful compilation alone does not establish readback correctness.

**Important correction to prior audit wording:** mere presence of GL_SRGB8_ALPHA8 in GLUtils.texImage2D(..., internalformat, bitmap, ...) is not by itself proof of a bug. Android's official GLUtils reference says this overload calls glTexImage2D() with the supplied arguments; OpenGL sRGB internal formats are designed to decode sRGB texture samples to linear values. Therefore the previous lead's claim that GLUtils necessarily substitutes GL_RGBA and causes double gamma is unverified and may be incorrect. Do not replace this with GL_RGBA8 plus a manual EOTF unless exact Adreno behavior, bitmap color encoding, shader domain, and upload/readback path have been validated together. Current shader appears to rely on the sRGB texture's automatic decode before linear-light Lanczos and color conversion; changing only the internal format would break that assumption.
- Primary reference: Android Developers GLUtils.texImage2D internalformat overload, https://developer.android.com/reference/android/opengl/GLUtils.html
- Primary reference: Android Developers ImageDecoder.setTargetColorSpace, https://developer.android.com/reference/android/graphics/ImageDecoder.html

### 14.6 VideoOptimizer — current source values and cadence audit
File: app/src/main/java/com/example/snaphq/video/VideoOptimizer.kt, blob a34ffc769e195b297513ea4e2852377ed9627999, 3402 lines.

**[CODE-VERIFIED] Actual current output settings**
- resolveAdaptiveFps() selects 30 or 60 fps using stream scan and, in some cases, a temporal probe.
- Actual configured bitrate is 9,500,000 bps for 60fps and 7,500,000 bps for 30fps. It is not 22 Mbps in the current source.
- FpsAuto.TARGET_BPS is 5.8 Mbps and is an internal selection heuristic; it is not the actual encoder bitrate.
- Current active Vivid uniforms include cgMicroLoc = 0.48f, cgVibLoc = 0.62f, and cgShadowLoc = 0.18f. These do not match the previous handover's stated 0.36 / 0.34 values.
- Active encoder path enumerates hardware encoders, prefers Qualcomm-like names, tries AVC before HEVC, configures its own MediaFormat, and falls back to AVC. QualcommEncoderConfig.kt remains unconnected to this path.
- Encoder output format is logged when MediaCodec reports INFO_OUTPUT_FORMAT_CHANGED; runtime logs and extracted MP4 metadata are required to know actual codec/profile/level/bitrate/color tags.

**[CODE-VERIFIED] Cadence concern requiring controlled fix/test**
- FrameGrid2to1 maps each pair of source frames to one output frame with output PTS spacing of 2 * stepUs.
- It is enabled when output is 30fps and stats.srcFps >= 50.0 && stats.gridClean.
- At exactly 50fps, that 2:1 mapping yields approximately 25fps timestamps (40ms spacing), not 30fps (33.333ms). At 60fps it yields the intended ~30fps cadence. This is an arithmetic mismatch for clean sources near 50fps if adaptive decision selects 30.
- Sources below 50fps are immediately assigned 30fps before temporal probe. They do not enter FrameGrid2to1 and useDropBlend is not enabled there; handleDecodedFrame() emits CFR slots by holding the latest decoded frame. Thus a 48fps source does not use motion blending in current code.
- useDropBlend branch in runDecodeLoop() is only used when a FrameGrid2to1 instance exists. Changing the threshold alone (e.g. 50 -> 45) would not solve 48fps cadence; it requires a rational resampler / explicit timestamp scheduler and matching blending policy. Do not make a one-line threshold change.
- For irregular/VFR sources, gridClean == false currently selects 60fps; generic timestamp-slot path may repeat or skip source frames depending on source timing. Output CFR timestamp policy needs measured cadence validation.
- These are source-level findings; recipient-side impact has not yet been demonstrated.

### 14.7 Next work order after reconciling handover
1. Keep current successful APK/build as a known-good compilation baseline; do not overwrite it with unreviewed changes.
2. Finish video timing audit, including 50fps FrameGrid2to1 arithmetic, 48fps behavior, VFR slot repeats/drops, encoder output timestamps, and audio synchronization. Design a rational CFR scheduler before touching thresholds.
3. Finish PhotoOptimizer correctness audit: sRGB upload/sample semantics, P3 detection/conversion, FBO half-float support/fallback, alpha/channel/readback metadata, halo mechanism, and 50MP peak memory. Preserve the five original failed image fixtures if available.
4. Implement one isolated fix at a time on a feature branch; compile with CI; run same source assets; then compare recipient-side results. Keep baseline and experimental APKs separately.
5. Do not treat 720p/6Mbps/GOP, 2.4MB image size, or model-proposed shader values as Snapchat limits until measured.
6. Keep this master file updated with raw evidence locations, source commit, test outcome, and rollback commit at every milestone.


### 14.8 CI verification and deeper CFR/timestamp audit — 2026-12-14

**CI re-verification [VERIFIED]**
- Workflow run 108, ID `49262050141`, on code/documentation parent commit `e1a94b65e282c5a10ebb6ec5538bc7b201bfa6ca` completed with conclusion `success`.
- This audit was then committed as `383faa565c85143a8010a6c47208f872bb01d307` (current main HEAD at the time of this update); the commit changes documentation only, not application source.
- The resulting workflow run 109, ID `49284649662`, was observed `in_progress` at 2026-12-14 12:19 UTC; do not claim its result until checked.
- The single `build` job succeeded; checkout, JDK 17, Gradle setup, Debug APK build, and APK upload all completed successfully.
- Artifact `SnapHD-v3.1`, ID `16739145719`, size 2,172,156 bytes, SHA-256 `e3bcfd79265c60613630c332e7d2e45b8f75552d0f7347ecb945a3bef10773a7`, expires 2027-03-14.
- This is a documentation-only commit relative to the previously successful code baseline. CI success still does not prove device runtime or Snapchat recipient quality.

**Additional source audit — timing path [CODE-VERIFIED]**
- `StreamScan` (lines 137-196) reads extractor sample PTS deltas, selects the median delta as `stepUs`, computes `srcFps = 1,000,000 / stepUs`, and calls a grid clean when at least 85% of deltas are within ±15% of that median. This is a coarse regularity classifier, not a full timestamp-grid reconstruction.
- For a clean 50fps stream, median `stepUs` is about 20,000us. `FrameGrid2to1.map()` outputs `slot * 2 * stepUs`, so output PTS spacing is about 40,000us (25fps), while the encoder is configured with nominal `KEY_FRAME_RATE = 30`. This confirms a nominal-vs-actual cadence mismatch in this branch.
- For a clean 60fps stream, the same mapping yields about 33,333us, which is consistent with 30fps.
- For sources below 50fps, `resolveAdaptiveFps()` immediately selects 30fps and skips the temporal probe. Therefore the blend flag remains false on this path. A 48fps source is sampled/dropped into a 30fps CFR grid without the motion-aware hold/blend path.
- For streams classified non-clean, the current selector forces 60fps. The generic `handleDecodedFrame()` maps decoded frames to a CFR output slot using nearest-slot rounding and emits the current texture for any newly reached slots. Depending on source cadence/gaps, this can drop source frames or repeat the current decoded frame; it is not a timestamp-aware motion interpolator.
- Even when the temporal probe enables blending, `FrameGrid2to1` remains a fixed 2:1 mapper based on median `stepUs`; it does not solve non-60-to-30 rational cadence conversion such as 50-to-30.
- The temporal probe's `luma` value controls whether blending is enabled (`luma >= 0.18`). Its sampling shader/channel semantics still need inspection before interpreting that metric as true luminance.
- Encoder `KEY_FRAME_RATE` is set to `outFps`, but EGL presentation timestamps are supplied by the app via `eglPresentationTimeANDROID`; actual encoded cadence must be judged from output sample PTS, not the nominal MediaFormat field.
- Audio timestamp handling remains structurally consistent on static inspection: source audio PTS is compared relative to `timeBaseUs`, and the same base is subtracted once when muxing. However, video PTS are generated from the EGL output grid while audio base is initialized from the first SurfaceTexture timestamp. A/V sync therefore remains a runtime measurement requirement, especially for trimmed/nonzero-start inputs and the 2:1 path.

**Engineering decision**
- Do not change the 50fps threshold or simply replace 2:1 mapping with a different integer ratio.
- Next design should use a rational output-time scheduler: define a monotonic output CFR timeline at exactly 30 or 60 fps, map each source frame by timestamp to the nearest/appropriate output interval, and make frame selection/blending policy explicit for 24/25/30/48/50/59.94/60fps plus VFR gaps.
- Add deterministic synthetic timestamp tests for monotonicity, exact duration, output frame count, duplicate/drop decisions, and audio offset before device-side tests.
- Runtime validation should extract encoded MP4 sample PTS and compare cadence, duration, frame count, and A/V offset. Then run same-file Snapchat A/B and inspect the receiver-side saved media.
- No source code was changed in this audit; the last known-good code/APK baseline remains untouched.


### 14.9 Stage 0 implementation — rational CFR grid prototype — 2026-12-14

**Branch and baseline**
- Created isolated branch `experiment/cfr-timegrid-stage0` from verified main HEAD `4aa38f48f92dfc0400ede90ff9535837ba64a82a`.
- Main remains unchanged. This branch is experimental and does not replace the known-good APK or legacy pipeline.
- Stage 0 scope is deliberately limited to pure timing arithmetic and JVM tests. No decoder, EGL, encoder, audio, muxer, or Snapchat behavior is changed.

**New implementation**
- Added `app/src/main/java/com/example/snaphq/video/timing/TimeGrid.kt`.
- `TimeGrid` represents fps as integer numerator/denominator and computes each frame PTS independently using exact BigInteger arithmetic and round-half-up to integer microseconds.
- EGL conversion helper uses checked Long multiplication (`relativePtsUs * 1000L`) and rejects overflow; no Int nanosecond intermediate.
- `frameCountBefore(durationUs)` counts the actual rounded grid points satisfying `D(k) < durationUs` by binary search. It does not substitute the continuous-time ceil formula. This resolves the 30000/1001fps, 33367us endpoint counterexample.
- The class intentionally does not implement frame selection or Android timestamp handling yet.

**Tests and CI**
- Added `app/src/test/java/com/example/snaphq/video/timing/TimeGridTest.kt`.
- Tests cover 24, 25, 30000/1001, 30, 48, 50, 60000/1001, 60, and 120fps; floor/ceil interval distribution; long-run non-accumulating calculation; strict rounded endpoints; EGL Long nanosecond conversion; overflow and invalid input.
- Added JUnit 4.13.2 as a test-only dependency.
- Updated GitHub Actions to run `gradle testDebugUnitTest --no-daemon` before `assembleDebug`, and enabled the experiment branch trigger.
- CI result must be checked before calling the implementation verified. GitHub CI success proves JVM tests and APK build only, not Android runtime correctness.

**Important design corrections**
- The exact integer grid, not the continuous ceil estimate, is authoritative for frame count.
- Claude's T/2 early-selection tolerance remains an unaccepted experiment. It is not implemented.
- No fixed output rate, source-rate preservation policy, source-frame selector, PTS FIFO, or runtime fallback has been implemented.
- Existing `VideoOptimizer.kt` and the known-good main branch remain untouched.

**Next gate**
1. Verify the Stage 0 workflow and inspect test reports.
2. Expand property/boundary tests, including large duration and all supported rational rates.
3. Implement a pure-JVM `FrameSelector` only after its phase, tie, VFR-gap, trim-start, and duplicate-PTS policies are explicitly specified.
4. Add log-only instrumentation to the Android path in a separate commit after pure-JVM behavior is stable.

### 14.10 Visual quality experiment 01 — halve Vivid micro-contrast only — 2026-12-14

**Evidence and adjudication**
- Independent visual audit (Gemini) compared user-supplied original camera footage, SnapHD Vivid output, and Snapchat result. The assistant has not independently viewed the media; visual findings are attributed to the audit.
- The strongest actionable finding is over-etched spatial texture in the SnapHD output. The report implicates multi-scale clarity/micro-contrast plus Wiener interaction. The exact causal contribution of each stage is not yet isolated.
- The report's claim that artificial high-frequency texture consumes Snapchat's bitrate budget is plausible but remains a hypothesis until same-source receiver-side A/B confirms it.
- Source inspection confirms the active clarity shader computes mcGain from uMicroContrast, midMask, shadow window, and edge guard; the active uniform was 0.48. Other detail terms, pyramid reconstruction gains, Wiener, temporal SSIM, tone curve, and color controls remain unchanged in this experiment.

**Change**
- On experiment/cfr-timegrid-stage0, changed only the active cgMicroLoc uniform from 0.48f to 0.24f (50% reduction).
- No changes to hueGain, uVibrancy, Wiener coefficients, pyramid reconstruction, fine-detail gain, tone curve, highlight handling, temporal SSIM, encoder, or timing code.
- This is a diagnostic bracket, not a claimed final tuning value. It tests whether reducing the micro-contrast term alone improves fine texture and Snapchat's receiver-side result.

**Test protocol**
1. Build/install this experimental APK; keep the known-good APK unchanged.
2. Process the exact same original 10.364s clip with the same preset and settings.
3. Send both baseline and experiment outputs through the same Snapchat Streak path, ideally close together under comparable network/app conditions.
4. Compare receiver-saved results, especially kitten fur, Arabic bag text, olive leaves, wall plaster, and pan edges. Also compare pre-upload outputs to confirm what changed before Snapchat.
5. Do not change color or Wiener settings during this test. If texture improves but output looks too soft, bracket 0.32 next; if no meaningful change, revert and isolate another stage.

**Status**
- Source edit committed; CI result pending at the time this note was written.
- Main branch and known-good artifact remain untouched. The timing prototype remains experimental and is not wired into the active video path.
### 14.11 Visual experiment 01 results and cadence audit — 2026-12-14

**Owner-provided independent visual/telemetry report**
- Gemini compared video_1 (raw), video_2 (SnapHD with micro-contrast 0.24), and video_3 (Snapchat result). The assistant has not independently viewed these clips.
- Reported improvement versus the 0.48 build: less wall-plaster mottling and less ringing around the white Arabic bag text; the text remained more legible after Snapchat processing.
- Reported remaining defects: kitten fur appears waxy/clumped; green leaves look overly bright/plastic; shaded white fur has a warm cream cast.
- The report attributes the fur issue to the 7-tap RGB Wiener stage and the color defects to vibrancy/hue shaping. These are plausible targets, not yet isolated causal findings.
- Decision: retain micro-contrast 0.24. Do not change Wiener, vibrancy, hue gain, tone curve, or highlight handling in the cadence-fix experiment.

**FPS root-cause verification from current source**
- Verified: resolveAdaptiveFps() called runTemporalProbe() for clean sources at/above 50fps, passed its luma/motion statistics to FpsAuto.decide(), and could select 30fps.
- Verified: when the decision was 30fps for a clean source at/above 50fps, the code instantiated FrameGrid2to1; when the probe luma was at least 0.18 it also enabled hold/blend processing.
- Important correction to the visual report: runTemporalProbe() does not always inspect the first nine frames. For clips longer than three seconds it first seeks to approximately one-third of the clip duration, then samples up to PROBE_FRAMES (nine) decoded frames. Therefore a claim that the decision was specifically caused by the initial pan is not established by this code path.
- The probe's luma and motion are heuristic inputs to a bitrate/judder model; they are not reliable evidence that 30fps is perceptually preferable for this source.

**CI and artifact for the 0.24 build**
- Workflow 115 completed successfully at head 932aa2080f2eff9f7a38a246ca690b72cb0c554d.
- JVM unit tests, Debug APK build, and artifact upload all succeeded.
- Artifact ID: 16772846220; artifact name: SnapHD-v3.1; ZIP digest: sha256:8d592b10b8029a804aa31152f5bc5d79a8ba7cba983c26bb996bd38cc7412a12.
- Extracted APK SHA-256: 1c1a72e147d4280a7382420825fc8bfcca5dcaa8e862831283dff9a897b59b93.
- This artifact is the 0.24 build with the previous adaptive FPS policy; it is not the cadence-fix build below.

### 14.12 Experiment 02 — preserve measured source cadence — 2026-12-14

**Change**
- Added pure Kotlin SourceFpsPolicy: use valid measured source FPS first, then declared MediaFormat.KEY_FRAME_RATE, then a conservative 30fps fallback; round fractional nominal rates (29.97→30, 59.94→60) and cap output at 60fps.
- Replaced the adaptive 30/60 decision in resolveAdaptiveFps() with the source-cadence policy.
- Disabled the adaptive probe/half-rate frame-grid and hold/blend selection for this path. The normal decoder-frame handler emits a CFR timeline at the selected integer output rate.
- Bitrate selection remains 9.5Mbps for rates >=50fps and 7.5Mbps below 50fps.
- Kept micro-contrast at 0.24. No changes to Wiener, vibrancy, hue gain, pyramid, tone curve, highlight handling, temporal SSIM shader, or audio code.
- Added JVM tests for 23.976/24, 25, 29.97/30, 48, 50, 59.94/60, invalid measurements, declared-rate fallback, and upper-rate clamping.

**Limitations and verification gates**
- This is nominal integer CFR preservation, not exact rational preservation of 30000/1001 or 60000/1001. The Stage 0 TimeGrid helper is still not wired into the Android EGL/encoder path.
- CI success will prove JVM policy tests and APK packaging only. Device-side verification must inspect the exported MP4 sample PTS, frame count, duration, and A/V offset; do not infer actual 60fps delivery from KEY_FRAME_RATE alone.
- Then compare the same 60fps source locally and after Snapchat. Only after cadence is confirmed should the next isolated visual experiment test Wiener luma/chroma separation, followed by vibrancy/green neutralization as a separate experiment.


### 14.13 Recovery of the pre-lead visual reference — 2026-12-14

**Owner feedback / correction**
- The owner reports that the best recipient-visible video result was achieved before the assistant took technical leadership, and that subsequent assistant-led processing regressions made the result worse than the unprocessed source.
- This supersedes the earlier provisional decision in 14.11 to retain micro-contrast 0.24. Do not treat 0.24 as a quality win; the owner has explicitly rejected the result.

**Recovered pre-takeover snapshot**
- Exact repository commit: `0ed4543e56a75ea4b7c5f073877928f99d4693fe` (2026-12-13 17:51:55 UTC).
- Created frozen recovery branch: `recovery/pre-takeover-reference`, pointing exactly to that commit.
- Recovered GitHub Actions run #104: ID `49143132961`, completed successfully.
- Artifact ID `16687459263`, name `SnapHD-v3.1`, not expired at recovery; artifact ZIP digest `sha256:0d694fed53e19c1f0c8ecbbeccf8dfc474c2cda4cc9720c3ac1c8d2c1f9aba0a`.
- Extracted APK SHA-256: `838ad8d0fdacd969db51da9175f86893c042a6767386abf12c7d7d34082c32d6`.
- The artifact was downloaded and verified against the GitHub artifact ZIP digest. CI success confirms build/package only, not runtime quality.

**Video-source provenance**
- The prior successful run #99 was commit `7ba6251008a74ee84e3af3e7d1b40572c8ec7a56`, run ID `49125796464`, artifact ID `16680882514`.
- The `VideoOptimizer.kt` blob SHA is identical at commits `7ba6251` and `0ed4543`: `a34ffc769e195b297513ea4e2852377ed9627999`. The final pre-takeover commit `0ed4543` changes `PhotoOptimizer.kt`, not the video source. Therefore the recovered #104 APK contains the same video implementation as the #99 snapshot.
- Verified active Vivid uniforms in the recovered source: micro-contrast 0.48, vibrancy 0.62, shadow lift 0.18. The adaptive FPS path and its optional half-rate FrameGrid2to1 / hold-blend path are present in this reference.
- The #99 video-source changes include the JND/noise-floor threshold adjustment and completion of the hold-frame/pre-SDR blend path. Preserve this exact code for the baseline; do not cherry-pick isolated parts until the output is tested.

**Decision / next experiment**
- Treat `0ed4543` + artifact `16687459263` as the frozen pre-takeover reference candidate, not yet as a proven universal optimum.
- Do not overwrite this branch or artifact. Keep all future experiments on separate branches.
- The next device-side comparison must use the same original clip, same Vivid preset, same Snapchat upload route, and recipient-saved result. Compare raw source, recovered #104 APK output, and current experimental APK output.
- No more color/Wiener/shader edits until the recovered reference has been checked against the owner's remembered best result. The FPS correction remains a separate hypothesis and must not be mixed into the visual baseline comparison.
- Main and the frozen recovery branch remain untouched by subsequent experimental changes.


### 14.14 Controlled visual re-test — restore micro-contrast only — 2026-12-14

**Purpose**
- Separate the owner's negative visual result for the 0.24 experiment from the independent FPS/cadence correction.
- Test whether restoring the pre-takeover micro-contrast value improves perceived detail while retaining the source-cadence FPS policy.

**Exact change**
- In `VideoOptimizer.kt`, changed only the active `cgMicroLoc` uniform from `0.24f` back to `0.48f`.
- Left SourceFpsPolicy, disabled FrameGrid2to1/hold blending, bitrate selection, Wiener, vibrancy 0.62, shadow lift 0.18, tone curve, temporal SSIM, encoder, audio, and all other settings untouched.
- Commit: `80fb32de5d637fa14cf8edb5d3084709fe99d410`.
- Verified the branch source contains exactly `GLES20.glUniform1f(cgMicroLoc, 0.48f)`.

**Build**
- GitHub Actions run #121, ID `49326729946`, triggered by this commit.
- Status at documentation time: in progress; no APK or test success is claimed yet.

**Interpretation**
- This is an isolated source-code change, not a visual-quality conclusion. Compare its recipient-side output against the frozen pre-takeover #104 APK and the earlier 0.24 build using the same source clip and Snapchat route.
- If this build improves detail but still differs from the pre-takeover result, the remaining likely difference is the FPS/hold-blend path; test that independently rather than combining further color changes.


### 14.15 Experiment 03 — neutralize green bias and reduce vibrancy — 2026-12-14

**Owner's visual verification of Build #121**
- Owner confirms source-FPS preservation restored clean, fluid motion during the opening camera pan (00:00.0–00:02.5). Decision: retain the source-cadence policy permanently.
- Owner confirms restoring micro-contrast from 0.24 to 0.48 reintroduced wall mottling, ringing/pixelation on white Arabic bag text, over-etched leaves, and waxy/clumped kitten fur. Decision: return active micro-contrast to 0.24.

**Implemented isolated color experiment**
- Starting point: experimental branch containing Build #121 source-cadence policy.
- Active micro-contrast: 0.24.
- Active vibrancy: 0.45 (down from 0.62).
- Removed the +0.10 Gaussian hue-gain peak centered at 145°; the green-region gain is now neutral with respect to that peak. Other hue shaping terms remain unchanged.
- Tone curve, highlight protection, Wiener filter, pyramid, encoder, and source-FPS policy are unchanged.
- This build intentionally does NOT decouple the Wiener filter. That is a separate next experiment, to avoid mixing the spatial-denoising variable with the color-neutralization test.

**Code**
- Branch: `experiment/color-neutralization-stage1`
- Code commit: `bddbc7631ca7c7f5c057059cc276226b60fdf092`
- Changed file: `app/src/main/java/com/example/snaphq/video/VideoOptimizer.kt`
- Added branch-scoped GitHub Actions workflow `.github/workflows/snapHD-experiment.yml` for APK build and artifact upload; awaiting its first run.

**Evaluation gate**
- Compare against Build #121 using the exact same source clip, Vivid preset, export route, Snapchat route, and recipient-saved output.
- Inspect green leaf hue/saturation, white fur neutrality, bag text edges, wall texture, and motion independently.
- If color improves but fur remains waxy, isolate Wiener luma/chroma separation in a subsequent build. Do not change the tone curve or highlight protection.
