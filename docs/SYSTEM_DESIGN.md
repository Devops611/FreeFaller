# System Design — Freefall Android

This document specifies runtime turn choreography, coordinate transformation math, safety/target state machines, and core data schemas for `ai.freefall.android`.

---

## 1. End-to-End Turn Sequence

The following sequence diagram traces a single user turn from screen capture through either `InstantCommands` fast-match or streaming `LlmProvider` inference, `SafetyGate` gating, `ElementTable.isStale()` verification, and `ActionExecutor` execution, with `KillSwitch` interruption.

```mermaid
sequenceDiagram
    autonumber
    participant SCS as ScreenCaptureService
    participant FG as FrameGate
    participant SFM as SecureFieldMask
    participant FR as FrameRing
    participant IC as InstantCommands
    participant BL as BrainLoop
    participant PB as PromptBuilder
    participant LLM as LlmProvider (SSE)
    participant LP as LineParser
    participant SG as SafetyGate
    participant OC as OverlayController
    participant ET as ElementTable
    participant AE as ActionExecutor
    participant KS as KillSwitch

    loop On ImageReader Frame
        SCS->>FG: sampleRgba() + feed(grid, shotW, shotH)
        alt changedRect != null or heartbeat >= 1.0s
            SCS->>SFM: check(mapping)
            alt Accessibility missing or root == null
                SFM-->>SCS: Verdict.Hold (drop frame)
            else Accessibility active
                SFM-->>SCS: Verdict.Mask(passwordRects)
                SCS->>SFM: applyMask(bmp, rects)
                SCS->>FR: push(ScreenFrame JPEG)
            end
        end
    end

    Note over IC,BL: User submits task (text or VoiceController STT)
    IC->>IC: match(utterance, w, h)
    alt Instant Match
        IC-->>BL: command lines (bypass LLM)
    else Requires Planner
        BL->>FR: waitFirst(timeoutMs = 5000)
        FR-->>BL: ScreenFrame
        BL->>ET: currentElementTable()
        ET-->>BL: ElementTable (#1..#N)
        BL->>PB: systemPrompt(...) + buildContext(task, elements)
        BL->>LLM: stream(systemPrompt, userContext, frames)
        loop Per SSE Text Chunk
            LLM-->>LP: feed(chunk)
            LP-->>BL: ParseResult.Parsed(cmd)
        end
    end

    par KillSwitch Monitor
        KS-->>BL: stoppedFlow == true -> cancel planner & gestures
    and Serial Command Execution
        BL->>SG: assess(cmd, targetLabel, isPasswordField)
        alt VerdictAction.DENY
            SG-->>BL: reject (log & feedback)
        else VerdictAction.CONFIRM
            SG-->>OC: prompt Confirm/Deny (CompletableDeferred)
            OC-->>BL: true (approved) / false (denied)
        else VerdictAction.ALLOW
            SG-->>BL: proceed
        end
        BL->>AE: execute(cmd, table, mapping)
        alt #N Element Command
            AE->>ET: isStale(snap)
            alt Stale
                ET-->>AE: true -> ExecResult(false, "none", "stale_target")
            else Fresh
                AE->>AE: node.performAction(...)
                AE-->>BL: ExecResult(true, "ax-*")
            end
        else Pixel Command
            AE->>AE: mapping.toGlobal(x, y) + dispatchGesture(...)
            AE-->>BL: ExecResult(true, "gesture-*")
        end
    end
```

---

## 2. Coordinate Mapping Mathematics (`Mapping`)

Implemented in `app/src/main/java/ai/freefall/android/control/Mapping.kt` using `DisplayGeometry(widthPx, heightPx, density)`.

### 2.1 Downscaling (`Mapping.frameSize`)
Given physical screen dimensions `(widthPx, heightPx)` and `maxEdge = 1280`:

```text
longEdge = max(widthPx, heightPx)
if longEdge <= maxEdge or longEdge <= 0:
    return (widthPx, heightPx)
k = maxEdge.toDouble() / longEdge
shotW = max(1, round(widthPx * k))
shotH = max(1, round(heightPx * k))
```

**Example (1080 × 2160 device):**  
`longEdge = 2160 > 1280` -> `k = 1280 / 2160 = 0.59259...` -> `shotW = 640`, `shotH = 1280`.

### 2.2 Screenshot Pixels to Physical Display Pixels (`Mapping.toGlobal`)
`toGlobal(x, y)` clamps screenshot coordinates to `[0, shotW - 1]` and `[0, shotH - 1]` and maps **pixel centers** (`+ 0.5`) back into physical screen coordinates for `AccessibilityService.dispatchGesture`:

