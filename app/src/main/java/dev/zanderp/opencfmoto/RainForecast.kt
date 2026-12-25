// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** RainViewer "Universal Blue" colours → radar reflectivity (dBZ). */
object RainPalette {
    private const val FIRST_DBZ = 15
    private val RGB = intArrayOf(
        0x88ddee, 0x6cd1eb, 0x51c5e8, 0x36bae5, 0x1baee2, 0x00a3e0, 0x009ad5, 0x0091ca, 0x0088bf, 0x007fb4,
        0x0077aa, 0x0070a3, 0x00699c, 0x006295, 0x005b8e, 0x005588, 0x005180, 0x004e78, 0x004a70, 0x004768,
        0xffee00, 0xffe000, 0xffd200, 0xffc500, 0xffb700, 0xffaa00, 0xff9f00, 0xff9500, 0xff8b00, 0xff8100,
        0xff4400, 0xf23600, 0xe62800, 0xd91b00, 0xcd0d00, 0xc10000, 0xa80000, 0x8f0000, 0x760000, 0x5d0000,
        0xffaaff, 0xff9fff, 0xff95ff, 0xff8bff, 0xff81ff, 0xff77ff, 0xff6cff, 0xff62ff, 0xff58ff, 0xff4eff,
        0xffffff,
    )

    /** Light rain is drawn green: RainViewer's light blue is too close to medium rain and the sea. */
    private const val LIGHT_FROM = 0xa6e88f
    private const val LIGHT_TO = 0x2fa84f

    /**
     * Name and first / last colour of each strength, weakest first. Edges in dBZ: under 15 (beige,
     * mostly doesn't reach the ground), 15 (~0.3 mm/h), 25 (~1.3), 35 (~6), 45 and up (~24, thunderstorm).
     */
    val LEGEND = listOf(
        Triple(R.string.rain_level_cloud, 0xe4ddc8, 0xded097),
        Triple(R.string.rain_level_light, LIGHT_FROM, LIGHT_TO),
        Triple(R.string.rain_level_medium, RGB[10], RGB[19]),
        Triple(R.string.rain_level_heavy, RGB[20], RGB[29]),
        Triple(R.string.rain_level_storm, RGB[30], RGB[39]),
    )

    /** 0 for "nothing worth calling rain": the scheme draws everything under 15 dBZ see-through. */
    fun dbz(argb: Int): Int {
        if ((argb ushr 24) < 250) return 0
        var best = 0
        var bestD = Int.MAX_VALUE
        for (i in RGB.indices) {
            val c = RGB[i]
            val d = abs((argb shr 16 and 255) - (c shr 16 and 255)) +
                abs((argb shr 8 and 255) - (c shr 8 and 255)) + abs((argb and 255) - (c and 255))
            if (d < bestD) { bestD = d; best = i }
            if (d == 0) break
        }
        return FIRST_DBZ + best
    }

    /** No echo at all, for [level] and [color]. */
    const val NONE = -11

    /** Beige under-15 dBZ echoes, from -10 dBZ up. Only their opacity tells them apart safely. */
    private val FAINT = longArrayOf(
        0x63615914, 0x66635a19, 0x69665c1e, 0x6c685d24, 0x6f6b5f29, 0x726e612e, 0x75706234, 0x78736439,
        0x7c75653e, 0x7f786744, 0x827b6949, 0x857d6a4e, 0x88806c54, 0x8b826d59, 0x8e856f5e, 0x92887164,
        0x9e93756e, 0xaa9e7978, 0xb6a97e82, 0xc2b4828c, 0xcec08796, 0xd2c48ba0, 0xd6c88faa, 0xdacc93b4,
        0xded097be,
    )

    /** ARGB each whole level is drawn in, starting at [NONE]. */
    private val LEVELS = IntArray(1 + FAINT.size + RGB.size) { i ->
        when {
            i == 0 -> (FAINT[0] shr 8).toInt()
            i <= FAINT.size -> FAINT[i - 1].let { ((it and 255) shl 24 or (it shr 8)).toInt() }
            i <= FAINT.size + 10 -> {
                val f = (i - 1 - FAINT.size) / 9f
                fun mix(s: Int) = ((LIGHT_FROM shr s and 255) * (1 - f) + (LIGHT_TO shr s and 255) * f + 0.5f).toInt() shl s
                0xFF000000.toInt() or mix(16) or mix(8) or mix(0)
            }
            else -> 0xFF000000.toInt() or RGB[i - 1 - FAINT.size]
        }
    }

