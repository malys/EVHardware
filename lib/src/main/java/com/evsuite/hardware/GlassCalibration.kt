package com.evsuite.hardware

import android.content.Context
import com.evsuite.hardware.saic.SaicVehicleControl.Window

/**
 * How long each window takes to travel, each way (CR-055).
 *
 * Only the driver's window reports a position; the other three are moved by time, so a
 * window that travels in 4 s held for 5 s is merely late, while one that needs 6 s stops
 * short of closed. The default suits most; a driver who finds a window stopping short
 * measures it in the diagnostic ([GlassMotion.measure]).
 *
 * Stored per window as `"open,close"` in ms, [MARGIN_MS] included so the window surely
 * reaches its stop. Loaded once at [EVHardware.init] and cached, like [GlassEvidence].
 */
object GlassCalibration {

    const val DEFAULT_MS = 5_000L
    const val MIN_MS = 1_500L
    const val MAX_MS = 15_000L

    /** Added to a measured time: the window reaches its stop even when the tap came early. */
    const val MARGIN_MS = 500L

    private const val STEP_MS = 100L
    private const val PREFS = "ev_settings"
    private const val KEY = "glass_course_"

    @Volatile
    private var cached: Map<Window, Pair<Long, Long>> = emptyMap()

    /** [window]'s stored times (open, close) in ms, margin included; null when on the default. */
    fun get(window: Window): Pair<Long, Long>? = cached[window]

    /** How long [window] is held to travel the whole way: its stored time or the default. */
    fun course(window: Window, open: Boolean): Long =
        cached[window]?.let { if (open) it.first else it.second } ?: DEFAULT_MS

    /** [window]'s real travel, without the margin — what a partial move is scaled on. */
    fun travel(window: Window, open: Boolean): Long =
        cached[window]?.let { (if (open) it.first else it.second) - MARGIN_MS } ?: DEFAULT_MS

    fun load(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        cached = Window.entries.mapNotNull { w -> parse(prefs.getString(KEY + w.name, null))?.let { w to it } }
            .toMap()
        AppLogger.i(TAG, "glass calibration: ${cached.ifEmpty { "default" }}")
    }

    /** Stores one direction measured by hand; the other keeps its time or the default. */
    fun record(context: Context, window: Window, open: Boolean, measuredMs: Long) {
        val v = rounded(measuredMs + MARGIN_MS)
        val old = cached[window] ?: (DEFAULT_MS to DEFAULT_MS)
        val pair = if (open) v to old.second else old.first to v
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY + window.name, "${pair.first},${pair.second}").apply()
        cached = cached + (window to pair)
        AppLogger.i(TAG, "glass calibration ${window.name}: open ${pair.first} ms, close ${pair.second} ms")
    }

    fun clear(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .apply { Window.entries.forEach { remove(KEY + it.name) } }.apply()
        cached = emptyMap()
    }

    /** `"open,close"` back to a pair, or null when absent or out of range. */
    internal fun parse(raw: String?): Pair<Long, Long>? {
        val parts = raw?.split(',')?.mapNotNull { it.trim().toLongOrNull() } ?: return null
        if (parts.size != 2 || parts.any { it !in MIN_MS..MAX_MS }) return null
        return parts[0] to parts[1]
    }

    internal fun rounded(ms: Long): Long =
        (Math.round(ms / STEP_MS.toDouble()) * STEP_MS).coerceIn(MIN_MS, MAX_MS)

    /** Test seam: sets the cache without touching storage. */
    internal fun setForTest(map: Map<Window, Pair<Long, Long>>) { cached = map }

    private const val TAG = "EV_GLASS"
}
