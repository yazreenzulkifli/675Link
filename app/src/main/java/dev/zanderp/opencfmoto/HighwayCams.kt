// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import org.json.JSONArray
import java.io.IOException

/**
 * Malaysian highway CCTV stills, as shown on https://www.jalanow.com (about 6 cameras per highway,
 * a new photo roughly every minute). Not an official API: it can change or stop at any time.
 *
 * The numbered files are reshuffled between cameras, so a photo's name is only right together with
 * the index it was published with. [load] therefore reads the index before and after the photos.
 */
object HighwayCams {
    const val SITE_URL = "https://www.jalanow.com/malaysia-highways-live-traffic-cameras.htm"
    const val REFRESH_MS = 60_000L
    /** Older photos are marked, so a stopped feed is not mistaken for the road right now. */
    const val OLD_AFTER_MS = 10 * 60_000L
    private const val BASE = "https://c1.fgies.com"
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val TRIES = 2
    private val SAFE_FILE = Regex("[A-Za-z0-9_-]+\\.jpe?g", RegexOption.IGNORE_CASE)

    data class Highway(val folder: String, val code: String, val name: String) {
        val label: String get() = "$code · $name"
    }

    /** [id] is the camera's own name at the source and stays the same when [file] is reshuffled. */
    data class Camera(val file: String, val name: String, val id: String)

    /**
     * [publishedAtMs] is when the site last copied the photo, which can be minutes after the camera
     * took it, so it only proves a photo is old, never that it is fresh. [ageMs] is the time since
     * then by the server's clock, so a wrong phone clock does not matter.
     */
    class Photo(val jpeg: ByteArray, val publishedAtMs: Long, val ageMs: Long) {
        val old: Boolean get() = ageMs > OLD_AFTER_MS
    }

    /** [photo] is null when only this camera failed. */
    data class Shot(val camera: Camera, val photo: Photo?)

    val HIGHWAYS = listOf(
        Highway("3PLS", "E1/E2", "PLUS North"),
        Highway("3SPL", "E2", "PLUS South"),
        Highway("3NKVE", "E1", "NKVE"),
        Highway("3LINK2", "E3", "Second Link (LINK2)"),
        Highway("3KESAS", "E5", "KESAS Shah Alam"),
        Highway("3ELT", "E6", "ELITE"),
        Highway("3CKH", "E7", "GRANSAGA Cheras–Kajang"),
        Highway("3KLK", "E8", "KL–Karak"),
        Highway("3LPT1", "E8", "LPT East Coast"),
        Highway("3LPT2", "E8", "LPT2 East Coast"),
        Highway("3BES", "E9", "BESRAYA"),
        Highway("3NPE", "E10", "NPE"),
        Highway("3LDP", "E11", "LDP Damansara–Puchong"),
        Highway("3AKL", "E12", "AKLEH"),
        Highway("3LKSA", "E13", "LKSA Kemuning–Shah Alam"),
        Highway("3DASH", "E13", "DASH Damansara–Shah Alam"),
        Highway("3LLB", "E17", "LLB"),
        Highway("3SILK", "E18", "SILK Kajang"),
        Highway("3SUKE", "E19", "SUKE"),
        Highway("3MEX", "E20", "MEX"),
        Highway("3LKS", "E21", "LEKAS Kajang–Seremban"),
        Highway("3SDE", "E22", "SDE"),
        Highway("3SPRINT", "E23", "SPRINT"),
        Highway("3LATAR", "E25", "LATAR"),
        Highway("3SKVE", "E26", "SKVE"),
        Highway("3EKVE", "E27", "EKVE"),
        Highway("3NNKSB", "E30", "NNKSB"),
        Highway("3WCE", "E32", "WCE West Coast"),
        Highway("3DUKE", "E33", "DUKE"),
        Highway("3GCE", "E35", "Guthrie Corridor (GCE)"),
        Highway("3SMART", "E38", "SMART Tunnel"),
        Highway("3SPE", "E39", "SPE Setiawangsa–Pantai"),
    )

    /** Blocking; throws when the highway cannot be loaded at all. */
    fun load(highway: Highway): List<Shot> = load(
        index = { parseIndex(AppHttp.getText("$BASE/${highway.folder}/latest.json?t=${System.currentTimeMillis()}")) },
        photo = { fetchPhoto("$BASE/${highway.folder}/${it.file}?t=${System.currentTimeMillis()}") },
    )

    internal fun load(index: () -> List<Camera>, photo: (Camera) -> Photo): List<Shot> {
        var before = index()
        repeat(TRIES) {
            if (before.isEmpty()) throw IOException("No cameras listed")
            val shots = before.map { cam ->
                Shot(cam, try { photo(cam) } catch (_: IOException) { null })
            }
            val after = index()
            if (after == before) return shots.sortedBy { it.camera.name }
            before = after
        }
        throw IOException("Camera list kept changing")
    }

    private fun parseIndex(json: String): List<Camera> {
        val arr = try { JSONArray(json) } catch (e: org.json.JSONException) { throw IOException("Bad camera list", e) }
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            camera(o.optString("file"), o.optString("name"), o.optString("original"))
        }
    }

    internal fun camera(file: String, name: String, original: String): Camera? {
        if (!SAFE_FILE.matches(file)) return null
        val id = original.ifBlank { name }.ifBlank { return null }
        return Camera(file, name.trim().ifBlank { id }, id)
    }

    /** "SHAH ALAM KM9.45 SB" → ("SHAH ALAM KM9.45", "SB"); no direction → null. */
    internal fun splitDirection(name: String): Pair<String, String?> {
        val dir = name.substringAfterLast(' ', "")
        return if (dir in setOf("NB", "SB", "EB", "WB")) name.substringBeforeLast(' ').trim() to dir else name to null
    }

    private fun fetchPhoto(url: String): Photo {
        val conn = AppHttp.openUrl(url).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            useCaches = false
            setRequestProperty("User-Agent", AppHttp.USER_AGENT)
        }
        try {
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
            val now = conn.date.takeIf { it > 0 } ?: System.currentTimeMillis()
            // No date from the server → treat as old rather than claim it is fresh.
            val published = conn.lastModified
            val out = java.io.ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) throw IOException("Photo too large")
                }
            }
            return Photo(out.toByteArray(), published, if (published > 0) (now - published).coerceAtLeast(0) else Long.MAX_VALUE)
        } finally {
            conn.disconnect()
        }
    }
}
