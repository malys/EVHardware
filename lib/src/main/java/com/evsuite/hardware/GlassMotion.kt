package com.evsuite.hardware

import com.evsuite.hardware.saic.SaicVehicleControl
import com.evsuite.hardware.saic.SaicVehicleControl.Window
import kotlin.math.abs

/**
 * Moves the glass to a position, one window after the other (CR-055).
 *
 * The commands that move this glass are switches held down ([VsmGlass.Command.UP] and its
 * opening counterpart): the window travels while the command keeps arriving every
 * [PULSE_MS] and stops when it does not. Four rules sit on top of that, each from an
 * observed failure (behaviour reference: MG4Dash, see `tasks/CR-055-window-motion.md`):
 *
 *  - **Never the auto moves.** A STOP does not end an auto move on the driver's window, so a
 *    move this code starts is always one it can stop — when the car pulls away above all.
 *  - **One window at a time on the wire.** Four windows written in the same few
 *    milliseconds lose part of the burst: some windows close and the others never start.
 *    Window `k` starts [START_GAP_MS] after window `k - 1`, and its pulses fall on its own
 *    [SLOT_MS] slot of every [PULSE_MS], so no two windows are ever written in one slot.
 *  - **Only the driver's window has a position.** It is held until its read reaches the
 *    target; the other three go by time ([GlassCalibration]) and their position is the
 *    estimate this object kept from its own last move.
 *  - **STOP twice.** Every window gets STOP when its move ends, then once more in turn.
 *
 * The standstill gate is re-checked before every pulse. On refusal every window is
 * released with STOP where it is — not abandoned on the last command it received.
 */
object GlassMotion {

    const val PULSE_MS = VsmGlass.PULSE_MS

    /** One window's place in a pulse: four windows share a [PULSE_MS]. */
    const val SLOT_MS = PULSE_MS / 4

    /** Between two windows' starts: two pulses and one slot, so their slots differ. */
    const val START_GAP_MS = 2 * PULSE_MS + SLOT_MS

    /** The longest the driver's window is held for a full course; its sensor ends it sooner. */
    const val SENSOR_MAX_MS = 6_000L

    /** A gap this small is no move; below it is closed, above `100 -` it is open. */
    const val SNAP_PERCENT = 2

    /** The driver's window read at its stop: closed at or below, open at or above `100 -`. */
    const val END_PERCENT = 1

    // ── Planning ─────────────────────────────────────────────────────────────

    /** How one window reaches a target from where it is. */
    sealed class Plan {
        object None : Plan()
        /** The whole way. */
        data class Full(val open: Boolean) : Plan()
        /** Held [open] or closed for [ms]. */
        data class Part(val open: Boolean, val ms: Long) : Plan()
        /** Position unknown: closed fully first, then opened for [ms]. */
        data class CloseThenOpen(val ms: Long) : Plan()
    }

    /**
     * [target] and [from] in percent (0 closed, 100 open; [from] null when unknown), with the
     * window's real travel each way in ms.
     */
    fun plan(target: Int, from: Int?, openMs: Long, closeMs: Long): Plan = when {
        target <= SNAP_PERCENT -> Plan.Full(open = false)
        target >= 100 - SNAP_PERCENT -> Plan.Full(open = true)
        from == null -> Plan.CloseThenOpen(target * openMs / 100)
        abs(target - from) <= SNAP_PERCENT -> Plan.None
        target > from -> Plan.Part(open = true, ms = (target - from) * openMs / 100)
        else -> Plan.Part(open = false, ms = (from - target) * closeMs / 100)
    }

    // ── Running ──────────────────────────────────────────────────────────────

    /** One window held [open] or closed for at most [maxMs]; [sensorTarget] ends it sooner. */
    data class Move(val area: Int, val open: Boolean, val maxMs: Long, val sensorTarget: Int? = null)

