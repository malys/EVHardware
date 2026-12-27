package com.evsuite.hardware.telemetry.model

import com.evsuite.hardware.FirmwareInfo
import com.evsuite.hardware.VehicleSpeedEvidence
import com.evsuite.hardware.telemetry.Provenanced
import com.evsuite.hardware.telemetry.StoredTrip
import com.evsuite.hardware.telemetry.TripSample
import com.evsuite.hardware.telemetry.UnavailableReason
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Driver-specific consumption in **percent of charge per 100 km**.
 *
 * [EnergyModel] answers the same question in kWh and cannot be trained on a car that does not
 * publish battery power — which is this car. `CarPropertyEvidence` records the evidence and
 * the conclusion: SWI68 publishes no battery power, so the kWh fit can never train, and an
 * arrival forecast here has to come from state of charge instead.
 *
 * **The unit is the point.** Converting a state of charge into kWh needs a pack capacity, and
 * on this vehicle the capacity is a specification sheet, not a measurement — an unmeasured
 * multiplier in front of every number the model produces. Fitting in percent removes it
 * entirely: state of charge is published by the car, distance is the speed integral the app
 * already gates on [VehicleSpeedEvidence], and every consumer of this — the charging-stop
 * plan, the reserve, the route what-if — already thinks in percent. Nothing is converted, so
 * nothing has to be assumed.
 *
 * It is not an SWI68 workaround. Every EV publishes a state of charge, so this fit works on
 * generations that publish power too; [EnergyModel] remains for the energy breakdown, which
 * genuinely needs to split kWh and has nothing to split without power.
 *
 * Shape: `rolling + aero × speed² + aux ÷ speed + thermal × |outside − 20 °C|`, every
 * prediction structurally [Provenanced] as estimated, and nothing predicted outside the
 * envelope the fit actually saw. The `aux ÷ speed` term is what [EnergyModel] lacks and this
 * car needed: heating, cooling and electronics draw a power whatever the speed, so in town
 * they cost more per kilometre. Without it the fit explained that cost by making speed look
 * free — a negative aero coefficient — and refused every model the car's own history offered
 * (2026-10-22 bundle: 143 segments over 77 km/h of span, `fit=refused(aero)`).
 */
data class SocConsumptionModel(
    val schemaVersion: Int = SCHEMA_VERSION,
    /** The distance conversion behind every segment this was fitted from. */
    val speedEvidence: VehicleSpeedEvidence,
    val rollingPercentPer100Km: Double,
    val aeroPercentPer100KmPerSpeedSquared: Double,
    val thermalPercentPer100KmPerDegree: Double,
    /** Percent per 100 km at 1 km/h from the speed-independent load; 0 when not fitted. */
    val auxPercentPer100KmTimesKmh: Double = 0.0,
    val residualRmsePercentPer100Km: Double,
    val segmentCount: Int,
    val envelope: EnergyModelEnvelope,
) {
    /** Percent of charge per 100 km at this speed and this outside temperature. */
    fun predict(speedKmh: Double, outsideTempCelsius: Double): Provenanced<Double> {
        if (!isValid() || !envelope.contains(speedKmh, outsideTempCelsius)) {
            return Provenanced.unavailable(UnavailableReason.MODEL_NOT_TRAINED)
        }
        val value = rollingPercentPer100Km +
            aeroPercentPer100KmPerSpeedSquared * speedKmh * speedKmh +
            auxPercentPer100KmTimesKmh / speedKmh +
            thermalPercentPer100KmPerDegree * abs(outsideTempCelsius - EnergyModel.COMFORT_TEMP_CELSIUS)
        if (!value.isFinite() || value <= 0.0) {
            return Provenanced.unavailable(UnavailableReason.MODEL_NOT_TRAINED)
        }
        val band = max(
            CONFIDENCE_MULTIPLIER * residualRmsePercentPer100Km,
            value * EnergyModel.MIN_RELATIVE_UNCERTAINTY,
        )
        return Provenanced.estimated(value, band)
    }

    internal fun isValid(): Boolean =
        schemaVersion == SCHEMA_VERSION &&
            rollingPercentPer100Km.isFinite() && rollingPercentPer100Km > 0.0 &&
            aeroPercentPer100KmPerSpeedSquared.isFinite() &&
            aeroPercentPer100KmPerSpeedSquared >= 0.0 &&
            thermalPercentPer100KmPerDegree.isFinite() &&
            thermalPercentPer100KmPerDegree >= 0.0 &&
            auxPercentPer100KmTimesKmh.isFinite() && auxPercentPer100KmTimesKmh >= 0.0 &&
            residualRmsePercentPer100Km.isFinite() && residualRmsePercentPer100Km >= 0.0 &&
            segmentCount >= SocConsumptionFitter.MIN_SEGMENTS && envelope.isValid()

    companion object {
        const val SCHEMA_VERSION = 1
        private const val CONFIDENCE_MULTIPLIER = 1.96
    }
}

