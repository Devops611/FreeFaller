# Architecture — Freefall Android

**Package Root:** `ai.freefall.android`  
**Source Root:** `app/src/main/java/ai/freefall/android/`  
**Unit Test Root:** `app/src/test/java/ai/freefall/android/`

---

## 1. Component Architecture

Freefall Android separates deterministic, JVM-testable **pure-Kotlin core logic** (command AST, incremental parsing, frame delta gating, ring buffer, coordinate mapping, safety gating, kill switch, session clocks, prompt building, planner loop) from **Android-framework adapters** (`MediaProjection`, `AccessibilityService`, `WindowManager`, `SpeechRecognizer`/`TextToSpeech`, `EncryptedSharedPreferences`, Jetpack Compose UI).

```mermaid
flowchart TD
    UI["MainActivity / FreefallHomeScreen (Compose UI)"] --> App["FreefallApp (SessionClock, FrameRing, KillSwitch)"]
    Voice["VoiceController (SpeechRecognizer + TextToSpeech)"] --> UI

    subgraph Capture ["Capture Pipeline (ai.freefall.android.capture)"]
        SCS["ScreenCaptureService (MediaProjection + VirtualDisplay)"] --> FG["FrameGate (256x160 Luma Grid)"]
        FG -->|changed or heartbeat| SFM["SecureFieldMask (Fail-Closed + isPassword Blackout)"]
        SFM -->|Verdict.Mask + JPEG| FR["FrameRing (Bounded Ring Buffer)"]
    end

    subgraph Brain ["Pure-Kotlin Brain (ai.freefall.android.brain & providers)"]
        IC["InstantCommands (Zero-LLM Fast Match)"]
        PB["PromptBuilder (Untrusted-Data Fencing)"]
        LLM["LlmProvider (OpenAI / Anthropic / Gemini / OpenRouter SSE)"]
        LP["LineParser (Incremental Command AST)"]
        BL["BrainLoop (Streaming Turn Orchestrator)"]
        DEC["Decider / LocalDecider (stepDone, needsReplan, risk)"]
        CLK["SessionClock / ActionTiming / TelemetryLogger"]

        IC --> LP
        FR --> BL
        PB --> LLM
        LLM -->|Flow of chunks| LP
        LP --> BL
        DEC --> BL
        BL --> CLK
    end

    subgraph Safety ["Safety & Emergency Stop (ai.freefall.android.safety)"]
        SG["SafetyGate (4-Tier ALLOW / CONFIRM / DENY)"]
        KS["KillSwitch (Atomic Stop + StateFlow)"]
    end

    subgraph Control ["Accessibility & Overlay (ai.freefall.android.control & overlay)"]
        FAS["FreefallAccessibilityService (Root Window + KeyEvents)"]
        ET["ElementTable (#N Snapshot + isStale)"]
        MAP["Mapping (toShot / toGlobal / frameSize)"]
        AE["ActionExecutor (performAction + dispatchGesture)"]
        OC["OverlayController (Stop Pill + Confirm Card + Guide Point)"]

        FAS --> ET
        FAS --> OC
        FAS --> AE
        MAP --> AE
        ET --> AE
    end

    subgraph Storage ["Credential Storage (ai.freefall.android.storage)"]
        KST["KeyStore (EncryptedSharedPreferences AES256-GCM)"]
    end

    FAS -->|rootInActiveWindow| SFM
    ET -->|ElementTable lines| PB
    BL --> SG
    IC --> SG
    SG -->|VerdictAction.CONFIRM| OC
    SG -->|ALLOW / Approved| AE
    OC -->|Stop Pill| KS
    FAS -->|Vol-Down x2| KS
    SCS -->|ACTION_SCREEN_OFF| KS
    KS -->|stoppedFlow| BL
    KST --> LLM
    BL -->|Command.Say| Voice
```

> **Implementation Status Note:** In the current scaffold, `BrainLoop`, `PromptBuilder`, `TelemetryLogger` (`brain/`), the concrete SSE clients and `Decider`/`LocalDecider` (`providers/`), and `KeyStore` (`storage/`) are specified for Milestones A–B (Tasks 2–4 in `TODO_BUILD_PLAN.md`); all other components shown above exist in the repository today.

---

## 2. Package Contracts

### `ai.freefall.android` (Application Root)
- **`FreefallApp`** (`FreefallApp.kt`): `Application` subclass holding process-wide singletons:
  - `clock: SessionClock`
  - `frameRing: FrameRing`
  - `killSwitch: KillSwitch`

