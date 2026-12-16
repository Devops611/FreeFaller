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
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import ai.freefall.android.FreefallApp
import ai.freefall.android.brain.ExecutionMode
import ai.freefall.android.brain.InstantCommands
import ai.freefall.android.capture.ScreenCaptureService
import ai.freefall.android.control.FreefallAccessibilityService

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
    var taskText by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(ExecutionMode.BACKGROUND) }
    var statusText by remember { mutableStateOf("Ready") }
    val stopped by app.killSwitch.stoppedFlow.collectAsState()

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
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
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Freefall Android", style = MaterialTheme.typography.headlineMedium)
        Text("Status: $statusText | KillSwitch: ${if (stopped) "STOPPED" else "ARMED"} | Mode: $mode")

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

        OutlinedTextField(
            value = taskText,
            onValueChange = { taskText = it },
            label = { Text("Task or instant command") },
            modifier = Modifier.fillMaxWidth()
        )

        Button(
            onClick = {
                val frame = app.frameRing.newest()
                val instant = InstantCommands.match(taskText, frame?.width ?: 1080, frame?.height ?: 2400)
                statusText = if (instant != null) {
                    "Instant match: ${instant.joinToString("; ")}"
                } else {
                    "Queued for LLM Planner ($mode): $taskText"
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Run Task")
        }
    }
}
