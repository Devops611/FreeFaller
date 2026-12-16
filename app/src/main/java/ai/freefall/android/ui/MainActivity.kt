package ai.freefall.android.ui

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import ai.freefall.android.FreefallApp
import ai.freefall.android.brain.BrainConfig
import ai.freefall.android.brain.BrainLoop
import ai.freefall.android.brain.ExecutionMode
import ai.freefall.android.brain.InstantCommands
import ai.freefall.android.brain.LineParser
import ai.freefall.android.brain.ParseResult
import ai.freefall.android.brain.TelemetryLogger
import ai.freefall.android.capture.ScreenCaptureService
import ai.freefall.android.control.ActionExecutor
import ai.freefall.android.control.ExecResult
import ai.freefall.android.control.FreefallAccessibilityService
import ai.freefall.android.control.Mapping
import ai.freefall.android.providers.LocalDecider
import ai.freefall.android.safety.SafetyGate
import ai.freefall.android.safety.VerdictAction
import ai.freefall.android.storage.KeyStore
import ai.freefall.android.storage.ProviderKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                FreefallHomeScreen(application as FreefallApp)
            }
        }
    }
}

@Composable
fun FreefallHomeScreen(app: FreefallApp) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyStore = remember(context) { KeyStore(context) }

    var selectedProvider by remember { mutableStateOf(keyStore.getSelectedProvider()) }
    var hasKey by remember { mutableStateOf(keyStore.hasApiKey(selectedProvider)) }
    var currentModel by remember { mutableStateOf(keyStore.getModel(selectedProvider)) }
    var showKeyDialog by remember { mutableStateOf(false) }

    var taskText by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(ExecutionMode.BACKGROUND) }
    var statusText by remember { mutableStateOf("Ready") }
    var runningJob by remember { mutableStateOf<Job?>(null) }
    val stopped by app.killSwitch.stoppedFlow.collectAsState()

    LaunchedEffect(stopped) {
        if (stopped) {
            runningJob?.cancel()
            runningJob = null
            statusText = app.killSwitch.reason ?: "Stopped"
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
            context.startForegroundService(svcIntent)
            FreefallAccessibilityService.instance?.overlay?.show()
            statusText = "Screen capture started"
        } else {
            statusText = "Screen capture permission denied"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Freefall Android", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Status: $statusText | KillSwitch: ${if (stopped) "STOPPED" else "ARMED"} | Mode: $mode",
            style = MaterialTheme.typography.bodyMedium
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }) {
                Text("1. Accessibility")
            }
            Button(onClick = {
                val mgr = context.getSystemService(MediaProjectionManager::class.java)
                projectionLauncher.launch(mgr.createScreenCaptureIntent())
            }) {
                Text("2. Start Capture")
            }
        }

        Text("Provider", style = MaterialTheme.typography.titleSmall)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ProviderKind.entries.forEach { kind ->
                FilterChip(
                    selected = selectedProvider == kind,
                    onClick = {
                        selectedProvider = kind
                        keyStore.setSelectedProvider(kind)
                        hasKey = keyStore.hasApiKey(kind)
                        currentModel = keyStore.getModel(kind)
                    },
                    label = { Text(kind.displayName) }
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "${selectedProvider.displayName}: $currentModel (${if (hasKey) "Key saved" else "No key"})",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = { showKeyDialog = true }) {
                Text(if (hasKey) "Update Key" else "Set API Key")
            }
        }

        Text("Mode", style = MaterialTheme.typography.titleSmall)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ExecutionMode.entries.forEach { m ->
                FilterChip(
                    selected = mode == m,
                    onClick = { mode = m },
                    label = { Text(m.name) }
                )
            }
        }

        OutlinedTextField(
            value = taskText,
            onValueChange = { taskText = it },
            label = { Text("Task or instant command") },
            modifier = Modifier.fillMaxWidth()
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = runningJob == null && taskText.isNotBlank(),
                onClick = {
                    val trimmedTask = taskText.trim()
                    val axService = FreefallAccessibilityService.instance
                    if (axService == null && mode != ExecutionMode.DRY_RUN) {
                        statusText = "Enable Accessibility Service first"
                        return@Button
                    }

                    val frame = app.frameRing.newest()
                    val instantLines = InstantCommands.match(
                        trimmedTask,
                        frame?.width ?: 1080,
                        frame?.height ?: 2400
                    )

                    if (instantLines != null) {
                        if (axService == null) {
                            statusText = "Instant match (dry-run): ${instantLines.joinToString("; ")}"
                            return@Button
                        }
                        runningJob = scope.launch {
                            try {
                                app.killSwitch.reset()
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
                                        outcomes.add("declined: ${TelemetryLogger.redactCommand(res.command)}")
                                        continue
                                    }
                                    val exec = executor.execute(res.command, null, mapping)
                                    outcomes.add(if (exec.ok) "ok (${exec.via})" else "err: ${exec.error}")
                                }
                                statusText = "Instant: ${outcomes.joinToString("; ")}"
                            } finally {
                                runningJob = null
                            }
                        }
                        return@Button
                    }

                    val llmProvider = keyStore.createProvider(selectedProvider)
                    if (llmProvider == null) {
                        statusText = "Set an API key for ${selectedProvider.displayName} first"
                        return@Button
                    }

                    app.killSwitch.reset()
                    axService?.overlay?.show()
                    statusText = "Running ${selectedProvider.displayName} ($mode)..."

                    runningJob = scope.launch {
                        val runsDir = File(context.filesDir, "runs")
                        val telemetry = TelemetryLogger(runsDir, app.clock)
                        try {
                            val executor = axService?.let { ActionExecutor(it, mode) }
                            val overlay = axService?.overlay
                            val loop = BrainLoop(
                                provider = llmProvider,
                                frameRing = app.frameRing,
                                decider = LocalDecider(),
                                config = BrainConfig(mode = mode),
                                safetyGate = SafetyGate(confirmationsEnabled = true),
                                killSwitch = app.killSwitch,
                                clock = app.clock,
                                telemetry = telemetry,
                                executeCommand = { cmd, table, mapping ->
                                    executor?.execute(cmd, table, mapping)
                                        ?: ExecResult(false, "none", "AccessibilityService not connected")
                                },
                                confirmAction = { cmd, verdict ->
                                    val isPasswordField = verdict.reason.contains("password", ignoreCase = true)
                                    val summary = TelemetryLogger.redactCommand(cmd, isPasswordField = isPasswordField)
                                    overlay?.confirm(summary, verdict.reason) ?: false
                                },
                                elementTableProvider = { axService?.currentElementTable() },
                                onSay = { msg ->
                                    scope.launch(Dispatchers.Main.immediate) {
                                        statusText = "Say: $msg"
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
                                norm1000 = selectedProvider == ProviderKind.GEMINI
                            )
                            val result = withContext(Dispatchers.Default) { loop.run(trimmedTask) }
                            statusText = buildString {
                                append("${result.status} (${result.turns}t, ${result.commands}c)")
                                if (result.summary.isNotBlank()) append(": ${result.summary}")
                                if (result.error != null) append(" [${result.error}]")
                            }
                        } finally {
                            telemetry.close()
                            runningJob = null
                        }
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Text(if (runningJob == null) "Run Task" else "Running...")
            }

            if (runningJob != null) {
                OutlinedButton(onClick = { app.killSwitch.trigger("User stopped") }) {
                    Text("Stop")
                }
            }
        }
    }

    if (showKeyDialog) {
        ProviderKeyDialog(
            provider = selectedProvider,
            hasExistingKey = hasKey,
            initialModel = currentModel,
            onDismiss = { showKeyDialog = false },
            onSave = { newKey, newModel ->
                if (newKey.isNotBlank()) {
                    keyStore.setApiKey(selectedProvider, newKey)
                }
                keyStore.setModel(selectedProvider, newModel)
                hasKey = keyStore.hasApiKey(selectedProvider)
                currentModel = keyStore.getModel(selectedProvider)
                showKeyDialog = false
                statusText = "${selectedProvider.displayName} settings updated"
            },
            onClearKey = {
                keyStore.setApiKey(selectedProvider, null)
                hasKey = keyStore.hasApiKey(selectedProvider)
                showKeyDialog = false
                statusText = "${selectedProvider.displayName} API key cleared"
            }
        )
    }
}

@Composable
private fun ProviderKeyDialog(
    provider: ProviderKind,
    hasExistingKey: Boolean,
    initialModel: String,
    onDismiss: () -> Unit,
    onSave: (apiKey: String, model: String) -> Unit,
    onClearKey: () -> Unit
) {
    var apiKeyInput by remember { mutableStateOf("") }
    var modelInput by remember { mutableStateOf(initialModel) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${provider.displayName} Settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = { apiKeyInput = it },
                    label = {
                        Text(
                            if (hasExistingKey) "New API Key (blank = keep existing)"
                            else "API Key"
                        )
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = modelInput,
                    onValueChange = { modelInput = it },
                    label = { Text("Model (default: ${provider.defaultModel})") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(apiKeyInput, modelInput) }) {
                Text("Save")
            }
        },
        dismissButton = {
            Row {
                if (hasExistingKey) {
                    TextButton(onClick = onClearKey) {
                        Text("Clear Key")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        }
    )
}