### `ai.freefall.android.brain`
- **`ExecutionMode`** & **`BrainConfig`** (`BrainConfig.kt`): Defines `DRY_RUN`, `BACKGROUND`, `DRIVE`, `GUIDE` modes and loop parameters (`maxTurns = 25`, `maxSeconds = 180.0`, `maxEdge = 1280`, `jpegQuality = 70`, `heartbeatSeconds = 1.0`, `earlyDoneThreshold = 0.85`, `confirmations = true`).
- **`Command`**, **`ParseResult`**, **`LineParser`** (`LineParser.kt`): Sealed command AST (`Click`, `Drag`, `Scroll`, `Type`, `Press`, `ElPress`, `ElType`, `ElFocus`, `Open`, `Wait`, `Say`, `Done`, `Point`) with `isMutating` and `isGuideSafe` flags; incremental newline-delimited parser (`feed()`, `finish()`, `parseLine()`) supporting coordinate clamping and `#N` ID validation against `validElementIds`.
- **`InstantCommands`** (`InstantCommands.kt`): Deterministic regex/keyword matcher (`match(utterance, frameWidth, frameHeight)`) emitting command lines for `back`, `home`, `recents`, `open`/`launch`, and `scroll up|down`.
- **`SessionClock`** & **`ActionTiming`** (`SessionClock.kt`): Monotonic nanosecond clock and 6-clock breakdown (`observation`, `transport`, `inference`, `dispatch`, `app_response`, `feedback`, plus `line` and `total`).
- *Planned (Tasks 2–3):* **`PromptBuilder`** (builds system prompt and untrusted-fenced context), **`TelemetryLogger`** (writes JSONL events to `filesDir/runs/<session>.jsonl`), **`BrainLoop`** (coordinates `FrameRing`, `LlmProvider`, `LineParser`, `Decider`, `SafetyGate`, `OverlayController`, `ActionExecutor`, and `KillSwitch`).

### `ai.freefall.android.capture`
- **`FrameGate`** (`FrameGate.kt`): `256 × 160` (`COLS = 256`, `ROWS = 160`) luma-grid change detector (`sampleRgba()`, `feed()`, `reset()`). Emits changed shot-space bounding box `[x, y, w, h]` or `null` when no cell exceeds `threshold = 6`.
- **`ScreenFrame`** & **`FrameRing`** (`FrameRing.kt`): Thread-safe bounded ring (`capacity = 8`) tracking monotonic `changes: Long` and suspending via `waitFirst(timeoutMs = 5000)`.
- **`SecureFieldMask`** (`SecureFieldMask.kt`): Fail-closed redactor (`check(mapping)` -> `Verdict.Mask` | `Verdict.Hold`, `applyMask(bitmap, rects)`). Holds capture whenever `FreefallAccessibilityService.instance == null` or `rootInActiveWindow == null`.
- **`ScreenCaptureService`** (`ScreenCaptureService.kt`): Foreground `MediaProjection` service (`foregroundServiceType="mediaProjection"`), running `VirtualDisplay` + `ImageReader` on `HandlerThread("freefall.capture")`.

### `ai.freefall.android.control`
- **`DisplayGeometry`** & **`Mapping`** (`Mapping.kt`): Pure-Kotlin coordinate transformer (`toGlobal()`, `toShot()`, `frameSize()`).
- **`ElementSnapshot`** & **`ElementTable`** (`ElementTable.kt`): Snapshots up to `MAX_ELEMENTS = 150` visible actionable/labeled `AccessibilityNodeInfo` items as `#N` entries (masking password labels as `"[password]"`), formats prompt lines (`toPromptLines(mapping)`), and performs pre-execution freshness checks (`isStale(expected)`).
- **`FreefallAccessibilityService`** (`FreefallAccessibilityService.kt`): Holds `instance` singleton, initializes `OverlayController`, filters `KEYCODE_VOLUME_DOWN` in `onKeyEvent()` for `KillSwitch`, and provides `currentElementTable()`.
- **`ActionExecutor`** & **`ExecResult`** (`ActionExecutor.kt`): Executes `Command` instances respecting `ExecutionMode.GUIDE` (`isGuideSafe`) and `DRY_RUN`, checking `ElementTable.isStale()` before `#N` node actions and dispatching gestures via `AccessibilityService.dispatchGesture()`.

