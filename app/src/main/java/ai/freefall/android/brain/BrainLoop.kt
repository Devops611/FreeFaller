package ai.freefall.android.brain

import ai.freefall.android.capture.FrameRing
import ai.freefall.android.capture.ScreenFrame
import ai.freefall.android.control.ElementTable
import ai.freefall.android.control.ExecResult
import ai.freefall.android.control.Mapping
import ai.freefall.android.providers.Decider
import ai.freefall.android.providers.LlmProvider
import ai.freefall.android.providers.LocalDecider
import ai.freefall.android.safety.KillSwitch
import ai.freefall.android.safety.SafetyGate
import ai.freefall.android.safety.Verdict
import ai.freefall.android.safety.VerdictAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

enum class RunStatus {
    DONE,
    ASKED,
    UNVERIFIED,
    MAX_TURNS,
    TIMEOUT,
    STOPPED,
    STUCK,
    ERROR
}

data class RunResult(
    val status: RunStatus,
    val summary: String = "",
    val turns: Int = 0,
    val commands: Int = 0,
    val timings: List<ActionTiming> = emptyList(),
    val error: String? = null,
    val verifiedP: Double? = null
)

/**
 * Pure-Kotlin coroutine planner loop (`src/freefall/brain/loop.py`).
 *
 * Per turn: takes the newest frame from [FrameRing], builds prompt context,
 * streams [LlmProvider] into [LineParser], and dispatches parsed commands
 * concurrently through [SafetyGate] -> [confirmAction] -> [executeCommand].
 */
