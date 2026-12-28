package com.evsuite.hardware.telemetry

import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale

/**
 * The pack's usable capacity as one local month of discharges measured it, from one source.
 *
 * A capacity and not a percentage: the figure it is a share of is the driver's setting, and a
 * correction there must move every past month with it. Months of two sources are two series, for
 * the reason [StateOfHealthEstimator] never pools them.
 */
data class MonthlyHealth(
    val month: YearMonth,
    val source: SohEnergySource,
    val usableCapacityKwh: Double,
    val bandKwh: Double,
    val windowCount: Int,
)

/**
 * The months the battery ledger no longer holds. The ledger is bounded by count and a car driven
 * daily fills it in about four months, while a pack takes years to show anything.
 *
 * Plain text, one month a line, for the reason [KnownRouteStore] gives.
 */
class MonthlyHealthStore(private val target: File) {

    fun read(): List<MonthlyHealth> = synchronized(LOCK) {
        runCatching { target.readLines() }.getOrDefault(emptyList()).mapNotNull(::decode)
    }

    /** Every month known once [entries], the whole ledger, has been measured. Oldest first. */
    fun update(entries: List<BatteryLedgerEntry>, zone: ZoneId): List<MonthlyHealth> = synchronized(LOCK) {
        val kept = read()
        val since = entries.minOfOrNull { it.atMs } ?: return@synchronized kept
        val oldest = YearMonth.from(Instant.ofEpochMilli(since).atZone(zone))
        // Rounded as the file rounds, or every month would look changed.
        val measured = StateOfHealthEstimator().monthly(entries, zone).mapNotNull { decode(encode(it)) }
        // The ledger speaks for every month it holds whole. It forgets its oldest month discharge
        // by discharge, so that one keeps whichever measurement saw more of it.
        val all = (measured + kept.filter { it.month <= oldest })
            .groupBy { it.month to it.source }
            .map { (_, both) -> both.maxBy { it.windowCount } }
            .sortedWith(compareBy({ it.month }, { it.source }))
        if (all != kept) write(all)
        all
    }

    private fun write(months: List<MonthlyHealth>): Boolean {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
        return try {
            FileOutputStream(temp).use { output ->
                output.write(months.joinToString("\n", transform = ::encode).toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            temp.renameTo(target).also { if (!it) temp.delete() }
        } catch (_: Exception) {
            temp.delete()
            false
        }
    }

    private fun encode(value: MonthlyHealth): String = String.format(
        Locale.ROOT, "%s|%s|%s|%.2f|%.2f|%d",
        VERSION, value.month, value.source.name, value.usableCapacityKwh, value.bandKwh, value.windowCount,
    )

    /** A line this build cannot read is a month forgotten, never a month guessed at. */
    private fun decode(line: String): MonthlyHealth? = runCatching {
        val parts = line.split('|')
        require(parts.size == 6 && parts[0] == VERSION)
        MonthlyHealth(
            month = YearMonth.parse(parts[1]),
            source = SohEnergySource.valueOf(parts[2]),
            usableCapacityKwh = parts[3].toDouble(),
            bandKwh = parts[4].toDouble(),
            windowCount = parts[5].toInt(),
        )
    }.getOrNull()

    companion object {
        const val FILE_NAME = "monthly-health.txt"
        private const val VERSION = "1"
        private val LOCK = Any()
    }
}
