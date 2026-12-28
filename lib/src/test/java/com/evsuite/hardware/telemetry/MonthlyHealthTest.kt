package com.evsuite.hardware.telemetry

import java.io.File
import java.nio.file.Files
import java.time.YearMonth
import java.time.ZoneOffset
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MonthlyHealthTest {
    private val directory = Files.createTempDirectory("monthly-health").toFile()
    private val file = File(directory, MonthlyHealthStore.FILE_NAME)

    @After fun tearDown() {
        directory.deleteRecursively()
    }

    @Test fun `each month gets its own median`() {
        val months = StateOfHealthEstimator()
            .monthly(discharges("2026-01", 3, 60.0) + discharges("2026-03", 2, 57.0), ZoneOffset.UTC)

        assertEquals(listOf(YearMonth.of(2026, 1), YearMonth.of(2026, 3)), months.map { it.month })
        assertEquals(60.0, months[0].usableCapacityKwh, 0.1)
        assertEquals(57.0, months[1].usableCapacityKwh, 0.1)
        assertEquals(listOf(3, 2), months.map { it.windowCount })
        assertTrue(months.all { it.source == SohEnergySource.VEHICLE_COUNTERS && it.bandKwh > 0.0 })
    }

    @Test fun `a cold month measures nothing`() {
        val months = StateOfHealthEstimator()
            .monthly(discharges("2026-01", 3, 52.0, tempCelsius = -4f), ZoneOffset.UTC)

        assertEquals(emptyList<MonthlyHealth>(), months)
    }

    @Test fun `a month outlives the ledger that measured it`() {
        val january = discharges("2026-01", 3, 60.0)
        val february = discharges("2026-02", 3, 59.0)
        val store = MonthlyHealthStore(file)
        store.update(january + february, ZoneOffset.UTC)

        // The bounded ledger drops January, then most of February.
        val left = february.takeLast(2) + discharges("2026-03", 1, 58.0)
        val months = store.update(left, ZoneOffset.UTC)

        assertEquals(listOf(3, 3, 1), months.map { it.windowCount })
        assertEquals(60.0, months.first().usableCapacityKwh, 0.1)
        assertEquals(months, MonthlyHealthStore(file).read())
    }

    @Test fun `a month the ledger holds whole is measured again, never remembered`() {
        val store = MonthlyHealthStore(file)
        val january = discharges("2026-01", 1, 60.0)
        store.update(january + discharges("2026-02", 3, 59.0), ZoneOffset.UTC)

        val months = store.update(january + discharges("2026-02", 2, 58.0), ZoneOffset.UTC)

        assertEquals(2, months.last().windowCount)
        assertEquals(58.0, months.last().usableCapacityKwh, 0.1)
    }

    @Test fun `an empty ledger and an unreadable line lose no month`() {
        val store = MonthlyHealthStore(file)
        val months = store.update(discharges("2026-01", 3, 60.0), ZoneOffset.UTC)
        file.appendText("\n9|garbage")

        assertEquals(months, store.update(emptyList(), ZoneOffset.UTC))
    }

    /** [count] discharges of 60 points, one every other day, on the car's own counters. */
    private fun discharges(
        month: String,
        count: Int,
        capacityKwh: Double,
        tempCelsius: Float = 18f,
    ): List<BatteryLedgerEntry> = (0 until count).flatMap { index ->
        val start = YearMonth.parse(month).atDay(2 + index * 2).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        listOf(
            entry(start, 95f, 0f, tempCelsius),
            entry(start + 20 * HOUR, 35f, (capacityKwh * 0.6).toFloat(), tempCelsius),
        )
    }

    private fun entry(atMs: Long, soc: Float, consumed: Float, temp: Float) = BatteryLedgerEntry(
        atMs = atMs,
        socPercent = soc,
        outsideTempCelsius = temp,
        vehicleConsumedKwh = consumed,
        vehicleRegeneratedKwh = 0f,
    )

    private companion object {
        const val HOUR = 3_600_000L
    }
}
