// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Rain alert while riding: checks the radar around the rider every minute and warns once per
 * shower (phone notification, voice, and a banner on the map via [addListener]).
 *
 * Runs under the same conditions as trip auto-logging — Android Auto streaming to the bike, or the
 * built-in map open — and is driven from [TripAutoLog.sync].
 */
object RainWatch {
    private const val CHANNEL_ID = "opencfmoto_rain"
    private const val NOTIF_ID = 6
    private const val TICK_MS = 60_000L
    private const val FIRST_TICK_MS = 4_000L
    private const val MAX_FIX_AGE_MS = 3 * 60_000L
    /** Rain alerts (notification, banner, voice) are parked for now; their setting is hidden too. */
    const val ENABLED = false
    private const val MAX_FRAME_AGE_MIN = 30.0
    private const val HALF_PX = 96
    /** Showers live 30-60 minutes here: moving an image further than this is guesswork. */
    private const val MAX_LEAD_MIN = 40

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(RainHit?) -> Unit>()
    private val gate = RainAlertGate()
    private val track = ArrayDeque<Location>()

    @Volatile private var running = false
    @Volatile var current: RainHit? = null
        private set
    private var app: Context? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null
    private var lastLog = ""

    // Only touched on RainRadar.io.
    private var gridKey = ""
    private var grid: RainGrid? = null
    private var gridMotion = RainForecaster.Motion(0.0, 0.0)

    fun addListener(l: (RainHit?) -> Unit) {
        listeners.add(l)
        l(current)
    }

    fun removeListener(l: (RainHit?) -> Unit) {
        listeners.remove(l)
    }

    /** Start or stop to match the setting and what is on screen. Safe to call often, any thread. */
    fun sync(context: Context) {
        val ctx = context.applicationContext
        main.post {
            val want = MapPrefs.rainAlerts(ctx) &&
                (ConnectionState.phase == Phase.STREAMING || TripAutoLog.mapUiLive)
            if (want && !running) start(ctx) else if (!want && running) stop()
        }
    }

