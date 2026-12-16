# Product Requirements Document (PRD) — Freefall Android

**Product:** Freefall Android (`ai.freefall.android`)  
**Version:** 0.1.0  
**Reference Implementation:** `/root/Freefall_Phone_Source/freefall-main` (desktop)  
**Target Platform:** Android API 26+ (Android 8.0 Oreo through Android 15 / API 35)

---

## 1. Vision

Freefall Android is a standalone, pure-Kotlin, privacy-first phone automation and visual guidance agent. It observes the device screen in real time via Android `MediaProjection`, reads semantic UI structure via `AccessibilityService`, streams compact visual-and-element context to a Vision-Language Model (VLM), and executes verified user-approved actions—or coaches the user visually without touching the UI—while keeping passwords, API credentials, and emergency stop control strictly under local device custody.

Unlike cloud-hosted screen-streaming bots or root-only automation frameworks, Freefall Android runs entirely on an unrooted stock Android device with:
- **Fail-closed visual redaction** (`SecureFieldMask`) before any frame leaves the capture surface.
- **Deterministic fast paths** (`InstantCommands`) that handle common navigation in zero LLM round-trips.
- **Line-by-line streaming execution** (`LlmProvider` + `LineParser`) so actions begin as soon as the model completes a command line.
- **Tiered action gating** (`SafetyGate`) and **stale-target verification** (`ElementTable`) before every mutating OS action.
- **Hardware and overlay emergency stops** (`KillSwitch`) that immediately halt execution.

---

## 2. Target Personas

1. **Hands-Free / Everyday Mobile User**
   - Uses push-to-talk voice (`VoiceController`) or short text prompts to navigate apps, open tools, scroll feeds, or fill routine forms without tedious multi-tap workflows.
   - Needs instant feedback (`Say`), low-latency basic navigation (`InstantCommands`), and confidence that irreversible actions (payments, deletes, sending messages) require explicit approval.

2. **Guided Learner / Accessibility-Assisted User**
   - Uses `ExecutionMode.GUIDE` so Freefall never injects taps or text, instead highlighting controls on screen (`Command.Point`) and speaking short instructions (`Command.Say`).
   - Retains full physical control over every tap and submission.

3. **Power User / Developer / QA Engineer**
   - Inspects deterministic behavior in `ExecutionMode.DRY_RUN`, reviews local 6-clock latency telemetry (`runs/<session>.jsonl`) via `SessionClock`, and configures their own VLM provider key (`OpenAiResponsesProvider`, `AnthropicProvider`, `GeminiProvider`, `OpenRouterProvider`) stored locally in `EncryptedSharedPreferences`.

---

## 3. Functional Requirements (FR-1 .. FR-8)

### FR-1: Execution Modes (`ExecutionMode`)
The system shall support four explicit execution modes defined in `ai.freefall.android.brain.ExecutionMode` and configured via `BrainConfig`:
- **`DRY_RUN`**: Runs observation, prompt generation, command parsing, and `SafetyGate` evaluation without injecting OS gestures or node actions (`ActionExecutor.execute()` returns `ExecResult(true, "dry-run")`).
- **`BACKGROUND`**: Default mode (`BrainConfig.mode = ExecutionMode.BACKGROUND`). Operates on the active app context using `#N` accessibility commands and coordinate gestures while respecting `SafetyGate` confirmations.
- **`DRIVE`**: Full interactive autonomous execution across apps with `SafetyGate` enforcement.
- **`GUIDE`**: Non-mutating coaching mode. `ActionExecutor.execute()` rejects any command where `!cmd.isGuideSafe` (`guide_mode: Guide never acts`), permitting only `Command.Point`, `Command.Say`, `Command.Wait`, and `Command.Done`.

### FR-2: Dual Targeting — `#N` Accessibility Elements vs. Pixel Coordinates
Freefall shall support both semantic element targeting and pixel-coordinate targeting:
- **`#N` Element Targeting (`ElementTable`)**:
  - `FreefallAccessibilityService.currentElementTable()` invokes `ElementTable.build(rootInActiveWindow)` to snapshot up to `MAX_ELEMENTS = 150` visible actionable or labeled nodes as `ElementSnapshot` records (`#1`, `#2`, ...), with coordinates mapped into screenshot space via `Mapping.toShot()`.
  - Supported commands: `Command.ElPress` (`press #N`), `Command.ElType` (`type #N "text"`), `Command.ElFocus` (`focus #N`).
  - Before executing any `#N` command, `ActionExecutor.execElement()` shall call `ElementTable.isStale(snap)` to verify `node.refresh()`, current bounds, and role; if changed, execution aborts with `"stale_target"`.
