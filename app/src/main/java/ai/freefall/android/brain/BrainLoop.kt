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
import ai.freefall.android.storage.MemoryStore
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
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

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
    private val config: BrainConfig = BrainConfig(),
    private val safetyGate: SafetyGate = SafetyGate(confirmationsEnabled = config.confirmations),
    private val killSwitch: KillSwitch = KillSwitch(),
    private val clock: SessionClock = SessionClock(),
    private val telemetry: TelemetryLogger? = null,
    private val executeCommand: suspend (Command, ElementTable?, Mapping?) -> ExecResult,
    private val confirmAction: suspend (Command, Verdict) -> Boolean = { _, _ -> false },
    private val elementTableProvider: () -> ElementTable? = { null },
    private val foregroundContextProvider: () -> String? = { null },
    private val memoryStore: MemoryStore? = null,
    private val onSay: ((String) -> Unit)? = null,
    private val onPoint: ((Command.Point) -> Unit)? = null,
    private val onStep: ((turn: Int, text: String) -> Unit)? = null,
    private val onActionExecuted: ((Command, ExecResult, ElementTable?, Mapping?) -> Unit)? = null,
    private val norm1000: Boolean = false,
    private val language: String = "Auto (match user's Bangla, Hindi, or English)",
    private val rolePersona: String? = null,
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
        val earlyDoneP: Double? = null,
        val askedText: String? = null,
        val stuckError: String? = null,
        val replanned: Boolean = false,
        val error: String? = null
    )

    private val feedback: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val history: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val allTimings: MutableList<ActionTiming> = Collections.synchronizedList(mutableListOf())
    private val confirmedActions: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private var prevActions: List<String> = emptyList()
    private var prevTreeHash: String? = null
    private var forceVisionNextTurn: Boolean = false
    private var repeatStreak: Int = 0
    private var unchangedStreak: Int = 0
    private var recalledMemoryHints: List<String> = emptyList()
    private var lastObservedPackage: String = ""

    private fun resetState() {
        feedback.clear()
        history.clear()
        allTimings.clear()
        confirmedActions.clear()
        prevActions = emptyList()
        prevTreeHash = null
        forceVisionNextTurn = false
        repeatStreak = 0
        unchangedStreak = 0
        recalledMemoryHints = emptyList()
        lastObservedPackage = ""
    }

    suspend fun run(task: String): RunResult {
        resetState()
        val startT = clock.now()
        val initialPkg = elementTableProvider()?.primaryPackage().orEmpty()
        if (initialPkg.isNotBlank()) lastObservedPackage = initialPkg
        recalledMemoryHints = memoryStore
            ?.recallRelevant(task, initialPkg, limit = 3)
            ?.map { m -> "- Past '${m.task}' (${m.packageName}): ${m.steps.take(5).joinToString(" -> ")} => ${m.summary}" }
            .orEmpty()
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
                    timings = snapshotTimings()
                )
                break
            }
            if (clock.now() - startT > config.maxSeconds) {
                finalResult = RunResult(
                    status = RunStatus.TIMEOUT,
                    turns = turn,
                    commands = totalCommands,
                    timings = snapshotTimings()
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
                            earlyDoneP = p
                        )
                    }
                    holdGate?.complete(Unit)
                }

                turnJob.await()
            }

            if (outcome.earlyDoneP != null) {
                finalResult = RunResult(
                    status = RunStatus.DONE,
                    summary = outcome.doneSummary ?: "verified complete by step_done",
                    turns = turn - 1,
                    commands = totalCommands,
                    timings = snapshotTimings(),
                    verifiedP = outcome.earlyDoneP
                )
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
                    timings = snapshotTimings()
                )
                break
            }

            if (outcome.error != null) {
                finalResult = RunResult(
                    status = RunStatus.ERROR,
                    turns = turn,
                    commands = totalCommands,
                    timings = snapshotTimings(),
                    error = outcome.error
                )
                break
            }

            if (outcome.stuckError != null) {
                finalResult = RunResult(
                    status = RunStatus.STUCK,
                    turns = turn,
                    commands = totalCommands,
                    timings = snapshotTimings(),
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
                        timings = snapshotTimings(),
                        verifiedP = verifiedP
                    )
                    break
                } else if (turn >= config.maxTurns) {
                    finalResult = RunResult(
                        status = RunStatus.UNVERIFIED,
                        summary = outcome.doneSummary,
                        turns = turn,
                        commands = totalCommands,
                        timings = snapshotTimings(),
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
                    timings = snapshotTimings()
                )
                break
            }

            if (turn >= config.maxTurns) {
                finalResult = RunResult(
                    status = RunStatus.MAX_TURNS,
                    turns = turn,
                    commands = totalCommands,
                    timings = snapshotTimings()
                )
            }
        }

        if (finalResult.status == RunStatus.DONE) {
            val steps = synchronized(confirmedActions) { confirmedActions.toList() }
            runCatching {
                memoryStore?.recordTrajectory(task, lastObservedPackage, finalResult.summary, steps)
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

    private fun snapshotTimings(): List<ActionTiming> =
        synchronized(allTimings) { allTimings.toList() }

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
        onStep?.invoke(turn, "Thinking...")
        val frame = frameRing.newest() ?: fallbackFrame
        val changes0 = frameRing.changes
        val table = elementTableProvider()
        table?.primaryPackage()?.takeIf { it.isNotBlank() }?.let { lastObservedPackage = it }
        val treeHashBefore = table?.stateHash()
        val attachVision = when (config.perceptionMode) {
            PerceptionMode.VISION_ALWAYS -> true
            PerceptionMode.ACCESSIBILITY_ONLY -> false
            PerceptionMode.AUTO -> forceVisionNextTurn || table == null || table.needsVisionFallback()
        }
        forceVisionNextTurn = false
        val mapping = Mapping(frame.width, frame.height, frame.display)

        val feedbackSnapshot = synchronized(feedback) { feedback.toList() }
        val historySnapshot = synchronized(history) { history.toList() }

        val fgContext = foregroundContextProvider()
        val isTerminalApp = PromptBuilder.isTerminalContext(table?.primaryPackage().orEmpty(), fgContext)

        val systemPrompt = PromptBuilder.systemPrompt(
            mode = config.mode,
            hasElements = table != null && table.ids.isNotEmpty(),
            width = frame.width,
            height = frame.height,
            norm1000 = norm1000,
            language = language,
            rolePersona = rolePersona,
            isTerminalApp = isTerminalApp
        )
        val userContext = PromptBuilder.buildContext(
            task = task,
            elementsText = table?.toPromptLines(mapping, norm1000 = norm1000)?.joinToString("\n"),
            foregroundContext = fgContext,
            memoryHints = recalledMemoryHints,
            feedback = feedbackSnapshot,
            history = historySnapshot,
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
            validElementIds = table?.ids ?: emptySet(),
            norm1000 = norm1000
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
        var streamError: String? = null

        val lastDispatchT = AtomicReference<Double?>(null)
        val replanned = AtomicBoolean(false)
        val turnActions = mutableListOf<String>()
        val turnSafeActions = mutableListOf<String>()
        val repeatBlocked = mutableListOf<String>()

        var streamJob: Job? = null

        val killJob = launch {
            killSwitch.stoppedFlow.first { it }
            streamJob?.cancel()
        }

        val replanJob = if (decider != null && config.mode != ExecutionMode.DRY_RUN && config.mode != ExecutionMode.GUIDE) {
            launch {
                watchReplan(
                    task = task,
                    requestT = requestT,
                    lastDispatchProvider = { lastDispatchT.get() },
                    onReplan = {
                        replanned.set(true)
                        feedback.add("The screen changed unexpectedly; re-plan from the new screenshot.")
                        streamJob?.cancel()
                    }
                )
            }
        } else {
            null
        }

        val dispatchJob = launch {
            holdGate?.await()
            for (queued in channel) {
                if (killSwitch.stopped || replanned.get()) break
                val cmd = queued.command
                val timing = queued.timing

                if (config.mode == ExecutionMode.GUIDE && !cmd.isGuideSafe) {
                    val elPassword = (cmd as? Command.ElType)?.let { table?.get(it.id)?.isPassword } ?: false
                    val safeCmd = TelemetryLogger.redactCommand(cmd, elPassword)
                    feedback.add("Refused $safeCmd: Guide mode never operates the device.")
                    refusedTurn = true
                    telemetry?.logEvent("guide_refused", "command" to safeCmd)
                    continue
                }

                val snap = when (cmd) {
                    is Command.ElPress -> table?.get(cmd.id)
                    is Command.ElLongPress -> table?.get(cmd.id)
                    is Command.ElScroll -> table?.get(cmd.id)
                    is Command.ElType -> table?.get(cmd.id)
                    is Command.ElPaste -> table?.get(cmd.id)
                    is Command.ElFocus -> table?.get(cmd.id)
                    else -> null
                }
                val targetLabel = snap?.label.orEmpty()
                val isPasswordField = snap?.isPassword ?: false
                val safeCmd = TelemetryLogger.redactCommand(cmd, isPasswordField)

                if (cmd.isMutating) {
                    val actionKey = cmd.raw.trim()
                    val idx = turnActions.size
                    turnActions.add(actionKey)
                    turnSafeActions.add(
                        if (cmd is Command.Type || cmd is Command.ElType) "type [redacted]"
                        else TelemetryLogger.redactSecrets(actionKey)
                    )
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

                val targetPackage = snap?.packageName ?: table?.primaryPackage().orEmpty()
                var verdict = safetyGate.assess(cmd, targetLabel, isPasswordField, targetPackage)
                if (verdict.action == VerdictAction.ALLOW &&
                    cmd.isMutating &&
                    !verdict.fastPath &&
                    decider != null
                ) {
                    val riskScore = decider.risk(safeCmd)
                    if (riskScore >= 3.0 && config.confirmations) {
                        verdict = Verdict(VerdictAction.CONFIRM, "decider risk=$riskScore")
                    }
                }

                when (verdict.action) {
                    VerdictAction.DENY -> {
                        feedback.add("Refused $safeCmd: ${verdict.reason}")
                        refusedTurn = true
                        telemetry?.logEvent("safety_deny", "command" to safeCmd, "reason" to verdict.reason)
                        continue
                    }
                    VerdictAction.CONFIRM -> {
                        val approved = confirmAction(cmd, verdict)
                        if (!approved) {
                            feedback.add("User declined $safeCmd: ${verdict.reason}")
                            refusedTurn = true
                            telemetry?.logEvent("confirm_declined", "command" to safeCmd, "reason" to verdict.reason)
                            continue
                        }
                    }
                    VerdictAction.ALLOW -> Unit
                }

                val dispatchedAt = clock.now()
                timing.dispatchedT = dispatchedAt
                lastDispatchT.set(dispatchedAt)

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

                val doneAt = clock.now()
                timing.appResponseT = doneAt
                timing.feedbackT = doneAt
                val safeTiming = timing.copy(command = safeCmd)
                allTimings.add(safeTiming)
                cmdCount++

                onStep?.invoke(turn, "$safeCmd -> ${execResult.via}")
                onActionExecuted?.invoke(cmd, execResult, table, mapping)

                telemetry?.logActionTiming(
                    timing = safeTiming,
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
                val framesForTurn = if (attachVision) listOf(frame) else emptyList()
                provider.stream(systemPrompt, userContext, framesForTurn).collect { chunk ->
                    if (killSwitch.stopped || replanned.get()) {
                        throw CancellationException("turn interrupted")
                    }
                    val now = clock.now()
                    if (headersT == null) {
                        headersT = now
                        lineStartT = now
                    }
                    val results = parser.feed(chunk)
                    for (res in results) {
                        if (killSwitch.stopped || replanned.get()) {
                            throw CancellationException("turn interrupted")
                        }
                        if (res is ParseResult.Parsed) {
                            val cmd = if (norm1000) rescaleNorm1000(res.command, frame.width, frame.height) else res.command
                            val elPassword = (cmd as? Command.ElType)?.let { table?.get(it.id)?.isPassword } ?: false
                            val lineDoneT = clock.now()
                            val timing = ActionTiming(
                                turn = turn,
                                index = index++,
                                command = TelemetryLogger.redactCommand(cmd, elPassword),
                                frameT = frame.timestampS,
                                requestT = requestT,
                                headersT = headersT,
                                lineStartT = lineStartT,
                                lineDoneT = lineDoneT
                            )
                            channel.send(QueuedCommand(cmd, timing))
                            lineStartT = clock.now()
                        } else if (res is ParseResult.Rejected) {
                            feedback.add("Invalid command '${res.raw}': ${res.reason}")
                        }
                    }
                }
                if (!killSwitch.stopped && !replanned.get()) {
                    for (res in parser.finish()) {
                        if (killSwitch.stopped || replanned.get()) {
                            throw CancellationException("turn interrupted")
                        }
                        if (res is ParseResult.Parsed) {
                            val cmd = if (norm1000) rescaleNorm1000(res.command, frame.width, frame.height) else res.command
                            val elPassword = (cmd as? Command.ElType)?.let { table?.get(it.id)?.isPassword } ?: false
                            val lineDoneT = clock.now()
                            val timing = ActionTiming(
                                turn = turn,
                                index = index++,
                                command = TelemetryLogger.redactCommand(cmd, elPassword),
                                frameT = frame.timestampS,
                                requestT = requestT,
                                headersT = headersT ?: requestT,
                                lineStartT = lineStartT ?: requestT,
                                lineDoneT = lineDoneT
                            )
                            channel.send(QueuedCommand(cmd, timing))
                        } else if (res is ParseResult.Rejected) {
                            feedback.add("Invalid command '${res.raw}': ${res.reason}")
                        }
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

        if (killSwitch.stopped || replanned.get()) {
            streamJob?.cancel()
        }

        streamJob?.join()
        dispatchJob.join()
        replanJob?.cancelAndJoin()
        killJob.cancelAndJoin()

        val treeHashAfter = elementTableProvider()?.stateHash()
        val stuckError = afterRepeat(changes0, treeHashBefore, treeHashAfter, turnActions, turnSafeActions, repeatBlocked)
        val askedOnly = lastSayText != null && !turnMutated && doneSummary == null && !sawWait

        TurnOutcome(
            commands = cmdCount,
            mutated = turnMutated,
            refused = refusedTurn,
            doneSummary = doneSummary,
            askedText = if (askedOnly) lastSayText else null,
            stuckError = stuckError,
            replanned = replanned.get(),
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
            val plan = synchronized(confirmedActions) {
                confirmedActions.takeLast(6).joinToString("; ")
            }.ifEmpty { task }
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
        treeHashBefore: String?,
        treeHashAfter: String?,
        acts: List<String>,
        safeActs: List<String>,
        repeatBlocked: List<String>
    ): String? {
        if (acts.isEmpty()) {
            prevTreeHash = treeHashAfter
            return null
        }
        val treeChanged = treeHashBefore != null && treeHashAfter != null && treeHashBefore != treeHashAfter
        val moved = treeChanged || (frameRing.changes > changes0)
        if (!moved) {
            unchangedStreak++
        } else {
            unchangedStreak = 0
        }
        if (acts == prevActions && !moved) {
            repeatStreak++
        } else {
            repeatStreak = 0
        }
        prevActions = acts.toList()
        prevTreeHash = treeHashAfter
        if (repeatBlocked.size == acts.size) {
            return ("skipped a third attempt at the same actions: " + repeatBlocked.joinToString("; ")).take(300)
        }
        if (unchangedStreak >= 4) {
            return "Screen state did not change for 4 consecutive turns (likely reached the end of the list or target unresponsive)."
        }
        if (repeatStreak == 1) {
            forceVisionNextTurn = true
            feedback.add(
                "Screen state did not change after repeating: ${safeActs.joinToString("; ")}. " +
                    "Switch strategy (e.g. scroll, press back, or use Vision coordinates) or say what is blocking you. " +
                    "The same actions again will be skipped."
            )
        } else if (unchangedStreak == 2) {
            forceVisionNextTurn = true
            feedback.add(
                "The screen did not move for 2 turns. If you are scrolling, you have reached the end of the list — stop scrolling and finish with done \"summary\"."
            )
        }
        return null
    }

    private fun rescaleNorm1000(cmd: Command, width: Int, height: Int): Command {
        fun sx(v: Int): Int = (v.coerceIn(0, 1000) * width / 1000.0)
            .roundToInt()
            .coerceIn(0, (width - 1).coerceAtLeast(0))

        fun sy(v: Int): Int = (v.coerceIn(0, 1000) * height / 1000.0)
            .roundToInt()
            .coerceIn(0, (height - 1).coerceAtLeast(0))

        return when (cmd) {
            is Command.Click -> cmd.copy(x = sx(cmd.x), y = sy(cmd.y))
            is Command.LongClick -> cmd.copy(x = sx(cmd.x), y = sy(cmd.y))
            is Command.Drag -> cmd.copy(x1 = sx(cmd.x1), y1 = sy(cmd.y1), x2 = sx(cmd.x2), y2 = sy(cmd.y2))
            is Command.Scroll -> cmd.copy(x = sx(cmd.x), y = sy(cmd.y))
            is Command.Point -> cmd.copy(x = sx(cmd.x), y = sy(cmd.y))
            else -> cmd
        }
    }
}
