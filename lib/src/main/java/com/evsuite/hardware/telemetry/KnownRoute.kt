package com.evsuite.hardware.telemetry

import com.evsuite.hardware.FirmwareInfo
import com.evsuite.hardware.telemetry.model.EnergyModel
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** Charge spent along a road, cumulative from its start; both lists share their indexes. */
data class SocCurve(val km: List<Double>, val percent: List<Double>) {
    init {
        require(km.size == percent.size && km.size >= 2) { "a curve needs two points" }
    }

    val totalKm: Double get() = km.last()
    val totalPercent: Double get() = percent.last()

    /** What had been spent at [atKm], straight between two points and clamped to the road. */
    fun at(atKm: Double): Double {
        val next = km.indexOfFirst { it >= atKm }
        if (next < 0) return percent.last()
        if (next == 0) return percent.first()
        val width = km[next] - km[next - 1]
        val share = if (width > 0.0) (atKm - km[next - 1]) / width else 1.0
        return percent[next - 1] + (percent[next] - percent[next - 1]) * share
    }

    /** The road as far as [atKm]. */
    fun upTo(atKm: Double): SocCurve {
        if (atKm >= totalKm) return this
        val before = km.indices.filter { km[it] < atKm }
        return SocCurve(before.map { km[it] } + atKm, before.map { percent[it] } + at(atKm))
    }

    /** The same road, its cost brought to [totalPercent]. */
    fun scaledTo(totalPercent: Double): SocCurve =
        if (this.totalPercent <= 0.0) this else copy(percent = percent.map { it * totalPercent / this.totalPercent })
}

/** The charge left at the end of a road whose cost is known where it is spent. */
object RouteForecast {

    data class Arrival(val percent: Double, val bandPercent: Double)

    /**
     * @param curves the road, once per time it is known; their mean is the answer.
     * @param measured whether the curves are past drives of this road rather than a model's idea
     *   of it. A drive running 10 % above a past one will likely stay there: same road, other
     *   wind, load or cold. Running under a *model* proves nothing about the road ahead: on
     *   2026-12-27 the flat first 52 km came 20 % under it and the last 150 km 15 % over.
     * @param drivenKm the drive so far, and [spentPercent] what it cost.
     */
    fun arrival(
        socPercent: Double,
        remainingKm: Double,
        curves: List<SocCurve>,
        measured: Boolean,
        drivenKm: Double,
        spentPercent: Double,
    ): Arrival? {
        if (curves.isEmpty() || !socPercent.isFinite() || !remainingKm.isFinite() || remainingKm < 0.0) return null
        val costs = curves.map { curve ->
            val at = (curve.totalKm - remainingKm).coerceAtLeast(0.0)
            val left = curve.totalKm - at
            // Longer than the road known: the few kilometres more cost what the others do.
            val ahead = if (left > 0.0) (curve.totalPercent - curve.at(at)) * remainingKm / left else 0.0
            ahead * pace(curve, at, drivenKm, spentPercent, measured)
        }
        val mean = costs.average()
        val spread = (costs.max() - costs.min()) / 2.0
        val band = max(spread, abs(mean) * if (measured) MEASURED_BAND else MODEL_BAND)
        return Arrival(socPercent - mean, band)
    }

    /** This drive against the curve over the road they share, pulled to 1 while little is spent. */
    private fun pace(curve: SocCurve, at: Double, drivenKm: Double, spentPercent: Double, measured: Boolean): Double {
        // Part of the drive was before the known road, or on another: its cost says nothing here.
        if (drivenKm <= 0.0 || drivenKm > at + KnownRoutes.MIN_SLACK_KM) return 1.0
        val behind = curve.at(at) - curve.at(at - drivenKm)
        val ratio = (spentPercent + SETTLE_PERCENT) / (behind + SETTLE_PERCENT)
        if (!ratio.isFinite()) return 1.0
        return ratio.coerceIn(if (measured) MIN_PACE else 1.0, MAX_PACE)
    }

