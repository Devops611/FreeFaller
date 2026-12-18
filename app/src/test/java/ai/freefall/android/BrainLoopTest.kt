package ai.freefall.android

import ai.freefall.android.brain.BrainConfig
import ai.freefall.android.brain.BrainLoop
import ai.freefall.android.brain.Command
import ai.freefall.android.brain.ExecutionMode
import ai.freefall.android.brain.PerceptionMode
import ai.freefall.android.brain.RunStatus
import ai.freefall.android.brain.SessionClock
import ai.freefall.android.brain.TelemetryLogger
import ai.freefall.android.capture.FrameRing
import ai.freefall.android.capture.ScreenFrame
import ai.freefall.android.control.DisplayGeometry
import ai.freefall.android.control.ElementBounds
import ai.freefall.android.control.ElementSnapshot
import ai.freefall.android.control.ElementTable
import ai.freefall.android.control.ExecResult
import ai.freefall.android.providers.Decider
import ai.freefall.android.providers.LlmProvider
import ai.freefall.android.providers.LocalDecider
import ai.freefall.android.safety.KillSwitch
import ai.freefall.android.safety.SafetyGate
import ai.freefall.android.storage.InMemoryMemoryStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BrainLoopTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun testFrame(seq: Long = 1L, changed: Boolean = true, timestampS: Double = 0.01): ScreenFrame =
        ScreenFrame(
            seq = seq,
            jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
            width = 720,
            height = 1280,
            timestampS = timestampS,
            display = DisplayGeometry(1080, 1920, 2f),
            changed = changed
        )

    private class FakeProvider(
        private val turns: List<List<String>>,
        override val name: String = "fake:test"
    ) : LlmProvider {
        var callCount = 0
            private set

        override fun stream(
            systemPrompt: String,
            userContext: String,
            frames: List<ScreenFrame>
        ): Flow<String> {
            val chunks = turns.getOrElse(callCount) { turns.last() }
            callCount++
            return flow {
                for (chunk in chunks) {
                    emit(chunk)
                }
            }
        }
    }

    @Test
    fun streamsPressAndDoneAndWritesTelemetry() = runTest {
        val ring = FrameRing()
        ring.push(testFrame())
        val clock = SessionClock()
        val runsDir = tempFolder.newFolder("runs")
        val telemetry = TelemetryLogger(runsDir, clock, sessionId = "happy-test")

        val provider = FakeProvider(
            listOf(
                listOf("press #1\n", "done \"tapped button\"\n")
            )
        )
        val executed = mutableListOf<Command>()

        val loop = BrainLoop(
            provider = provider,
            frameRing = ring,
            decider = LocalDecider(),
            safetyGate = SafetyGate(confirmationsEnabled = true),
            clock = clock,
            telemetry = telemetry,
            config = BrainConfig(mode = ExecutionMode.BACKGROUND, maxTurns = 5),
            executeCommand = { cmd, _, _ ->
                executed.add(cmd)
                ExecResult(ok = true, via = "test-exec")
            }
        )

        val result = loop.run("Tap button 1")
        telemetry.close()

        assertEquals(RunStatus.DONE, result.status)
        assertEquals("tapped button", result.summary)
        assertEquals(1, result.turns)
        assertEquals(2, result.commands)
        assertEquals(1, executed.size)
        assertTrue(executed[0] is Command.ElPress)
        assertEquals(1, (executed[0] as Command.ElPress).id)

        val logFile = telemetry.file
        assertNotNull(logFile)
        val lines = logFile!!.readLines()
        assertTrue(lines.any { it.contains(""""type":"action"""") && it.contains(""""clocks_ms"""") })
        assertTrue(lines.any { it.contains(""""observation"""") && it.contains(""""total"""") })
        assertFalse(lines.any { it.contains("jpeg") })
    }

    @Test
    fun repeatGuardAbortsOnThirdIdenticalTurn() = runTest {
        val ring = FrameRing()
        ring.push(testFrame(seq = 1L, changed = true))

        val provider = FakeProvider(
            listOf(
                listOf("click 100 200\n"),
                listOf("click 100 200\n"),
                listOf("click 100 200\n")
            )
        )
        val executed = mutableListOf<Command>()

        val loop = BrainLoop(
            provider = provider,
            frameRing = ring,
            decider = LocalDecider(),
            config = BrainConfig(
                mode = ExecutionMode.BACKGROUND,
                maxTurns = 10,
                earlyDoneThreshold = null
            ),
            executeCommand = { cmd, _, _ ->
                executed.add(cmd)
                ExecResult(ok = true, via = "test-tap")
            }
        )

        val result = loop.run("Keep clicking")
        assertEquals(RunStatus.STUCK, result.status)
        assertEquals(2, executed.size)
        assertTrue(result.error?.contains("skipped a third attempt") == true)
    }

    @Test
    fun killSwitchAbortsLoopImmediately() = runTest {
        val ring = FrameRing()
        ring.push(testFrame())
        val killSwitch = KillSwitch()
        val executed = mutableListOf<Command>()

        val provider = FakeProvider(
            listOf(
                listOf("click 50 50\n"),
                listOf("click 60 60\n")
            )
        )

        val loop = BrainLoop(
            provider = provider,
            frameRing = ring,
            decider = LocalDecider(),
            killSwitch = killSwitch,
            config = BrainConfig(
                mode = ExecutionMode.BACKGROUND,
                maxTurns = 5,
                earlyDoneThreshold = null
            ),
            executeCommand = { cmd, _, _ ->
                executed.add(cmd)
                killSwitch.trigger("User pressed Stop")
                ExecResult(ok = true, via = "test-tap")
            }
        )

        val result = loop.run("Tap twice")
        assertEquals(RunStatus.STOPPED, result.status)
        assertEquals("User pressed Stop", result.summary)
        assertEquals(1, executed.size)
        assertEquals(1, provider.callCount)
    }

    @Test
    fun earlyDoneCancelsUnnecessarySecondTurn() = runTest {
        val ring = FrameRing()
        ring.push(testFrame(seq = 1L, changed = true))

        val highConfidenceDecider = object : Decider {
            override val name: String = "fake-confident"
            override suspend fun stepDone(task: String, expectedEffect: String, frame: ScreenFrame?): Double = 0.95
            override suspend fun needsReplan(task: String, planSoFar: String, frame: ScreenFrame?): Double = 0.0
            override suspend fun risk(actionText: String, levels: Int): Double = 0.0
        }

        val executed = mutableListOf<Command>()
        val slowSecondTurnProvider = object : LlmProvider {
            override val name: String = "slow-second"
            private var turn = 0
            override fun stream(systemPrompt: String, userContext: String, frames: List<ScreenFrame>): Flow<String> {
                turn++
                return flow {
                    if (turn == 1) {
                        emit("click 10 20\n")
                    } else {
                        delay(500)
                        emit("click 30 40\n")
                    }
                }
            }
        }

        val loop = BrainLoop(
            provider = slowSecondTurnProvider,
            frameRing = ring,
            decider = highConfidenceDecider,
            config = BrainConfig(
                mode = ExecutionMode.BACKGROUND,
                maxTurns = 5,
                earlyDoneThreshold = 0.85
            ),
            executeCommand = { cmd, _, _ ->
                executed.add(cmd)
                ExecResult(ok = true, via = "test-tap")
            }
        )

        val result = loop.run("Tap once")
        assertEquals(RunStatus.DONE, result.status)
        assertEquals(1, result.turns)
        assertEquals(1, executed.size)
        assertEquals(0.95, result.verifiedP ?: 0.0, 0.001)
    }

    @Test
    fun localDeciderRiskAndTelemetryRedaction() = runTest {
        val decider = LocalDecider()
        assertEquals(4.0, decider.risk("press Send", levels = 5), 0.001)
        assertEquals(4.0, decider.risk("\u200BЅеnd", levels = 5), 0.001)
        assertEquals(0.0, decider.risk("click Search", levels = 5), 0.001)
        assertEquals(0.5, decider.stepDone("t", "e", null), 0.001)
        assertEquals(0.1, decider.needsReplan("t", "p", null), 0.001)

        val runsDir = tempFolder.newFolder("runs-redact")
        val logger = TelemetryLogger(runsDir, SessionClock(), sessionId = "redact-test")
        logger.logEvent(
            "secret_check",
            "key" to "sk-1234567890abcdef",
            "bytes" to byteArrayOf(1, 2, 3, 4)
        )
        val timing = ai.freefall.android.brain.ActionTiming(
            turn = 1,
            index = 0,
            command = "type #2 \"mySecretPass\""
        )
        logger.logActionTiming(timing, isPasswordField = true, ok = true, via = "ax-value")
        logger.close()

        val text = logger.file!!.readText()
        assertFalse(text.contains("sk-1234567890abcdef"))
        assertFalse(text.contains("mySecretPass"))
        assertTrue(text.contains("[redacted]"))
        assertTrue(text.contains("<omitted-bytes:4>"))
    }

    @Test
    fun replanWatchInterruptsTurnWithoutClosedSendChannelError() = runTest {
        val clock = SessionClock { testScheduler.currentTime * 1_000_000L }
        val ring = FrameRing()
        ring.push(testFrame(seq = 1L, changed = true, timestampS = 0.0))
        val runsDir = tempFolder.newFolder("runs-replan")
        val telemetry = TelemetryLogger(runsDir, clock, sessionId = "replan-test")
        val executed = mutableListOf<Command>()

        val replanDecider = object : Decider {
            override val name: String = "replan-test"
            override suspend fun stepDone(task: String, expectedEffect: String, frame: ScreenFrame?): Double = 0.9
            override suspend fun needsReplan(task: String, planSoFar: String, frame: ScreenFrame?): Double = 0.85
            override suspend fun risk(actionText: String, levels: Int): Double = 0.0
        }

        val provider = object : LlmProvider {
            override val name: String = "replan-stream"
            private var turn = 0
            override fun stream(systemPrompt: String, userContext: String, frames: List<ScreenFrame>): Flow<String> {
                turn++
                return flow {
                    if (turn == 1) {
                        emit("wait 20\n")
                        delay(50)
                        ring.push(
                            ScreenFrame(
                                seq = 2L,
                                jpeg = byteArrayOf(1, 2, 3),
                                width = 720,
                                height = 1280,
                                timestampS = clock.now() + 0.01,
                                display = DisplayGeometry(1080, 1920, 2f),
                                changed = true,
                                changedRect = intArrayOf(0, 0, 720, 1280)
                            )
                        )
                        delay(1200)
                        emit("click 100 100\n")
                    } else {
                        emit("done \"replanned ok\"\n")
                    }
                }
            }
        }

        val loop = BrainLoop(
            provider = provider,
            frameRing = ring,
            decider = replanDecider,
            clock = clock,
            telemetry = telemetry,
            config = BrainConfig(
                mode = ExecutionMode.BACKGROUND,
                maxTurns = 4,
                earlyDoneThreshold = null
            ),
            replanPollMs = 10L,
            executeCommand = { cmd, _, _ ->
                executed.add(cmd)
                ExecResult(ok = true, via = "test")
            }
        )

        val result = loop.run("Complete task after unexpected dialog")
        telemetry.close()

        assertEquals(RunStatus.DONE, result.status)
        assertEquals("replanned ok", result.summary)
        assertEquals(2, result.turns)
        assertTrue(executed.none { it is Command.Click })
        assertTrue(telemetry.file!!.readText().contains(""""type":"needs_replan""""))
    }

    @Test
    fun runResultTimingsRedactsSecretsAndPasswordCommands() = runTest {
        val ring = FrameRing()
        ring.push(testFrame())

        val provider = FakeProvider(
            listOf(
                listOf("type \"sk-secretkey12345\"\n", "type \"hunter2\"\n", "done \"typed\"\n")
            )
        )

        val loop = BrainLoop(
            provider = provider,
            frameRing = ring,
            decider = LocalDecider(),
            config = BrainConfig(mode = ExecutionMode.BACKGROUND, maxTurns = 3),
            executeCommand = { _, _, _ -> ExecResult(ok = true, via = "test") }
        )

        val result = loop.run("Enter token")
        assertEquals(RunStatus.DONE, result.status)
        assertTrue(result.timings.isNotEmpty())
        assertFalse(result.timings.any { it.command.contains("sk-secretkey12345") })
        assertFalse(result.timings.any { it.command.contains("hunter2") })
        assertTrue(result.timings.any { it.command == "type [redacted]" })

        val redactedElType = TelemetryLogger.redactCommand(
            Command.ElType("type #2 \"mySecretPass\"", 2, "mySecretPass"),
            isPasswordField = true
        )
        assertEquals("type #2 [redacted]", redactedElType)
    }

    @Test
    fun norm1000RescalesClickDragScrollAndPointToScreenshotPixels() = runTest {
        val ring = FrameRing()
        ring.push(testFrame()) // 720x1280

        val executed = mutableListOf<Command>()
        val pointed = mutableListOf<Command.Point>()
        val provider = FakeProvider(
            listOf(
                listOf(
                    "click 900 1000\n",
                    "drag 100 200 500 500\n",
                    "scroll 500 250 0 -400\n",
                    "point 1000 500 \"Target\"\n",
                    "done \"rescaled\"\n"
                )
            )
        )

        val loop = BrainLoop(
            provider = provider,
            frameRing = ring,
            decider = LocalDecider(),
            norm1000 = true,
            config = BrainConfig(mode = ExecutionMode.BACKGROUND, maxTurns = 3),
            executeCommand = { cmd, _, _ ->
                executed.add(cmd)
                ExecResult(ok = true, via = "test")
            },
            onPoint = { pt -> pointed.add(pt) }
        )

        val result = loop.run("Test norm1000 rescaling")
        assertEquals(RunStatus.DONE, result.status)

        val click = executed.filterIsInstance<Command.Click>().single()
        assertEquals(648, click.x)
        assertEquals(1279, click.y)

        val drag = executed.filterIsInstance<Command.Drag>().single()
        assertEquals(72, drag.x1)
        assertEquals(256, drag.y1)
        assertEquals(360, drag.x2)
        assertEquals(640, drag.y2)

        val scroll = executed.filterIsInstance<Command.Scroll>().single()
        assertEquals(360, scroll.x)
        assertEquals(320, scroll.y)
        assertEquals(0, scroll.dx)
        assertEquals(-400, scroll.dy)

        val pt = pointed.single()
        assertEquals(719, pt.x)
        assertEquals(640, pt.y)
        assertEquals("Target", pt.label)
    }

    @Test
    fun autoPerceptionSkipsImageOnRichAccessibilityTreeAndForcesVisionOnStall() = runTest {
        val ring = FrameRing()
        ring.push(testFrame(seq = 1L, changed = true))

        val richTable = ElementTable(
            mapOf(
                1 to ElementSnapshot(1, "Button", "OK", ElementBounds(10, 10, 100, 60), true, false, "com.app", clickable = true),
                2 to ElementSnapshot(2, "EditText", "Name", ElementBounds(10, 80, 300, 140), true, false, "com.app", editable = true),
                3 to ElementSnapshot(3, "Button", "Cancel", ElementBounds(10, 160, 100, 220), true, false, "com.app", clickable = true)
            )
        )

        val frameCounts = mutableListOf<Int>()
        val provider = object : LlmProvider {
            override val name = "fake:auto"
            var turn = 0
            override fun stream(systemPrompt: String, userContext: String, frames: List<ScreenFrame>): Flow<String> {
                frameCounts.add(frames.size)
                turn++
                return flow {
                    when (turn) {
                        1 -> emit("press #1\n")
                        2 -> emit("press #1\n")
                        else -> emit("done \"recovered\"\n")
                    }
                }
            }
        }

        val loop = BrainLoop(
            provider = provider,
            frameRing = ring,
            decider = LocalDecider(),
            config = BrainConfig(mode = ExecutionMode.BACKGROUND, perceptionMode = PerceptionMode.AUTO, maxTurns = 4),
            elementTableProvider = { richTable },
            executeCommand = { _, _, _ -> ExecResult(ok = true, via = "test") }
        )

        val result = loop.run("Tap OK")
        assertEquals(RunStatus.DONE, result.status)
        assertEquals(listOf(0, 0, 1), frameCounts)
    }

    @Test
    fun memoryStoreRecordsAndRecallsTrajectoriesAcrossRuns() = runTest {
        val ring = FrameRing()
        ring.push(testFrame(seq = 1L, changed = true))
        val memory = InMemoryMemoryStore()
        val capturedContexts = mutableListOf<String>()

        val provider = object : LlmProvider {
            override val name = "fake:mem"
            override fun stream(systemPrompt: String, userContext: String, frames: List<ScreenFrame>): Flow<String> {
                capturedContexts.add(userContext)
                return flow {
                    emit("open_settings wifi\n")
                    emit("done \"opened wifi\"\n")
                }
            }
        }

        val loop = BrainLoop(
            provider = provider,
            frameRing = ring,
            decider = LocalDecider(),
            config = BrainConfig(mode = ExecutionMode.BACKGROUND, maxTurns = 3),
            memoryStore = memory,
            executeCommand = { _, _, _ -> ExecResult(ok = true, via = "test") }
        )

        val first = loop.run("Turn on wifi settings")
        assertEquals(RunStatus.DONE, first.status)
        assertEquals(1, memory.count())

        val second = loop.run("Check wifi settings again")
        assertEquals(RunStatus.DONE, second.status)
        assertTrue(capturedContexts.last().contains("Recalled past trajectories"))
        assertTrue(capturedContexts.last().contains("Turn on wifi settings"))
    }

    @Test
    fun unchangedScreenStopsVariedScrollLoop() = runTest {
        val ring = FrameRing()
        ring.push(testFrame(seq = 1L, changed = true))

        val provider = FakeProvider(
            listOf(
                listOf("drag 240 800 240 200\n"),
                listOf("drag 240 810 240 210\n"),
                listOf("drag 240 820 240 220\n"),
                listOf("drag 240 830 240 230\n"),
                listOf("drag 240 840 240 240\n")
            )
        )

        val loop = BrainLoop(
            provider = provider,
            frameRing = ring,
            decider = LocalDecider(),
            config = BrainConfig(mode = ExecutionMode.BACKGROUND, maxTurns = 10),
            executeCommand = { _, _, _ -> ExecResult(ok = true, via = "gesture-swipe") }
        )

        val result = loop.run("Scroll app drawer to the bottom")
        assertEquals(RunStatus.STUCK, result.status)
        assertEquals(4, result.turns)
    }
}