    data class Outcome(
        /** The gate refused before a pulse: the car moved or its speed went unreadable. */
        val refused: Boolean,
        /** [run]'s `cancelled` said stop. */
        val cancelled: Boolean,
        /** A write threw or the service was gone. */
        val failed: Boolean,
        /** How long each started window was held, by area. */
        val elapsedMs: Map<Int, Long>,
    ) {
        val completed: Boolean get() = !refused && !cancelled && !failed
    }

    /**
     * Runs [moves] to their end. Blocking — off the main thread. Every dependency is a
     * parameter: the schedule and the refusals are what is worth testing, not the binder.
     */
    internal fun run(
        moves: List<Move>,
        openCommand: Int,
        closeCommand: Int,
        allowed: () -> Boolean,
        write: (area: Int, command: Int) -> Boolean,
        read: (area: Int) -> Int?,
        nowMs: () -> Long,
        sleep: (Long) -> Unit,
        cancelled: () -> Boolean = { false },
    ): Outcome {
        require(moves.size <= 4 && moves.map { it.area }.toSet().size == moves.size)
        val elapsed = HashMap<Int, Long>()
        if (moves.isEmpty()) return Outcome(false, false, false, elapsed)

        val n = moves.size
        val started = LongArray(n) { -1L }
        val done = BooleanArray(n)
        var refused = false
        var stopped = false
        var failed = false
        val t0 = nowMs()
        var tick = 0L

        loop@ while (!done.all { it }) {
            // Slot k of a pulse belongs to window k; window k starts on tick 9k, and 9k ≡ k mod 4.
            val k = (tick % 4).toInt()
            if (k < n && !done[k] && tick * SLOT_MS >= k * START_GAP_MS) {
                if (!allowed()) { refused = true; break@loop }
                if (cancelled()) { stopped = true; break@loop }
                val m = moves[k]
                val now = nowMs()
                if (started[k] < 0) started[k] = now
                val held = now - started[k]
                val target = m.sensorTarget
                val pos = if (target != null) read(m.area) else null
                val reached = target != null && pos != null &&
                    (if (m.open) pos >= target else pos <= target)
                if (held >= m.maxMs || reached) {
                    write(m.area, VsmGlass.Command.STOP)
                    done[k] = true
                    elapsed[m.area] = held
                } else if (!write(m.area, if (m.open) openCommand else closeCommand)) {
                    failed = true
                }
            }
            tick++
            // Keep the rhythm: a late tick moves to the slot that is due now rather than
            // running the missed ones back to back, which would bunch two windows together.
            val now = nowMs()
            tick = maxOf(tick, (now - t0) / SLOT_MS)
            val wait = t0 + tick * SLOT_MS - now
            if (wait > 0) sleep(wait)
        }

        // Released where it is: every window not yet stopped gets STOP now…
        val end = nowMs()
        moves.forEachIndexed { k, m ->
            if (!done[k]) {
                write(m.area, VsmGlass.Command.STOP)
                if (started[k] >= 0) elapsed[m.area] = end - started[k]
            }
        }
        // …then once more each, in turn, for a car that kept only part of a burst.
        moves.forEach { m ->
            sleep(SLOT_MS)
            write(m.area, VsmGlass.Command.STOP)
        }
        return Outcome(refused, stopped, failed, elapsed)
    }

    // ── The car ──────────────────────────────────────────────────────────────

    enum class Verdict { DONE, REFUSED, FAILED, NO_PROOF, NO_PATH }

    /**
     * What this object last moved each window to, in percent; null when unknown.
     *
     * ponytail: only this process's own moves are known — the driver's switch, the key fob
     * or a restart make it stale, and a partial target then lands off by that much. A move
     * to fully open or fully closed is always the whole course, so those stay exact.
     */
    private val estimates = arrayOfNulls<Int>(4)

