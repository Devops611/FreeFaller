package ai.freefall.android.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.SpeechRecognizer
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import ai.freefall.android.FreefallApp
import ai.freefall.android.brain.AgentForegroundService
import ai.freefall.android.brain.BrainConfig
import ai.freefall.android.brain.BrainLoop
import ai.freefall.android.brain.ExecutionMode
import ai.freefall.android.brain.InstantCommands
import ai.freefall.android.brain.LineParser
import ai.freefall.android.brain.ParseResult
import ai.freefall.android.brain.PerceptionMode
import ai.freefall.android.brain.RunStatus
import ai.freefall.android.brain.TelemetryLogger
import ai.freefall.android.capture.ScreenCaptureService
import ai.freefall.android.control.ActionExecutor
import ai.freefall.android.control.ExecResult
import ai.freefall.android.control.FreefallAccessibilityService
import ai.freefall.android.control.Mapping
import ai.freefall.android.overlay.OverlayController
import ai.freefall.android.providers.AnthropicProvider
import ai.freefall.android.providers.GeminiProvider
import ai.freefall.android.providers.LocalDecider
import ai.freefall.android.providers.ModelCatalog
import ai.freefall.android.providers.OpenAiCompatibleProvider
import ai.freefall.android.providers.OpenAiResponsesProvider
import ai.freefall.android.providers.OpenRouterProvider
import ai.freefall.android.safety.PowerMode
import ai.freefall.android.safety.SafetyGate
import ai.freefall.android.safety.VerdictAction
import ai.freefall.android.skills.BuiltInRoles
import ai.freefall.android.skills.CoworkerRole
import ai.freefall.android.skills.CoworkerSkill
import ai.freefall.android.skills.RecordedStep
import ai.freefall.android.skills.SkillCategory
import ai.freefall.android.skills.SkillStore
import ai.freefall.android.storage.KeyStore
import ai.freefall.android.storage.ProviderKind
import ai.freefall.android.storage.ProviderProfile
import ai.freefall.android.voice.AppLanguage
import ai.freefall.android.voice.VoiceController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File

private val MobOperatorDarkColors = darkColorScheme(
    primary = Color(0xFF00E5FF),
    onPrimary = Color(0xFF04131A),
    primaryContainer = Color(0xFF0F3B36),
    onPrimaryContainer = Color(0xFFA7F3D0),
    secondary = Color(0xFF10B981),
    secondaryContainer = Color(0xFF13223F),
    onSecondaryContainer = Color(0xFFD6E4FF),
    tertiary = Color(0xFF38BDF8),
    background = Color(0xFF0B1020),
    onBackground = Color(0xFFEAF0FA),
    surface = Color(0xFF121A2E),
    onSurface = Color(0xFFEAF0FA),
    surfaceVariant = Color(0xFF19233C),
    onSurfaceVariant = Color(0xFFB5C2DC),
    error = Color(0xFFEF4444),
    errorContainer = Color(0xFF45121B),
    onErrorContainer = Color(0xFFFECACA)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = MobOperatorDarkColors) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    FreefallHomeScreen(application as FreefallApp)
                }
            }
        }
    }
}

