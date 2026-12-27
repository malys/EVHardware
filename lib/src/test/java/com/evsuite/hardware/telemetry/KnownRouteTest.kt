package com.evsuite.hardware.telemetry

import com.evsuite.hardware.FirmwareInfo
import com.evsuite.hardware.VehicleSpeedEvidence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class KnownRouteTest {

    private val generation = FirmwareInfo.Gen.SWI68
    private val evidence = VehicleSpeedEvidence(generation, VehicleSpeedEvidence.CURRENT)

    /**
     * The drive of 2026-12-27, about ten kilometres a line: distance, mean speed, points of
     * charge. Flat department roads, the coast motorway from km 52, then the climb and the wind.
     */
    private val drive = listOf(
        10.2 to (40 to 1.34), 10.2 to (57 to 1.82), 10.3 to (64 to 2.4), 10.7 to (59 to 1.54),
        10.4 to (64 to 2.68), 10.4 to (105 to 2.69), 10.4 to (105 to 2.68), 10.4 to (105 to 3.36),
        10.4 to (106 to 2.78), 10.4 to (107 to 3.17), 10.4 to (106 to 3.45), 10.4 to (107 to 3.64),
        10.4 to (107 to 3.07), 10.6 to (107 to 3.26), 10.5 to (107 to 3.74), 10.3 to (60 to 3.26),
        10.5 to (98 to 4.13), 10.3 to (100 to 2.78), 10.5 to (101 to 4.99), 10.4 to (106 to 3.17),
        10.5 to (98 to 4.32), 11.4 to (98 to 3.55), 10.6 to (80 to 3.26), 10.2 to (83 to 2.78),
        10.3 to (92 to 3.36), 10.2 to (83 to 3.55), 10.5 to (90 to 2.87), 10.4 to (67 to 2.49),
        10.2 to (44 to 2.88), 8.1 to (23 to 2.59),
    )

    private fun route(
        legs: List<Pair<Double, Pair<Int, Double>>> = drive,
        placed: Boolean = true,
        reversedPlaces: Boolean = false,
    ): KnownRoute {
        var km = 0.0
        var spent = 0.0
        val total = legs.sumOf { it.first }
        // Ten kilometres of road is about ten cells: a line of places nobody could mistake.
        fun lat(at: Double) = if (!placed) null else (4400 + (if (reversedPlaces) total - at else at)).toInt()
        val points = listOf(RoutePoint(0.0, 0.0, 0.0, lat(0.0), if (placed) 300 else null)) + legs.map { (length, leg) ->
            km += length
            spent += leg.second
            RoutePoint(km, spent, leg.first.toDouble(), lat(km), if (placed) 300 else null)
        }
        return KnownRoute(1L, 2L, 10.0, points)
    }

    private fun KnownRoute.upTo(km: Double) = copy(points = points.filter { it.km <= km })

    // --- RouteForecast ---

    @Test fun `a road driven before keeps its hard end in sight while the start is easy`() {
        val road = route()
        val early = road.upTo(52.0).points.last()
        val left = road.totalKm - early.km
        val soc = 100.0 - early.spentPercent
        val evenRate = soc - early.spentPercent / early.km * left
        assertEquals(41.5, evenRate, 1.0)

        val known = RouteForecast.arrival(
            soc, left, listOf(road.curve(null, 0.0)), measured = true, early.km, early.spentPercent,
        )!!
        assertEquals(100.0 - road.totalPercent, known.percent, 0.1)
        assertTrue(known.bandPercent in 5.0..8.0)
    }

    @Test fun `a drive costing more than the last one keeps costing more, a model running under does not`() {
        val road = route().curve(null, 0.0)
        val half = 155.0
        val spent = road.at(half)
        fun arrival(factor: Double, measured: Boolean) = RouteForecast.arrival(
            60.0, road.totalKm - half, listOf(road), measured, half, spent * factor,
        )!!.percent
        val asPlanned = arrival(1.0, measured = true)
        assertTrue(arrival(1.2, measured = true) < asPlanned - 5.0)
        assertTrue(arrival(0.8, measured = true) > asPlanned + 5.0)
        assertEquals(asPlanned, arrival(0.8, measured = false), 1e-9)
        assertTrue(arrival(1.2, measured = false) < asPlanned - 5.0)
    }

    @Test fun `no curve and no distance are no forecast`() {
        assertNull(RouteForecast.arrival(80.0, 100.0, emptyList(), true, 0.0, 0.0))
        assertNull(RouteForecast.arrival(80.0, Double.NaN, listOf(route().curve(null, 0.0)), true, 0.0, 0.0))
    }

    @Test fun `a colder day moves the known cost by the driver's own fit`() {
        val road = route()
        assertEquals(road.totalPercent, road.curve(10.0, 0.5).totalPercent, 1e-9)
        assertEquals(road.totalPercent + 0.5 * 10.0 / 100.0 * road.totalKm, road.curve(0.0, 0.5).totalPercent, 1e-9)
        assertEquals(road.totalPercent, road.curve(null, 0.5).totalPercent, 1e-9)
    }

    // --- KnownRoutes ---

    @Test fun `the road ahead is recognised by the place, not on the way back`() {
        val past = route()
        val today = past.upTo(156.0)
        val here = today.points.last()
        val left = past.totalKm - here.km
        fun ahead(routes: List<KnownRoute>) = KnownRoutes.ahead(routes, today, left, null, here.latE2, here.lonE2)
        assertEquals(listOf(past), ahead(listOf(past)))
        // Half way, the drive home is at the same place with the same distance left.
        assertTrue(ahead(listOf(route(drive.reversed(), reversedPlaces = true))).isEmpty())
        // From the first metre too: nothing driven yet, the place alone.
        val start = past.points.first()
        assertEquals(1, KnownRoutes.ahead(listOf(past), null, past.totalKm, null, start.latE2, start.lonE2).size)
    }

    @Test fun `a road expected at another pace is another road`() {
        val past = route()
        val start = past.points.first()
        fun at(kmh: Double) =
            KnownRoutes.ahead(listOf(past), null, past.totalKm, past.totalKm / kmh, start.latE2, start.lonE2).size
        assertEquals(1, at(80.0))
        assertEquals(0, at(50.0))
    }

    @Test fun `drives without places match on their speeds, and only that way round`() {
        val past = route(placed = false)
        val back = route(drive.reversed(), placed = false)
        val today = route().upTo(73.0)
        val left = past.totalKm - today.totalKm
        assertEquals(listOf(past), KnownRoutes.ahead(listOf(past, back), today, left, null, 4473, 300))
        // Too little driven to tell.
        val early = route().upTo(11.0)
        assertTrue(KnownRoutes.ahead(listOf(past), early, past.totalKm - early.totalKm, null, 4410, 300).isEmpty())
    }

    @Test fun `a planned road is known by its two ends and its length`() {
        val past = route()
        val plan = listOf(past.points.first(), past.points.last().copy(km = past.totalKm * 1.02))
        assertEquals(1, KnownRoutes.sameRoad(listOf(past), plan).size)
        assertTrue(KnownRoutes.sameRoad(listOf(past), listOf(plan[0], plan[1].copy(km = 200.0))).isEmpty())
        assertTrue(KnownRoutes.sameRoad(listOf(past), listOf(plan[0], plan[1].copy(latE2 = 4500))).isEmpty())
    }

    @Test fun `past drives in weather like today's speak first, the others when they are all there is`() {
        val winter = route().copy(meanOutsideTempCelsius = 4.0)
        val summer = route().copy(meanOutsideTempCelsius = 31.0)
        assertEquals(listOf(winter), KnownRoutes.likeToday(listOf(winter, summer), 9.0))
        assertEquals(listOf(summer), KnownRoutes.likeToday(listOf(winter, summer), 27.0))
        assertEquals(listOf(summer), KnownRoutes.likeToday(listOf(summer), 2.0))
        assertEquals(listOf(winter, summer), KnownRoutes.likeToday(listOf(winter, summer), null))
    }

    // --- Tracing and storing ---

    private val minute = 60_000L

    /** [minutes] at 60 km/h, a sample every five seconds, two tenths of a point a minute. */
    private fun trip(startMin: Long, minutes: Int, fromSoc: Float, place: Int? = 4400): StoredTrip {
        val start = startMin * minute
        val samples = (0..minutes * 12).map { i ->
            TripSample(
                atMs = start + i * 5_000L, speedKmh = 60f, batteryPowerKw = 10f,
                socPercent = fromSoc - i / 60f, outsideTempCelsius = 10f, cabinTempCelsius = null,
                batteryTempCelsius = null, climatePowerOn = null, climateAcOn = null, climateFanLevel = null,
                latE2 = place?.plus(((startMin * 60 + i * 5) / 60).toInt()), lonE2 = place?.let { 300 },
            )
        }
        return StoredTrip(
            EnergyTripSummary(
                startedAtMs = start, endedAtMs = start + minutes * minute, durationMs = minutes * minute,
                distanceKm = minutes.toDouble(), startSocPercent = fromSoc, endSocPercent = fromSoc - minutes / 5f,
                consumedKwh = null, regeneratedKwh = null, distanceAvailable = true, speedEvidence = evidence,
            ),
            samples,
        )
    }

    @Test fun `two drives around a lunch are one road`() {
        val trips = listOf(trip(70, 40, 70f), trip(0, 40, 78f))
        val road = KnownRoutes.trace(KnownRoutes.journeys(trips).single(), generation)!!
        assertEquals(80.0, road.totalKm, 1e-6)
        assertEquals(16.0, road.totalPercent, 0.05)
        assertEquals(10.0, road.meanOutsideTempCelsius!!, 1e-6)
        assertTrue(road.placed)
        assertEquals(60.0, road.points.last().speedKmh, 1e-6)
        // Two hours, or a charge, and they are two.
        assertEquals(2, KnownRoutes.journeys(listOf(trip(160, 40, 70f), trip(0, 40, 78f))).size)
        assertEquals(2, KnownRoutes.journeys(listOf(trip(70, 40, 90f), trip(0, 40, 78f))).size)
    }

    @Test fun `a journey with a leg missing its track is no road`() {
        assertNull(KnownRoutes.trace(listOf(trip(0, 40, 78f), trip(50, 40, 70f).copy(samples = null)), generation))
        val holed = trip(0, 40, 78f).let { it.copy(samples = it.samples!!.filterIndexed { i, _ -> i !in 100..200 }) }
        assertNull(KnownRoutes.trace(listOf(holed), generation))
    }

    @Test fun `the store keeps a road after the history forgot it, and forgets it with its trip`() {
        val file = File(Files.createTempDirectory("roads").toFile(), KnownRouteStore.FILE_NAME)
        val store = KnownRouteStore(file)
        val trips = listOf(trip(70, 40, 70f), trip(0, 40, 78f))
        assertTrue(store.remember(trips, generation))
        val stored = store.read().single()
        assertEquals(80.0, stored.totalKm, 0.01)
        assertTrue(stored.placed)
        assertFalse("nothing new", store.remember(trips, generation))
        // The history dropped the first drive: the whole journey stays.
        assertFalse(store.remember(trips.take(1), generation))
        assertEquals(listOf(stored), store.read())

        assertTrue(store.forget(70 * minute))
        assertTrue(store.read().isEmpty())
    }

    @Test fun `a daily road gives way before the one driven twice a year`() {
        val yearly = route().copy(startedAtMs = 0L, endedAtMs = 1L)
        val commutes = (1..5L).map { route(drive.take(4)).copy(startedAtMs = it * 10, endedAtMs = it * 10 + 1) }
        val kept = KnownRouteStore.bounded((commutes + yearly).sortedByDescending { it.startedAtMs }, 4)
        assertEquals(listOf(50L, 40L, 30L, 0L), kept.map { it.startedAtMs })
    }

    @Test fun `short drives are not kept, places missing stay missing, a broken line is skipped`() {
        val file = File(Files.createTempDirectory("roads").toFile(), KnownRouteStore.FILE_NAME)
        val store = KnownRouteStore(file)
        assertFalse(store.remember(listOf(trip(0, 20, 78f)), generation))
        assertTrue(store.remember(listOf(trip(0, 40, 78f, place = null)), generation))
        assertNull(store.read().single().points.first().latE2)
        file.appendText("\n1|garbage")
        assertNotNull(store.read().single())
        assertTrue(store.clear())
        assertTrue(store.read().isEmpty())
    }
}