$$
c_x = \text{clamp}(x,\; 0.0,\; \max(0, \text{shotW} - 1))
$$
$$
c_y = \text{clamp}(y,\; 0.0,\; \max(0, \text{shotH} - 1))
$$
$$
g_x = \frac{(c_x + 0.5) \cdot \text{display.widthPx}}{\max(1, \text{shotW})}, \qquad
g_y = \frac{(c_y + 0.5) \cdot \text{display.heightPx}}{\max(1, \text{shotH})}
$$

**Why `+ 0.5`?** Mapping the center of screenshot pixel `(0, 0)` on a `640 × 1280` frame for a `1080 × 2160` display produces `gx = 0.5 * 1080 / 640 = 0.84375f` and `gy = 0.5 * 2160 / 1280 = 0.84375f`, ensuring `toShot(gx, gy)` round-trips deterministically back to `(0, 0)` (`CoreLogicTest.mappingToGlobalUsesPixelCenters`).

### 2.3 Physical Display Pixels to Screenshot Pixels (`Mapping.toShot`)
Used by `ElementTable.toPromptLines()` and `SecureFieldMask.collectPasswordRects()` to project `AccessibilityNodeInfo` screen bounds into screenshot coordinates:

```text
if gx < 0 || gx >= display.widthPx || gy < 0 || gy >= display.heightPx:
    return null
sx = (gx * shotW / max(1, display.widthPx)).toInt()
sy = (gy * shotH / max(1, display.heightPx)).toInt()
return (sx, sy)
```

---

## 3. State Machines

### 3.1 `KillSwitch` State Machine (`safety/KillSwitch.kt`)

`KillSwitch` maintains an atomic `_reason: AtomicReference<String?>` and `stoppedFlow: StateFlow<Boolean>` (`doubleTapWindowMs = 1000L`).

```mermaid
stateDiagram-v2
    [*] --> ARMED : init (stopped=false, reason=null)
    ARMED --> ARMED : onVolumeDown(t) [first tap or delta > 1000ms]
    ARMED --> STOPPED : onVolumeDown(t) [0 <= t - lastTapMs <= 1000ms]
    ARMED --> STOPPED : trigger("Overlay Stop button")
    ARMED --> STOPPED : trigger("Screen turned off")
    STOPPED --> STOPPED : trigger(why) [ignored, compareAndSet(null, why) fails]
    STOPPED --> ARMED : reset() [explicit user restart]
```

**Invariants:**
- Only the first `trigger(why)` wins (`_reason.compareAndSet(null, why)`), preserving the root stop reason.
- `onVolumeDown(nowMs)` is `@Synchronized`; `reset()` clears `lastTapMs`, `_reason`, and `_stopped`.

### 3.2 `SafetyGate` Decision Flow (`safety/SafetyGate.kt`)

Every mutating `Command` passes sequentially through the 4-tier gate in `SafetyGate.assess(cmd, targetLabel, isPasswordField)`:

```mermaid
stateDiagram-v2
    [*] --> CheckMutating
    CheckMutating --> ALLOW : !cmd.isMutating ("non-mutating")
    CheckMutating --> Tier1_ShellCheck : cmd.isMutating
    Tier1_ShellCheck --> DENY : Type/ElType matches dangerousShell regex
    Tier1_ShellCheck --> Tier2_NewlineCheck : safe text or non-type cmd
    Tier2_NewlineCheck --> MaybeConfirm : Type/ElType contains CR or LF
    Tier2_NewlineCheck --> Tier2_PasswordCheck : single-line or non-type
    Tier2_PasswordCheck --> MaybeConfirm : isPasswordField == true
    Tier2_PasswordCheck --> Tier2_RiskyWordCheck : isPasswordField == false
    Tier2_RiskyWordCheck --> MaybeConfirm : targetLabel contains riskyWords
    Tier2_RiskyWordCheck --> Tier3_FastPath : no risky words
    Tier3_FastPath --> ALLOW : ElPress/ElType and targetLabel non-blank (fastPath=true)
    Tier3_FastPath --> Tier4_Floor : pixel cmd or blank label
    Tier4_Floor --> ALLOW : default low risk (or Decider risk score)

    state MaybeConfirm {
        [*] --> CheckFlag
        CheckFlag --> CONFIRM : confirmationsEnabled == true
        CheckFlag --> ALLOW_NO_CONFIRM : confirmationsEnabled == false
    }
```

