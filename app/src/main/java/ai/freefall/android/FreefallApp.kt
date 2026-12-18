package ai.freefall.android

import android.app.Application
import ai.freefall.android.brain.SessionClock
import ai.freefall.android.capture.FrameRing
import ai.freefall.android.safety.KillSwitch
import ai.freefall.android.safety.PowerGuard
import ai.freefall.android.skills.FlowRecorder
import ai.freefall.android.storage.SqliteMemoryStore
import ai.freefall.android.voice.VoiceController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

class FreefallApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val clock = SessionClock()
    val frameRing = FrameRing()
    val killSwitch = KillSwitch()
    val flowRecorder = FlowRecorder()
    val powerGuard = PowerGuard()
    val memoryStore: SqliteMemoryStore by lazy { SqliteMemoryStore(this) }
    val voiceController: VoiceController by lazy { VoiceController(this).apply { initTts() } }

    @Volatile
    var activeTaskJob: Job? = null

    @Volatile
    var activeLiveCallJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        powerGuard.attach(this)
    }
}