    /**
     * Moves each window in [targets] to its position in percent (0 closed, 100 open).
     *
     * Refused without the commands [GlassEvidence] recorded on this car, and before the
     * first pulse when the car is not stopped. Serialized: a calibration and a rule never
     * write the glass at the same time.
     */
    @Synchronized
    fun moveTo(targets: Map<Window, Int>): Verdict {
        val proof = GlassEvidence.proof ?: return Verdict.NO_PROOF
        if (!SaicVehicleControl.isGlassWritable) return Verdict.NO_PATH
        if (!VehicleWriteGate.allow("glass move")) return Verdict.REFUSED

        val first = mutableListOf<Move>()
        val second = mutableListOf<Move>()
        val clamped = targets.mapValues { it.value.coerceIn(0, 100) }
        clamped.forEach { (w, target) ->
            val sensor = w == Window.DRIVER
            val from = (if (sensor) SaicVehicleControl.windowPercent(w) else null) ?: estimates[w.area]
            val openMs = GlassCalibration.travel(w, open = true)
            val closeMs = GlassCalibration.travel(w, open = false)
            fun full(open: Boolean) = Move(
                w.area, open,
                maxMs = if (sensor) maxOf(GlassCalibration.course(w, open), SENSOR_MAX_MS)
                else GlassCalibration.course(w, open),
                sensorTarget = if (!sensor) null else if (open) 100 - END_PERCENT else END_PERCENT,
            )
            // A partial move on the driver's window is ended by its sensor; the time is only
            // its bound, so an unreadable sensor still stops near the target, never at the end.
            fun part(open: Boolean, ms: Long) = Move(
                w.area, open,
                maxMs = if (sensor) ms + GlassCalibration.MARGIN_MS else ms,
                sensorTarget = if (sensor) target else null,
            )
            when (val p = plan(target, from, openMs, closeMs)) {
                Plan.None -> {}
                is Plan.Full -> first += full(p.open)
                is Plan.Part -> first += part(p.open, p.ms)
                is Plan.CloseThenOpen -> { first += full(false); second += part(true, p.ms) }
            }
        }

        var outcome = runOnCar(first, proof)
        if (outcome.completed && second.isNotEmpty()) outcome = runOnCar(second, proof)
        clamped.keys.forEach { estimates[it.area] = if (outcome.completed) clamped[it] else null }
        AppLogger.i(TAG, "move $clamped: $outcome")
        return when {
            outcome.refused -> { VehicleWriteGate.allow("glass move (during)"); Verdict.REFUSED }
            outcome.failed -> Verdict.FAILED
            else -> Verdict.DONE
        }
    }

    /**
     * Calibration: holds [window] open or closed until [cancelled] — the driver saying it
     * reached its stop — and answers how long that took, or null when the gate refused, the
     * window was never stopped by hand within [GlassCalibration.MAX_MS], or nothing is proven.
     */
    @Synchronized
    fun measure(window: Window, open: Boolean, cancelled: () -> Boolean): Long? {
        val proof = GlassEvidence.proof ?: return null
        if (!SaicVehicleControl.isGlassWritable) return null
        if (!VehicleWriteGate.allow("glass calibration")) return null
        val out = runOnCar(listOf(Move(window.area, open, GlassCalibration.MAX_MS)), proof, cancelled)
        // A tap can mean "at its stop" or "stop now": the position is not known either way.
        estimates[window.area] = null
        AppLogger.i(TAG, "measure ${window.name} ${if (open) "open" else "close"}: $out")
        return if (out.cancelled && !out.failed) out.elapsedMs[window.area] else null
    }

    private fun runOnCar(
        moves: List<Move>,
        proof: GlassEvidence.Proof,
        cancelled: () -> Boolean = { false },
    ): Outcome = run(
        moves = moves,
        openCommand = proof.openCommand,
        closeCommand = proof.closeCommand,
        allowed = { VehicleWriteGate.decideNow() == VehicleWriteGate.Decision.ALLOWED },
        write = { area, command -> SaicVehicleControl.writeWindow(Window.entries[area], command) },
        read = { area -> SaicVehicleControl.windowPercent(Window.entries[area]) },
        nowMs = System::currentTimeMillis,
        sleep = { Thread.sleep(it) },
        cancelled = cancelled,
    )

    private const val TAG = "EV_GLASS"
}