    /** Level of a RainViewer colour. Like [dbz], but keeps the faint echoes; for drawing only. */
    fun level(argb: Int): Int {
        val a = argb ushr 24
        if (a >= 250) return dbz(argb)
        if (a < 10) return NONE
        return FAINT.indices.minByOrNull { abs((FAINT[it] and 255).toInt() - a) }!! + NONE + 1
    }

    /** Colour of a level that may lie between two whole ones. */
    fun color(level: Float): Int {
        val p = (level - NONE).coerceIn(0f, LEVELS.size - 1f)
        val i = p.toInt()
        val f = p - i
        val a = LEVELS[i]
        if (f < 0.004f) return if (i == 0) 0 else a
        val b = LEVELS[i + 1]
        fun mix(s: Int) = ((a ushr s and 255) + ((b ushr s and 255) - (a ushr s and 255)) * f + 0.5f).toInt() shl s
        return mix(24) or mix(16) or mix(8) or mix(0)
    }
}

/** Square patch of radar in global zoom-7 pixels; [dbz] is row-major from ([left], [top]). */
class RainGrid(val left: Int, val top: Int, val size: Int, val dbz: IntArray) {
    fun at(x: Int, y: Int): Int {
        val c = x - left
        val r = y - top
        return if (c in 0 until size && r in 0 until size) dbz[r * size + c] else 0
    }
}

/** Rider in global pixels plus velocity in km/h (east / north); zero when parked. */
data class RainRider(val lat: Double, val lon: Double, val eastKmh: Double = 0.0, val northKmh: Double = 0.0)

data class RainHit(
    /** 0 = raining here now. */
    val minutes: Int,
    /** How far the rider will have gone when they meet it; null when parked. */
    val distanceM: Double?,
    val heavy: Boolean,
)

/**
 * Short-range rain prediction: measure how the rain moved between two past radar images, slide
 * it forward, and walk the rider forward along their current course until the two meet.
 */
object RainForecaster {
    const val ZOOM = 7
    const val TILE_PX = 256
    const val WORLD_PX = TILE_PX shl ZOOM
    const val HORIZON_MIN = 30
    /** ~0.6 mm/h: light but real rain. Lower echoes are often clutter or never reach the road. */
    const val RAIN_DBZ = 20
    /** ~12 mm/h. */
    const val HEAVY_DBZ = 40
    private const val MAX_STORM_KMH = 90.0
    private const val MIN_RIDE_KMH = 12.0
    private const val MATCH_HALF_PX = 64

    /** Rain movement in pixels per minute. */
    data class Motion(val dx: Double, val dy: Double)

    fun pxX(lon: Double): Double = (lon + 180.0) / 360.0 * WORLD_PX
    fun pxY(lat: Double): Double =
        (1.0 - asinh(tan(Math.toRadians(lat.coerceIn(-85.0, 85.0)))) / PI) / 2.0 * WORLD_PX

    fun kmPerPx(lat: Double): Double =
        40_075.017 / WORLD_PX * cos(Math.toRadians(lat)).coerceAtLeast(0.05)