    /** Charge spent before the drive's own pace weighs as much as the curve. */
    private const val SETTLE_PERCENT = 10.0
    private const val MIN_PACE = 0.7
    private const val MAX_PACE = 1.5

    /** Starting values, until repeated drives of one road say how much they differ. */
    private const val MEASURED_BAND = 0.08
    const val MODEL_BAND = 0.15
}

/** One point of a driven or planned road; places in hundredths of a degree, about a kilometre. */
data class RoutePoint(
    val km: Double,
    val spentPercent: Double,
    /** Mean over the stretch ending here. */
    val speedKmh: Double,
    val latE2: Int? = null,
    val lonE2: Int? = null,
) {
    val placed: Boolean get() = latE2 != null && lonE2 != null

    fun near(latE2: Int?, lonE2: Int?): Boolean =
        this.latE2 != null && this.lonE2 != null && latE2 != null && lonE2 != null &&
            abs(this.latE2 - latE2) <= KnownRoutes.NEAR_CELLS && abs(this.lonE2 - lonE2) <= KnownRoutes.NEAR_CELLS
}

/** A road this car drove, and what it cost where. */
data class KnownRoute(
    val startedAtMs: Long,
    val endedAtMs: Long,
    val meanOutsideTempCelsius: Double?,
    val points: List<RoutePoint>,
) {
    val totalKm: Double get() = points.last().km
    val totalPercent: Double get() = points.last().spentPercent
    val placed: Boolean get() = points.all { it.placed }

    /**
     * The cost of the road, moved from that day's temperature to today's by the driver's own fit
     * ([thermalPercentPer100KmPerDegree], 0 without one).
     */
    fun curve(outsideTempCelsius: Double?, thermalPercentPer100KmPerDegree: Double): SocCurve {
        val shift = if (outsideTempCelsius == null || meanOutsideTempCelsius == null) 0.0 else {
            thermalPercentPer100KmPerDegree / 100.0 *
                (abs(outsideTempCelsius - EnergyModel.COMFORT_TEMP_CELSIUS) -
                    abs(meanOutsideTempCelsius - EnergyModel.COMFORT_TEMP_CELSIUS))
        }
        return SocCurve(points.map { it.km }, points.map { it.spentPercent + shift * it.km })
    }

    /** The pace this drive held from [atKm] to its end. */
    internal fun meanSpeedAfter(atKm: Double): Double? {
        var hours = 0.0
        var driven = 0.0
        points.zipWithNext { a, b ->
            if (a.km >= atKm && b.speedKmh > 0.0) {
                driven += b.km - a.km
                hours += (b.km - a.km) / b.speedKmh
            }
        }
        return if (hours > 0.0) driven / hours else null
    }

    internal fun speedAt(km: Double): Double = (points.firstOrNull { it.km >= km } ?: points.last()).speedKmh
}

/**
 * Roads driven before, found again.
 *
 * A model prices a road from its speeds; the same road driven last season says what it costs with
 * its climbs, its wind and its traffic, where they are. The place recognises it. Drives recorded
 * before places were kept are recognised by their length and their speed along the way, which
 * needs [MIN_BLIND_KM] of driving, or a planned route to compare.
 */
object KnownRoutes {
    /** One point about every two kilometres: the length a tenth of a percent of gauge can price. */
    const val STEP_KM = 2.0

    /** Shorter, a drive is a few percent of charge and any rate prices it. */
    const val MIN_ROUTE_KM = 30.0

    /** A pause this short with no charge in it is part of the journey. */
    const val MAX_PAUSE_MS = 60 * 60_000L

    /** About two kilometres: the step between two points, and the cell's own rounding. */
    const val NEAR_CELLS = 2

    /** Past drives this close to today's temperature say more than the others, moved or not. */
    private const val LIKE_TODAY_CELSIUS = 10.0

    /** Two distances to the same place differ by the lanes taken, a detour, a station. */
    const val MIN_SLACK_KM = 3.0
    private const val SLACK_SHARE = 0.05

    const val MIN_BLIND_KM = 15.0