private enum class StatusTone { NEUTRAL, SUCCESS, ERROR, RUNNING }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FreefallHomeScreen(app: FreefallApp) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = app.appScope
    val keyStore = remember(context) { KeyStore(context) }
    val skillStore = remember(context) { SkillStore(context) }
    val voice = app.voiceController

    LaunchedEffect(Unit) {
        app.powerGuard.refresh(context)
    }

    var selectedProvider by remember { mutableStateOf(keyStore.getSelectedProvider()) }
    var hasKey by remember { mutableStateOf(keyStore.hasApiKey(selectedProvider)) }
    var currentModel by remember { mutableStateOf(keyStore.getModel(selectedProvider)) }
    var currentBaseUrl by remember { mutableStateOf(keyStore.getBaseUrl(selectedProvider).orEmpty()) }
    var savedProfiles by remember { mutableStateOf(keyStore.getProfiles()) }
    var activeProfileId by remember { mutableStateOf(keyStore.getActiveProfileId()) }
    var autoFailover by remember { mutableStateOf(keyStore.isAutoFailoverEnabled()) }
    var showKeyDialog by remember { mutableStateOf(false) }

    var taskText by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(ExecutionMode.BACKGROUND) }
    var perceptionMode by remember { mutableStateOf(PerceptionMode.AUTO) }
    var memoryCount by remember { mutableStateOf(runCatching { app.memoryStore.count() }.getOrDefault(0)) }
    var selectedLang by remember { mutableStateOf(keyStore.getLanguage()) }
    var setupExpanded by remember { mutableStateOf(false) }
    var selectedCategory by remember { mutableStateOf(SkillCategory.ALL) }
    var customSkills by remember { mutableStateOf(skillStore.getCustomSkills()) }
    var customRoles by remember { mutableStateOf(skillStore.getCustomRoles()) }
    var activeRole by remember { mutableStateOf(skillStore.activeRole()) }
    var showAddRoleDialog by remember { mutableStateOf(false) }
    var recordingFlow by remember { mutableStateOf(app.flowRecorder.isRecording) }
    var pendingRecordedSteps by remember { mutableStateOf<List<RecordedStep>>(emptyList()) }
    var showSaveFlowDialog by remember { mutableStateOf(false) }
    val powerSnap by app.powerGuard.snapshot.collectAsState()

    LaunchedEffect(selectedLang) {
        voice.setLanguage(selectedLang)
    }
    var statusText by remember { mutableStateOf("Enable Accessibility & Screen Capture, then enter a task.") }
    var statusTone by remember { mutableStateOf(StatusTone.NEUTRAL) }
    var runningJob by remember { mutableStateOf(app.activeTaskJob) }
    var liveCallJob by remember { mutableStateOf(app.activeLiveCallJob) }
    var listeningVoice by remember { mutableStateOf(false) }
    var captureRequested by remember { mutableStateOf(false) }
    val liveLogs = remember { mutableStateListOf<String>() }

    val stopped by app.killSwitch.stoppedFlow.collectAsState()
    val axConnected = FreefallAccessibilityService.instance != null
    val hasFrame = app.frameRing.newest() != null
    val captureActive = captureRequested || hasFrame

    LaunchedEffect(stopped) {
        if (stopped) {
            liveCallJob?.cancel()
            liveCallJob = null
            app.activeLiveCallJob = null
            runningJob?.cancel()
            runningJob = null
            app.activeTaskJob = null
            listeningVoice = false
            voice.stopListening()
            voice.stopSpeaking()
            statusText = app.killSwitch.reason ?: "Stopped"
            statusTone = StatusTone.ERROR
            captureRequested = false
        }
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            app.killSwitch.reset()
            val svcIntent = Intent(context, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, res.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svcIntent)
            } else {
                context.startService(svcIntent)
            }
            FreefallAccessibilityService.instance?.overlay?.show()
            captureRequested = true
            statusText = "Screen capture started. Ready for tasks!"
            statusTone = StatusTone.SUCCESS
        } else {
            statusText = "Screen capture permission was denied."
            statusTone = StatusTone.ERROR
        }
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            listeningVoice = true
            voice.startListening(
                onResult = { spoken ->
                    listeningVoice = false
                    taskText = spoken
                    statusText = "Heard: \"$spoken\""
                    statusTone = StatusTone.NEUTRAL
                },
                onError = { code ->
                    listeningVoice = false
                    statusText = "Voice input error ($code)"
                    statusTone = StatusTone.ERROR
                }
            )
        } else {
            statusText = "Microphone permission needed for voice input."
            statusTone = StatusTone.ERROR
        }
    }

    suspend fun animateCursorForCommand(
        overlay: OverlayController?,
        cmd: ai.freefall.android.brain.Command,
        table: ai.freefall.android.control.ElementTable?,
        mapping: Mapping?
    ) {
        if (overlay == null || mode == ExecutionMode.DRY_RUN || mode == ExecutionMode.GUIDE) return
        val dm = context.resources.displayMetrics
        val wPx = dm.widthPixels.toFloat()
        val hPx = dm.heightPixels.toFloat()
        when (cmd) {
            is ai.freefall.android.brain.Command.ElPress -> {
                val b = table?.get(cmd.id)?.bounds
                if (b != null) overlay.animateCursorTo(b.centerX().toFloat(), b.centerY().toFloat(), clickRipple = true)
            }
            is ai.freefall.android.brain.Command.ElLongPress -> {
                val b = table?.get(cmd.id)?.bounds
                if (b != null) overlay.animateCursorTo(b.centerX().toFloat(), b.centerY().toFloat(), clickRipple = true, durationMs = 260L)
            }
            is ai.freefall.android.brain.Command.ElScroll -> {
                val b = table?.get(cmd.id)?.bounds
                if (b != null) {
                    val cx = b.centerX().toFloat()
                    val cy = b.centerY().toFloat()
                    val dy = if (cmd.forward) -b.height() * 0.25f else b.height() * 0.25f
                    overlay.animateDrag(cx, cy, cx, cy + dy)
                }
            }
            is ai.freefall.android.brain.Command.ElFocus -> {
                val b = table?.get(cmd.id)?.bounds
                if (b != null) overlay.animateCursorTo(b.centerX().toFloat(), b.centerY().toFloat(), clickRipple = true)
            }
            is ai.freefall.android.brain.Command.ElType,
            is ai.freefall.android.brain.Command.ElPaste -> {
                val id = if (cmd is ai.freefall.android.brain.Command.ElType) cmd.id else (cmd as ai.freefall.android.brain.Command.ElPaste).id
                val b = table?.get(id)?.bounds
                if (b != null) overlay.animateCursorTo(b.centerX().toFloat(), b.centerY().toFloat(), clickRipple = true)
            }
            is ai.freefall.android.brain.Command.Click -> {
                val pt = mapping?.toGlobal(cmd.x.toDouble(), cmd.y.toDouble())
                if (pt != null) overlay.animateCursorTo(pt.first, pt.second, clickRipple = true)
            }
            is ai.freefall.android.brain.Command.LongClick -> {
                val pt = mapping?.toGlobal(cmd.x.toDouble(), cmd.y.toDouble())
                if (pt != null) overlay.animateCursorTo(pt.first, pt.second, clickRipple = true, durationMs = 260L)
            }
            is ai.freefall.android.brain.Command.Drag -> {
                val p1 = mapping?.toGlobal(cmd.x1.toDouble(), cmd.y1.toDouble())
                val p2 = mapping?.toGlobal(cmd.x2.toDouble(), cmd.y2.toDouble())
                if (p1 != null && p2 != null) overlay.animateDrag(p1.first, p1.second, p2.first, p2.second)
            }
            is ai.freefall.android.brain.Command.Scroll -> {
                val p1 = mapping?.toGlobal(cmd.x.toDouble(), cmd.y.toDouble())
                val p2 = mapping?.toGlobal((cmd.x + cmd.dx).toDouble(), (cmd.y + cmd.dy).toDouble())
                if (p1 != null && p2 != null) overlay.animateDrag(p1.first, p1.second, p2.first, p2.second)
                else overlay.animateDrag(wPx / 2f, hPx * 0.65f, wPx / 2f, hPx * 0.35f)
            }
            is ai.freefall.android.brain.Command.Press -> {
                val x = when (cmd.keys.singleOrNull()) {
                    "back" -> wPx * 0.25f
                    "recents" -> wPx * 0.75f
                    else -> wPx * 0.50f
                }
                overlay.animateCursorTo(x, hPx * 0.94f, clickRipple = true, durationMs = 180L)
            }
            is ai.freefall.android.brain.Command.Open,
            is ai.freefall.android.brain.Command.OpenUri,
            is ai.freefall.android.brain.Command.OpenSettings -> {
                overlay.animateCursorTo(wPx * 0.5f, hPx * 0.45f, clickRipple = true, durationMs = 180L)
            }
            else -> overlay.showCursorIdle()
        }
    }

    suspend fun executeTaskSuspend(trimmedTask: String, speakReply: Boolean): String {
        val axService = FreefallAccessibilityService.instance
        if (axService == null && mode != ExecutionMode.DRY_RUN) {
            statusText = "Enable Accessibility Service first (Step 1)."
            statusTone = StatusTone.ERROR
            return statusText
        }

        val frame = app.frameRing.newest()
        val instantLines = InstantCommands.match(
            trimmedTask,
            frame?.width ?: 1080,
            frame?.height ?: 2400
        )

        if (instantLines != null) {
            if (axService == null) {
                val msg = "Instant (dry-run): ${instantLines.joinToString("; ")}"
                statusText = msg
                statusTone = StatusTone.SUCCESS
                return msg
            }
            app.killSwitch.reset()
            statusText = "Running: $trimmedTask"
            statusTone = StatusTone.RUNNING
            axService.overlay?.updateStatus("⚡ $trimmedTask")
            val executor = ActionExecutor(axService, mode)
            val gate = SafetyGate(confirmationsEnabled = true)
            val parser = LineParser(frame?.width ?: 1080, frame?.height ?: 2400)
            val mapping = frame?.let { Mapping(it.width, it.height, it.display) }
            val results = instantLines.flatMap { parser.feed("$it\n") } + parser.finish()
            val outcomes = mutableListOf<String>()
            for (res in results) {
                if (res !is ParseResult.Parsed) continue
                val verdict = gate.assess(res.command)
                val approved = when (verdict.action) {
                    VerdictAction.ALLOW -> true
                    VerdictAction.DENY -> false
                    VerdictAction.CONFIRM ->
                        axService.overlay?.confirm(
                            TelemetryLogger.redactCommand(res.command),
                            verdict.reason
                        ) ?: false
                }
                if (!approved) {
                    outcomes.add("declined")
                    continue
                }
                animateCursorForCommand(axService.overlay, res.command, null, mapping)
                val exec = executor.execute(res.command, null, mapping)
                outcomes.add(if (exec.ok) exec.via else "${exec.via}: ${exec.error}")
            }
            val summary = "Done: ${outcomes.joinToString("; ")}"
            statusText = summary
            statusTone = StatusTone.SUCCESS
            axService.overlay?.updateStatus("Done ✅")
            if (speakReply) voice.speakAndAwait(selectedLang.doneReply)
            return summary
        }

        val llmProvider = keyStore.createFailoverProvider(
            onFallback = { from, to, reason ->
                val note = "⚡ Failover: $from → $to ($reason)"
                axService?.overlay?.updateStatus("⚡ Backup: $to")
                scope.launch(Dispatchers.Main.immediate) {
                    statusText = note
                    liveLogs.add(note)
                }
            }
        )
        if (llmProvider == null) {
            val msg = "Add an API key for ${selectedProvider.displayName} first (Step 2)."
            statusText = msg
            statusTone = StatusTone.ERROR
            showKeyDialog = true
            return msg
        }

        if (app.frameRing.newest() == null && !captureActive) {
            val msg = "Start Screen Capture first (Step 1) so the AI can see your screen."
            statusText = msg
            statusTone = StatusTone.ERROR
            return msg
        }

        app.killSwitch.reset()
        app.powerGuard.refresh(context)
        app.powerGuard.taskActive.set(true)
        liveLogs.clear()
        axService?.overlay?.show("T1 • ${activeRole.title}...")
        statusText = "Running as ${activeRole.title} (${selectedProvider.displayName})..."
        statusTone = StatusTone.RUNNING
        if (speakReply) voice.speak(selectedLang.workingReply)

        val runsDir = File(context.filesDir, "runs")
        val telemetry = TelemetryLogger(runsDir, app.clock)
        AgentForegroundService.start(context, trimmedTask)
        return try {
            val executor = axService?.let { ActionExecutor(it, mode) }
            val overlay = axService?.overlay
            overlay?.show("Working...")
            overlay?.showCursorIdle()
            val loop = BrainLoop(
                provider = llmProvider,
                frameRing = app.frameRing,
                decider = LocalDecider(),
                config = BrainConfig(mode = mode, perceptionMode = perceptionMode),
                safetyGate = SafetyGate(confirmationsEnabled = true, strictConfirm = activeRole.strictConfirm),
                killSwitch = app.killSwitch,
                clock = app.clock,
                telemetry = telemetry,
                executeCommand = { cmd, table, mapping ->
                    animateCursorForCommand(overlay, cmd, table, mapping)
                    if (cmd.isMutating) overlay?.setTouchThrough(true)
                    try {
                        executor?.execute(cmd, table, mapping)
                            ?: ExecResult(false, "none", "AccessibilityService not connected")
                    } finally {
                        if (cmd.isMutating) overlay?.setTouchThrough(false)
                    }
                },
                confirmAction = { cmd, verdict ->
                    val isPasswordField = verdict.reason.contains("password", ignoreCase = true)
                    val summary = TelemetryLogger.redactCommand(cmd, isPasswordField = isPasswordField)
                    if (speakReply) voice.speak("Please confirm: $summary")
                    overlay?.confirm(summary, verdict.reason) ?: false
                },
                elementTableProvider = { axService?.currentElementTable() },
                foregroundContextProvider = { axService?.foregroundSummary() },
                memoryStore = app.memoryStore,
                onSay = { msg ->
                    voice.speak(msg)
                    scope.launch(Dispatchers.Main.immediate) {
                        statusText = "Say: $msg"
                        overlay?.updateStatus("💬 $msg")
                        liveLogs.add("💬 $msg")
                    }
                },
                onPoint = { pt ->
                    val latest = app.frameRing.newest()
                    if (latest != null && overlay != null) {
                        val mapping = Mapping(latest.width, latest.height, latest.display)
                        val (gx, gy) = mapping.toGlobal(pt.x.toDouble(), pt.y.toDouble())
                        overlay.showPoint(gx, gy, pt.label)
                    }
                },
                onStep = { turn, text ->
                    val line = "T$turn • $text"
                    overlay?.updateStatus(line)
                    AgentForegroundService.updateStatus(line)
                    scope.launch(Dispatchers.Main.immediate) {
                        statusText = line
                        liveLogs.add(line)
                        if (liveLogs.size > 40) liveLogs.removeAt(0)
                    }
                },
                onActionExecuted = { cmd, exec, table, mapping ->
                    if (exec.ok && overlay != null && mode != ExecutionMode.DRY_RUN) {
                        when (cmd) {
                            is ai.freefall.android.brain.Command.ElPress -> {
                                val b = table?.get(cmd.id)?.bounds
                                if (b != null) overlay.showPoint(b.centerX().toFloat(), b.centerY().toFloat(), "Tap #${cmd.id}", durationMs = 900L)
                            }
                            is ai.freefall.android.brain.Command.Click -> if (mapping != null) {
                                val (gx, gy) = mapping.toGlobal(cmd.x.toDouble(), cmd.y.toDouble())
                                overlay.showPoint(gx, gy, "Tap", durationMs = 900L)
                            }
                            else -> {}
                        }
                    }
                },
                norm1000 = selectedProvider == ProviderKind.GEMINI,
                language = selectedLang.promptInstruction,
                rolePersona = activeRole.personaInstruction
            )
            val result = withContext(Dispatchers.Default) { loop.run(trimmedTask) }
            statusTone = if (result.status == RunStatus.DONE) StatusTone.SUCCESS else StatusTone.ERROR
            overlay?.updateStatus(if (result.status == RunStatus.DONE) "Done ✅" else result.status.name)
            val finalMsg = buildString {
                append("${result.status} (${result.turns} turns, ${result.commands} cmds)")
                if (result.summary.isNotBlank()) append(": ${result.summary}")
                if (result.error != null) append("\nError: ${result.error}")
            }
            statusText = finalMsg
            if (speakReply) {
                val spokenSummary = when {
                    result.status == RunStatus.DONE && result.summary.isNotBlank() -> result.summary
                    result.status == RunStatus.DONE -> selectedLang.doneReply
                    else -> result.error ?: "Stopped with ${result.status.name}."
                }
                voice.speakAndAwait(spokenSummary)
            }
            finalMsg
        } finally {
            AgentForegroundService.stop(context)
            app.powerGuard.taskActive.set(false)
            app.powerGuard.refresh(context)
            memoryCount = runCatching { app.memoryStore.count() }.getOrDefault(memoryCount)
            telemetry.close()
        }
    }

    suspend fun listenOnceSuspend(): Result<String> {
        val deferred = CompletableDeferred<Result<String>>()
        listeningVoice = true
        voice.startListening(
            onResult = { spoken ->
                listeningVoice = false
                if (!deferred.isCompleted) deferred.complete(Result.success(spoken))
            },
            onError = { code ->
                listeningVoice = false
                if (!deferred.isCompleted) deferred.complete(Result.failure(RuntimeException("Speech error $code")))
            },
            onPartial = { partial ->
                statusText = "🎙️ $partial"
            }
        )
        return deferred.await()
    }

    LaunchedEffect(axConnected, selectedLang) {
        val overlay = FreefallAccessibilityService.instance?.overlay ?: return@LaunchedEffect
        overlay.onMicAction = {
            scope.launch {
                if (listeningVoice) {
                    voice.stopListening()
                    listeningVoice = false
                    overlay.setMicListening(false)
                    overlay.updateStatus("Ready")
                    return@launch
                }
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    return@launch
                }
                // Barge-in: stop ongoing speech/task immediately so user can speak next command
                voice.stopSpeaking()
                runningJob?.cancel()
                runningJob = null
                app.activeTaskJob = null
                liveCallJob?.cancel()
                liveCallJob = null
                app.activeLiveCallJob = null
                app.killSwitch.reset()

                overlay.setMicListening(true)
                overlay.updateStatus("🎙️ Listening...")
                statusText = "🎙️ Listening (${selectedLang.label})..."
                statusTone = StatusTone.RUNNING

                val heard = listenOnceSuspend()
                overlay.setMicListening(false)
                val spoken = heard.getOrNull()?.trim().orEmpty()
                if (spoken.isEmpty()) {
                    overlay.updateStatus("Ready")
                    statusText = "No speech detected."
                    statusTone = StatusTone.NEUTRAL
                    return@launch
                }
                taskText = spoken
                liveLogs.add("🗣️ You: $spoken")
                runningJob = scope.launch {
                    try {
                        executeTaskSuspend(spoken, speakReply = true)
                    } finally {
                        runningJob = null
                        app.activeTaskJob = null
                    }
                }.also { app.activeTaskJob = it }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val setupReady = axConnected && captureActive && (savedProfiles.isNotEmpty() || hasKey || selectedProvider == ProviderKind.CUSTOM)

        // Header + Control Telemetry Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    "MobOperator",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "moboperator.com • Coworker Control Panel",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = { setupExpanded = !setupExpanded },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        if (setupReady) "⚙️ Panel" else "⚙️ Setup",
                        maxLines = 1,
                        softWrap = false
                    )
                }
                if (captureActive || runningJob != null || liveCallJob != null) {
                    Button(
                        onClick = {
                            app.killSwitch.trigger("Stopped from app")
                            FreefallAccessibilityService.instance?.overlay?.hide()
                            context.stopService(Intent(context, ScreenCaptureService::class.java))
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    ) {
                        Text("STOP", maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // System Health Telemetry Strip (AX / CAP / API / MODE)
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val apiOk = hasKey || selectedProvider == ProviderKind.CUSTOM
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "AX ${if (axConnected) "●" else "○"}  •  CAP ${if (captureActive) "●" else "○"}  •  API ${if (apiOk) "●" else "○"}",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (setupReady) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        "🔋 ${powerSnap.batteryPct}%  •  🌡️ ${powerSnap.thermal.label}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        softWrap = false
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Role: ${activeRole.title}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "Mode: ${modeLabel(mode)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        // Native Language Activation Bar (Top-level for 1-tap switching)
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AppLanguage.entries.forEach { lang ->
                FilterChip(
                    selected = selectedLang == lang,
                    onClick = {
                        selectedLang = lang
                        keyStore.setLanguage(lang)
                        voice.setLanguage(lang)
                    },
                    label = { Text(lang.label) }
                )
            }
        }

        // Status Banner
        val cardColors = when (statusTone) {
            StatusTone.SUCCESS -> CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            StatusTone.ERROR -> CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            StatusTone.RUNNING -> CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
            StatusTone.NEUTRAL -> CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        }
        Card(modifier = Modifier.fillMaxWidth(), colors = cardColors) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (statusTone == StatusTone.RUNNING) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                }
                Text(statusText, style = MaterialTheme.typography.bodyMedium)
            }
        }

        // Primary Coworker Workspace Card
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val callButtonLabel = when {
                    liveCallJob != null && selectedLang == AppLanguage.BANGLA -> "🔴 লাইভ কল বন্ধ করুন"
                    liveCallJob != null && selectedLang == AppLanguage.HINDI -> "🔴 लाइव कॉल बंद करें"
                    liveCallJob != null -> "🔴 End Live Coworker Call"
                    selectedLang == AppLanguage.BANGLA -> "🎙️ লাইভ ভয়েস কল শুরু করুন (বাংলা)"
                    selectedLang == AppLanguage.HINDI -> "🎙️ लाइव वॉइस कॉल शुरू करें (हिन्दी)"
                    else -> "🎙️ Start Live Coworker Call"
                }

                Button(
                    enabled = runningJob == null,
                    onClick = {
                        if (liveCallJob != null) {
                            liveCallJob?.cancel()
                            liveCallJob = null
                            app.activeLiveCallJob = null
                            listeningVoice = false
                            voice.stopListening()
                            voice.stopSpeaking()
                            FreefallAccessibilityService.instance?.overlay?.updateStatus("Call ended")
                            statusText = "Live Voice Call ended."
                            statusTone = StatusTone.NEUTRAL
                            return@Button
                        }
                        val granted = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            return@Button
                        }
                        app.killSwitch.reset()
                        FreefallAccessibilityService.instance?.overlay?.show("🎙️ Live Call")
                        liveCallJob = scope.launch {
                            try {
                                statusText = "🎙️ Live Call active (${selectedLang.label})..."
                                statusTone = StatusTone.RUNNING
                                voice.speakAndAwait(selectedLang.liveGreeting)
                                while (isActive && !app.killSwitch.stopped) {
                                    FreefallAccessibilityService.instance?.overlay?.updateStatus("🎙️ Listening...")
                                    statusText = "🎙️ Listening (${selectedLang.label})..."
                                    statusTone = StatusTone.RUNNING
                                    val heard = listenOnceSuspend()
                                    val spoken = heard.getOrNull()?.trim().orEmpty()
                                    if (spoken.isEmpty()) {
                                        delay(350)
                                        continue
                                    }
                                    taskText = spoken
                                    liveLogs.add("🗣️ You: $spoken")
                                    if (spoken.lowercase() in setOf(
                                            "stop", "cancel", "end call", "stop freefall", "stop moboperator", "exit",
                                            "থামো", "বন্ধ করো", "रुको", "बंद करो"
                                        )
                                    ) {
                                        voice.speakAndAwait(selectedLang.doneReply)
                                        break
                                    }
                                    executeTaskSuspend(spoken, speakReply = true)
                                    delay(300)
                                }
                            } finally {
                                listeningVoice = false
                                voice.stopListening()
                                liveCallJob = null
                                app.activeLiveCallJob = null
                                FreefallAccessibilityService.instance?.overlay?.updateStatus("Ready")
                            }
                        }.also { app.activeLiveCallJob = it }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (liveCallJob != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(callButtonLabel)
                }

                HorizontalDivider()

                val taskPlaceholder = when (selectedLang) {
                    AppLanguage.BANGLA -> "যেমন: সেটিংস খোলো বা Wi-Fi চালু করো"
                    AppLanguage.HINDI -> "जैसे: सेटिंग्स खोलो या Wi-Fi चालू करो"
                    else -> "e.g. Open Settings or Turn on Wi-Fi"
                }
                OutlinedTextField(
                    value = taskText,
                    onValueChange = { taskText = it },
                    label = { Text("Command / Task (${selectedLang.label})") },
                    placeholder = { Text(taskPlaceholder) },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 3
                )

                val quickSamples = when (selectedLang) {
                    AppLanguage.BANGLA -> listOf("সেটিংস খোলো", "নিচে যাও", "হোমে যাও")
                    AppLanguage.HINDI -> listOf("सेटिंग्स खोलो", "नीचे जाओ", "होम जाओ")
                    else -> listOf("Open Settings", "Scroll down", "Go home")
                }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    quickSamples.forEach { sample ->
                        AssistChip(
                            onClick = { taskText = sample },
                            label = { Text(sample) }
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        enabled = runningJob == null && liveCallJob == null && !listeningVoice,
                        onClick = {
                            val granted = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.RECORD_AUDIO
                            ) == PackageManager.PERMISSION_GRANTED
                            if (granted) {
                                listeningVoice = true
                                voice.startListening(
                                    onResult = { spoken ->
                                        listeningVoice = false
                                        taskText = spoken
                                        statusText = "Heard: \"$spoken\""
                                        statusTone = StatusTone.NEUTRAL
                                    },
                                    onError = { code ->
                                        listeningVoice = false
                                        statusText = "Voice error ($code)"
                                        statusTone = StatusTone.ERROR
                                    }
                                )
                            } else {
                                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        }
                    ) {
                        Text(if (listeningVoice) "Listening..." else "🎙️ Speak")
                    }

                    Button(
                        enabled = runningJob == null && liveCallJob == null && taskText.isNotBlank(),
                        onClick = {
                            val trimmedTask = taskText.trim()
                            runningJob = scope.launch {
                                try {
                                    executeTaskSuspend(trimmedTask, speakReply = true)
                                } finally {
                                    runningJob = null
                                    app.activeTaskJob = null
                                }
                            }.also { app.activeTaskJob = it }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (runningJob == null) "Run Task" else "Running...")
                    }
                }
            }
        }

        // Skills, Categories & Flow Recorder Card
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Role: ${activeRole.title}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f).padding(end = 6.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (activeRole.isCustom) {
                            TextButton(
                                onClick = {
                                    skillStore.deleteCustomRole(activeRole.id)
                                    customRoles = skillStore.getCustomRoles()
                                    activeRole = skillStore.activeRole()
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text("Delete", maxLines = 1, softWrap = false)
                            }
                        }
                        TextButton(
                            onClick = { showAddRoleDialog = true },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text("+ Custom", maxLines = 1, softWrap = false)
                        }
                    }
                }
                val allRoles = remember(customRoles) { skillStore.allRoles() }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    allRoles.forEach { role ->
                        FilterChip(
                            selected = activeRole.id == role.id,
                            onClick = {
                                skillStore.setActiveRoleId(role.id)
                                activeRole = role
                                statusText = "Coworker role: ${role.title}"
                                statusTone = StatusTone.SUCCESS
                            },
                            label = { Text(role.title) }
                        )
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Skills & Flow Recorder", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    OutlinedButton(
                        enabled = axConnected && runningJob == null,
                        onClick = {
                            if (!recordingFlow) {
                                app.flowRecorder.start()
                                recordingFlow = true
                                FreefallAccessibilityService.instance?.overlay?.show("🔴 Recording Flow...")
                                statusText = "🔴 Recording your screen actions... Tap Stop & Save when done."
                                statusTone = StatusTone.RUNNING
                            } else {
                                val steps = app.flowRecorder.stop()
                                recordingFlow = false
                                FreefallAccessibilityService.instance?.overlay?.updateStatus("Ready")
                                if (steps.isEmpty()) {
                                    statusText = "No actions recorded yet."
                                    statusTone = StatusTone.NEUTRAL
                                } else {
                                    pendingRecordedSteps = steps
                                    showSaveFlowDialog = true
                                }
                            }
                        }
                    ) {
                        Text(if (recordingFlow) "⏹️ Save Flow (${app.flowRecorder.currentCount()})" else "🔴 Record Flow")
                    }
                }

                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SkillCategory.entries.forEach { cat ->
                        FilterChip(
                            selected = selectedCategory == cat,
                            onClick = { selectedCategory = cat },
                            label = { Text(cat.label) }
                        )
                    }
                }

                val visibleSkills = remember(selectedCategory, customSkills) {
                    skillStore.allSkills(selectedCategory)
                }
                if (visibleSkills.isEmpty()) {
                    Text("No recorded flows yet. Tap 🔴 Record Flow to teach MobOperator!", style = MaterialTheme.typography.bodySmall)
                } else {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        visibleSkills.forEach { skill ->
                            AssistChip(
                                onClick = {
                                    if (runningJob == null && liveCallJob == null) {
                                        val prompt = skill.buildTaskPrompt(taskText.trim())
                                        taskText = skill.name
                                        runningJob = scope.launch {
                                            try {
                                                executeTaskSuspend(prompt, speakReply = true)
                                            } finally {
                                                runningJob = null
                                                app.activeTaskJob = null
                                            }
                                        }.also { app.activeTaskJob = it }
                                    }
                                },
                                label = {
                                    val prefix = if (skill.isCustom) "▶ " else "⚡ "
                                    Text("$prefix${skill.name}")
                                }
                            )
                        }
                    }
                }
            }
        }

        // Collapsible Setup & AI Settings (auto-shown until ready, or toggled via ⚙️ Setup)
        if (!setupReady || setupExpanded) {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Setup & AI Settings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                    SetupRow(
                        title = "Accessibility Service",
                        subtitle = if (axConnected) "Connected (reads #N elements & taps)" else "Greyed out? Tap once in Accessibility, then unlock",
                        ok = axConnected,
                        actionLabel = if (axConnected) "Settings" else "Enable",
                        onAction = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    )

                    if (!axConnected) {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    "Unlock Restricted Settings (Android 13-15)",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    "1. Tap 'Enable' above and tap MobOperator once so Android shows 'Restricted setting'.\n" +
                                        "2. Open App Info -> tap ⋮ (top-right) -> 'Allow restricted settings'.\n" +
                                        "3. On Realme/OPPO/OnePlus where ⋮ is hidden, allow via ADB or Shizuku:",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            runCatching {
                                                context.startActivity(
                                                    Intent(
                                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                        Uri.parse("package:${context.packageName}")
                                                    )
                                                )
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                    ) {
                                        Text("Open App Info", maxLines = 1, softWrap = false)
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            val cmd = "adb shell appops set ${context.packageName} ACCESS_RESTRICTED_SETTINGS allow"
                                            clipboard.setText(AnnotatedString(cmd))
                                            statusText = "Copied ADB unlock command to clipboard."
                                            statusTone = StatusTone.SUCCESS
                                        },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                    ) {
                                        Text("Copy ADB Unlock", maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider()

                    SetupRow(
                        title = "Screen Capture",
                        subtitle = if (captureActive) "Active (STOP pill visible)" else "Required for AI to see screen",
                        ok = captureActive,
                        actionLabel = if (captureActive) "Restart" else "Start",
                        onAction = {
                            val mgr = context.getSystemService(MediaProjectionManager::class.java)
                            projectionLauncher.launch(mgr.createScreenCaptureIntent())
                        }
                    )

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("AI Provider", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        OutlinedButton(onClick = { showKeyDialog = true }) {
                            Text(if (hasKey || selectedProvider == ProviderKind.CUSTOM) "Configure & Test" else "Add API Key")
                        }
                    }

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ProviderKind.entries.forEach { kind ->
                            FilterChip(
                                selected = selectedProvider == kind,
                                onClick = {
                                    selectedProvider = kind
                                    keyStore.setSelectedProvider(kind)
                                    hasKey = keyStore.hasApiKey(kind)
                                    currentModel = keyStore.getModel(kind)
                                    currentBaseUrl = keyStore.getBaseUrl(kind).orEmpty()
                                },
                                label = { Text(kind.displayName, maxLines = 1, softWrap = false) }
                            )
                        }
                    }

                    Text(
                        text = "${selectedProvider.displayName} • $currentModel • " +
                            if (hasKey) "Key saved ✅" else if (selectedProvider == ProviderKind.CUSTOM) "Custom endpoint" else "No API key ⚠️",
                        style = MaterialTheme.typography.bodySmall
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Auto-Failover on Limit", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text("Automatically switch to next saved profile on 429/402", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(
                            checked = autoFailover,
                            onCheckedChange = {
                                autoFailover = it
                                keyStore.setAutoFailoverEnabled(it)
                            }
                        )
                    }

                    if (savedProfiles.isNotEmpty()) {
                        Text("Saved Profiles (${savedProfiles.size})", style = MaterialTheme.typography.labelMedium)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            savedProfiles.forEach { prof ->
                                val isActive = prof.id == activeProfileId
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    FilterChip(
                                        selected = isActive,
                                        onClick = {
                                            activeProfileId = prof.id
                                            keyStore.setActiveProfileId(prof.id)
                                            selectedProvider = prof.kind
                                            keyStore.setSelectedProvider(prof.kind)
                                            currentModel = prof.model
                                            currentBaseUrl = prof.baseUrl
                                            statusText = "Active profile: ${prof.label}"
                                            statusTone = StatusTone.SUCCESS
                                        },
                                        label = { Text("${if (isActive) "★ " else ""}${prof.label}") },
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(onClick = {
                                        keyStore.deleteProfile(prof.id)
                                        savedProfiles = keyStore.getProfiles()
                                        activeProfileId = keyStore.getActiveProfileId()
                                    }) {
                                        Text("✕")
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider()

                    Text("Control Mode", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ExecutionMode.entries.forEach { m ->
                            FilterChip(
                                selected = mode == m,
                                onClick = { mode = m },
                                label = { Text(modeLabel(m), maxLines = 1, softWrap = false) }
                            )
                        }
                    }
                    Text(modeDescription(mode), style = MaterialTheme.typography.bodySmall)

                    HorizontalDivider()

                    Text("Power & Thermal Mode", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        PowerMode.entries.forEach { pm ->
                            FilterChip(
                                selected = powerSnap.mode == pm,
                                onClick = {
                                    app.powerGuard.setPowerMode(pm)
                                    app.powerGuard.refresh(context)
                                },
                                label = { Text(pm.label, maxLines = 1, softWrap = false) }
                            )
                        }
                    }
                    Text(
                        "Eco saves battery & heat (0.5-1.0 FPS). Balanced auto-throttles when Warm or battery <= 15%.",
                        style = MaterialTheme.typography.bodySmall
                    )

                    HorizontalDivider()

                    val pm = remember { context.getSystemService(PowerManager::class.java) }
                    val ignoringBatteryOpt = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Background Survival (Doze)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                if (ignoringBatteryOpt) "Battery optimization exempted ✅" else "Allow unrestricted background execution",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        if (!ignoringBatteryOpt) {
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        val intent = Intent(
                                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                        context.startActivity(intent)
                                    }
                                }
                            ) {
                                Text("Exempt")
                            }
                        }
                    }

                    HorizontalDivider()

                    Text("Perception Mode", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val labels = mapOf(
                            PerceptionMode.AUTO to "Auto (Hybrid)",
                            PerceptionMode.VISION_ALWAYS to "Vision Always",
                            PerceptionMode.ACCESSIBILITY_ONLY to "Tree Only"
                        )
                        PerceptionMode.entries.forEach { pm ->
                            FilterChip(
                                selected = perceptionMode == pm,
                                onClick = { perceptionMode = pm },
                                label = { Text(labels[pm] ?: pm.name, maxLines = 1, softWrap = false) }
                            )
                        }
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Trajectory Memory (SQLite FTS)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text("$memoryCount saved task trajectories", style = MaterialTheme.typography.bodySmall)
                        }
                        if (memoryCount > 0) {
                            TextButton(
                                onClick = {
                                    runCatching { app.memoryStore.clear() }
                                    memoryCount = 0
                                }
                            ) {
                                Text("Clear")
                            }
                        }
                    }
                }
            }
        }
        if (liveLogs.isNotEmpty()) {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Live Coworker Feed", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = { liveLogs.clear() }) {
                            Text("Clear")
                        }
                    }
                    HorizontalDivider()
                    liveLogs.takeLast(14).forEach { entry ->
                        Text(entry, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
    }

    if (showSaveFlowDialog) {
        var flowName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showSaveFlowDialog = false },
            title = { Text("Save Recorded Flow (${pendingRecordedSteps.size} steps)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = flowName,
                        onValueChange = { flowName = it },
                        label = { Text("Skill / Flow Name") },
                        placeholder = { Text("e.g. Check Wi-Fi or Morning Update") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        pendingRecordedSteps.take(5).joinToString("\n") { "• ${it.describe()}" },
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = flowName.isNotBlank(),
                    onClick = {
                        val saved = CoworkerSkill(
                            name = flowName.trim(),
                            categoryName = SkillCategory.CUSTOM_FLOW.name,
                            description = "User-recorded ${pendingRecordedSteps.size}-step workflow",
                            promptGuide = "Execute the user's recorded workflow '${flowName.trim()}' accurately.",
                            recordedSteps = pendingRecordedSteps,
                            isCustom = true
                        )
                        skillStore.saveCustomSkill(saved)
                        customSkills = skillStore.getCustomSkills()
                        selectedCategory = SkillCategory.CUSTOM_FLOW
                        showSaveFlowDialog = false
                        statusText = "Saved skill: ${saved.name} (${saved.recordedSteps.size} steps)"
                        statusTone = StatusTone.SUCCESS
                    }
                ) {
                    Text("Save Skill")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSaveFlowDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showAddRoleDialog) {
        var roleTitle by remember { mutableStateOf("") }
        var rolePersona by remember { mutableStateOf("") }
        var strictConfirm by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showAddRoleDialog = false },
            title = { Text("Create Custom Coworker Role") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = roleTitle,
                        onValueChange = { roleTitle = it },
                        label = { Text("Role Title") },
                        placeholder = { Text("e.g. E-commerce Manager") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = rolePersona,
                        onValueChange = { rolePersona = it },
                        label = { Text("Expert Instructions") },
                        placeholder = { Text("How this coworker should think & act...") },
                        minLines = 3,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Strict confirmation before changes", style = MaterialTheme.typography.bodySmall)
                        Switch(checked = strictConfirm, onCheckedChange = { strictConfirm = it })
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = roleTitle.isNotBlank() && rolePersona.isNotBlank(),
                    onClick = {
                        val created = CoworkerRole(
                            title = roleTitle.trim(),
                            personaInstruction = rolePersona.trim(),
                            strictConfirm = strictConfirm,
                            isCustom = true
                        )
                        skillStore.saveCustomRole(created)
                        skillStore.setActiveRoleId(created.id)
                        customRoles = skillStore.getCustomRoles()
                        activeRole = created
                        showAddRoleDialog = false
                        statusText = "Added custom role: ${created.title}"
                        statusTone = StatusTone.SUCCESS
                    }
                ) {
                    Text("Save Role")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddRoleDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showKeyDialog) {
        ProviderKeyDialog(
            provider = selectedProvider,
            hasExistingKey = hasKey,
            storedKey = keyStore.getApiKey(selectedProvider),
            initialModel = currentModel,
            initialBaseUrl = currentBaseUrl,
            onDismiss = { showKeyDialog = false },
            onSave = { newKey, newModel, newBaseUrl ->
                if (newKey.isNotBlank()) {
                    keyStore.setApiKey(selectedProvider, newKey)
                }
                keyStore.setModel(selectedProvider, newModel)
                keyStore.setBaseUrl(selectedProvider, newBaseUrl)
                hasKey = keyStore.hasApiKey(selectedProvider)
                currentModel = keyStore.getModel(selectedProvider)
                currentBaseUrl = keyStore.getBaseUrl(selectedProvider).orEmpty()

                val effectiveKey = newKey.trim().ifEmpty { keyStore.getApiKey(selectedProvider).orEmpty() }
                val effectiveModel = currentModel
                val effectiveUrl = currentBaseUrl.ifBlank { selectedProvider.defaultBaseUrl }
                val hostTag = runCatching { java.net.URI(effectiveUrl).host }.getOrNull().orEmpty()
                val label = if (selectedProvider == ProviderKind.CUSTOM && hostTag.isNotBlank()) {
                    "$hostTag • $effectiveModel"
                } else {
                    "${selectedProvider.displayName} • $effectiveModel"
                }
                val profileId = "${selectedProvider.id}|$effectiveUrl|$effectiveModel"
                val profile = ProviderProfile(
                    id = profileId,
                    label = label,
                    kindId = selectedProvider.id,
                    model = effectiveModel,
                    baseUrl = effectiveUrl,
                    apiKey = effectiveKey,
                    enabled = true
                )
                keyStore.saveProfile(profile)
                keyStore.setActiveProfileId(profile.id)
                savedProfiles = keyStore.getProfiles()
                activeProfileId = keyStore.getActiveProfileId()

                showKeyDialog = false
                statusText = "Saved profile: $label"
                statusTone = StatusTone.SUCCESS
            },
            onClearKey = {
                keyStore.setApiKey(selectedProvider, null)
                hasKey = keyStore.hasApiKey(selectedProvider)
                showKeyDialog = false
                statusText = "${selectedProvider.displayName} API key cleared"
                statusTone = StatusTone.NEUTRAL
            }
        )
    }
}

@Composable
private fun SetupRow(
    title: String,
    subtitle: String,
    ok: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("${if (ok) "✅" else "⚠️"} $title", fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(modifier = Modifier.width(8.dp))
        OutlinedButton(onClick = onAction) {
            Text(actionLabel)
        }
    }
}

private fun modeLabel(mode: ExecutionMode): String = when (mode) {
    ExecutionMode.BACKGROUND -> "Background"
    ExecutionMode.DRIVE -> "Drive"
    ExecutionMode.GUIDE -> "Guide"
    ExecutionMode.DRY_RUN -> "Dry Run"
}

private fun modeDescription(mode: ExecutionMode): String = when (mode) {
    ExecutionMode.BACKGROUND -> "Acts via Accessibility (#N elements) first, falls back to gestures."
    ExecutionMode.DRIVE -> "Uses real touch gestures (tap/swipe) on screen coordinates."
    ExecutionMode.GUIDE -> "Visual guidance only — points and explains without tapping."
    ExecutionMode.DRY_RUN -> "Plans commands without touching your screen."
}

private fun modelPresets(provider: ProviderKind): List<String> = when (provider) {
    ProviderKind.OPENAI -> listOf("gpt-4.1", "gpt-4.1-mini", "gpt-4o")
    ProviderKind.GEMINI -> listOf("gemini-2.5-flash", "gemini-2.5-pro")
    ProviderKind.ANTHROPIC -> listOf("claude-sonnet-4-20250514", "claude-3-7-sonnet-20250219")
    ProviderKind.OPENROUTER -> listOf("google/gemini-2.5-flash", "openai/gpt-4o-mini", "anthropic/claude-sonnet-4")
    ProviderKind.CUSTOM -> listOf("gpt-4o-mini", "claude-sonnet-4-20250514", "gemini-2.5-flash")
}

private fun endpointPresets(): List<Pair<String, String>> = listOf(
    "OmniRoute" to "https://omni.moboperator.com/v1",
    "OpenCode" to OpenAiCompatibleProvider.OPENCODE_BASE_URL,
    "Kilo" to OpenAiCompatibleProvider.KILO_BASE_URL,
    "Groq" to "https://api.groq.com/openai/v1",
    "Ollama" to "http://127.0.0.1:11434/v1"
)

@Composable
private fun ProviderKeyDialog(
    provider: ProviderKind,
    hasExistingKey: Boolean,
    storedKey: String?,
    initialModel: String,
    initialBaseUrl: String,
    onDismiss: () -> Unit,
    onSave: (apiKey: String, model: String, baseUrl: String) -> Unit,
    onClearKey: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var apiKeyInput by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var modelInput by remember { mutableStateOf(initialModel) }
    var baseUrlInput by remember {
        mutableStateOf(
            if (initialBaseUrl.isNotBlank()) initialBaseUrl
            else if (provider == ProviderKind.CUSTOM) provider.defaultBaseUrl
            else ""
        )
    }
    var testing by remember { mutableStateOf(false) }
    var fetchingModels by remember { mutableStateOf(false) }
    var detectedModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var modelFilter by remember { mutableStateOf("") }
    var testResult by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${provider.displayName} API Setup") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (provider == ProviderKind.CUSTOM) {
                    Text("Endpoint Presets (OpenCode / Kilo / Any)", style = MaterialTheme.typography.labelMedium)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        endpointPresets().forEach { (label, url) ->
                            AssistChip(
                                onClick = {
                                    baseUrlInput = url
                                    detectedModels = emptyList()
                                },
                                label = { Text(label) }
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = baseUrlInput,
                    onValueChange = { baseUrlInput = it },
                    label = { Text(if (provider == ProviderKind.CUSTOM) "Endpoint Base URL" else "Base URL (optional)") },
                    placeholder = { Text(provider.defaultBaseUrl) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = { apiKeyInput = it },
                    label = {
                        Text(
                            when {
                                hasExistingKey -> "API Key (leave blank to keep saved)"
                                provider == ProviderKind.CUSTOM -> "API Key (optional for local)"
                                else -> "Paste ${provider.displayName} API Key"
                            }
                        )
                    },
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showKey = !showKey }) {
                            Text(if (showKey) "Hide" else "Show")
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedButton(
                    enabled = !fetchingModels,
                    onClick = {
                        val effectiveKey = apiKeyInput.trim().ifEmpty { storedKey?.trim().orEmpty() }
                        val effectiveUrl = baseUrlInput.trim().ifEmpty { provider.defaultBaseUrl }
                        fetchingModels = true
                        testResult = "Detecting models from $effectiveUrl..."
                        scope.launch {
                            runCatching {
                                ModelCatalog.fetchModels(provider, effectiveKey, effectiveUrl)
                            }.onSuccess { list ->
                                detectedModels = list
                                if (list.isNotEmpty() && modelInput.trim() !in list) {
                                    modelInput = list.first()
                                }
                                testResult = if (list.isEmpty()) {
                                    "Connected, but endpoint returned 0 models. Enter model manually."
                                } else {
                                    "✅ Detected ${list.size} models. Tap one below to select!"
                                }
                            }.onFailure { e ->
                                testResult = "❌ Model detect failed: ${e.message ?: e::class.java.simpleName}"
                            }
                            fetchingModels = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (fetchingModels) "Detecting Models..." else "Auto-Detect Models")
                }

                if (detectedModels.isNotEmpty()) {
                    if (detectedModels.size > 6) {
                        OutlinedTextField(
                            value = modelFilter,
                            onValueChange = { modelFilter = it },
                            label = { Text("Search ${detectedModels.size} models") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    val filtered = detectedModels.filter {
                        modelFilter.isBlank() || it.contains(modelFilter.trim(), ignoreCase = true)
                    }.take(30)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        filtered.forEach { m ->
                            FilterChip(
                                selected = modelInput.trim() == m,
                                onClick = { modelInput = m },
                                label = { Text(m) }
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = modelInput,
                    onValueChange = { modelInput = it },
                    label = { Text("Selected Model") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    modelPresets(provider).forEach { preset ->
                        AssistChip(
                            onClick = { modelInput = preset },
                            label = { Text(preset) }
                        )
                    }
                }

                OutlinedButton(
                    enabled = !testing,
                    onClick = {
                        val effectiveKey = apiKeyInput.trim().ifEmpty { storedKey?.trim().orEmpty() }
                        val effectiveUrl = baseUrlInput.trim().trimEnd('/').ifEmpty { provider.defaultBaseUrl }
                        if (effectiveKey.isEmpty() && provider != ProviderKind.CUSTOM) {
                            testResult = "❌ Enter an API key first."
                            return@OutlinedButton
                        }
                        val effectiveModel = modelInput.trim().ifEmpty { provider.defaultModel }
                        testing = true
                        testResult = "Testing connection..."
                        scope.launch {
                            val msg = withContext(Dispatchers.IO) {
                                runCatching {
                                    val p = when (provider) {
                                        ProviderKind.OPENAI -> OpenAiResponsesProvider(
                                            apiKey = effectiveKey,
                                            model = effectiveModel,
                                            baseUrl = effectiveUrl
                                        )
                                        ProviderKind.ANTHROPIC -> AnthropicProvider(
                                            apiKey = effectiveKey,
                                            model = effectiveModel,
                                            baseUrl = effectiveUrl
                                        )
                                        ProviderKind.GEMINI -> GeminiProvider(
                                            apiKey = effectiveKey,
                                            model = effectiveModel,
                                            baseUrl = effectiveUrl
                                        )
                                        ProviderKind.OPENROUTER -> OpenRouterProvider(
                                            apiKey = effectiveKey,
                                            model = effectiveModel,
                                            baseUrl = effectiveUrl
                                        )
                                        ProviderKind.CUSTOM -> OpenAiCompatibleProvider(
                                            apiKey = effectiveKey,
                                            model = effectiveModel,
                                            baseUrl = effectiveUrl,
                                            label = "custom"
                                        )
                                    }
                                    val reply = StringBuilder()
                                    withTimeout(15_000L) {
                                        p.stream("Reply with OK.", "ping", emptyList()).take(3).collect {
                                            reply.append(it)
                                        }
                                    }
                                    "✅ Connected! Reply: ${reply.toString().trim().ifEmpty { "(stream ok)" }}"
                                }.getOrElse { e ->
                                    "❌ ${e.message ?: e::class.java.simpleName}"
                                }
                            }
                            testing = false
                            testResult = msg
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (testing) "Testing..." else "Test Connection")
                }

                testResult?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(apiKeyInput, modelInput, baseUrlInput) }) {
                Text("Save")
            }
        },
        dismissButton = {
            Row {
                if (hasExistingKey) {
                    TextButton(onClick = onClearKey) {
                        Text("Clear")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        }
    )
}