    /** Best match of [new] against shifted [old]; no movement when the match is weak. */
    fun motion(old: RainGrid, new: RainGrid, minutes: Double, lat: Double): Motion {
        val still = Motion(0.0, 0.0)
        if (minutes < 5) return still
        val cx = new.left + new.size / 2
        val cy = new.top + new.size / 2
        val xs = ArrayList<Int>()
        val ys = ArrayList<Int>()
        val vs = ArrayList<Int>()
        var sumNew = 0.0
        for (y in cy - MATCH_HALF_PX until cy + MATCH_HALF_PX) {
            for (x in cx - MATCH_HALF_PX until cx + MATCH_HALF_PX) {
                val v = new.at(x, y)
                if (v >= RAIN_DBZ) { xs += x; ys += y; vs += v; sumNew += v.toDouble() * v }
            }
        }
        if (xs.size < 12) return still
        val reach = (MAX_STORM_KMH * minutes / 60.0 / kmPerPx(lat)).roundToInt().coerceIn(1, 32)
        val px = xs.toIntArray()
        val py = ys.toIntArray()
        val pv = vs.toIntArray()
        var best = 0.0
        var bestScore = 0.0
        var bx = 0
        var by = 0
        for (sy in -reach..reach) for (sx in -reach..reach) {
            var cross = 0.0
            var sumOld = 0.0
            for (i in px.indices) {
                val o = old.at(px[i] - sx, py[i] - sy)
                if (o < RAIN_DBZ) continue
                cross += o.toDouble() * pv[i]
                sumOld += o.toDouble() * o
            }
            if (sumOld == 0.0) continue
            // Overlap counts missing pixels against the shift; the small distance penalty keeps
            // big featureless areas from "moving" at random.
            val score = cross / sqrt(sumOld * sumNew)
            val ranked = score - 0.05 * hypot(sx.toDouble(), sy.toDouble()) / reach
            if (ranked > best) { best = ranked; bestScore = score; bx = sx; by = sy }
        }
        if (bestScore < 0.3) return still // tropical showers change shape a lot in 20 minutes
        return Motion(bx / minutes, by / minutes)
    }

    /** First rain the rider meets within [horizonMin], or null; 0 asks only about right now. */
    fun forecast(
        grid: RainGrid, motion: Motion, frameAgeMin: Double, rider: RainRider, horizonMin: Int = HORIZON_MIN,
    ): RainHit? {
        val km = kmPerPx(rider.lat)
        val speed = hypot(rider.eastKmh, rider.northKmh)
        val riding = speed >= MIN_RIDE_KMH
        val vx = if (riding) rider.eastKmh / 60.0 / km else 0.0
        val vy = if (riding) -rider.northKmh / 60.0 / km else 0.0
        val x0 = pxX(rider.lon)
        val y0 = pxY(rider.lat)
        fun peak(m: Int): Int {
            val lead = m + frameAgeMin
            val x = floor(x0 + vx * m - motion.dx * lead).toInt()
            val y = floor(y0 + vy * m - motion.dy * lead).toInt()
            var wet = 0
            var max = 0
            for (oy in -1..1) for (ox in -1..1) {
                val v = grid.at(x + ox, y + oy)
                if (v >= RAIN_DBZ) wet++
                if (v > max) max = v
            }
            // One lone pixel is usually noise.
            return if (wet >= 2) max else 0
        }
        val first = (0..horizonMin).firstOrNull { peak(it) > 0 } ?: return null
        val worst = (first..(first + 5).coerceAtMost(horizonMin)).maxOf { peak(it) }
        return RainHit(
            minutes = first,
            distanceM = if (riding) speed / 60.0 * first * 1000.0 else null,
            heavy = worst >= HEAVY_DBZ,
        )
    }

    /** Velocity from course and speed, as [RainRider] wants it. */
    fun rider(lat: Double, lon: Double, speedKmh: Double, bearingDeg: Double): RainRider {
        val b = Math.toRadians(bearingDeg)
        return RainRider(lat, lon, speedKmh * sin(b), speedKmh * cos(b))
    }
}

/** Decides when a rain prediction deserves a new alert, so one shower speaks up only once. */
class RainAlertGate {
    private var alerted = false
    private var alertedHeavy = false
    private var lastHitMs = 0L

    fun shouldAlert(hit: RainHit?, nowMs: Long): Boolean {
        if (alerted && nowMs - lastHitMs > DRY_RESET_MS) {
            alerted = false
            alertedHeavy = false
        }
        if (hit == null) return false
        lastHitMs = nowMs
        if (alerted && (alertedHeavy || !hit.heavy)) return false
        alerted = true
        alertedHeavy = hit.heavy
        return true
    }

    companion object {
        const val DRY_RESET_MS = 15 * 60_000L
    }
}