    /** Far enough back for the way the car came to show in kilometre cells. */
    const val WAY_KM = 10.0
    private const val MAX_SPEED_GAP_KMH = 15.0

    /** Under this share of the recorded distance the track has holes, and prices the wrong road. */
    private const val MIN_TRACKED_SHARE = 0.95
    private const val MAX_SAMPLE_GAP_MS = 120_000L
    private const val MILLIS_PER_HOUR = 3_600_000.0

    /** Consecutive drives with a pause and no charge between them, each group oldest first. */
    fun journeys(tripsNewestFirst: List<StoredTrip>): List<List<StoredTrip>> {
        val groups = ArrayList<MutableList<StoredTrip>>()
        for (trip in tripsNewestFirst.asReversed()) {
            val before = groups.lastOrNull()?.last()?.summary
            if (before != null && TripJoin.canJoin(before, trip.summary) &&
                trip.summary.startedAtMs - before.endedAtMs <= MAX_PAUSE_MS
            ) {
                groups.last() += trip
            } else {
                groups += mutableListOf(trip)
            }
        }
        return groups
    }

    /** One journey as a road, or null when a leg lost its track or its distance is not believed. */
    fun trace(
        journey: List<StoredTrip>,
        generation: FirmwareInfo.Gen = FirmwareInfo.getGeneration(),
    ): KnownRoute? {
        if (journey.isEmpty()) return null
        val recordedKm = journey.sumOf { it.summary.modellableDistanceKm(generation) ?: return null }
        val points = ArrayList<RoutePoint>()
        var startSoc: Double? = null
        var soc = 0.0
        var km = 0.0
        var stretchKm = 0.0
        var stretchHours = 0.0
        var temps = 0.0
        var tempCount = 0
        var latE2: Int? = null
        var lonE2: Int? = null
        fun mark() {
            val speed = if (stretchHours > 0.0) stretchKm / stretchHours else 0.0
            points += RoutePoint(km, (startSoc ?: soc) - soc, speed, latE2, lonE2)
            stretchKm = 0.0
            stretchHours = 0.0
        }
        for (trip in journey) {
            var previous: TripSample? = null
            for (sample in trip.samples ?: return null) {
                sample.latE2?.let { latE2 = it }
                sample.lonE2?.let { lonE2 = it }
                sample.outsideTempCelsius?.let { temps += it; tempCount++ }
                sample.socPercent?.toDouble()?.let { reading ->
                    soc = reading
                    if (startSoc == null) startSoc = reading
                }
                val from = previous
                previous = sample
                if (points.isEmpty()) {
                    // The first fix can come after the first metres; the road starts there.
                    if (startSoc != null) mark()
                    continue
                }
                val gapMs = sample.atMs - (from ?: continue).atMs
                if (from.speedKmh == null || sample.speedKmh == null || gapMs !in 1..MAX_SAMPLE_GAP_MS) continue
                val hours = gapMs / MILLIS_PER_HOUR
                val step = (from.speedKmh + sample.speedKmh) / 2.0 * hours
                km += step
                stretchKm += step
                stretchHours += hours
                if (stretchKm >= STEP_KM) mark()
            }
        }
        if (stretchKm > 0.0) mark()
        if (points.size < 2 || km < recordedKm * MIN_TRACKED_SHARE) return null
        // The recorder integrated the distance every second, the track holds one read in five.
        val scale = recordedKm / km
        // A receiver that found its first fix on the way: the start is where it was found.
        val first = points.firstOrNull { it.placed }
        return KnownRoute(
            startedAtMs = journey.first().summary.startedAtMs,
            endedAtMs = journey.last().summary.endedAtMs,
            meanOutsideTempCelsius = if (tempCount > 0) temps / tempCount else null,
            points = points.map {
                it.copy(
                    km = it.km * scale,
                    latE2 = it.latE2 ?: first?.latE2.takeIf { _ -> first != null && first.km <= MIN_SLACK_KM },
                    lonE2 = it.lonE2 ?: first?.lonE2.takeIf { _ -> first != null && first.km <= MIN_SLACK_KM },
                )
            },
        )
    }

