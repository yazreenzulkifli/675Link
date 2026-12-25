// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Live rain radar from RainViewer (https://www.rainviewer.com/api.html): the last 2 hours in
 * 10-minute steps, as map tiles up to zoom 7. Free for personal / small community use, with a
 * visible credit; there are no forecast frames, so [RainForecaster] extrapolates from past ones.
 *
 * Everything here goes through [AppHttp] so it uses mobile data while bound to the bike's Wi‑Fi.
 */
object RainRadar {
    const val MAX_ZOOM = 7
    /** The layer fades from [OPACITY_FAR] to a light tint so roads stay readable while riding. */
    const val FADE_FROM_ZOOM = 9f
    const val FADE_TO_ZOOM = 13f
    const val OPACITY_FAR = 0.6f
    const val OPACITY_NEAR = 0.22f
    /** The radar screen has a plain grey map and is about the rain, so it is drawn stronger there. */
    const val RADAR_OPACITY_FAR = 0.8f
    const val RADAR_OPACITY_NEAR = 0.5f
    /** The radar screen opens this far around the rider. */
    const val VIEW_RADIUS_M = 8_000.0
    /** The replay jumps from one half hour to the next, like Rain Alarm's. */
    private const val REPLAY_STEP_SEC = 1_800L
    const val SITE_URL = "https://www.rainviewer.com/"
    const val RAIN_ALARM_URL = "https://www.rain-alarm.com/"
    private const val INDEX_URL = "https://api.rainviewer.com/public/weather-maps.json"
    private const val DEFAULT_HOST = "https://tilecache.rainviewer.com"
    /** "Universal Blue" — the only colour scheme the free API still serves. */
    private const val COLOR = 2
    private const val INDEX_FRESH_MS = 3 * 60_000L
    private const val RETRY_MS = 30_000L
    const val MAX_TILE_BYTES = 2 * 1024 * 1024

    /** Over Malaysia an image shows the rain from this long before its label; see [lagSec]. */
    private const val MALAYSIA_LAG_SEC = 10 * 60L

    /**
     * How much older the rain in an image is than the time RainViewer gives it. Measured in
     * December 2026 against Rain Alarm, so both show the same rain at the same time. MET Malaysia
     * stamps that rain another 10 minutes earlier. Other countries haven't been measured.
     */
    fun lagSec(lat: Double, lon: Double): Long =
        if (lat in 0.5..8.0 && lon in 99.0..119.5) MALAYSIA_LAG_SEC else 0L

    /** [shiftX], [shiftY]: rain moved forward this many zoom-7 pixels (512 px tiles) to estimate now. */
    data class Frame(val timeSec: Long, val path: String, val shiftX: Int = 0, val shiftY: Int = 0, val estimate: Boolean = false) {
        val key: String get() = if (estimate) "$path@$shiftX,$shiftY" else path
    }

    /** [now] is the newest image moved to the present, when that could be worked out. */
    data class Index(val host: String, val frames: List<Frame>, val lagSec: Long = 0L, val now: Frame? = null) {
        val latest: Frame get() = frames.last()
        val live: Frame get() = now ?: latest
        /** The half hours of the last 2 hours, ending on [live]. */
        val replay: List<Frame> get() = frames.filter { it != live && seenAtSec(it) % REPLAY_STEP_SEC == 0L } + live
        /** When the rain in [f] was really there. */
        fun seenAtSec(f: Frame): Long = f.timeSec - lagSec
    }

    /** Shared by the map layer and the rain alert, so a tile is never fetched twice at once. */
    val io: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "rain-radar").apply { isDaemon = true }
    }

    @Volatile var index: Index? = null
        private set
    private var indexAtMs = 0L
    private var lastTryMs = 0L

    private val tiles = object : LruCache<String, Bitmap>(16 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    /** Blocking. Returns the newest list we have, or null when none was ever loaded. */
    @Synchronized
    fun refresh(): Index? {
        val now = System.currentTimeMillis()
        if (now - indexAtMs in 0 until INDEX_FRESH_MS || now - lastTryMs in 0 until RETRY_MS) return index
        lastTryMs = now
        try {
            parseIndex(AppHttp.getText(INDEX_URL))?.let {
                index = it
                indexAtMs = now
            }
        } catch (e: Exception) {
            LogBus.log("[RAIN] radar list failed: $e")
        }
        return index
    }

    internal fun parseIndex(json: String): Index? {
        val root = JSONObject(json)
        val past = root.optJSONObject("radar")?.optJSONArray("past") ?: return null
        val frames = (0 until past.length()).mapNotNull { i ->
            val o = past.optJSONObject(i) ?: return@mapNotNull null
            val time = o.optLong("time")
            val path = o.optString("path")
            if (time <= 0L || !path.startsWith("/")) null else Frame(time, path)
        }.sortedBy { it.timeSec }
        if (frames.isEmpty()) return null
        val host = root.optString("host").takeIf {
            it.startsWith("https://") && it.removePrefix("https://").endsWith(".rainviewer.com")
        } ?: DEFAULT_HOST
        return Index(host, frames)
    }

    /** RainViewer's own smoothed 512 px tile; [base] is host + frame path. */
    fun smoothTileUrl(base: String, z: Int, x: Int, y: Int): String = "$base/512/$z/$x/$y/$COLOR/1_1.png"

    /** Blocking. Unsmoothed 256 px tile whose colours map exactly to dBZ ([RainPalette]). */
    fun dataTile(ix: Index, frame: Frame, z: Int, x: Int, y: Int): Bitmap? =
        tile("${ix.host}${frame.path}/256/$z/$x/$y/$COLOR/0_0.png")

    /** Blocking. Opaque pixels have no radar coverage. */
    fun coverageTile(ix: Index, z: Int, x: Int, y: Int): Bitmap? =
        tile("${ix.host}/v2/coverage/0/256/$z/$x/$y/0/0_0.png")

    private fun tile(url: String): Bitmap? {
        tiles.get(url)?.let { return it }
        return try {
            val bytes = AppHttp.getBytes(url, maxBytes = MAX_TILE_BYTES)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { tiles.put(url, it) }
        } catch (e: Exception) {
            LogBus.log("[RAIN] tile failed: $e")
            null
        }
    }
}
