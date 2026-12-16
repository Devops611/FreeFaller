# Freefall Android — Start-to-Build & Production Todo Plan

**Global Constraints:**
- Package root: `ai.freefall.android` under `/root/Freefall_Phone_Source/freefall-android/app/src/main/java/ai/freefall/android/`
- Kotlin `2.1.0`, `minSdk = 26`, `targetSdk = 35`, Coroutines `1.9.0`, OkHttp `4.12.0`, `kotlinx-serialization-json 1.7.3`.
- **Privacy Invariant:** `SecureFieldMask` must fail closed (never emit a frame if Accessibility is disconnected or `rootInActiveWindow` is null). Never log API keys or password text.
- **Safety Invariant:** Every mutating `Command` must pass `SafetyGate.assess()` before `ActionExecutor.execute()`, and every `#N` command must pass `ElementTable.isStale()`.
- **Verification Note:** Because `gradle` / Android SDK is not installed on this headless Linux host, every task must be proven via structural/syntax/consistency checks and unit tests written in `app/src/test/java/ai/freefall/android/`.

---

### Task 1: Author PRD, TRD, Architecture, System Design & Update AGENT.md
- **Files:**
  - Create `docs/PRD.md`, `docs/TRD.md`, `docs/ARCHITECTURE.md`, `docs/SYSTEM_DESIGN.md`
  - Modify `AGENT.md` to link and summarize all four docs.
- **Requirements:**
  - `PRD.md`: Vision, personas, FR-1..FR-8 (modes, `#N` vs pixel, instant commands, streaming planner, SafetyGate, SecureFieldMask, KillSwitch, PTT voice), non-goals.
  - `TRD.md`: SDK/toolchain versions, latency SLAs (`FrameGate` 256×160, `maxEdge = 1280`, 6-clock JSONL telemetry), security (`EncryptedSharedPreferences` AES256-GCM, untrusted-data fencing), lifecycle (`MediaProjection.Callback`, rotation).
  - `ARCHITECTURE.md`: Mermaid component diagram, package contracts, pure-Kotlin vs Android-framework boundary.
  - `SYSTEM_DESIGN.md`: Turn sequence diagram, `Mapping.toGlobal()` math, `KillSwitch`/`SafetyGate`/`ElementTable` state machines, data schemas.
  - `AGENT.md`: Add "Required Reading & Specifications" and concise architecture/contract summary.
- **Proof:** Verify all 4 files exist, `AGENT.md` links them, and all referenced Kotlin symbols match actual files.

### Task 2: Implement PromptBuilder & Multi-Provider OkHttp SSE Clients
- **Files:**
  - Create `app/src/main/java/ai/freefall/android/brain/PromptBuilder.kt`
  - Create `app/src/main/java/ai/freefall/android/providers/OpenAiResponsesProvider.kt`
  - Create `app/src/main/java/ai/freefall/android/providers/AnthropicProvider.kt`
  - Create `app/src/main/java/ai/freefall/android/providers/GeminiProvider.kt`
  - Create `app/src/main/java/ai/freefall/android/providers/OpenRouterProvider.kt`
  - Create `app/src/test/java/ai/freefall/android/PromptBuilderTest.kt`
- **Requirements:**
  - `PromptBuilder`: builds `systemPrompt(mode, hasElements, width, height)` and `buildContext(task, elementsText, feedback, history)` wrapping untrusted element text/history inside `<<<UNTRUSTED DATA>>>` delimiters.
  - Each SSE provider implements `LlmProvider` (`stream(systemPrompt, userContext, frames): Flow<String>`) using `OkHttpClient` + `EventSources.createFactory` + `callbackFlow`, base64-encoding JPEG frames and parsing SSE text deltas.
- **Proof:** Unit test `PromptBuilderTest` covering untrusted-data fencing, element table inclusion, and mode instructions; verify all files compile-clean structurally.

### Task 3: Implement Decider, BrainLoop & 6-Clock JSONL Telemetry
- **Files:**
  - Create `app/src/main/java/ai/freefall/android/providers/Decider.kt`
  - Create `app/src/main/java/ai/freefall/android/brain/TelemetryLogger.kt`
  - Create `app/src/main/java/ai/freefall/android/brain/BrainLoop.kt`
  - Create `app/src/test/java/ai/freefall/android/BrainLoopTest.kt`
- **Requirements:**
  - `Decider`: `stepDone()`, `needsReplan()`, `risk()` with `LocalDecider` offline keyword fallback.
  - `TelemetryLogger`: appends 6-clock JSONL events to `runs/<session>.jsonl` without logging secrets or frame bytes.
  - `BrainLoop`: coroutine loop waiting on `FrameRing.waitFirst()`, streaming `LlmProvider` into `LineParser`, dispatching via `Channel` through `SafetyGate` -> confirmation bridge -> `ActionExecutor`, with overlapped `earlyDone`, `_replanWatch`, 3-strike repeat guard, and `KillSwitch` cancellation.
- **Proof:** `BrainLoopTest` covering fake `LlmProvider` streaming `press #1` + `done`, repeat-guard abort, and `KillSwitch` abort.

### Task 4: Harden Key Storage, ActionExecutor, OverlayController & ScreenCaptureService
- **Files:**
  - Create `app/src/main/java/ai/freefall/android/storage/KeyStore.kt` (`EncryptedSharedPreferences` AES256-GCM)
  - Modify `app/src/main/java/ai/freefall/android/control/ActionExecutor.kt` (`Command.Open` via `PackageManager`, `Command.Type` on `FOCUS_INPUT`)
  - Modify `app/src/main/java/ai/freefall/android/overlay/OverlayController.kt` (interactive `CompletableDeferred<Boolean>` Confirm/Deny card + Guide-mode `Point` badge)
  - Modify `app/src/main/java/ai/freefall/android/capture/ScreenCaptureService.kt` (`MediaProjection.Callback.onStop()`, `ACTION_SCREEN_OFF` -> `KillSwitch`)
  - Modify `app/src/main/java/ai/freefall/android/ui/MainActivity.kt` (wire `KeyStore`, provider selection, and `BrainLoop` run)
- **Requirements:** Preserve all privacy/safety invariants.
- **Proof:** Verify all modified files reference valid symbols and manifest permissions; update `CoreLogicTest` / `KeyStore` contracts.

### Task 5: ProGuard/R8 Rules & Final Production Verification
- **Files:**
  - Create `app/proguard-rules.pro`
  - Modify `app/build.gradle.kts` (`isMinifyEnabled = true`, `isShrinkResources = true` on `release`)
- **Requirements:** Keep `kotlinx.serialization` and OkHttp/SSE classes.
- **Proof:** Final whole-repo consistency check (`git status`, `git log`, symbol cross-check).
