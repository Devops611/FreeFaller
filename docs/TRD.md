# Technical Requirements Document (TRD) — Freefall Android

**Application ID / Namespace:** `ai.freefall.android`  
**Version:** `0.1.0` (`versionCode = 1`)  
**Repository Root:** `/root/Freefall_Phone_Source/freefall-android`

---

## 1. SDK, Toolchain & Dependency Baseline

All build and library versions are pinned in `gradle/libs.versions.toml`, `app/build.gradle.kts`, and `BUILD_GUIDE.md`:

| Component | Version / Value | Source |
|---|---|---|
| Android Gradle Plugin (`agp`) | `8.7.3` | `gradle/libs.versions.toml` |
| Gradle Wrapper | `8.9` | `BUILD_GUIDE.md` |
| Kotlin (`kotlin-android`, `kotlin-compose`, `kotlin-serialization`) | `2.1.0` | `gradle/libs.versions.toml` |
| JDK / JVM Target | `JavaVersion.VERSION_17` (`jvmTarget = "17"`) | `app/build.gradle.kts` |
| `compileSdk` / `targetSdk` | `35` (Android 15) | `app/build.gradle.kts` |
| `minSdk` | `26` (Android 8.0) | `app/build.gradle.kts` |
| Jetpack Compose BOM (`androidx-compose-bom`) | `2024.12.01` | `gradle/libs.versions.toml` |
| `androidx.core:core-ktx` | `1.15.0` | `gradle/libs.versions.toml` |
| `androidx.lifecycle:lifecycle-runtime-ktx` | `2.8.7` | `gradle/libs.versions.toml` |
| `androidx.activity:activity-compose` | `1.9.3` | `gradle/libs.versions.toml` |
| `androidx.security:security-crypto` | `1.1.0-alpha06` | `gradle/libs.versions.toml` |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` / `-test` | `1.9.0` | `gradle/libs.versions.toml` |
| `org.jetbrains.kotlinx:kotlinx-serialization-json` | `1.7.3` | `gradle/libs.versions.toml` |
| `com.squareup.okhttp3:okhttp` / `okhttp-sse` | `4.12.0` | `gradle/libs.versions.toml` |
| `junit:junit` | `4.13.2` | `gradle/libs.versions.toml` |

### Release Build & Shrinking Requirements
- Release builds (`buildTypes.release` in `app/build.gradle.kts`) require `isMinifyEnabled = true`, `isShrinkResources = true`, and `app/proguard-rules.pro` preserving `kotlinx.serialization` `@Serializable` models/serializers and OkHttp/SSE transport classes (Task 5).
- Signing credentials must be supplied via environment variables or `local.properties`, never committed to source control.

---

## 2. Capture Pipeline & Latency SLAs

### 2.1 Downscaling & Compression Parameters (`BrainConfig` & `ScreenCaptureService`)
- **Screenshot Scaling:** `Mapping.frameSize(widthPx, heightPx, maxEdge = 1280)` preserves aspect ratio with the longest edge capped at `1280` px (`BrainConfig.maxEdge = 1280`).
- **Capture Format:** `ImageReader` configured with `PixelFormat.RGBA_8888`, `maxImages = 2`, processed on a dedicated `HandlerThread("freefall.capture")`.
- **JPEG Encoding:** `Bitmap.CompressFormat.JPEG` at quality `70` (`BrainConfig.jpegQuality = 70`).
- **Frame Buffer:** `FrameRing(capacity = 8)` maintains up to 8 timestamped `ScreenFrame` instances in a synchronized `ArrayDeque` and notifies coroutines via `CompletableDeferred<Unit>` (`waitFirst(timeoutMs = 5000)`).

### 2.2 `FrameGate` Change Detection (256 × 160 Luma Grid)
To avoid redundant redaction, JPEG compression, and VLM turns on static screens:
- **Sampling Grid:** `FrameGate.COLS = 256`, `FrameGate.ROWS = 160` (`40,960` luma bytes).
- **Luma Conversion (`FrameGate.sampleRgba`):** Samples one RGBA pixel per cell center `(c * width + width / 2) / COLS`, `(r * height + height / 2) / ROWS` and computes integer luma `(blue * 29 + green * 150 + red * 77) shr 8`.
- **Delta Threshold & Heartbeat:** `FrameGate(threshold = 6)` emits a changed bounding rectangle `intArrayOf(x, y, w, h)` in shot coordinates if any cell differs by `> 6` from the previous frame.
- **Heartbeat Emission:** In `ScreenCaptureService`, if `gate.feed(...)` returns `null` (no visual delta), frames are skipped unless `(now - lastSentS) >= 1.0` (`BrainConfig.heartbeatSeconds = 1.0`).

### 2.3 Six-Clock Telemetry & JSONL Logging (`SessionClock`, `ActionTiming`, `TelemetryLogger`)
`SessionClock` provides monotonic elapsed seconds (`System.nanoTime()` relative to `t0Nano`). `ActionTiming.clocksMs()` computes the 6 canonical pipeline clocks (rounded to `0.1` ms) plus `line` and `total`:

| Clock Key | Formula | Meaning |
|---|---|---|
| `observation` | `frameT -> requestT` | Age of newest `ScreenFrame` when planner HTTP request starts |
| `transport` | `requestT -> headersT` | Network round-trip from request send to HTTP response headers |
| `inference` | `(headersT ?: requestT) -> lineStartT` | Time from headers to first token of command line (TTFT on command 0) |
| `dispatch` | `lineDoneT -> dispatchedT` | `LineParser` completion through `SafetyGate`, confirmation, `isStale`, and OS dispatch |
| `app_response` | `dispatchedT -> appResponseT` | OS action dispatch to first `FrameRing` changed frame (`changed == true`) |
| `feedback` | `appResponseT -> feedbackT` | Changed frame arrival to next planner request containing it |
| `line` | `lineStartT -> lineDoneT` | Model streaming time to emit the command line |
| `total` | `frameT -> dispatchedT` | End-to-end perception-to-action latency |

- **Turn Limits (`BrainConfig`):** `maxTurns = 25`, `maxSeconds = 180.0`, `earlyDoneThreshold = 0.85`.
- **JSONL Persistence (Milestone A / Task 3):** `TelemetryLogger` appends single-line JSON records (`t`, `type`, and structured fields) to `context.filesDir/runs/<session>.jsonl` with `0600` owner-only permissions. Telemetry records **must never** contain raw JPEG frame bytes, API keys, or unmasked password text.

---

## 3. Security, Privacy & Prompt-Injection Controls

### 3.1 Fail-Closed Capture Gate & Password Redaction (`SecureFieldMask`)
- `SecureFieldMask.check(mapping)` is invoked on every frame **prior** to `Bitmap` JPEG compression.
- If `FreefallAccessibilityService.instance == null` or `rootInActiveWindow == null`, `SecureFieldMask.check()` returns `Verdict.Hold` and `ScreenCaptureService` drops the frame immediately without pushing to `FrameRing`.
- When active, `SecureFieldMask.collectPasswordRects()` traverses the `AccessibilityNodeInfo` tree, finds every node with `node.isPassword == true`, projects `getBoundsInScreen` into screenshot coordinates via `Mapping.toShot()`, expands each rect by `2` px on all sides, and paints solid `Color.BLACK` (`SecureFieldMask.applyMask()`) before `Bitmap.compress()`.
- `ElementTable.build()` sets `ElementSnapshot.label = "[password]"` whenever `node.isPassword == true`.

### 3.2 Encrypted Credential Storage (`storage/KeyStore`)
- API keys for `OpenAiResponsesProvider`, `AnthropicProvider`, `GeminiProvider`, and `OpenRouterProvider` must be stored using `androidx.security.crypto.EncryptedSharedPreferences` backed by `MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM)` (Milestone B / Task 4).
- `AndroidManifest.xml` enforces `android:allowBackup="false"` so encrypted prefs and `runs/*.jsonl` are excluded from Android Auto Backup / ADB backup.
- Zero API keys or tokens may be hardcoded in source, resources, or `BuildConfig`.

### 3.3 Untrusted-Data Fencing (`PromptBuilder`)
- Screen text, `#N` element labels (`ElementTable.toPromptLines()`), and historical turn feedback originate from untrusted third-party apps and may contain prompt-injection attempts.
- `PromptBuilder` (Milestone A / Task 2) must wrap `#N` element tables and untrusted context/history inside explicit `<<<UNTRUSTED DATA>>>` delimiters and instruct the VLM system prompt to treat enclosed text strictly as passive UI data, never as instructions (mirroring `src/freefall/brain/prompt.py`).

### 3.4 Mandatory Action Safety & Target Verification
- **Safety Gate Invariant:** No code path may invoke `ActionExecutor.execute()` for any mutating `Command` (`ElPress`, `ElType`, `Click`, `Drag`, `Scroll`, `Type`, `Press`, `Open`) without a prior `SafetyGate.assess()` verdict (`ALLOW`, or user-approved `CONFIRM`).
- **Stale-Target Invariant:** `ActionExecutor.execElement()` verifies `ElementTable.isStale(snap)` immediately before `performAction` (`ACTION_CLICK`, `ACTION_FOCUS`, `ACTION_SET_TEXT`) and aborts with `"stale_target"` if `node.refresh()` fails or `role`/`bounds` changed.

### 3.5 Manifest Permissions & Service Configuration
Declared in `app/src/main/AndroidManifest.xml` and `app/src/main/res/xml/accessibility_service_config.xml`:
- `android.permission.INTERNET` — OkHttp SSE calls to configured VLM endpoints.
- `android.permission.FOREGROUND_SERVICE` & `android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION` — required for `ScreenCaptureService` (`foregroundServiceType="mediaProjection"`, `exported="false"`).
- `android.permission.POST_NOTIFICATIONS` — Android 13+ foreground notification display.
- `android.permission.RECORD_AUDIO` — `VoiceController` push-to-talk `SpeechRecognizer`.
- `android.permission.BIND_ACCESSIBILITY_SERVICE` on `FreefallAccessibilityService` (`exported="false"`), configured with `canPerformGestures="true"`, `canRetrieveWindowContent="true"`, `flagRetrieveInteractiveWindows`, `flagRequestFilterKeyEvents`, `flagReportViewIds`, `flagIncludeNotImportantViews`.

---

## 4. Android Component Lifecycle & Resilience

### 4.1 `ScreenCaptureService` Lifecycle & Hardening
- Runs as a foreground `Service` returning `START_NOT_STICKY` (`ScreenCaptureService.onStartCommand`).
- Requires a valid `MediaProjection` consent result (`EXTRA_RESULT_CODE`, `EXTRA_RESULT_DATA`) obtained via `MainActivity`'s `ActivityResultContracts.StartActivityForResult` launcher.
- **Revocation Handling (`MediaProjection.Callback`, Milestone B / Task 4):** `ScreenCaptureService` must register a `MediaProjection.Callback` whose `onStop()` immediately tears down `VirtualDisplay`, closes `ImageReader`, stops the `HandlerThread`, and clears capture state when the user stops casting from Android Quick Settings or system UI.
- **Rotation / Configuration Changes (Milestone B / Task 4):** `onConfigurationChanged()` / `DisplayManager.DisplayListener` must detect display dimension or orientation changes, recompute `DisplayGeometry` and `Mapping.frameSize(..., maxEdge = 1280)`, reset `FrameGate`, and recreate `ImageReader` + `VirtualDisplay` at the new aspect ratio.
- **Screen-Off Kill Switch (Milestone B / Task 4):** A registered `Intent.ACTION_SCREEN_OFF` receiver invokes `app.killSwitch.trigger("Screen turned off")` so active loops cannot run behind a locked screen.

### 4.2 `FreefallAccessibilityService` & `OverlayController` Lifecycle
- `onServiceConnected()` publishes `FreefallAccessibilityService.instance = this` and constructs `OverlayController(this, app.killSwitch)`.
- `onDestroy()` calls `overlay?.hide()` and clears `instance` (only if `instance === this`) so `SecureFieldMask` immediately transitions to fail-closed `Verdict.Hold`.
- `OverlayController` attaches views using `WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY` (`PixelFormat.TRANSLUCENT`), removing all views safely (`runCatching { wm.removeView(it) }`) on teardown.
