package dev.freefall.mobile.agent

import dev.freefall.mobile.core.ActionTiming
import dev.freefall.mobile.core.Command
import dev.freefall.mobile.core.InstantCommands
import dev.freefall.mobile.core.LineParser
import dev.freefall.mobile.core.Mode
import dev.freefall.mobile.core.ParsedLine
import dev.freefall.mobile.core.Redact
import dev.freefall.mobile.core.SafetyGate
import dev.freefall.mobile.core.TargetInfo
import dev.freefall.mobile.core.Verdict
import dev.freefall.mobile.data.RunLog
import dev.freefall.mobile.provider.CancelToken
import dev.freefall.mobile.provider.ChatMessage
import dev.freefall.mobile.provider.ErrorKind
import dev.freefall.mobile.provider.LlmProvider
import dev.freefall.mobile.provider.ProviderException
import dev.freefall.mobile.provider.StreamListener
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * The agent: one task at a time (the Android port of Freefall's acting lock), a streaming plan -> gate ->
 * act loop, pause when the user touches the phone, and an emergency [stop] that works from anywhere.
 *
 * Flow per turn: observe (screenshot + element table) -> stream the planner's reply -> every complete line
 * is parsed, safety-gated and dispatched on a worker thread WHILE the model keeps writing -> settle -> repeat
 * until `done`, the turn limit, a refusal, a decline, a stop or an error.
 */
class AgentController(
    private val deviceProvider: () -> Device?,
    private val providerFactory: (onRetry: (Int, ProviderException, Long) -> Unit) -> LlmProvider,
    private val configProvider: () -> AgentConfig,
    private val logDir: File,
    private val nowNs: () -> Long = System::nanoTime,
) {
    private class StopException(val why: String) : RuntimeException(why)

    private val listeners = CopyOnWriteArrayList<AgentListener>()
    private val pauseLock = Object()
    private val startLock = Any()

    @Volatile
    private var thread: Thread? = null

    @Volatile
    private var stopped = false

    @Volatile
    private var stopReason = ""

    @Volatile
    private var paused = false

    @Volatile
    private var pausedThisTurn = false

    @Volatile
    private var currentCancel = CancelToken()

    @Volatile
    var status: AgentStatus = AgentStatus(AgentState.IDLE, "Ready")
        private set

    val feed = CopyOnWriteArrayList<String>()

    val isRunning: Boolean get() = thread?.isAlive == true
    val isPaused: Boolean get() = paused

    fun addListener(l: AgentListener) {
        listeners.add(l)
        l.onStatus(status)
    }

    fun removeListener(l: AgentListener) {
        listeners.remove(l)
    }

    private fun setStatus(state: AgentState, message: String, task: String = status.task, turn: Int = status.turn, mode: Mode = status.mode) {
        val s = AgentStatus(state, Redact.redact(message), task, turn, mode)
        status = s
        listeners.forEach { it.onStatus(s) }
    }

    private fun say(line: String) {
        val clean = Redact.redact(line)
        feed.add(clean)
        while (feed.size > 60) feed.removeAt(0)
        listeners.forEach { it.onFeed(clean) }
    }

    // ---------------------------------------------------------------------------------------- control

    fun start(task: String, source: String = "text"): StartResult {
        val text = task.trim()
        if (text.isEmpty()) return StartResult.Refused("Type or say what you want Freefall to do.")
        synchronized(startLock) {
            if (isRunning) return StartResult.Refused("Another Freefall task is already running. Stop it first.")
            val device = deviceProvider()
                ?: return StartResult.Refused("The Freefall accessibility service is not running. Enable it in Permissions.")
            val cfg = configProvider()
            stopped = false
            stopReason = ""
            paused = false
            pausedThisTurn = false
            currentCancel = CancelToken()
            feed.clear()
            val t = Thread({ runTask(text, source, device, cfg) }, "freefall-agent")
            thread = t
            setStatus(AgentState.THINKING, "Starting...", text, 0, cfg.mode)
            t.start()
            return StartResult.Started
        }
    }

    /** EMERGENCY STOP. Safe to call from any thread, any time, repeatedly. */
    fun stop(reason: String = "Stopped by you") {
        if (!isRunning) return
        stopped = true
        stopReason = reason
        currentCancel.cancel()
        deviceProvider()?.cancelConfirm()
        synchronized(pauseLock) {
            paused = false
            pauseLock.notifyAll()
        }
    }

    fun pause(reason: String = "Paused") {
        if (!isRunning || stopped || paused) return
        paused = true
        pausedThisTurn = true
        currentCancel.cancel()
        setStatus(AgentState.PAUSED, reason)
        say("Paused: $reason")
    }

    fun resume() {
        if (!paused) return
        synchronized(pauseLock) {
            paused = false
            pauseLock.notifyAll()
        }
    }

    /** The user touched the phone while the agent was working: pause so the two never fight. */
    fun onUserInput() {
        val s = status.state
        if (isRunning && (s == AgentState.THINKING || s == AgentState.ACTING)) {
            pause("You touched the screen")
        }
    }

    private fun checkStop() {
        if (stopped) throw StopException(stopReason.ifBlank { "Stopped" })
    }

    private fun awaitResume() {
        synchronized(pauseLock) {
            while (paused && !stopped) pauseLock.wait(200)
        }
        checkStop()
    }

    private fun sleepChecked(ms: Long) {
        var left = ms
        while (left > 0) {
            checkStop()
            val step = minOf(left, 50L)
            Thread.sleep(step)
            left -= step
        }
    }

    // ------------------------------------------------------------------------------------------- run

    private class TurnState(val n: Int, val obs: Observation) {
        var requestNs: Long? = null
        var headersNs: Long? = null
        var mutating = 0
        var executed = 0
        var finished = false
        var aborted = false
        var sawSay = false
        var summary = ""
        var index = 0
    }

    private class Pending(val timing: ActionTiming, val fields: Map<String, Any?>, val lineMs: Double?)

    private fun runTask(task: String, source: String, device: Device, cfg: AgentConfig) {
        val log = RunLog(logDir, nowNs = nowNs)
        log.event("session_start", mapOf("task" to task, "mode" to cfg.mode.name, "model" to cfg.model, "source" to source, "vision" to cfg.vision))
        var outcome = "done"
        var detail = ""
        val pending = ArrayList<Pending>()
        val notes = ArrayList<String>()
        val results = ArrayList<String>()
        val dispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "freefall-dispatch") }
        try {
            val gate = SafetyGate(cfg.confirmations)
            val (sw, sh) = device.screenSize()
            val instant = InstantCommands.match(task, sw, sh)
            if (instant != null) {
                setStatus(AgentState.ACTING, "Instant command (no model call)", mode = cfg.mode)
                log.event("instant", mapOf("lines" to instant.joinToString(" | ")))
                val obs = Observation.blank(sw, sh, nowNs())
                val ts = TurnState(0, obs)
                val parser = LineParser(sw to sh)
                val lines = instant.flatMap { parser.feed(it + "\n") }
                for (l in lines) handleParsed(l, ts, cfg, device, gate, log, pending, notes, results, nowNs(), nowNs())
                detail = "Instant command"
                if (ts.aborted || ts.executed == 0) {
                    outcome = "error"
                    detail = synchronized(results) { results.lastOrNull() } ?: "Instant command did not run"
                }
            } else {
                val r = planLoop(task, cfg, device, gate, log, pending, notes, results, dispatcher)
                outcome = r.first
                detail = r.second
            }
        } catch (e: StopException) {
            outcome = "stopped"
            detail = e.why
        } catch (e: ProviderException) {
            if (stopped) {
                outcome = "stopped"
                detail = stopReason
            } else {
                outcome = "error"
                detail = e.userMessage()
            }
        } catch (e: Throwable) {
            outcome = "error"
            detail = "Unexpected error: " + (e.message ?: e.javaClass.simpleName)
        } finally {
            dispatcher.shutdownNow()
            flush(pending, null, log)
            log.event("session_end", mapOf("outcome" to outcome, "detail" to detail))
            log.close()
            deviceProvider()?.cancelConfirm()
            val finalState = when (outcome) {
                "done" -> AgentState.DONE
                "stopped" -> AgentState.STOPPED
                else -> AgentState.ERROR
            }
            val msg = when (outcome) {
                "done" -> detail.ifBlank { "Done" }
                "stopped" -> detail.ifBlank { "Stopped" }
                else -> detail
            }
            say(if (outcome == "error") "Error: $msg" else msg)
            setStatus(finalState, msg)
            thread = null
        }
    }

    private fun planLoop(
        task: String,
        cfg: AgentConfig,
        device: Device,
        gate: SafetyGate,
        log: RunLog,
        pending: MutableList<Pending>,
        notes: MutableList<String>,
        results: MutableList<String>,
        dispatcher: ExecutorService,
    ): Pair<String, String> {
        val provider = providerFactory { attempt, e, delay ->
            log.event("retry", mapOf("attempt" to attempt, "kind" to e.kind.name, "delay_ms" to delay, "error" to (e.message ?: "")))
        }
        val maxTurns = when (cfg.mode) {
            Mode.DRY_RUN -> 1
            Mode.GUIDE -> minOf(6, cfg.maxTurns)
            Mode.LIVE -> cfg.maxTurns
        }
        var turn = 0
        var emptyTurns = 0
        var replans = 0
        var refusals = 0
        while (turn < maxTurns) {
            checkStop()
            awaitResume()
            pausedThisTurn = false
            turn++
            setStatus(AgentState.THINKING, "Looking at the screen", turn = turn)
            val obs = device.observe(cfg.vision)
                ?: throw ProviderException(ErrorKind.CONFIG, "Could not read the screen. Is the Freefall accessibility service still enabled?")
            checkStop()
            val dataUrl = obs.jpeg?.let { "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(it) }
            val withImage = cfg.vision && dataUrl != null
            val ts = TurnState(turn, obs)
            val parser = LineParser(obs.shotWidth to obs.shotHeight, obs.elements.map { it.id }.toSet())
            val messages = listOf(
                ChatMessage("system", Prompt.system(cfg.mode)),
                Prompt.turn(task, turn, maxTurns, obs, withImage, notes, results, dataUrl),
            )
            log.event("turn", mapOf("turn" to turn, "elements" to obs.elements.size, "shot" to "${obs.shotWidth}x${obs.shotHeight}", "image" to withImage, "jpeg_bytes" to (obs.jpeg?.size ?: 0), "note" to obs.note))

            val cancel = CancelToken()
            currentCancel = cancel
            if (stopped || paused) cancel.cancel()
            val futures = ArrayList<Future<*>>()
            var atLineStart = true
            var lineStartNs = 0L
            val listener = object : StreamListener {
                override fun onRequestSent() {
                    ts.requestNs = nowNs()
                    flush(pending, ts.requestNs, log)
                    setStatus(AgentState.THINKING, "Waiting for the model", turn = turn)
                }

                override fun onHeaders() {
                    ts.headersNs = nowNs()
                }

                override fun onDelta(text: String) {
                    val now = nowNs()
                    if (atLineStart && text.isNotBlank()) {
                        lineStartNs = now
                        atLineStart = false
                    }
                    val parsed = parser.feed(text)
                    if (text.endsWith("\n")) atLineStart = true
                    val started = lineStartNs
                    for (p in parsed) {
                        val done = nowNs()
                        futures += dispatcher.submit(Runnable { handleParsed(p, ts, cfg, device, gate, log, pending, notes, results, started, done) })
                    }
                    if (parsed.isNotEmpty()) lineStartNs = now
                }
            }
            var cancelledByUs = false
            try {
                provider.streamChat(cfg.model, messages, cfg.maxTokens, listener, cancel)
            } catch (e: ProviderException) {
                if (e.kind != ErrorKind.CANCELLED) {
                    waitAll(futures)
                    throw e
                }
                cancelledByUs = true
            }
            if (!cancelledByUs) {
                for (p in parser.finish()) {
                    val now = nowNs()
                    futures += dispatcher.submit(Runnable { handleParsed(p, ts, cfg, device, gate, log, pending, notes, results, now, now) })
                }
            }
            waitAll(futures)
            checkStop()
            if (pausedThisTurn || paused) {
                // The user touched the phone: the plan is stale. Wait, then replan this turn from a fresh screen.
                results += "turn $turn was interrupted by the user touching the screen; screen may have changed"
                awaitResume()
                if (++replans > 5) return "stopped" to "Paused too many times; stopping"
                turn--
                continue
            }
            if (ts.finished) return "done" to ts.summary.ifBlank { "Done" }
            if (ts.aborted) {
                refusals++
                if (refusals >= 3) return "error" to "Stopped: the safety gate refused several commands in a row"
            }
            if (ts.executed == 0 && !ts.sawSay && !ts.aborted) {
                emptyTurns++
                results += "turn $turn: no usable commands were produced (write command lines only)"
                if (emptyTurns >= 2) return "error" to "The model did not produce any usable commands. Try a different model."
            } else {
                emptyTurns = 0
            }
            if (cfg.mode == Mode.DRY_RUN) return "done" to "Dry-run complete: planned ${ts.executed} step(s), nothing was touched"
            setStatus(AgentState.ACTING, "Waiting for the screen to settle", turn = turn)
            device.awaitSettle(400, 3_000)
        }
        return "error" to "Reached the turn limit ($maxTurns) before the task finished"
    }

    private fun waitAll(futures: List<Future<*>>) {
        for (f in futures) {
            try {
                f.get()
            } catch (e: ExecutionException) {
                val c = e.cause
                if (c is StopException) throw c
                throw (c ?: e)
            }
        }
    }

    private fun flush(pending: MutableList<Pending>, feedbackNs: Long?, log: RunLog) {
        synchronized(pending) {
            for (p in pending) {
                if (feedbackNs != null && p.timing.appResponseNs != null) p.timing.feedbackNs = feedbackNs
                val f = LinkedHashMap(p.fields)
                f["turn"] = p.timing.turn
                f["index"] = p.timing.index
                f["command"] = p.timing.command
                f["clocks"] = p.timing.clocks()
                f["line_ms"] = p.lineMs
                log.event("action", f)
            }
            pending.clear()
        }
    }

    // ----------------------------------------------------------------------------------- dispatching

    private fun resolveTarget(cmd: Command, obs: Observation): TargetInfo? = when (cmd) {
        is Command.ElPress -> obs.element(cmd.id)?.toTarget()
        is Command.ElType -> obs.element(cmd.id)?.toTarget()
        is Command.Tap -> obs.hit(obs.toScreenX(cmd.x), obs.toScreenY(cmd.y))?.toTarget()
        is Command.TypeText -> (obs.elements.firstOrNull { it.focused && it.editable }
            ?: obs.elements.singleOrNull { it.editable })?.toTarget()
        is Command.Press -> obs.elements.firstOrNull { it.focused }?.toTarget()
        is Command.PointEl -> obs.element(cmd.id)?.toTarget()
        else -> null
    }

    private fun handleParsed(
        p: ParsedLine,
        ts: TurnState,
        cfg: AgentConfig,
        device: Device,
        gate: SafetyGate,
        log: RunLog,
        pending: MutableList<Pending>,
        notes: MutableList<String>,
        results: MutableList<String>,
        lineStartNs: Long,
        lineDoneNs: Long,
    ) {
        checkStop()
        if (p is ParsedLine.Invalid) {
            log.event("invalid_line", mapOf("turn" to ts.n, "line" to p.raw.take(200), "reason" to p.reason))
            synchronized(results) { results += "invalid line \"${p.raw.take(60)}\": ${p.reason}" }
            return
        }
        p as ParsedLine.Ok
        val cmd = p.command
        if (ts.finished || ts.aborted || paused) return
        if (pausedThisTurn) return
        awaitResume()
        val timing = ActionTiming(ts.n, ts.index++, Describe.logForm(p.raw, cmd))
        timing.frameNs = ts.obs.capturedNs
        timing.requestNs = ts.requestNs
        timing.headersNs = ts.headersNs
        timing.lineStartNs = lineStartNs
        timing.lineDoneNs = lineDoneNs

        fun record(verdict: String, executed: Boolean, result: String) {
            val fields = mapOf("verdict" to verdict, "executed" to executed, "result" to result)
            synchronized(pending) { pending += Pending(timing, fields, timing.lineMs()) }
            synchronized(results) { results += "turn ${ts.n}: ${timing.command} -> $result" }
        }

        when (cmd) {
            is Command.Say -> {
                ts.sawSay = true
                device.say(cmd.text)
                say("Freefall: ${cmd.text}")
                timing.dispatchedNs = nowNs()
                record("allow", true, "said")
                return
            }
            is Command.Note -> {
                synchronized(notes) { notes += cmd.text }
                timing.dispatchedNs = nowNs()
                record("allow", true, "noted")
                return
            }
            is Command.Done -> {
                ts.finished = true
                ts.summary = cmd.summary
                timing.dispatchedNs = nowNs()
                record("allow", true, "done")
                return
            }
            is Command.Wait -> {
                sleepChecked(cmd.ms.toLong())
                timing.dispatchedNs = nowNs()
                record("allow", true, "waited ${cmd.ms} ms")
                ts.executed++
                return
            }
            else -> Unit
        }

        if (cmd.mutating && ++ts.mutating > dev.freefall.mobile.core.CommandLimits.MAX_COMMANDS_PER_TURN) {
            timing.dispatchedNs = nowNs()
            record("skipped", false, "skipped: more than ${dev.freefall.mobile.core.CommandLimits.MAX_COMMANDS_PER_TURN} actions in one turn")
            return
        }

        val target = resolveTarget(cmd, ts.obs)
        val desc = Describe.command(cmd, target)
        val verdict = gate.assess(cmd, target, cfg.mode)
        when (verdict) {
            is Verdict.Deny -> {
                ts.aborted = true
                timing.dispatchedNs = nowNs()
                say("Refused: $desc (${verdict.reason})")
                log.event("refusal", mapOf("turn" to ts.n, "command" to timing.command, "reason" to verdict.reason))
                record("deny", false, "REFUSED by safety gate: ${verdict.reason}")
                currentCancel.cancel()
                return
            }
            is Verdict.Confirm -> {
                if (cfg.mode != Mode.LIVE) {
                    say("Would ask first: $desc (${verdict.reason})")
                } else {
                    setStatus(AgentState.CONFIRMING, "Confirm: $desc")
                    say("Asking you: $desc - ${verdict.reason}")
                    val ok = device.confirm(verdict.reason, desc, 20_000)
                    checkStop()
                    if (!ok) {
                        ts.aborted = true
                        timing.dispatchedNs = nowNs()
                        log.event("declined", mapOf("turn" to ts.n, "command" to timing.command, "reason" to verdict.reason))
                        record("confirm-declined", false, "declined by user: ${verdict.reason}")
                        currentCancel.cancel()
                        throw StopException("You declined: $desc")
                    }
                    log.event("confirmed", mapOf("turn" to ts.n, "command" to timing.command))
                    setStatus(AgentState.ACTING, desc)
                }
            }
            Verdict.Allow -> Unit
        }
        val vlabel = if (verdict is Verdict.Confirm) "confirm" else "allow"
        setStatus(AgentState.ACTING, desc)
        device.showTarget(cmd, ts.obs, desc, cfg.mode != Mode.LIVE)

        if (cfg.mode == Mode.DRY_RUN || cmd is Command.PointAt || cmd is Command.PointEl) {
            sleepChecked(if (cfg.mode == Mode.DRY_RUN) 900 else 1500)
            timing.dispatchedNs = nowNs()
            val r = if (cfg.mode == Mode.DRY_RUN) "dry-run: would $desc" else "pointed at $desc"
            say(r)
            record(vlabel, false, r)
            ts.executed++
            return
        }

        checkStop()
        val res = device.execute(cmd, ts.obs)
        timing.dispatchedNs = nowNs()
        timing.appResponseNs = device.awaitUiChange(timing.dispatchedNs!!, if (cmd is Command.Open) 1_500 else 700)
        say(if (res.ok) "Did: $desc" else "Failed: $desc (${res.message})")
        record(vlabel, res.ok, res.message)
        ts.executed++
    }
}