- **Pixel Coordinate Targeting (`Mapping`)**:
  - When a target lacks an accessibility node (e.g., canvas views, custom renderers, WebViews), the planner emits screenshot-space coordinates for `Command.Click` (`click X Y`, `double X Y`), `Command.Drag` (`drag X1 Y1 X2 Y2`), `Command.Scroll` (`scroll X Y DX DY`), and `Command.Point` (`point X Y ["label"]`).
  - `ActionExecutor` transforms screenshot coordinates to physical display pixels using `Mapping.toGlobal()` and injects gestures via `AccessibilityService.dispatchGesture()`.
- **Global & App Navigation Commands**:
  - `Command.Press` (`press back`, `press home`, `press recents`) maps to `AccessibilityService.performGlobalAction()`.
  - `Command.Open` (`open "App"`) resolves and launches installed apps via `PackageManager` (`FLAG_ACTIVITY_NEW_TASK`).
  - `Command.Type` (`type "text"`) types into the currently focused `FOCUS_INPUT` editable node.

### FR-3: Deterministic Instant Commands (`InstantCommands`)
Before invoking any remote VLM, `InstantCommands.match(utterance, frameWidth, frameHeight)` shall deterministically recognize high-frequency commands:
- `"go back"` / `"back"` -> `press back`
- `"go home"` / `"home"` -> `press home`
- `"recents"` / `"recent apps"` -> `press recents`
- `"open <name>"` / `"launch <name>"` -> `open "<name>"`
- `"scroll up|down [N]"` -> `scroll <frameWidth/2> <frameHeight/2> 0 <±notches*120>` (clamped to `1..20` notches, default `3`).

All command lines produced by `InstantCommands` remain subject to `LineParser`, `SafetyGate.assess()`, and `ActionExecutor.execute()`.

### FR-4: Streaming VLM Planner & Incremental Line Execution
When an utterance does not match `InstantCommands`:
- The planner (`BrainLoop`, planned in Milestone A / Task 3) waits for an initial frame from `FrameRing.waitFirst()`, builds the prompt via `PromptBuilder` (Milestone A / Task 2), and streams text tokens from an `LlmProvider` (`Flow<String>`).
- `LineParser.feed(chunk)` incrementally parses each newline-terminated line into `ParseResult.Parsed(Command)`, `ParseResult.Rejected(raw, reason)`, or `ParseResult.Prose(raw)` without waiting for the full response to finish.
- Parsed commands flow serially through a coroutine `Channel` to `SafetyGate` -> user confirmation (if `CONFIRM`) -> `ActionExecutor`.
- The loop incorporates overlapped `earlyDone` evaluation (`BrainConfig.earlyDoneThreshold = 0.85`), `_replanWatch` monitoring `FrameRing.changes`, a 3-strike repeat guard, and `Decider` (`stepDone`, `needsReplan`, `risk` with `LocalDecider` offline fallback) bounded by `BrainConfig.maxTurns = 25` and `BrainConfig.maxSeconds = 180.0`.

### FR-5: Four-Tier Safety Gate (`SafetyGate`)
Every mutating `Command` (`cmd.isMutating == true`)—whether from `InstantCommands` or an `LlmProvider`—shall pass `SafetyGate.assess(cmd, targetLabel, isPasswordField)` before `ActionExecutor.execute()`:
1. **Tier 1 — Hard Deny (`VerdictAction.DENY`)**: Blocks dangerous piped shell commands (`(curl|wget)\b.*\|\s*(sh|bash|zsh)\b`) in `Command.Type` / `Command.ElType`.
2. **Tier 2 — Always Confirm (`VerdictAction.CONFIRM` when `confirmationsEnabled = true`)**: Triggers on line breaks (`\n`, `\r`) in typed text, password target fields (`isPasswordField = true`), or target labels containing risky keywords (`send`, `submit`, `pay`, `purchase`, `buy`, `checkout`, `confirm order`, `delete`, `remove`, `erase`, `transfer`, `wire`, `unsubscribe`, `sign out`).
3. **Tier 3 — Fast Path (`VerdictAction.ALLOW`, `fastPath = true`)**: Allows `Command.ElPress` and `Command.ElType` on non-password, non-risky elements with a non-blank label.
4. **Tier 4 — Default / Risk Scoring**: Returns `VerdictAction.ALLOW` for low-risk actions or delegates to `Decider.risk()` scoring when configured.
5. **Interactive Confirmation UI**: When `SafetyGate` returns `VerdictAction.CONFIRM`, `OverlayController` presents an interactive Confirm / Deny card on `TYPE_ACCESSIBILITY_OVERLAY` bridged to the planner via `CompletableDeferred<Boolean>`.

