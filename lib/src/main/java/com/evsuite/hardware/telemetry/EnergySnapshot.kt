package com.evsuite.hardware.telemetry

import com.evsuite.hardware.model.DriveMode
import com.evsuite.hardware.model.RegenLevel

import com.evsuite.hardware.FirmwareInfo

/** One immutable, nullable, read-only view of the vehicle's energy state. */
data class EnergySnapshot(
    val timestampMs: Long,
    val firmware: FirmwareInfo.Gen,
    val socPercent: Float?,
    val rangeKm: Float?,
    val speedKmh: Float?,
    /** Positive means energy leaves the battery; negative means charging or regeneration. */
    val batteryPowerKw: Float?,
    val outsideTempCelsius: Float?,
    val cabinTempCelsius: Float?,
    val batteryTempCelsius: Float?,
    val batteryEnergyKwh: Float?,
    val batteryCapacityKwh: Float?,
    val odometerKm: Float?,
    val chargePortConnected: Boolean?,
    val chargingStatus: Int?,
    /**
     * The vehicle's own kWh counters since the end of the last charge, when it keeps any.
     *
     * Defaulted rather than required: they arrived with the battery ledger, every existing
     * caller builds this snapshot positionally, and a counter this car may not keep must not
     * become a parameter every one of them has to pass as null.
     */
    val vehicleConsumedKwh: Float? = null,
    val vehicleRegeneratedKwh: Float? = null,
    val parked: Boolean?,
    val climate: ClimateSnapshot,
    val tirePressures: TirePressureSnapshot,
    /**
     * CP-086. The widest-open window, 0 closed to 100 open; null where the car does not answer,
     * never 0 — a closed window and an unread one are different facts to the attribution.
     */
    val widestWindowPercent: Int? = null,
    /**
     * The vendor's own drive mode and regen codes, unmapped: [DriveMode.ofRaw] and
     * [RegenLevel.ofRaw] decode them, and a code neither knows stays a code rather than
     * becoming NORMAL or MEDIUM. Null where the car did not answer.
     */
    val driveModeRaw: Int? = null,
    val regenLevelRaw: Int? = null,
    /**
     * Where the car is, from a receiver the app owns: the vehicle publishes neither. The height
     * is what a climb costs; the place is in hundredths of a degree, about a kilometre, which is
     * enough to know a road again ([KnownRoutes]) and too coarse to name an address.
     */
    val altitudeMetres: Float? = null,
    val latE2: Int? = null,
    val lonE2: Int? = null,
) {
    val hasVehicleData: Boolean
        get() = socPercent != null || rangeKm != null || speedKmh != null ||
            batteryPowerKw != null || outsideTempCelsius != null || cabinTempCelsius != null ||
            batteryTempCelsius != null || batteryEnergyKwh != null || batteryCapacityKwh != null ||
            odometerKm != null || chargePortConnected != null || chargingStatus != null ||
            vehicleConsumedKwh != null || vehicleRegeneratedKwh != null ||
            parked != null || climate.hasData || tirePressures.hasData ||
            widestWindowPercent != null || driveModeRaw != null || regenLevelRaw != null
}

data class TirePressureSnapshot(
    val frontLeftKpa: Float?,
    val frontRightKpa: Float?,
    val rearLeftKpa: Float?,
    val rearRightKpa: Float?,
) {
    val hasData: Boolean
        get() = frontLeftKpa != null || frontRightKpa != null ||
            rearLeftKpa != null || rearRightKpa != null

    /**
     * The lowest of the four, or null unless every wheel answered. A missing wheel is not a
     * healthy one: taking the minimum of three would let a rule call the car fine while the
     * fourth sensor — maybe the flat tyre — had not been heard from.
     */
    val lowestKpa: Float?
        get() = if (frontLeftKpa != null && frontRightKpa != null &&
            rearLeftKpa != null && rearRightKpa != null
        ) minOf(frontLeftKpa, frontRightKpa, rearLeftKpa, rearRightKpa) else null
}

data class ClimateSnapshot(
    val powerOn: Boolean?,
    val acOn: Boolean?,
    val autoOn: Boolean?,
    val econOn: Boolean?,
    val recirculationOn: Boolean?,
    val fanLevel: Int?,
    val fanLevelMax: Int?,
    val driverTargetCelsius: Float?,
    val passengerTargetCelsius: Float?,
) {
    val hasData: Boolean
        get() = powerOn != null || acOn != null || autoOn != null || econOn != null ||
            recirculationOn != null || fanLevel != null || fanLevelMax != null ||
            driverTargetCelsius != null || passengerTargetCelsius != null
}