    /**
     * The past drives that went from here to [remainingKm] further on, whichever way they began.
     * The guidance names no destination: the place, the way the car came, the distance left and
     * the pace it is expected at ([remainingHours]) are what tells one road from another.
     */
    fun ahead(
        routes: List<KnownRoute>,
        today: KnownRoute?,
        remainingKm: Double,
        remainingHours: Double?,
        latE2: Int?,
        lonE2: Int?,
    ): List<KnownRoute> {
        val slack = slackKm(remainingKm)
        val cameFrom = today?.points?.lastOrNull { it.placed && today.totalKm - it.km >= WAY_KM }
        return routes.filter { route ->
            val at = route.totalKm - remainingKm
            if (at < -slack) return@filter false
            if (remainingHours != null && remainingHours > 0.0) {
                val pastKmh = route.meanSpeedAfter(at)
                if (pastKmh != null && abs(pastKmh - remainingKm / remainingHours) > MAX_SPEED_GAP_KMH) return@filter false
            }
            if (route.placed && latE2 != null && lonE2 != null) {
                // The way back passes the same places: ten kilometres ago tells the direction.
                val before = cameFrom?.let { at - (today.totalKm - it.km) }?.takeIf { it >= 0.0 }
                route.passes(at, slack, latE2, lonE2) &&
                    (before == null || route.passes(before, slack, cameFrom.latE2, cameFrom.lonE2))
            } else {
                today != null && today.totalKm >= MIN_BLIND_KM && abs(today.totalKm - at) <= slack &&
                    speedGap(route, today.points) <= MAX_SPEED_GAP_KMH
            }
        }
    }

    private fun KnownRoute.passes(atKm: Double, slack: Double, latE2: Int?, lonE2: Int?): Boolean =
        points.any { abs(it.km - atKm) <= slack + STEP_KM && it.near(latE2, lonE2) }

    /** The past drives of a planned road, from its start to its end. */
    fun sameRoad(routes: List<KnownRoute>, plan: List<RoutePoint>): List<KnownRoute> {
        if (plan.size < 2) return emptyList()
        val first = plan.first()
        val last = plan.last()
        return routes.filter { route ->
            if (abs(route.totalKm - last.km) > slackKm(last.km)) return@filter false
            if (route.placed && first.placed && last.placed) {
                route.points.first().near(first.latE2, first.lonE2) && route.points.last().near(last.latE2, last.lonE2)
            } else {
                speedGap(route, plan) <= MAX_SPEED_GAP_KMH
            }
        }
    }

    /**
     * The drives made in weather like today's when there are any, else all of them. The same road
     * in July and in January are two costs: their mean is neither.
     */
    fun likeToday(routes: List<KnownRoute>, outsideTempCelsius: Double?): List<KnownRoute> =
        routes.filter {
            outsideTempCelsius != null && it.meanOutsideTempCelsius != null &&
                abs(it.meanOutsideTempCelsius - outsideTempCelsius) <= LIKE_TODAY_CELSIUS
        }.ifEmpty { routes }

    /** Mean distance between two speeds along the same kilometres, weighted by those kilometres. */
    private fun speedGap(route: KnownRoute, points: List<RoutePoint>): Double {
        var gap = 0.0
        points.zipWithNext { a, b -> gap += abs(b.speedKmh - route.speedAt((a.km + b.km) / 2.0)) * (b.km - a.km) }
        return gap / (points.last().km - points.first().km)
    }

    private fun slackKm(km: Double): Double = max(MIN_SLACK_KM, km * SLACK_SHARE)
}

/**
 * The roads worth remembering, apart from the trip history: that file keeps a track for a few
 * weeks, and a road driven twice a year has to outlive it.
 *
 * Plain text, one road a line, app-private and never exported. Not Gson: every store written with
 * it had to be named in the consumer's R8 rules, and each one forgotten lost its data on the car.
 */
class KnownRouteStore(private val target: File) {

    fun read(): List<KnownRoute> = synchronized(LOCK) {
        runCatching { target.readLines() }.getOrDefault(emptyList()).mapNotNull(::decode)
    }

