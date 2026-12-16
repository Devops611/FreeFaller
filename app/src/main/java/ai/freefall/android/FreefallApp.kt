package ai.freefall.android

import android.app.Application
import ai.freefall.android.brain.SessionClock
import ai.freefall.android.capture.FrameRing
import ai.freefall.android.safety.KillSwitch

class FreefallApp : Application() {
    val clock = SessionClock()
    val frameRing = FrameRing()
    val killSwitch = KillSwitch()
}