### 3.3 `ElementTable` `#N` Target Lifecycle (`control/ElementTable.kt` & `ActionExecutor.kt`)

```mermaid
stateDiagram-v2
    [*] --> UNBUILT
    UNBUILT --> SNAPSHOTTED : ElementTable.build(root) [<= 150 visible nodes]
    SNAPSHOTTED --> MISSING : table.get(id) == null ("element #id not in table")
    SNAPSHOTTED --> VERIFYING : ActionExecutor.execElement(id)
    VERIFYING --> STALE : !snap.node.refresh() or role/bounds changed ("stale_target")
    VERIFYING --> DISABLED : !snap.enabled ("element_disabled")
    VERIFYING --> EXECUTED : fresh & enabled -> performAction / fallback tap
```

---

## 4. Data Schemas

### 4.1 `ScreenFrame` & `DisplayGeometry` (`capture/FrameRing.kt`, `control/Mapping.kt`)
```kotlin
data class DisplayGeometry(
    val widthPx: Int,
    val heightPx: Int,
    val density: Float = 1f
)

data class ScreenFrame(
    val seq: Long,
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    val timestampS: Double,
    val display: DisplayGeometry,
    val changed: Boolean,
    val changedRect: IntArray? = null // [x, y, w, h] in shot pixels
)
```

### 4.2 `ElementSnapshot` (`control/ElementTable.kt`)
```kotlin
data class ElementSnapshot(
    val id: Int,
    val role: String,
    val label: String, // "[password]" when isPassword == true
    val bounds: Rect,  // screen coordinates at snapshot time
    val enabled: Boolean,
    val isPassword: Boolean,
    val packageName: String,
    val node: AccessibilityNodeInfo
)
```
Prompt formatting via `ElementTable.toPromptLines(mapping)`:
```text
#<id> <role> "<label[0..60]>" [shotX,shotY,shotW,shotH] [(disabled)]
```

### 4.3 `Command` AST (`brain/LineParser.kt`)
All 13 sealed subclasses of `Command`:

| Class | Syntax Example | `isMutating` | `isGuideSafe` |
|---|---|---|---|
| `Command.Click` | `click X Y` / `double X Y` | `true` | `false` |
| `Command.Drag` | `drag X1 Y1 X2 Y2` | `true` | `false` |
| `Command.Scroll` | `scroll X Y DX DY` | `true` | `false` |
| `Command.Type` | `type "text"` | `true` | `false` |
| `Command.Press` | `press back` / `press home` / `press recents` | `true` | `false` |
| `Command.ElPress` | `press #N` | `true` | `false` |
| `Command.ElType` | `type #N "text"` | `true` | `false` |
| `Command.ElFocus` | `focus #N` | `false` | `false` |
| `Command.Open` | `open "App"` | `true` | `false` |
| `Command.Wait` | `wait MS` (clamped `50..10_000`) | `false` | `true` |
| `Command.Say` | `say "text"` | `false` | `true` |
| `Command.Done` | `done "summary"` | `false` | `true` |
| `Command.Point` | `point X Y ["label"]` | `false` | `true` |

### 4.4 `BrainConfig`, `Verdict` & `ExecResult`
```kotlin
data class BrainConfig(
    val mode: ExecutionMode = ExecutionMode.BACKGROUND,
    val maxTurns: Int = 25,
    val maxSeconds: Double = 180.0,
    val maxEdge: Int = 1280,
    val jpegQuality: Int = 70,
    val heartbeatSeconds: Double = 1.0,
    val earlyDoneThreshold: Double? = 0.85,
    val confirmations: Boolean = true
)

data class Verdict(val action: VerdictAction, val reason: String = "", val fastPath: Boolean = false)
data class ExecResult(val ok: Boolean, val via: String, val error: String? = null)
```

### 4.5 Six-Clock Telemetry & JSONL Event Schema (`SessionClock.kt` & Planned `TelemetryLogger`)
`ActionTiming.clocksMs()` emits:
```json
{
  "t": 4.2185,
  "type": "action",
  "turn": 1,
  "index": 0,
  "command": "press #3",
  "via": "ax-press",
  "ok": true,
  "clocks_ms": {
    "observation": 12.4,
    "transport": 185.2,
    "inference": 210.0,
    "dispatch": 8.7,
    "app_response": 94.3,
    "feedback": 6.1,
    "line": 14.5,
    "total": 430.8
  }
}
```
- **Storage path:** `context.filesDir/runs/<session>.jsonl` (owner-only `0600`).
- **Redaction rule:** Frame bytes, API keys, and unredacted password contents are never written to JSONL records.