    @SuppressLint("MissingPermission")
    private fun start(ctx: Context) {
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        app = ctx
        running = true
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (p !in lm.allProviders) continue
                lm.requestLocationUpdates(p, 5_000L, 0f, location, Looper.getMainLooper())
                lm.getLastKnownLocation(p)?.let { onFix(it) }
            } catch (e: Exception) {
                LogBus.log("[RAIN] $p unavailable: $e")
            }
        }
        LogBus.log("[RAIN] alert on")
        main.postDelayed(tick, FIRST_TICK_MS)
    }

    private fun stop() {
        running = false
        main.removeCallbacks(tick)
        try {
            (app?.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.removeUpdates(location)
        } catch (_: Exception) {}
        track.clear()
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ttsReady = false
        pendingSpeech = null
        publish(null)
        LogBus.log("[RAIN] alert off")
    }

    private val location = object : LocationListener {
        override fun onLocationChanged(loc: Location) = onFix(loc)
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private fun onFix(loc: Location) {
        val last = track.lastOrNull()
        if (last != null) {
            val dt = loc.elapsedRealtimeNanos - last.elapsedRealtimeNanos
            if (dt <= 0) return
            // Coarse cell/Wi‑Fi fixes would make the course jump while GPS is working.
            if (loc.provider != LocationManager.GPS_PROVIDER &&
                last.provider == LocationManager.GPS_PROVIDER && dt < 30_000_000_000L
            ) return
            // A jump no bike can make (tunnel exit, first real fix after a stale one).
            if (last.distanceTo(loc) / (dt / 1e9) > 100) track.clear()
        }
        track.addLast(loc)
        while (track.size > 1 && loc.elapsedRealtimeNanos - track.first().elapsedRealtimeNanos > 120_000_000_000L) {
            track.removeFirst()
        }
    }

    /** Course over the last two minutes, so a bend in the road doesn't swing the prediction. */
    private fun rider(): RainRider? {
        val now = track.lastOrNull() ?: return null
        val ageMs = (SystemClock.elapsedRealtimeNanos() - now.elapsedRealtimeNanos) / 1_000_000
        if (ageMs > MAX_FIX_AGE_MS) return null
        val from = track.first()
        val secs = (now.elapsedRealtimeNanos - from.elapsedRealtimeNanos) / 1e9
        return when {
            // Standing still now: rain has to come to us.
            now.hasSpeed() && now.speed < 1.5f && secs < 100 -> RainRider(now.latitude, now.longitude)
            secs >= 45 && from.provider == now.provider -> RainForecaster.rider(
                now.latitude, now.longitude,
                from.distanceTo(now) / secs * 3.6, from.bearingTo(now).toDouble(),
            )
            now.hasSpeed() && now.hasBearing() -> RainForecaster.rider(
                now.latitude, now.longitude, now.speed * 3.6, now.bearing.toDouble(),
            )
            else -> RainRider(now.latitude, now.longitude)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            main.postDelayed(this, TICK_MS)
            val rider = rider() ?: run {
                logOnce("no GPS fix yet")
                publish(null)
                return
            }
            RainRadar.io.execute {
                val hit = try {
                    check(rider)
                } catch (e: Exception) {
                    logOnce("check failed: $e")
                    null
                }
                main.post { if (running) onResult(hit) }
            }
        }
    }

    /** Runs on [RainRadar.io]. */
    private fun check(rider: RainRider): RainHit? {
        val ix = RainRadar.refresh() ?: return null
        val newest = ix.latest
        val ageMin = (System.currentTimeMillis() / 1000 - newest.timeSec) / 60.0
        if (ageMin > MAX_FRAME_AGE_MIN) {
            logOnce("radar is out of date")
            return null
        }
        val now = patch(ix, rider.lat, rider.lon) ?: return null
        val hit = RainForecaster.forecast(now, gridMotion, leadMin(ix, rider.lat, rider.lon).toDouble(), rider)
        val kmh = 60 * RainForecaster.kmPerPx(rider.lat)
        LogBus.logThrottled(
            "rain-check",
            "[RAIN] image ${ageMin.toInt()} min old, rain moving E%.0f N%.0f km/h, rider E%.0f N%.0f km/h → %s".format(
                Locale.US, gridMotion.dx * kmh, -gridMotion.dy * kmh, rider.eastKmh, rider.northKmh,
                hit ?: "dry for ${RainForecaster.HORIZON_MIN} min",
            ),
            5 * 60_000L,
        )
        return hit
    }

    /** The newest image around a place, with [gridMotion] set to how its rain moves. */
    private fun patch(ix: RainRadar.Index, lat: Double, lon: Double): RainGrid? {
        val cx = RainForecaster.pxX(lon).toInt()
        val cy = RainForecaster.pxY(lat).toInt()
        val newest = ix.latest
        // Re-cut the patch when a new image arrives or the place has moved ~20 km.
        val key = "${newest.path}|${cx / 16}|${cy / 16}"
        grid?.let { if (key == gridKey) return it }
        if (!covered(ix, cx, cy)) {
            logOnce("no radar coverage here")
            return null
        }
        val now = load(ix, newest, cx, cy) ?: return null
        // About 20 minutes back: long enough to see movement, short enough to still match.
        val old = ix.frames.lastOrNull { newest.timeSec - it.timeSec >= 20 * 60 }
        val before = old?.let { load(ix, it, cx, cy) }
        gridMotion = if (old != null && before != null) {
            RainForecaster.motion(before, now, (newest.timeSec - old.timeSec) / 60.0, lat)
        } else {
            RainForecaster.Motion(0.0, 0.0)
        }
        grid = now
        gridKey = key
        return now
    }

    /** Minutes from what the newest image shows to now; in steps, so the map isn't redrawn every minute. */
    private fun leadMin(ix: RainRadar.Index, lat: Double, lon: Double): Int {
        val sec = System.currentTimeMillis() / 1000 - ix.latest.timeSec + RainRadar.lagSec(lat, lon)
        return (Math.round(sec / 300.0) * 5).toInt().coerceIn(0, MAX_LEAD_MIN)
    }

    /** Blocking, on [RainRadar.io]. Adds the real image times, and the rain moved to now, for a place. */
    fun atPlace(ix: RainRadar.Index, lat: Double, lon: Double): RainRadar.Index {
        val timed = ix.copy(lagSec = RainRadar.lagSec(lat, lon))
        val ageMin = (System.currentTimeMillis() / 1000 - ix.latest.timeSec) / 60.0
        if (ageMin > MAX_FRAME_AGE_MIN || patch(ix, lat, lon) == null) return timed
        val lead = leadMin(ix, lat, lon)
        // The map's radar tiles have twice the pixels of the ones measured here.
        return timed.copy(
            now = ix.latest.copy(
                shiftX = Math.round(gridMotion.dx * lead * 2).toInt(),
                shiftY = Math.round(gridMotion.dy * lead * 2).toInt(),
                estimate = true,
            ),
        )
    }

    enum class PlaceRain { DRY, RAIN, HEAVY, UNKNOWN }

    /** Blocking, on [RainRadar.io]. Rain at a place now, matching the "now" image on the map. */
    fun placeRain(lat: Double, lon: Double): PlaceRain {
        val ix = RainRadar.refresh() ?: return PlaceRain.UNKNOWN
        val ageMin = (System.currentTimeMillis() / 1000 - ix.latest.timeSec) / 60.0
        if (ageMin > MAX_FRAME_AGE_MIN) return PlaceRain.UNKNOWN
        val cx = RainForecaster.pxX(lon).toInt()
        val cy = RainForecaster.pxY(lat).toInt()
        if (!covered(ix, cx, cy)) return PlaceRain.UNKNOWN
        val now = patch(ix, lat, lon) ?: return PlaceRain.UNKNOWN
        val lead = leadMin(ix, lat, lon).toDouble()
        val hit = RainForecaster.forecast(now, gridMotion, lead, RainRider(lat, lon), horizonMin = 0)
        return when {
            hit == null -> PlaceRain.DRY
            hit.heavy -> PlaceRain.HEAVY
            else -> PlaceRain.RAIN
        }
    }

    private fun covered(ix: RainRadar.Index, x: Int, y: Int): Boolean {
        val t = RainForecaster.TILE_PX
        val bmp = RainRadar.coverageTile(ix, RainForecaster.ZOOM, x / t, y / t) ?: return true
        return (bmp.getPixel(x % t, y % t) ushr 24) < 128
    }

    private fun load(ix: RainRadar.Index, frame: RainRadar.Frame, cx: Int, cy: Int): RainGrid? {
        val t = RainForecaster.TILE_PX
        val n = 1 shl RainForecaster.ZOOM
        val left = cx - HALF_PX
        val top = cy - HALF_PX
        val size = HALF_PX * 2
        val out = IntArray(size * size)
        for (ty in Math.floorDiv(top, t)..Math.floorDiv(top + size - 1, t)) {
            if (ty !in 0 until n) continue
            for (tx in Math.floorDiv(left, t)..Math.floorDiv(left + size - 1, t)) {
                val bmp: Bitmap = RainRadar.dataTile(ix, frame, RainForecaster.ZOOM, Math.floorMod(tx, n), ty)
                    ?: return null
                val px = IntArray(t * t)
                bmp.getPixels(px, 0, t, 0, 0, t, t)
                for (y in maxOf(top, ty * t) until minOf(top + size, (ty + 1) * t)) {
                    for (x in maxOf(left, tx * t) until minOf(left + size, (tx + 1) * t)) {
                        out[(y - top) * size + (x - left)] = RainPalette.dbz(px[(y - ty * t) * t + (x - tx * t)])
                    }
                }
            }
        }
        return RainGrid(left, top, size, out)
    }

    private fun onResult(hit: RainHit?) {
        publish(hit)
        val ctx = app ?: return
        if (!gate.shouldAlert(hit, SystemClock.elapsedRealtime())) return
        val text = describe(ctx, hit!!)
        LogBus.log("[RAIN] alert: $text")
        notify(ctx, text)
        if (MapPrefs.voicePrompts(ctx)) speak(ctx, spoken(ctx, hit))
    }

    private fun publish(hit: RainHit?) {
        current = hit
        for (l in listeners) l(hit)
    }

    /** "Heavy rain ahead · 12 km · 15 min" */
    fun describe(ctx: Context, hit: RainHit): String {
        val what = ctx.getString(
            when {
                hit.minutes <= 1 -> if (hit.heavy) R.string.rain_heavy_here else R.string.rain_here
                hit.distanceM != null -> if (hit.heavy) R.string.rain_heavy_ahead else R.string.rain_ahead
                else -> if (hit.heavy) R.string.rain_heavy_coming else R.string.rain_coming
            },
        )
        if (hit.minutes <= 1) return what
        val dist = hit.distanceM?.let { " · " + GpxNav.formatDistance(it, MapPrefs.units(ctx)) } ?: ""
        return what + dist + " · " + ctx.getString(R.string.rain_about_min, hit.minutes)
    }

    private fun spoken(ctx: Context, hit: RainHit): String {
        val res = when {
            hit.minutes <= 1 -> return ctx.getString(if (hit.heavy) R.string.rain_heavy_here else R.string.rain_here)
            hit.distanceM != null -> if (hit.heavy) R.string.rain_say_heavy_ahead else R.string.rain_say_ahead
            else -> if (hit.heavy) R.string.rain_say_heavy_coming else R.string.rain_say_coming
        }
        return ctx.getString(res, hit.minutes)
    }

    private fun notify(ctx: Context, text: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, ctx.getString(R.string.rain_channel), NotificationManager.IMPORTANCE_HIGH),
            )
            val open = PendingIntent.getActivity(
                ctx, 6,
                Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            nm.notify(
                NOTIF_ID,
                Notification.Builder(ctx, CHANNEL_ID)
                    .setContentTitle(text)
                    .setContentText(ctx.getString(R.string.rain_notif_text))
                    .setSmallIcon(R.drawable.ic_rain)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setTimeoutAfter(30 * 60_000L)
                    .build(),
            )
        } catch (e: Exception) {
            LogBus.log("[RAIN] notification failed: $e")
        }
    }

    /** Own speech client: it queues behind turn prompts instead of cutting them off. */
    private fun speak(ctx: Context, text: String) {
        if (ttsReady) {
            tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "rain")
            return
        }
        pendingSpeech = text
        if (tts != null) return
        tts = TextToSpeech(ctx) { status ->
            main.post {
                val t = tts ?: return@post
                if (status != TextToSpeech.SUCCESS) {
                    LogBus.log("[RAIN] voice unavailable")
                    return@post
                }
                t.language = Locale.getDefault()
                ttsReady = true
                pendingSpeech?.let { t.speak(it, TextToSpeech.QUEUE_ADD, null, "rain") }
                pendingSpeech = null
            }
        }
    }

    private fun logOnce(msg: String) {
        if (msg == lastLog) return
        lastLog = msg
        LogBus.log("[RAIN] $msg")
    }
}
