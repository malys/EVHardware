package com.evsuite.hardware.saic

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import com.evsuite.hardware.AppLogger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * MG4Radio (Skittle6938/MG4Radio), the restyled radio, driven through its media session.
 *
 * When it is installed it is the radio the driver listens to, so [SaicRadio] hands it every
 * command rather than talking to the stock tuner service behind its back. On SWI68 it sits
 * next to the stock radio app; on SWI69 it replaces `com.saicmotor.radio` under the same name,
 * which is why it is recognised by its own `radiodash.version` meta-data and not by package.
 *
 * Public interface only: the session `RadioMBService` publishes (play, pause, next/previous
 * favourite) and MG4Radio's documented `__ACTION_SET_BAND__` custom action, offered when the
 * session extras carry `radiodash.set_band`. It exposes no frequency command.
 */
object Mg4Radio {

    private const val TAG = "EV_MG4RADIO"
    const val PACKAGE = "com.saicmotor.radio"
    private const val BROWSER_SERVICE = "com.saicmotor.radio.service.RadioMBService"
    private const val VERSION_META = "radiodash.version"
    private const val SET_BAND = "__ACTION_SET_BAND__"
    private const val SET_BAND_FLAG = "radiodash.set_band"
    private const val CONNECT_TIMEOUT_MS = 2_000L

    @Volatile private var appContext: Context? = null
    @Volatile private var browser: MediaBrowser? = null
    @Volatile private var controller: MediaController? = null
    private val handler by lazy { Handler(HandlerThread("mg4radio").apply { start() }.looper) }

    fun connect(context: Context) { appContext = context.applicationContext }

    /** MG4Radio installed and enabled: the stock radio carries no `radiodash.version`. */
    val isInstalled: Boolean
        get() {
            val pm = appContext?.packageManager ?: return false
            return try {
                val info = pm.getApplicationInfo(PACKAGE, PackageManager.GET_META_DATA)
                info.enabled && isRadioDash(info)
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }

    /**
     * Radio Dash and not the stock radio. Both can answer to [PACKAGE]; only MG4Radio carries
     * `radiodash.version`. Read the info with [PackageManager.GET_META_DATA].
     */
    fun isRadioDash(info: ApplicationInfo): Boolean = info.metaData?.containsKey(VERSION_META) == true

    fun play(): Boolean = command("play") { it.transportControls.play() }
    fun pause(): Boolean = command("pause") { it.transportControls.pause() }
    fun next(): Boolean = command("next") { it.transportControls.skipToNext() }
    fun previous(): Boolean = command("previous") { it.transportControls.skipToPrevious() }

    /** Null when the session could not be reached or published no state. */
    fun isPlaying(): Boolean? = session()?.playbackState?.let { it.state == PlaybackState.STATE_PLAYING }

    /** [SaicRadio] band to MG4Radio's band name, or null for a band it does not take. */
    fun bandName(band: Int): String? = when (band) {
        SaicRadio.BAND_DAB -> "DAB"
        SaicRadio.BAND_FM -> "FM"
        SaicRadio.BAND_AM -> "AM"
        else -> null
    }

    /** False when the band is unknown or this MG4Radio predates `__ACTION_SET_BAND__`. */
    fun selectBand(band: Int): Boolean {
        val name = bandName(band) ?: return false
        val c = session() ?: return false
        if (c.extras?.getBoolean(SET_BAND_FLAG, false) != true) {
            AppLogger.i(TAG, "set band not offered by this MG4Radio")
            return false
        }
        return command("band $name") { it.transportControls.sendCustomAction(SET_BAND, Bundle().apply { putString("band", name) }) }
    }

    fun openScreen(): Boolean {
        val ctx = appContext ?: return false
        val launch = ctx.packageManager.getLaunchIntentForPackage(PACKAGE) ?: return false
        return try {
            ctx.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
        } catch (e: Exception) {
            AppLogger.w(TAG, "screen not opened: ${e.message}"); false
        }
    }

    private fun command(name: String, block: (MediaController) -> Unit): Boolean {
        val c = session() ?: return false
        return try {
            block(c); AppLogger.i(TAG, "$name sent"); true
        } catch (e: Exception) {
            AppLogger.w(TAG, "$name refused: ${(e.cause ?: e).message}"); false
        }
    }

    /**
     * The session, connecting through MG4Radio's browser service when none is held. Blocks up
     * to [CONNECT_TIMEOUT_MS]: callers are rule workers, never the main thread.
     */
    @Synchronized
    private fun session(): MediaController? {
        if (browser?.isConnected == true) controller?.let { return it }
        val ctx = appContext ?: return null
        val latch = CountDownLatch(1)
        handler.post {
            browser?.disconnect()
            var b: MediaBrowser? = null
            b = MediaBrowser(ctx, ComponentName(PACKAGE, BROWSER_SERVICE), object : MediaBrowser.ConnectionCallback() {
                override fun onConnected() {
                    controller = MediaController(ctx, b!!.sessionToken); latch.countDown()
                }
                override fun onConnectionFailed() { controller = null; latch.countDown() }
                override fun onConnectionSuspended() { controller = null }
            }, null)
            browser = b
            b!!.connect()
        }
        if (!latch.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) AppLogger.w(TAG, "browser connect timed out")
        return controller.also { if (it == null) AppLogger.w(TAG, "no MG4Radio session") }
    }
}
