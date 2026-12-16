# AGENT.md — Production-Readiness Playbook for AI Agents

This file instructs AI coding agents on how to take `/root/Freefall_Phone_Source/freefall-android` from its current scaffold to a production-ready Android application, while preserving every safety, privacy, and architectural invariant from the reference implementation in `/root/Freefall_Phone_Source/freefall-main`.

---

## 1. Architectural Invariants (DO NOT VIOLATE)

1. **Fail-Closed Privacy (`SecureFieldMask`):**
   - Never emit a `ScreenFrame` if `FreefallAccessibilityService.instance` is null or `rootInActiveWindow` is unavailable.
   - Never log or transmit password field values; only mask `node.isPassword` bounding rectangles in black before JPEG encoding.
   - Never include API keys or typed password text in telemetry JSONL logs.
2. **Safety Gate Before Every Mutating Action (`SafetyGate`):**
   - Every command—whether from `InstantCommands` or an LLM `LlmProvider` stream—must pass through `SafetyGate.assess()` before `ActionExecutor.execute()`.
   - Never bypass `SafetyGate` for `ElPress`, `ElType`, `Click`, `Drag`, `Scroll`, `Type`, or `Open`.
3. **Stale-Target Verification (`ElementTable`):**
   - All `#N` commands (`ElPress`, `ElFocus`, `ElType`) must call `ElementTable.isStale(snap)` right before acting and abort with `stale_target` if role or bounds changed.
4. **Kill Switch Priority (`KillSwitch`):**
   - Overlay Stop button, Volume-Down double-tap (`onKeyEvent`), and `ACTION_SCREEN_OFF` must immediately set `KillSwitch.stopped = true` and cancel active planner/gesture coroutines.
5. **No Untrusted Data Injection:**
   - Wrap `#N` element labels/text and task history inside explicit untrusted-data delimiters when building LLM prompts (mirroring `src/freefall/server/session.py` and `src/freefall/brain/prompt.py`).

---

## 2. Reference Map (Desktop Source → Android Target)

When implementing missing features, inspect the exact behavior in `../freefall-main`:
- **Planner loop, `_replan_watch`, `_early_done`, 3-strike repeat guard:** `../freefall-main/src/freefall/brain/loop.py`
- **System prompt & context builder:** `../freefall-main/src/freefall/brain/prompt.py`
- **Line grammar & lenient aliases:** `../freefall-main/src/freefall/commands.py`
- **Providers (OpenAI Responses, Anthropic, Gemini, OpenRouter):** `../freefall-main/src/freefall/providers/*.py`
- **Decider (`step_done`, `needs_replan`, `risk`) & `LocalDecider`:** `../freefall-main/src/freefall/decide/`
- **Safety rules & fast path:** `../freefall-main/src/freefall/safety/gate.py`
- **6-clock telemetry & JSONL writer:** `../freefall-main/src/freefall/clock.py`, `../freefall-main/src/freefall/telemetry.py`

---

## 3. Production-Readiness Work Queue

Execute these tasks in order, writing unit tests for every pure-Kotlin component:

### Milestone A — Complete the Pure-Kotlin Brain
1. **Implement `brain/PromptBuilder.kt`:** Port `system_prompt` and `build_context` (with `#N` element table, screen size, mode, feedback, and untrusted-data fences).
2. **Implement `providers/` SSE Clients:**
   - `OpenAiResponsesProvider.kt` (OkHttp SSE streaming text deltas)
   - `AnthropicProvider.kt` (Messages API SSE)
   - `GeminiProvider.kt` (`streamGenerateContent?alt=sse`)
   - `OpenRouterProvider.kt` (OpenAI-compatible SSE)
   - Use `kotlinx.serialization.json` and zero hardcoded keys.
3. **Implement `providers/Decider.kt`:** Support `step_done`, `needs_replan`, and `risk` scoring with `LocalDecider` keyword fallback and timeout guard.
4. **Implement `brain/BrainLoop.kt`:**
   - Wait for first frame in `FrameRing`.
   - Stream `LlmProvider` into `LineParser`, push parsed commands into a `Channel`, execute serially via `ActionExecutor` after `SafetyGate` + user confirmation.
   - Add overlapped `early_done`, `_replan_watch` (watching `FrameRing.changes`), and 3-strike repeat guard.
   - Record 6-clock timings via `SessionClock` to `filesDir/runs/<session>.jsonl` (`0600` mode).

### Milestone B — Harden Android Capture, Control & Security
5. **Key Storage (`EncryptedSharedPreferences`):** Store OpenAI/Anthropic/Gemini/OpenRouter API keys using `androidx.security:security-crypto` (`MasterKey.AES256_GCM`).
6. **Complete `ActionExecutor.kt`:**
   - Implement `Command.Open` using `PackageManager` app-name lookup + `startActivity` (`FLAG_ACTIVITY_NEW_TASK`).
   - Implement `Command.Type` on the currently focused editable `AccessibilityNodeInfo` (`FOCUS_INPUT`).
   - Handle `ACTION_SCREEN_OFF` broadcast receiver to trigger `KillSwitch`.
7. **Complete `OverlayController.kt`:**
   - Add interactive **Confirm / Deny** modal card on `TYPE_ACCESSIBILITY_OVERLAY` when `SafetyGate` returns `VerdictAction.CONFIRM` (bridged via `CompletableDeferred<Boolean>`).
   - Add Guide-mode canvas overlay for `Command.Point` (`circle`, `arrow`, `box`, `label`).
8. **Harden `ScreenCaptureService.kt`:**
   - Register `MediaProjection.Callback` (`onStop`) to clean up `VirtualDisplay` and `ImageReader` when the user revokes casting from Quick Settings.
   - Handle screen rotation / configuration changes by recreating `VirtualDisplay` with updated `DisplayGeometry`.

### Milestone C — Testing, Lint & Release Hardening
9. **Expand Unit Tests (`app/src/test/`):**
   - `BrainLoopTest` (mock `LlmProvider` + mock `ActionExecutor`, test `early_done`, repeat guard, `KillSwitch` abort).
   - `InstantCommandsTest`, `PromptBuilderTest`, `DeciderTest`.
10. **ProGuard / R8 Rules (`app/proguard-rules.pro`):** Keep `kotlinx.serialization` models and OkHttp/SSE classes; enable `isMinifyEnabled = true` for `release`.
11. **Lint & CI Verification:**
    - Run `./gradlew :app:testDebugUnitTest`
    - Run `./gradlew :app:lintDebug`
    - Run `./gradlew :app:assembleRelease` (or `assembleDebug`)

---

## 4. Verification Rules for Agents

- Never claim a build or test passed unless you ran `./gradlew ...` after your final edit and observed `BUILD SUCCESSFUL` with zero failed tests.
- If `gradle` or Android SDK is missing in the environment, report the exact missing tool and do not fabricate build output.