class BrainLoop(
    private val provider: LlmProvider,
    private val frameRing: FrameRing,
    private val decider: Decider? = LocalDecider(),
    private val safetyGate: SafetyGate = SafetyGate(),
    private val killSwitch: KillSwitch = KillSwitch(),
    private val clock: SessionClock = SessionClock(),
    private val telemetry: TelemetryLogger? = null,
    private val config: BrainConfig = BrainConfig(),
    private val executeCommand: suspend (Command, ElementTable?, Mapping?) -> ExecResult,
    private val confirmAction: suspend (Command, Verdict) -> Boolean = { _, _ -> false },
    private val elementTableProvider: () -> ElementTable? = { null },
    private val onSay: ((String) -> Unit)? = null,
    private val onPoint: ((Command.Point) -> Unit)? = null,
    private val norm1000: Boolean = false,
    private val firstFrameTimeoutMs: Long = 5000L,
    private val replanPollMs: Long = 100L,
    private val replanMinArea: Double = 0.02,
    private val doneThreshold: Double = 0.5
) {
    private data class QueuedCommand(
        val command: Command,
        val timing: ActionTiming
    )

    private data class TurnOutcome(
        val commands: Int = 0,
        val mutated: Boolean = false,
        val refused: Boolean = false,
        val doneSummary: String? = null,
        val askedText: String? = null,
        val stuckError: String? = null,
        val replanned: Boolean = false,
        val error: String? = null
    )

    private val feedback = mutableListOf<String>()
    private val history = mutableListOf<String>()
    private val allTimings = mutableListOf<ActionTiming>()
    private val confirmedActions = mutableListOf<String>()

    private var prevActions: List<String> = emptyList()
    private var repeatStreak: Int = 0

    suspend fun run(task: String): RunResult {
        val startT = clock.now()
        telemetry?.logEvent("run_start", "mode" to config.mode.name, "provider" to provider.name)

        val firstFrame = frameRing.waitFirst(timeoutMs = firstFrameTimeoutMs)
        if (firstFrame == null) {
            val res = RunResult(
                status = RunStatus.ERROR,
                error = "no frames captured within ${firstFrameTimeoutMs}ms"
            )
            telemetry?.logEvent("run_end", "status" to res.status.name, "error" to res.error)
            return res
        }

        var turn = 0
        var totalCommands = 0
        var prevTurnMutated = false
        var prevRefusedTurn = false
        var finalResult = RunResult(status = RunStatus.MAX_TURNS)

        while (turn < config.maxTurns) {
            if (killSwitch.stopped) {
                finalResult = RunResult(
                    status = RunStatus.STOPPED,
                    summary = killSwitch.reason ?: "stopped",
                    turns = turn,
                    commands = totalCommands,
                    timings = allTimings.toList()
                )
                break
            }
            if (clock.now() - startT > config.maxSeconds) {
                finalResult = RunResult(
                    status = RunStatus.TIMEOUT,
                    turns = turn,
                    commands = totalCommands,
                    timings = allTimings.toList()
                )
                break
            }

            turn++
            val earlyThreshold = config.earlyDoneThreshold
            val runEarlyDone = prevTurnMutated &&
                !prevRefusedTurn &&
                earlyThreshold != null &&
                decider != null &&
                config.mode != ExecutionMode.DRY_RUN &&
                config.mode != ExecutionMode.GUIDE

            val outcome: TurnOutcome = coroutineScope {
                val holdGate = if (runEarlyDone) CompletableDeferred<Unit>() else null
                val earlyJob = if (runEarlyDone) {
                    async {
                        val f = frameRing.newest()
                        if (f == null) null
                        else decider!!.stepDone(task, "everything the task asks for is complete", f)
                    }
                } else {
                    null
                }

                val turnJob = async { runTurn(turn, task, firstFrame, holdGate) }

                if (earlyJob != null) {
                    val p = try {
                        earlyJob.await()
                    } catch (e: CancellationException) {
                        turnJob.cancelAndJoin()
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (p != null && p >= earlyThreshold!!) {
                        turnJob.cancelAndJoin()
                        telemetry?.logEvent("early_done", "turn" to turn, "p" to p)
                        return@coroutineScope TurnOutcome(
                            doneSummary = "verified complete by step_done",
                            replanned = false
                        ).also {
                            finalResult = RunResult(
                                status = RunStatus.DONE,
                                summary = "verified complete by step_done",
                                turns = turn - 1,
                                commands = totalCommands,
                                timings = allTimings.toList(),
                                verifiedP = p
                            )
                        }
                    }
                    holdGate?.complete(Unit)
                }

                turnJob.await()
            }

            if (finalResult.status == RunStatus.DONE && outcome.doneSummary == "verified complete by step_done" && outcome.commands == 0) {
                // Early done short-circuited before the turn executed any commands.
                break
            }

            totalCommands += outcome.commands
            prevTurnMutated = outcome.mutated
            prevRefusedTurn = outcome.refused

            if (killSwitch.stopped) {
                finalResult = RunResult(
                    status = RunStatus.STOPPED,
                    summary = killSwitch.reason ?: "stopped",
                    turns = turn,
                    commands = totalCommands,
                    timings = allTimings.toList()
                )
                break
            }

            if (outcome.error != null) {
                finalResult = RunResult(
                    status = RunStatus.ERROR,
                    turns = turn,
                    commands = totalCommands,
                    timings = allTimings.toList(),
                    error = outcome.error
                )
                break
            }

            if (outcome.stuckError != null) {
                finalResult = RunResult(
                    status = RunStatus.STUCK,
                    turns = turn,
                    commands = totalCommands,
                    timings = allTimings.toList(),
                    error = outcome.stuckError
                )
                break
            }

            if (outcome.doneSummary != null) {
                val verifiedP = verifyDone(task, outcome.doneSummary)
                if (verifiedP == null || verifiedP >= doneThreshold) {
                    finalResult = RunResult(
                        status = RunStatus.DONE,
                        summary = outcome.doneSummary,
                        turns = turn,
                        commands = totalCommands,
                        timings = allTimings.toList(),
                        verifiedP = verifiedP
                    )
                    break
                } else if (turn >= config.maxTurns) {
                    finalResult = RunResult(
                        status = RunStatus.UNVERIFIED,
                        summary = outcome.doneSummary,
                        turns = turn,
                        commands = totalCommands,
                        timings = allTimings.toList(),
                        verifiedP = verifiedP
                    )
                    break
                } else {
                    feedback.add("You wrote done, but the screen does not show the expected effect yet.")
                }
            }

            if (outcome.askedText != null) {
                finalResult = RunResult(
                    status = RunStatus.ASKED,
                    summary = outcome.askedText,
                    turns = turn,
                    commands = totalCommands,
                    timings = allTimings.toList()
                )
                break
            }

            if (turn >= config.maxTurns) {
                finalResult = RunResult(
                    status = RunStatus.MAX_TURNS,
                    turns = turn,
                    commands = totalCommands,
                    timings = allTimings.toList()
                )
            }
        }

        telemetry?.logEvent(
            "run_end",
            "status" to finalResult.status.name,
            "turns" to finalResult.turns,
            "commands" to finalResult.commands,
            "error" to finalResult.error
        )
        return finalResult
    }

    private suspend fun verifyDone(task: String, summary: String): Double? {
        if (decider == null || config.mode == ExecutionMode.DRY_RUN || config.mode == ExecutionMode.GUIDE) {
            return null
        }
        val frame = frameRing.newest() ?: return null
        val p = decider.stepDone(task, summary, frame)
        telemetry?.logEvent("done_check", "p" to p, "decider" to decider.name)
        return p
    }

    private suspend fun runTurn(
        turn: Int,
        task: String,
        fallbackFrame: ScreenFrame,
        holdGate: CompletableDeferred<Unit>?
    ): TurnOutcome = coroutineScope {
        val frame = frameRing.newest() ?: fallbackFrame
        val changes0 = frameRing.changes
        val table = elementTableProvider()
        val mapping = Mapping(frame.width, frame.height, frame.display)

        val systemPrompt = PromptBuilder.systemPrompt(
            mode = config.mode,
            hasElements = table != null && table.ids.isNotEmpty(),
            width = frame.width,
            height = frame.height,
            norm1000 = norm1000
        )
        val userContext = PromptBuilder.buildContext(
            task = task,
            elementsText = table?.toPromptLines(mapping)?.joinToString("\n"),
            feedback = feedback,
            history = history,
            turn = turn,
            maxTurns = config.maxTurns,
            mode = config.mode,
            width = frame.width,
            height = frame.height,
            norm1000 = norm1000
        )

        val parser = LineParser(
            width = frame.width,
            height = frame.height,
            validElementIds = table?.ids ?: emptySet()
        )
        val channel = Channel<QueuedCommand>(Channel.UNLIMITED)
        val requestT = clock.now()
        telemetry?.logEvent(
            "turn_start",
            "turn" to turn,
            "frame_seq" to frame.seq,
            "width" to frame.width,
            "height" to frame.height
        )

        var cmdCount = 0
        var turnMutated = false
        var refusedTurn = false
        var doneSummary: String? = null
        var lastSayText: String? = null
        var sawWait = false
        var lastDispatchT: Double? = null
        var replanned = false
        var streamError: String? = null

        val turnActions = mutableListOf<String>()
        val repeatBlocked = mutableListOf<String>()

        val streamJob: Job
        val killJob = launch {
            killSwitch.stoppedFlow.first { it }
            channel.close()
        }

        val replanJob = if (decider != null && config.mode != ExecutionMode.DRY_RUN && config.mode != ExecutionMode.GUIDE) {
            launch {
                watchReplan(
                    task = task,
                    requestT = requestT,
                    lastDispatchProvider = { lastDispatchT },
                    onReplan = {
                        replanned = true
                        feedback.add("The screen changed unexpectedly; re-plan from the new screenshot.")
                        channel.close()
                    }
                )
            }
        } else {
            null
        }

        val dispatchJob = launch {
            holdGate?.await()
            for (queued in channel) {
                if (killSwitch.stopped || replanned) break
                val cmd = queued.command
                val timing = queued.timing

                if (config.mode == ExecutionMode.GUIDE && !cmd.isGuideSafe) {
                    val safeCmd = TelemetryLogger.redactCommand(cmd)
                    feedback.add("Refused $safeCmd: Guide mode never operates the device.")
                    refusedTurn = true
                    telemetry?.logEvent("guide_refused", "command" to safeCmd)
                    continue
                }

                val snap = when (cmd) {
                    is Command.ElPress -> table?.get(cmd.id)
                    is Command.ElType -> table?.get(cmd.id)
                    is Command.ElFocus -> table?.get(cmd.id)
                    else -> null
                }
                val targetLabel = snap?.label.orEmpty()
                val isPasswordField = snap?.isPassword ?: false

                if (cmd.isMutating) {
                    val actionKey = cmd.raw.trim()
                    val idx = turnActions.size
                    turnActions.add(actionKey)
                    if (repeatStreak >= 1 && turnActions == prevActions.take(idx + 1)) {
                        val blockedLabel = if (cmd is Command.Type || cmd is Command.ElType) {
                            "type [redacted]"
                        } else {
                            TelemetryLogger.redactSecrets(actionKey)
                        }
                        repeatBlocked.add(blockedLabel)
                        telemetry?.logEvent("repeat_skipped", "turn" to turn, "command" to blockedLabel)
                        continue
                    }
                }

                var verdict = safetyGate.assess(cmd, targetLabel, isPasswordField)
                if (verdict.action == VerdictAction.ALLOW &&
                    cmd.isMutating &&
                    !verdict.fastPath &&
                    decider != null
                ) {
                    val riskScore = decider.risk(TelemetryLogger.redactCommand(cmd, isPasswordField))
                    if (riskScore >= 3.0 && config.confirmations) {
                        verdict = Verdict(VerdictAction.CONFIRM, "decider risk=$riskScore")
                    }
                }

                when (verdict.action) {
                    VerdictAction.DENY -> {
                        val safeCmd = TelemetryLogger.redactCommand(cmd, isPasswordField)
                        feedback.add("Refused $safeCmd: ${verdict.reason}")
                        refusedTurn = true
                        telemetry?.logEvent("safety_deny", "command" to safeCmd, "reason" to verdict.reason)
                        continue
                    }
                    VerdictAction.CONFIRM -> {
                        val approved = confirmAction(cmd, verdict)
                        if (!approved) {
                            val safeCmd = TelemetryLogger.redactCommand(cmd, isPasswordField)
                            feedback.add("User declined $safeCmd: ${verdict.reason}")
                            refusedTurn = true
                            telemetry?.logEvent("confirm_declined", "command" to safeCmd, "reason" to verdict.reason)
                            continue
                        }
                    }
                    VerdictAction.ALLOW -> Unit
                }

                timing.dispatchedT = clock.now()
                lastDispatchT = timing.dispatchedT

                val execResult = when (cmd) {
                    is Command.Wait -> {
                        sawWait = true
                        delay(cmd.ms.toLong())
                        ExecResult(true, "wait")
                    }
                    is Command.Say -> {
                        lastSayText = cmd.text
                        onSay?.invoke(cmd.text)
                        ExecResult(true, "say")
                    }
                    is Command.Point -> {
                        onPoint?.invoke(cmd)
                        ExecResult(true, "point")
                    }
                    is Command.Done -> {
                        doneSummary = cmd.summary
                        ExecResult(true, "done")
                    }
                    else -> executeCommand(cmd, table, mapping)
                }

                timing.appResponseT = clock.now()
                timing.feedbackT = clock.now()
                allTimings.add(timing)
                cmdCount++

                val safeCmd = TelemetryLogger.redactCommand(cmd, isPasswordField)
                telemetry?.logActionTiming(
                    timing = timing,
                    isPasswordField = isPasswordField,
                    ok = execResult.ok,
                    via = execResult.via,
                    verdict = verdict.action.name,
                    error = execResult.error
                )

                if (cmd.isMutating) {
                    turnMutated = true
                    confirmedActions.add(safeCmd)
                    history.add("Turn $turn: $safeCmd -> ${if (execResult.ok) "ok" else execResult.error ?: "failed"}")
                }
                if (!execResult.ok && execResult.error != null) {
                    feedback.add("$safeCmd failed: ${execResult.error}")
                    refusedTurn = true
                }
            }
        }

        streamJob = launch {
            try {
                var headersT: Double? = null
                var lineStartT: Double? = null
                var index = 0
                provider.stream(systemPrompt, userContext, listOf(frame)).collect { chunk ->
                    if (killSwitch.stopped || replanned) {
                        throw CancellationException("turn interrupted")
                    }
                    val now = clock.now()
                    if (headersT == null) {
                        headersT = now
                        lineStartT = now
                    }
                    val results = parser.feed(chunk)
                    for (res in results) {
                        if (res is ParseResult.Parsed) {
                            val lineDoneT = clock.now()
                            val timing = ActionTiming(
                                turn = turn,
                                index = index++,
                                command = TelemetryLogger.redactCommand(res.command),
                                frameT = frame.timestampS,
                                requestT = requestT,
                                headersT = headersT,
                                lineStartT = lineStartT,
                                lineDoneT = lineDoneT
                            )
                            channel.send(QueuedCommand(res.command, timing))
                            lineStartT = clock.now()
                        } else if (res is ParseResult.Rejected) {
                            feedback.add("Invalid command '${res.raw}': ${res.reason}")
                        }
                    }
                }
                for (res in parser.finish()) {
                    if (res is ParseResult.Parsed) {
                        val lineDoneT = clock.now()
                        val timing = ActionTiming(
                            turn = turn,
                            index = index++,
                            command = TelemetryLogger.redactCommand(res.command),
                            frameT = frame.timestampS,
                            requestT = requestT,
                            headersT = headersT ?: requestT,
                            lineStartT = lineStartT ?: requestT,
                            lineDoneT = lineDoneT
                        )
                        channel.send(QueuedCommand(res.command, timing))
                    } else if (res is ParseResult.Rejected) {
                        feedback.add("Invalid command '${res.raw}': ${res.reason}")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                streamError = TelemetryLogger.redactSecrets(e.message ?: e::class.simpleName ?: "stream error")
                telemetry?.logEvent("stream_error", "turn" to turn, "error" to streamError)
            } finally {
                channel.close()
            }
        }

        val monitorJob = launch {
            while (streamJob.isActive && !killSwitch.stopped && !replanned) {
                delay(25L)
            }
            if ((killSwitch.stopped || replanned) && streamJob.isActive) {
                streamJob.cancel()
            }
        }

        streamJob.join()
        monitorJob.cancelAndJoin()
        dispatchJob.join()
        replanJob?.cancelAndJoin()
        killJob.cancelAndJoin()

        val stuckError = afterRepeat(changes0, turnActions, repeatBlocked)
        val askedOnly = lastSayText != null && !turnMutated && doneSummary == null && !sawWait

        TurnOutcome(
            commands = cmdCount,
            mutated = turnMutated,
            refused = refusedTurn,
            doneSummary = doneSummary,
            askedText = if (askedOnly) lastSayText else null,
            stuckError = stuckError,
            replanned = replanned,
            error = streamError
        )
    }

    private suspend fun watchReplan(
        task: String,
        requestT: Double,
        lastDispatchProvider: () -> Double?,
        onReplan: () -> Unit
    ) {
        var checkedSeq = frameRing.newest()?.seq ?: 0L
        while (true) {
            delay(replanPollMs)
            val f = frameRing.newest() ?: continue
            if (!f.changed || f.timestampS <= requestT || f.seq <= checkedSeq) continue
            val lastDispatch = lastDispatchProvider()
            if (lastDispatch != null && clock.now() - lastDispatch < 1.0) continue
            checkedSeq = f.seq
            val rect = f.changedRect
            if (rect != null && rect.size >= 4) {
                val area = rect[2].toDouble() * rect[3].toDouble()
                if (area < replanMinArea * f.width * f.height) continue
            }
            val plan = confirmedActions.takeLast(6).joinToString("; ").ifEmpty { task }
            val p = decider?.needsReplan(task, plan, f) ?: 0.0
            if (p >= 0.6) {
                telemetry?.logEvent("needs_replan", "frame_seq" to f.seq, "p" to p)
                onReplan()
                return
            }
        }
    }

    private fun afterRepeat(
        changes0: Long,
        acts: List<String>,
        repeatBlocked: List<String>
    ): String? {
        if (acts.isEmpty()) return null
        val moved = frameRing.changes > changes0
        if (acts == prevActions && !moved) {
            repeatStreak++
        } else {
            repeatStreak = 0
        }
        prevActions = acts.toList()
        if (repeatBlocked.size == acts.size) {
            return ("skipped a third attempt at the same actions: " + repeatBlocked.joinToString("; ")).take(300)
        }
        if (repeatStreak == 1) {
            feedback.add(
                "You wrote exactly the same actions as last turn: ${acts.joinToString("; ")}. " +
                    "They did not finish the task. Do something different, or say what is blocking you. " +
                    "The same actions again will be skipped."
            )
        }
        return null
    }
}