sealed interface SocConsumptionFitResult {
    data class Ready(val model: SocConsumptionModel) : SocConsumptionFitResult
    data class Unavailable(val reason: UnavailableReason) : SocConsumptionFitResult
}

/**
 * Turns recorded tracks into the segments a percent-per-100-km fit can be built from.
 *
 * State of charge is a coarse signal — a step is around 1 % of the pack, which is four or five
 * kilometres of motorway — so a per-sample reading says nothing and a fit built on one would
 * be fitting quantisation. Segments are therefore accumulated until the charge has actually
 * moved by [minSocDropPercent], and only then does one training point exist: the distance the
 * speed integral covered, the mean temperature over it, and the charge it cost.
 *
 * A hole in the track ends the current segment rather than being bridged. A sampler suspended
 * in a tunnel or by the driver leaving the screen loses distance it never recorded, and a
 * segment spanning that hole would charge the missing kilometres' energy to the ones on either
 * side of it.
 *
 * Bounded and allocation-light: one pass per trip, one small object per emitted segment, and
 * a cap on how many segments a fit will look at.
 */
class SocConsumptionFitter(
    private val minSocDropPercent: Double = MIN_SOC_DROP_PERCENT,
    private val maxSegments: Int = MAX_SEGMENTS,
    private val maxResidualRmse: Double = MAX_RESIDUAL_RMSE_PERCENT_PER_100_KM,
) {
    /** One training point: what a stretch of road cost, and the conditions it cost it in. */
    data class Segment(
        val distanceKm: Double,
        val meanSpeedKmh: Double,
        val meanOutsideTempCelsius: Double,
        val socDropPercent: Double,
        /** Which collected trip it came from: [windowRmse] never joins two trips. */
        val trip: Int = 0,
    ) {
        val percentPer100Km: Double get() = socDropPercent * 100.0 / distanceKm
    }

    /**
     * Whether a trip's stored distance was integrated under the conversion in force now.
     *
     * The distance is the speed integral, so a trip recorded under a conversion that is no
     * longer believed correct contributes nothing. CP-036's 3.6x error is invisible in the
     * stored number and would be fitted as a real consumption.
     */
    private fun usable(trip: StoredTrip, generation: FirmwareInfo.Gen): Boolean =
        trip.summary.speedEvidence?.matchesCurrent(generation) == true

    /** The training points a history yields, in one pass, capped at [maxSegments]. */
    private fun collectAll(trips: List<StoredTrip>, generation: FirmwareInfo.Gen): List<Segment> {
        val segments = ArrayList<Segment>()
        val track = ArrayList<Segment>()
        for ((index, trip) in trips.withIndex()) {
            if (!usable(trip, generation)) continue
            track.clear()
            collect(trip.samples.orEmpty(), track)
            trip.segments?.let { track += read(it) }
            track.mapTo(segments) { it.copy(trip = index) }
            if (segments.size >= maxSegments) break
        }
        return segments
    }

    /** The segments of a track about to be dropped, as `km,km/h,°C,%` a segment; null when it yields none. */
    fun digest(samples: List<TripSample>): String? = ArrayList<Segment>().also { collect(samples, it) }
        .joinToString(";") {
            String.format(
                Locale.ROOT, "%.2f,%.1f,%.1f,%.2f",
                it.distanceKm, it.meanSpeedKmh, it.meanOutsideTempCelsius, it.socDropPercent,
            )
        }.takeIf { it.isNotEmpty() }

    /** [digest] read back; a segment this build cannot read is skipped, never guessed at. */
    private fun read(digest: String): List<Segment> = digest.split(';').mapNotNull { text ->
        val field = text.split(',').mapNotNull { it.toDoubleOrNull()?.takeIf(Double::isFinite) }
        if (field.size != 4 || field[0] < MIN_SEGMENT_KM || field[3] <= 0.0) null
        else Segment(field[0], field[1], field[2], field[3])
    }

    /**
     * What the history looks like to [fit], as one line for a diagnostic bundle.
     *
     * Two different gates answer [UnavailableReason.INSUFFICIENT_SAMPLES] — too few segments,
     * and a speed span too narrow to separate rolling from aero — and the reason code cannot
     * tell them apart. Two validation bundles reported that one word while asking the driver
     * for opposite things: more kilometres, or one motorway leg. A third cause is silent
     * altogether — a trip skipped for a speed conversion that is no longer believed leaves no
     * trace at all, and a history of them looks exactly like a history of short drives.
     *
     * Diagnostic only: it runs the same collection pass and solve as [fit] a second time, so
     * call it from a probe and not from a screen.
     */
    fun describe(
        trips: List<StoredTrip>,
        generation: FirmwareInfo.Gen = FirmwareInfo.getGeneration(),
    ): String {
        if (generation == FirmwareInfo.Gen.UNKNOWN) return "firmware=unknown"
        val segments = collectAll(trips, generation)
        val head = "used=${trips.count { usable(it, generation) }}/${trips.size} " +
            "segments=${segments.size}/$MIN_SEGMENTS"
        if (segments.isEmpty()) return head
        val span = segments.maxOf { it.meanSpeedKmh } - segments.minOf { it.meanSpeedKmh }
        val line = "$head span=${span.roundToInt()}/${MIN_SPEED_SPAN_KMH.roundToInt()} km/h"
        if (segments.size < MIN_SEGMENTS || span < MIN_SPEED_SPAN_KMH) return line
        // Past both gates the line used to stop, and a bundle could not say whether a model
        // came out of the solve. Appended, so a parser of the prefix above still matches.
        val evidence = VehicleSpeedEvidence(generation, VehicleSpeedEvidence.CURRENT)
        val solved = solve(segments, evidence)
        val model = solved.model ?: return "$line fit=refused(${solved.refusal})"
        val rmse = model.residualRmsePercentPer100Km
        return line + String.format(
            Locale.ROOT,
            " fit=ready rmse=%.2f rolling=%.2f aero=%.6f${if (solved.aeroFixed) "(prior)" else ""} aux=%.1f thermal=%.3f",
            rmse,
            model.rollingPercentPer100Km,
            model.aeroPercentPer100KmPerSpeedSquared,
            model.auxPercentPer100KmTimesKmh,
            model.thermalPercentPer100KmPerDegree,
        ) + (solved.windowRmse?.let { String.format(Locale.ROOT, " window_rmse=%.2f", it) } ?: "")
    }

    /**
     * The training points [fit] would use, for a diagnostic bundle: the 2026-10-22 refusal could
     * not be replayed off the car because only trip totals left it.
     */
    fun segments(
        trips: List<StoredTrip>,
        generation: FirmwareInfo.Gen = FirmwareInfo.getGeneration(),
    ): List<Segment> = if (generation == FirmwareInfo.Gen.UNKNOWN) emptyList() else collectAll(trips, generation)

    /** What [solve] produced: a model, or the name of the guard that refused one. */
    private class Solved(
        val model: SocConsumptionModel?,
        val refusal: String? = null,
        val windowRmse: Double? = null,
        /** True when speed² is [PRIOR_AERO_PERCENT_PER_100_KM_PER_SPEED_SQUARED], not fitted. */
        val aeroFixed: Boolean = false,
    )

    fun fit(
        trips: List<StoredTrip>,
        generation: FirmwareInfo.Gen = FirmwareInfo.getGeneration(),
    ): SocConsumptionFitResult = fitSegments(segments(trips, generation), generation)

    /**
     * [fit] on every trip but the one asked for. The tracks are read once for all of them: judging a
     * year of trips one by one would otherwise read the whole history as many times.
     */
    fun fitWithout(
        trips: List<StoredTrip>,
        generation: FirmwareInfo.Gen = FirmwareInfo.getGeneration(),
    ): (StoredTrip) -> SocConsumptionFitResult {
        val all = segments(trips, generation)
        return { left ->
            val at = trips.indexOfFirst { it === left }
            fitSegments(all.filter { it.trip != at }, generation)
        }
    }

    private fun fitSegments(segments: List<Segment>, generation: FirmwareInfo.Gen): SocConsumptionFitResult {
        if (generation == FirmwareInfo.Gen.UNKNOWN) {
            return SocConsumptionFitResult.Unavailable(UnavailableReason.UNSUPPORTED_FIRMWARE)
        }
        // Built from the passed generation rather than read from the device, so the gate can
        // be exercised on the JVM. A correctness gate that only runs on a car is untested.
        val evidence = VehicleSpeedEvidence(generation, VehicleSpeedEvidence.CURRENT)

        if (segments.size < MIN_SEGMENTS) {
            return SocConsumptionFitResult.Unavailable(UnavailableReason.INSUFFICIENT_SAMPLES)
        }

        if (segments.maxOf { it.meanSpeedKmh } - segments.minOf { it.meanSpeedKmh } <
            MIN_SPEED_SPAN_KMH
        ) {
            return SocConsumptionFitResult.Unavailable(UnavailableReason.INSUFFICIENT_SAMPLES)
        }
        return solve(segments, evidence).model?.let { SocConsumptionFitResult.Ready(it) }
            ?: SocConsumptionFitResult.Unavailable(UnavailableReason.MODEL_NOT_TRAINED)
    }

    /**
     * The least-squares solve behind [fit], shared with [describe] so both report one answer.
     *
     * Every coefficient is a physical quantity that cannot be negative, so the fit is bounded:
     * the constant and speed² are always in, and the auxiliary and thermal terms are each tried
     * in and out — the least-error model whose every coefficient is physical wins. A term that
     * would only fit with a negative sign is left out rather than believed; speed² is never left
     * out, because a model in which speed costs nothing cannot answer "what if I drove slower".
     */
    private fun solve(segments: List<Segment>, evidence: VehicleSpeedEvidence): Solved {
        val minSpeed = segments.minOf { it.meanSpeedKmh }
        val maxSpeed = segments.maxOf { it.meanSpeedKmh }
        val minTemp = segments.minOf { it.meanOutsideTempCelsius }
        val maxTemp = segments.maxOf { it.meanOutsideTempCelsius }
        // A driver who has only recorded one kind of weather has no evidence about weather; the
        // envelope keeps the narrow range, so the model refuses the cold instead of guessing.
        val weather = maxTemp - minTemp >= MIN_TEMPERATURE_SPAN_CELSIUS
        val base = listOf(LeastSquares.Term.CONSTANT, LeastSquares.Term.SPEED_SQUARED)
        val optional = listOfNotNull(
            LeastSquares.Term.INVERSE_SPEED,
            LeastSquares.Term.TEMPERATURE.takeIf { weather },
        )
        val candidates = optional.indices.fold(listOf(emptyList<LeastSquares.Term>())) { sets, at ->
            sets + sets.map { it + optional[at] }
        }.sortedByDescending { it.size }

        var best: Pair<DoubleArray, List<LeastSquares.Term>>? = null
        var bestError = Double.POSITIVE_INFINITY
        // Candidates run fullest first, so the one left here is the base model's: the refusal a
        // reader can act on ("aero" — speed looked free), not a degenerate richer fit's.
        var baseRefusal: String? = null
        var aeroFixed = false
        // [fixedAero] null fits speed² with the rest; given, speed² is held at it and the others
        // are fitted on what it leaves.
        fun attempt(fixedAero: Double?) {
            for (extra in candidates) {
                val terms = base + extra
                val fitted = if (fixedAero == null) terms else terms - LeastSquares.Term.SPEED_SQUARED
                val equations = LeastSquares(fitted)
                for (segment in segments) {
                    val held = fixedAero?.let { it * segment.meanSpeedKmh * segment.meanSpeedKmh } ?: 0.0
                    equations.add(segment.meanSpeedKmh, segment.meanOutsideTempCelsius, segment.percentPer100Km - held)
                }
                val solvedFitted = equations.solve()
                val coefficients = if (fixedAero == null || solvedFitted == null) solvedFitted else
                    terms.map { term ->
                        if (term == LeastSquares.Term.SPEED_SQUARED) fixedAero else solvedFitted[fitted.indexOf(term)]
                    }.toDoubleArray()
                val refusal = when {
                    coefficients == null -> "singular"
                    coefficients.any { !it.isFinite() } -> "nonfinite"
                    coefficients[0] <= 0.0 -> "rolling"
                    else -> terms.indices.drop(1).firstOrNull { coefficients[it] < 0.0 }?.let { name(terms[it]) }
                }
                if (refusal != null) {
                    if (fixedAero == null) baseRefusal = refusal
                    continue
                }
                val error = squaredError(segments, terms, checkNotNull(coefficients))
                if (error < bestError) {
                    bestError = error
                    best = coefficients to terms
                }
            }
        }
        attempt(fixedAero = null)
        // Town drives alone cannot tell speed² from the constant and the 1/speed term: between
        // 10 and 50 km/h it is a few percent of the consumption, and the fit put it slightly
        // under zero. On 2026-11-24 three more town trips, once the motorway ones had aged out
        // of the history, turned a ready model into refused(aero), and with it every verdict
        // and the score's efficiency. The physics then supplies it; the envelope still keeps
        // the model to the speeds it saw. On that history the error was the same (10,75).
        // Only where the air was never the main cost: a history that reached the motorway and
        // still says faster is cheaper disagrees with itself, and stays refused by name.
        if (best == null && baseRefusal == "aero" && maxSpeed < PRIOR_AERO_MAX_SPEED_KMH) {
            attempt(fixedAero = PRIOR_AERO_PERCENT_PER_100_KM_PER_SPEED_SQUARED)
            aeroFixed = best != null
        }
        val (coefficients, terms) = best ?: return Solved(null, baseRefusal)
        fun coefficient(term: LeastSquares.Term) = terms.indexOf(term).let { if (it < 0) 0.0 else coefficients[it] }

        val rmse = sqrt(bestError / segments.size)
        // The gate reads the error at the scale a prediction is used at. A 2 km segment is a few
        // tenths of a gauge point and one climb or descent; grade is not in the model and only
        // averages out over a drive. On 2026-10-29 the car's 318 segments read 13,03 and were
        // refused, while the same fit judged on ten-kilometre windows read 7,24 (CP-095).
        // The band the model carries stays the per-segment figure: wider, never narrower.
        val window = windowRmse(segments) { predict(it, terms, coefficients) }
        if (!rmse.isFinite()) return Solved(null, "rmse=nonfinite")
        if (window != null) {
            if (!window.isFinite() || window > maxResidualRmse) {
                return Solved(null, String.format(Locale.ROOT, "window_rmse=%.2f rmse=%.2f", window, rmse))
            }
        } else if (rmse > maxResidualRmse) {
            return Solved(null, String.format(Locale.ROOT, "rmse=%.2f", rmse))
        }
        val model = SocConsumptionModel(
            speedEvidence = evidence,
            rollingPercentPer100Km = coefficients[0],
            aeroPercentPer100KmPerSpeedSquared = coefficient(LeastSquares.Term.SPEED_SQUARED),
            thermalPercentPer100KmPerDegree = coefficient(LeastSquares.Term.TEMPERATURE),
            auxPercentPer100KmTimesKmh = coefficient(LeastSquares.Term.INVERSE_SPEED),
            residualRmsePercentPer100Km = rmse,
            segmentCount = segments.size,
            envelope = EnergyModelEnvelope(minSpeed, maxSpeed, minTemp, maxTemp),
        )
        return if (model.isValid()) Solved(model, windowRmse = window, aeroFixed = aeroFixed) else Solved(null, "invalid")
    }

    /**
     * RMSE over consecutive segments of one trip summed to [WINDOW_KM], distance-weighted; a
     * trip's remainder shorter than that is dropped. Null when fewer than [MIN_SEGMENTS] windows
     * exist, and the caller then judges the segments themselves, as before.
     */
    internal fun windowRmse(segments: List<Segment>, predict: (Segment) -> Double): Double? {
        var squared = 0.0
        var windows = 0
        var trip = Int.MIN_VALUE
        var km = 0.0
        var drop = 0.0
        var predictedKm = 0.0
        for (segment in segments) {
            if (segment.trip != trip) {
                trip = segment.trip
                km = 0.0
                drop = 0.0
                predictedKm = 0.0
            }
            km += segment.distanceKm
            drop += segment.socDropPercent
            predictedKm += predict(segment) * segment.distanceKm
            if (km < WINDOW_KM) continue
            val error = drop * 100.0 / km - predictedKm / km
            squared += error * error
            windows++
            km = 0.0
            drop = 0.0
            predictedKm = 0.0
        }
        return if (windows < MIN_SEGMENTS) null else sqrt(squared / windows)
    }

    private fun predict(segment: Segment, terms: List<LeastSquares.Term>, coefficients: DoubleArray): Double =
        terms.indices.sumOf {
            coefficients[it] * LeastSquares.value(terms[it], segment.meanSpeedKmh, segment.meanOutsideTempCelsius)
        }

    private fun squaredError(
        segments: List<Segment>,
        terms: List<LeastSquares.Term>,
        coefficients: DoubleArray,
    ): Double = segments.sumOf { segment ->
        val error = segment.percentPer100Km - predict(segment, terms, coefficients)
        error * error
    }

    private fun name(term: LeastSquares.Term) = when (term) {
        LeastSquares.Term.CONSTANT -> "rolling"
        LeastSquares.Term.SPEED_SQUARED -> "aero"
        LeastSquares.Term.INVERSE_SPEED -> "aux"
        LeastSquares.Term.TEMPERATURE -> "thermal"
    }

    /**
     * Walks one track, emitting a segment each time the charge has moved enough to divide by.
     *
     * Internal rather than private so the segmentation can be tested on its own: what this
     * refuses to build a segment from is most of what makes the fit trustworthy.
     */
    internal fun collect(samples: List<TripSample>, out: MutableList<Segment>) {
        // Two steps of this track's own gauge, never more than [minSocDropPercent]. SWI68
        // publishes tenths of a percent, and waiting for two whole points there threw away
        // every town drive shorter than ten kilometres — most of what the car is used for.
        val minDrop = gaugeStep(samples)?.let { minOf(minSocDropPercent, 2.0 * it) }
            ?: minSocDropPercent
        var startSoc: Double? = null
        var distanceKm = 0.0
        var hours = 0.0
        var tempSum = 0.0
        var tempCount = 0

        fun reset(soc: Double?) {
            startSoc = soc
            distanceKm = 0.0
            hours = 0.0
            tempSum = 0.0
            tempCount = 0
        }

        for (index in samples.indices) {
            val sample = samples[index]
            val soc = sample.socPercent?.toDouble()?.takeIf { it.isFinite() }
            if (index == 0) {
                reset(soc)
                continue
            }
            val previous = samples[index - 1]
            val previousSpeed = previous.speedKmh?.toDouble()
            val speed = sample.speedKmh?.toDouble()
            val durationMs = sample.atMs - previous.atMs
            if (previousSpeed == null || speed == null ||
                !previousSpeed.isFinite() || !speed.isFinite() ||
                previousSpeed < 0.0 || speed < 0.0 ||
                durationMs !in 1..MAX_SAMPLE_GAP_MS
            ) {
                // Distance across the hole is unknown, and a segment that spanned it would
                // charge the missing kilometres to the ones on either side.
                reset(soc)
                continue
            }
            val intervalHours = durationMs / MILLIS_PER_HOUR
            distanceKm += (previousSpeed + speed) / 2.0 * intervalHours
            hours += intervalHours
            sample.outsideTempCelsius?.toDouble()?.takeIf { it.isFinite() }?.let {
                tempSum += it
                tempCount++
            }

            val start = startSoc
            if (soc == null) continue
            if (start == null) {
                reset(soc)
                continue
            }
            // Charging, or a pack rebalancing upward: the segment is no longer a drive.
            if (soc > start) {
                reset(soc)
                continue
            }
            val drop = start - soc
            // A short stretch keeps accumulating rather than being thrown away: on a fine gauge
            // the drop arrives before the distance does.
            if (drop < minDrop || distanceKm < MIN_SEGMENT_KM) continue
            emit(distanceKm, hours, tempSum, tempCount, drop)?.let(out::add)
            reset(soc)
            if (out.size >= maxSegments) return
        }
    }

    /** The smallest move this track's gauge made, or null when it never moved. */
    private fun gaugeStep(samples: List<TripSample>): Double? {
        var step: Double? = null
        var previous: Double? = null
        for (sample in samples) {
            val soc = sample.socPercent?.toDouble()?.takeIf { it.isFinite() } ?: continue
            val move = previous?.let { abs(soc - it) }
            // Float storage turns 0.1 into 0.0999…; anything below a hundredth is that noise.
            if (move != null && move >= 0.01) step = minOf(step ?: move, move)
            previous = soc
        }
        return step
    }

    private fun emit(
        distanceKm: Double,
        hours: Double,
        tempSum: Double,
        tempCount: Int,
        dropPercent: Double,
    ): Segment? {
        if (tempCount == 0 || hours <= 0.0 || distanceKm < MIN_SEGMENT_KM) return null
        val meanSpeed = distanceKm / hours
        val meanTemp = tempSum / tempCount
        if (meanSpeed !in MIN_SPEED_KMH..MAX_SPEED_KMH) return null
        if (meanTemp !in MIN_TEMP_CELSIUS..MAX_TEMP_CELSIUS) return null
        val segment = Segment(distanceKm, meanSpeed, meanTemp, dropPercent)
        if (segment.percentPer100Km !in 0.0..MAX_CONSUMPTION_PERCENT_PER_100_KM) return null
        return segment
    }

    companion object {
        /** Below this the drop is quantisation, not consumption. */
        const val MIN_SOC_DROP_PERCENT = 2.0

        /** Three coefficients from a dozen points is already generous. */
        const val MIN_SEGMENTS = 12
        const val MAX_SEGMENTS = 5_000
        const val MAX_RESIDUAL_RMSE_PERCENT_PER_100_KM = 12.0
        const val MIN_SEGMENT_KM = 2.0

        /**
         * Speed² when the history cannot fit it, in gauge percent per 100 km per (km/h)²:
         * ½ × 1,2 kg/m³ × 0,67 m² (MG4 Cd 0,287 on about 2,33 m², specification, not this car)
         * through a 0,85 drivetrain, over the 61 kWh the 64 kWh pack spans on the gauge. A
         * calibration knob, used only between the speeds the history saw.
         */
        const val PRIOR_AERO_PERCENT_PER_100_KM_PER_SPEED_SQUARED = 0.00166

        /** Below this mean speed, drag is a minor share of the consumption and cannot be fitted. */
        const val PRIOR_AERO_MAX_SPEED_KMH = 80.0

        /** The distance [windowRmse] judges a fit over: shorter than most drives, longer than a hill. */
        const val WINDOW_KM = 10.0

        private const val MIN_SPEED_KMH = 10.0
        private const val MAX_SPEED_KMH = 180.0
        private const val MIN_TEMP_CELSIUS = -40.0
        private const val MAX_TEMP_CELSIUS = 60.0
        private const val MIN_SPEED_SPAN_KMH = 20.0
        private const val MIN_TEMPERATURE_SPAN_CELSIUS = 5.0

        /** A tenth of the pack every ten kilometres is not a car, it is a broken record. */
        private const val MAX_CONSUMPTION_PERCENT_PER_100_KM = 100.0
        private const val MAX_SAMPLE_GAP_MS = 120_000L
        private const val MILLIS_PER_HOUR = 3_600_000.0
    }
}
