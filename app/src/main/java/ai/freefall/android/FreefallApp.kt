package ai.freefall.android

import android.app.Application
import ai.freefall.android.brain.SessionClock
import ai.freefall.android.capture.FrameRing
import ai.freefall.android.safety.KillSwitch
import ai.freefall.android.safety.PowerGuard
import ai.freefall.android.skills.FlowRecorder

class FreefallApp : Application() {
    val clock = SessionClock()
    val frameRing = FrameRing()
    val killSwitch = KillSwitch()
    val flowRecorder = FlowRecorder()
    val powerGuard = PowerGuard()

    override fun onCreate() {
        super.onCreate()
        powerGuard.attach(this)
    }
}