    /** Adds the journeys of [tripsNewestFirst] long enough to matter. True when the file changed. */
    fun remember(
        tripsNewestFirst: List<StoredTrip>,
        generation: FirmwareInfo.Gen = FirmwareInfo.getGeneration(),
    ): Boolean = synchronized(LOCK) {
        val kept = read()
        val found = KnownRoutes.journeys(tripsNewestFirst)
            .mapNotNull { KnownRoutes.trace(it, generation) }
            .filter { it.totalKm >= KnownRoutes.MIN_ROUTE_KM && it.totalPercent > 0.0 }
            // Rounded as the file rounds, or every road would look changed.
            .mapNotNull { decode(encode(it)) }
            // The history forgets a journey's first drive before its last: keep the whole one.
            .filter { new -> kept.none { it.startedAtMs < new.startedAtMs && it.endedAtMs >= new.endedAtMs } }
        val all = (found + kept.filter { old -> found.none { old.startedAtMs in it.startedAtMs..it.endedAtMs } })
            .sortedByDescending { it.startedAtMs }
            .let { bounded(it, MAX_ROUTES) }
        all != kept && write(all)
    }

    /** Forgets the road a deleted trip was part of. */
    fun forget(startedAtMs: Long): Boolean = synchronized(LOCK) {
        val kept = read()
        val left = kept.filterNot { startedAtMs in it.startedAtMs..it.endedAtMs }
        left.size == kept.size || write(left)
    }

    fun clear(): Boolean = synchronized(LOCK) { !target.exists() || target.delete() }

    private fun write(routes: List<KnownRoute>): Boolean {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
        return try {
            FileOutputStream(temp).use { output ->
                output.write(routes.joinToString("\n", transform = ::encode).toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            temp.renameTo(target).also { if (!it) temp.delete() }
        } catch (_: Exception) {
            temp.delete()
            false
        }
    }

    private fun encode(route: KnownRoute): String {
        val head = listOf(
            VERSION, route.startedAtMs, route.endedAtMs,
            route.meanOutsideTempCelsius?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "",
        ).joinToString("|")
        return head + "|" + route.points.joinToString(";") {
            String.format(Locale.ROOT, "%.2f,%.2f,%.0f,", it.km, it.spentPercent, it.speedKmh) +
                "${it.latE2 ?: ""},${it.lonE2 ?: ""}"
        }
    }

    /** A line this build cannot read is a road forgotten, never a road guessed at. */
    private fun decode(line: String): KnownRoute? = runCatching {
        val parts = line.split('|')
        require(parts.size == 5 && parts[0] == VERSION)
        KnownRoute(
            startedAtMs = parts[1].toLong(),
            endedAtMs = parts[2].toLong(),
            meanOutsideTempCelsius = parts[3].takeIf { it.isNotEmpty() }?.toDouble(),
            points = parts[4].split(';').map { text ->
                val field = text.split(',')
                require(field.size == 5)
                RoutePoint(
                    field[0].toDouble(), field[1].toDouble(), field[2].toDouble(),
                    field[3].takeIf { it.isNotEmpty() }?.toInt(), field[4].takeIf { it.isNotEmpty() }?.toInt(),
                )
            }.also { require(it.size >= 2) },
        )
    }.getOrNull()

    companion object {
        const val FILE_NAME = "known-routes.txt"

        /** Years of long drives. About 600 KB when every one is 300 km. */
        const val MAX_ROUTES = 120

        /**
         * [newestFirst] without the oldest drives of whichever road is driven most: a commute long
         * enough to be kept must not push out the road driven once a season.
         */
        internal fun bounded(newestFirst: List<KnownRoute>, max: Int): List<KnownRoute> {
            val left = newestFirst.toMutableList()
            while (left.size > max) {
                left -= left.asReversed().maxBy { KnownRoutes.sameRoad(left, it.points).size }
            }
            return left
        }

        private const val VERSION = "1"
        private val LOCK = Any()
    }
}