### FR-6: Fail-Closed Privacy (`SecureFieldMask` & Log Hygiene)
- `ScreenCaptureService` shall pass every captured frame through `SecureFieldMask.check(mapping)` before encoding or buffering.
- **Fail-Closed Gate**: If `FreefallAccessibilityService.instance == null` or `rootInActiveWindow == null`, `SecureFieldMask.check()` returns `Verdict.Hold` and **no frame is encoded or pushed to `FrameRing`**.
- **Password Field Redaction**: Every node with `node.isPassword == true` has its screen bounds mapped via `Mapping.toShot()`, padded by 2px in screenshot space, and filled solid `Color.BLACK` by `SecureFieldMask.applyMask()` prior to JPEG compression.
- **Element Table Sanitization**: `ElementTable.build()` replaces the text/label of any `node.isPassword` node with `"[password]"`.
- **Credential & Telemetry Hygiene**: API keys are never hardcoded or logged; telemetry JSONL logs never record raw JPEG bytes, API keys, or unredacted password contents.

### FR-7: Emergency Kill Switch (`KillSwitch`)
Users shall be able to halt all agent activity instantaneously from any screen via `ai.freefall.android.safety.KillSwitch`:
1. **Floating Overlay Stop Pill**: `OverlayController` renders an always-accessible `"STOP Freefall"` button (`TYPE_ACCESSIBILITY_OVERLAY`) that calls `killSwitch.trigger("Overlay Stop button")`.
2. **Hardware Volume-Down Double-Tap**: `FreefallAccessibilityService.onKeyEvent()` feeds `KEYCODE_VOLUME_DOWN` `ACTION_DOWN` timestamps into `KillSwitch.onVolumeDown(eventTime)`; two presses within `doubleTapWindowMs = 1000L` call `trigger("Volume Down pressed twice")`.
3. **Screen-Off Broadcast**: `ACTION_SCREEN_OFF` triggers `KillSwitch` so automation cannot continue with the display locked/off.
4. **Immediate Effect**: `KillSwitch.trigger()` atomically sets `_reason` and updates `stoppedFlow` (`StateFlow<Boolean>`) to `true`, cancelling active planner streams and gesture coroutines.

### FR-8: Push-to-Talk Voice & Spoken Feedback (`VoiceController`)
- `VoiceController` provides on-device Android `SpeechRecognizer` push-to-talk (STT) using `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` (`LANGUAGE_MODEL_FREE_FORM`) requiring `RECORD_AUDIO` permission, feeding recognized utterances into the `InstantCommands` / planner pipeline.
- `VoiceController` initializes Android `TextToSpeech` (`Locale.US`) and invokes `speak(text)` (`QUEUE_FLUSH`, utterance `"freefall-say"`) when `Command.Say` executes.

---

## 4. Non-Goals

The following are explicitly out of scope for Freefall Android v0.1.0:
1. **Root, ADB, or System-Signed Privileges**: Freefall must operate strictly with standard user-granted Android permissions (`AccessibilityService`, `MediaProjection`, `POST_NOTIFICATIONS`, `RECORD_AUDIO`).
2. **Custom Input Method Editor (IME)**: Complex multi-key hardware chords (`Command.Press` chords other than `back`, `home`, `recents`) are not supported without a custom IME and return an explicit unsupported error.
3. **Bypassing Android OS Security Surfaces**: Freefall will never attempt to capture `FLAG_SECURE` surfaces protected by the OS, auto-approve Android's `MediaProjection` system consent dialog, or auto-enable `AccessibilityService`.
4. **Cloud Telemetry or Remote Frame Archival**: All session logs (`runs/<session>.jsonl`) and API keys remain strictly local on-device (`android:allowBackup="false"`).
5. **Autonomous UI Manipulation in `GUIDE` Mode**: `GUIDE` mode is strictly read-and-highlight; it will never dispatch taps, swipes, or text input.