### `ai.freefall.android.safety`
- **`SafetyGate`**, **`Verdict`**, **`VerdictAction`** (`SafetyGate.kt`): 4-tier pre-action gate returning `ALLOW`, `CONFIRM`, or `DENY` (`fastPath` for safe named `#N` inputs).
- **`KillSwitch`** (`KillSwitch.kt`): Thread-safe emergency stop flag (`stoppedFlow: StateFlow<Boolean>`, `stopped`, `reason`, `onVolumeDown(nowMs)`, `trigger(why)`, `reset()`).

### `ai.freefall.android.providers`
- **`LlmProvider`** (`LlmProvider.kt`): Streaming VLM contract (`val name: String`, `fun stream(systemPrompt, userContext, frames): Flow<String>`).
- *Planned (Tasks 2–3):* `OpenAiResponsesProvider`, `AnthropicProvider`, `GeminiProvider`, `OpenRouterProvider` (OkHttp SSE adapters), and `Decider` / `LocalDecider` (`stepDone`, `needsReplan`, `risk`).

### `ai.freefall.android.overlay`
- **`OverlayController`** (`OverlayController.kt`): Manages `TYPE_ACCESSIBILITY_OVERLAY` floating `"STOP Freefall"` pill; planned Task 4 additions add interactive Confirm/Deny modal (`CompletableDeferred<Boolean>`) and Guide-mode `Command.Point` overlay.

### `ai.freefall.android.voice`
- **`VoiceController`** (`VoiceController.kt`): Wraps Android `SpeechRecognizer` (push-to-talk STT) and `TextToSpeech` (`speak()` for `Command.Say`).

### `ai.freefall.android.ui`
- **`MainActivity`** & **`FreefallHomeScreen`** (`MainActivity.kt`): Jetpack Compose entry point for enabling Accessibility, requesting `MediaProjection` consent, observing `KillSwitch.stoppedFlow`, selecting `ExecutionMode`, and submitting tasks.

### `ai.freefall.android.storage` *(Planned — Task 4)*
- **`KeyStore`**: `EncryptedSharedPreferences` (`MasterKey.AES256_GCM`) wrapper for provider API keys.

---

## 3. Pure-Kotlin vs. Android-Framework Boundary

Keeping core decision, parsing, mapping, and safety logic free of `android.*` imports enables fast JVM unit tests (`./gradlew :app:testDebugUnitTest`) without Robolectric or an emulator.

| Layer | Pure-Kotlin (JVM-Testable, Zero `android.*` Imports) | Android-Framework Bound (`android.*` / `androidx.*`) |
|---|---|---|
| **Brain** | `BrainConfig`, `ExecutionMode`, `Command`, `ParseResult`, `LineParser`, `InstantCommands`, `SessionClock`, `ActionTiming`, *(planned)* `PromptBuilder`, `BrainLoop`, `TelemetryLogger` | *(none; `TelemetryLogger` receives a `File` / writer injected from `context.filesDir`)* |
| **Capture** | `FrameGate`, `ScreenFrame`, `FrameRing` | `ScreenCaptureService`, `SecureFieldMask` (`Bitmap`, `Canvas`, `Rect`, `AccessibilityNodeInfo`) |
| **Control** | `DisplayGeometry`, `Mapping` | `FreefallAccessibilityService`, `ElementTable` (`Rect`, `AccessibilityNodeInfo`), `ActionExecutor` (`Path`, `Bundle`, `GestureDescription`) |
| **Safety** | `SafetyGate`, `Verdict`, `VerdictAction`, `KillSwitch` | *(wired by Android triggers: `OverlayController`, `FreefallAccessibilityService.onKeyEvent`, `ACTION_SCREEN_OFF`)* |
| **Providers** | `LlmProvider` interface, *(planned)* SSE parsers, `Decider` / `LocalDecider` | OkHttp transport (JVM-testable with `MockWebServer`) |
| **UI / Overlay / Voice / Storage** | *(none)* | `FreefallApp`, `MainActivity`, `OverlayController`, `VoiceController`, *(planned)* `KeyStore` |

### Boundary Rules
1. **Never import `android.*` inside `brain/`, `safety/`, `FrameGate`, `FrameRing`, or `Mapping`.** Represent rectangles and geometry in pure Kotlin (`DisplayGeometry`, `IntArray`, `Pair`) at the boundary.
2. **All Android side effects sit behind thin interfaces or service adapters** (`LlmProvider`, `ActionExecutor`, `OverlayController`), allowing `BrainLoop` and `SafetyGate` to be exhaustively unit-tested on the JVM with fake providers and clocks.
