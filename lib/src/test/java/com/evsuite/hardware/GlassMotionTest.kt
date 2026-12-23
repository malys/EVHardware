package com.evsuite.hardware

import com.evsuite.hardware.GlassMotion.Move
import com.evsuite.hardware.GlassMotion.Plan
import com.evsuite.hardware.VsmGlass.Command
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CR-055: the schedule of a glass move, without a car.
 *
 * What matters is what reaches the wire and when — one window per slot, a refusal that
 * releases every window, a sensor that ends the driver's move — so the clock is fake and
 * every write is recorded with its time.
 */
class GlassMotionTest {

    private data class Write(val at: Long, val area: Int, val command: Int)

    private class Car(var allowedUntil: Long = Long.MAX_VALUE) {
        var now = 0L
        val writes = mutableListOf<Write>()
        var position: (Long) -> Int? = { null }

        fun run(moves: List<Move>, cancelled: () -> Boolean = { false }) = GlassMotion.run(
            moves = moves,
            openCommand = Command.DOWN,
            closeCommand = Command.UP,
            allowed = { now < allowedUntil },
            write = { area, command -> writes += Write(now, area, command); true },
            read = { position(now) },
            nowMs = { now },
            sleep = { now += it },
            cancelled = cancelled,
        )
    }

    private fun closeAll(ms: Long = 1_000L) = (0..3).map { Move(it, open = false, maxMs = ms) }

    @Test fun `plans follow the target and what is known`() {
        assertEquals(Plan.Full(false), GlassMotion.plan(0, 60, 4_000, 4_000))
        assertEquals(Plan.Full(true), GlassMotion.plan(100, null, 4_000, 4_000))
        assertEquals(Plan.None, GlassMotion.plan(25, 26, 4_000, 4_000))
        assertEquals(Plan.Part(true, 1_000), GlassMotion.plan(50, 25, 4_000, 4_000))
        assertEquals(Plan.Part(false, 1_500), GlassMotion.plan(25, 75, 4_000, 3_000))
        // Unknown position: closed first, so the part-way move starts from a known place.
        assertEquals(Plan.CloseThenOpen(1_000), GlassMotion.plan(25, null, 4_000, 4_000))
    }

    @Test fun `no two windows are ever written in the same slot`() {
        val car = Car()
        val out = car.run(closeAll())

        assertTrue(out.completed)
        assertEquals("one write per instant", car.writes.size, car.writes.map { it.at }.toSet().size)
        // Window k starts START_GAP_MS after window k - 1, then pulses every PULSE_MS.
        (0..3).forEach { k ->
            val mine = car.writes.filter { it.area == k && it.command == Command.UP }
            assertEquals(k * GlassMotion.START_GAP_MS, mine.first().at)
            mine.zipWithNext().forEach { (a, b) -> assertEquals(GlassMotion.PULSE_MS, b.at - a.at) }
        }
    }

    @Test fun `every window ends with STOP twice and never an auto command`() {
        val car = Car()
        car.run(closeAll())

        (0..3).forEach { k ->
            val mine = car.writes.filter { it.area == k }
            assertEquals(listOf(Command.STOP, Command.STOP), mine.takeLast(2).map { it.command })
        }
        assertTrue(car.writes.none { it.command == Command.AUTO_UP || it.command == Command.AUTO_DOWN })
    }

    @Test fun `the car moving off releases every window at once`() {
        val car = Car(allowedUntil = 600L)
        val out = car.run(closeAll(5_000L))

        assertTrue(out.refused)
        assertFalse(out.completed)
        assertTrue("nothing moves after the refusal",
            car.writes.none { it.at >= 600L && it.command != Command.STOP })
        (0..3).forEach { k ->
            assertEquals(Command.STOP, car.writes.last { it.area == k }.command)
        }
        // A window whose turn had not come is still released — and never started.
        assertTrue(car.writes.none { it.area == 3 && it.command == Command.UP })
    }

    @Test fun `a refusal before the first pulse sends nothing but STOP`() {
        val car = Car(allowedUntil = 0L)
        val out = car.run(closeAll())

        assertTrue(out.refused)
        assertTrue(car.writes.all { it.command == Command.STOP })
    }

    @Test fun `the driver's sensor ends the move before its time`() {
        val car = Car()
        // Opens 1 % every 40 ms: reads 99 % at 3 960 ms.
        car.position = { t -> (t / 40).toInt().coerceAtMost(100) }
        val out = car.run(listOf(Move(0, open = true, maxMs = 6_000L, sensorTarget = 99)))

        assertTrue(out.completed)
        val held = out.elapsedMs.getValue(0)
        assertTrue("stopped by the sensor, not the clock: $held", held in 3_960L..4_080L)
    }

    @Test fun `an unreadable sensor falls back to the time bound`() {
        val car = Car()
        val out = car.run(listOf(Move(0, open = true, maxMs = 1_200L, sensorTarget = 25)))

        assertTrue(out.completed)
        assertTrue(out.elapsedMs.getValue(0) in 1_200L..1_320L)
    }

    @Test fun `a cancelled move reports how long it was held`() {
        val car = Car()
        val out = car.run(listOf(Move(1, open = false, maxMs = 15_000L)), cancelled = { car.now >= 3_000L })

        assertTrue(out.cancelled)
        assertFalse(out.completed)
        assertEquals(3_000L, out.elapsedMs.getValue(1))
        assertEquals(Command.STOP, car.writes.last().command)
    }

    @Test fun `nothing to move writes nothing`() {
        val car = Car()
        assertTrue(car.run(emptyList()).completed)
        assertTrue(car.writes.isEmpty())
    }

    @Test fun `calibration values are parsed strictly and rounded`() {
        assertEquals(4_500L to 5_200L, GlassCalibration.parse("4500,5200"))
        assertNull(GlassCalibration.parse(null))
        assertNull(GlassCalibration.parse("4500"))
        assertNull(GlassCalibration.parse("900,5000"))
        assertNull(GlassCalibration.parse("4500,abc"))
        assertEquals(4_300L, GlassCalibration.rounded(4_260L))
        assertEquals(GlassCalibration.MIN_MS, GlassCalibration.rounded(200L))
        assertEquals(GlassCalibration.MAX_MS, GlassCalibration.rounded(60_000L))
    }
}
