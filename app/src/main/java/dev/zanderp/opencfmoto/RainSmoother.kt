// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Redraws RainViewer tiles sharply past zoom 7, where the map would only stretch their pixels into
 * squares: colours → rain strength, smooth interpolation, → colours again. It invents no detail;
 * the strengths stay those of the original image.
 *
 * Runs as an interceptor of MapLibre's HTTP client, so MapLibre keeps doing the tile loading.
 */
object RainSmoother : Interceptor {
    /** Deepest zoom drawn here; 8 output pixels per radar pixel, which the map may stretch further. */
    const val MAX_ZOOM = 10
    private const val SRC = 512
    private const val OUT = 512
    private const val MARK = "/smooth3/"
    private val PATH = Regex("""^(/.+)/smooth3/(-?\d+)_(-?\d+)/(\d+)/(\d+)/(\d+)\.png$""")
    private val PNG = "image/png".toMediaType()

    /** One radar tile as rain strength; 0.25 MB each. */
    private val fields = LruCache<String, ByteArray>(32)
    private val locks = Array(64) { Any() }

    fun urlTemplate(host: String, frame: RainRadar.Frame): String = 
        "$host${frame.path}$MARK${frame.shiftX}_${frame.shiftY}/{z}/{x}/{y}.png"

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val m = request.url.takeIf { it.host.endsWith(".rainviewer.com") }
            ?.let { PATH.matchEntire(it.encodedPath) } ?: return chain.proceed(request)
        val base = "https://${request.url.host}${m.groupValues[1]}"
        val shiftX = m.groupValues[2].toInt()
        val shiftY = m.groupValues[3].toInt()
        val z = m.groupValues[4].toInt()
        val x = m.groupValues[5].toInt()
        val y = m.groupValues[6].toInt()
        // The map moved on: don't hold up the tiles it wants now.
        val checkCanceled = { if (chain.call().isCanceled()) throw IOException("Canceled") }
        val png = if (z <= RainRadar.MAX_ZOOM && shiftX == 0 && shiftY == 0) {
            // Sharp enough as it is: only the colours change.
            val f = field(RainRadar.smoothTileUrl(base, z, x, y), checkCanceled)
            checkCanceled()
            png(IntArray(f.size) { RainPalette.color(f[it].toFloat()) }, SRC)
        } else {
            draw(base, z, x, y, shiftX, shiftY, checkCanceled)
        }
        return Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            // A radar image never changes once published.
            .header("Cache-Control", "max-age=7200")
            .body(png.toResponseBody(PNG))
            .build()
    }

    private fun draw(
        base: String, z: Int, x: Int, y: Int, shiftX: Int, shiftY: Int, checkCanceled: () -> Unit,
    ): ByteArray {
        val from = minOf(z, RainRadar.MAX_ZOOM)
        val span = SRC shr (z - from)
        val scale = 1f / (1 shl (RainRadar.MAX_ZOOM - from))
        val left = x * span - (shiftX * scale).roundToInt()
        val top = y * span - (shiftY * scale).roundToInt()
        val n = 1 shl from
        val near = HashMap<Int, ByteArray?>()
        fun at(px: Int, py: Int): Int {
            val ty = Math.floorDiv(py, SRC)
            if (ty !in 0 until n) return RainPalette.NONE
            val tx = Math.floorMod(Math.floorDiv(px, SRC), n)
            val f = near.getOrPut(ty * n + tx) {
                field(RainRadar.smoothTileUrl(base, from, tx, ty), checkCanceled)
            }!!
            return f[Math.floorMod(py, SRC) * SRC + Math.floorMod(px, SRC)].toInt()
        }
        val argb = if (span == OUT) {
            // Sharp enough as it is: only move it.
            IntArray(OUT * OUT) { RainPalette.color(at(left + it % OUT, top + it / OUT).toFloat()) }
        } else {
            render(left, top, span, OUT, ::at)
        }
        checkCanceled()
        return png(argb, OUT)
    }

    private fun png(argb: IntArray, size: Int): ByteArray {
        val bmp = Bitmap.createBitmap(argb, size, size, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream(32 * 1024)
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    /** Through the map's own client, which keeps its connection open. */
    private fun download(url: String): ByteArray {
        val request = Request.Builder().url(url).header("User-Agent", AppHttp.USER_AGENT).build()
        AppHttp.mapLibreOkHttpClient().newCall(request).execute().use { res ->
            val body = res.body
            if (!res.isSuccessful || body == null) throw IOException("radar tile: HTTP ${res.code}")
            if (body.contentLength() > RainRadar.MAX_TILE_BYTES) throw IOException("radar tile too large")
            return body.bytes()
        }
    }

    private fun field(url: String, checkCanceled: () -> Unit): ByteArray = synchronized(locks[Math.floorMod(url.hashCode(), locks.size)]) {
        fields.get(url)?.let { return it }
        checkCanceled()
        val bytes = download(url)
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        if (bmp == null || bmp.width != SRC || bmp.height != SRC) throw IOException("bad radar tile")
        val px = IntArray(SRC * SRC)
        bmp.getPixels(px, 0, SRC, 0, 0, SRC, SRC)
        bmp.recycle()
        // A tile holds under 90 colours: remember them without a boxed lookup per pixel.
        val keys = IntArray(1024)
        val levels = ByteArray(1024) { RainPalette.NONE.toByte() } // colour 0 = no echo
        val out = ByteArray(px.size) { i ->
            val c = px[i]
            val slot = (c * -1640531527) ushr 22
            if (keys[slot] != c) {
                keys[slot] = c
                levels[slot] = RainPalette.level(c).toByte()
            }
            levels[slot]
        }
        fields.put(url, out)
        out
    }

    /**
     * [span] radar pixels from ([left], [top]), drawn as [size] × [size] ARGB. Cubic B-spline: it
     * has no overshoot, so it never shows more rain than its surroundings hold.
     */
    internal fun render(left: Int, top: Int, span: Int, size: Int, at: (Int, Int) -> Int): IntArray {
        var wet = false
        val v = spline(span, span, size, size) { x, y ->
            at(left + x, top + y).also { if (it != RainPalette.NONE) wet = true }.toFloat()
        }
        return if (wet) IntArray(v.size) { RainPalette.color(v[it]) } else IntArray(v.size)
    }

    /** [at] is asked for up to 2 pixels outside the grid. */
    private inline fun spline(w: Int, h: Int, outW: Int, outH: Int, at: (Int, Int) -> Float): FloatArray {
        val sw = w + 4
        val sh = h + 4
        val src = FloatArray(sw * sh)
        for (r in 0 until sh) for (c in 0 until sw) src[r * sw + c] = at(c - 2, r - 2)
        val (fx, wx) = weights(w, outW)
        val (fy, wy) = weights(h, outH)
        val rows = FloatArray(sh * outW)
        for (r in 0 until sh) for (i in 0 until outW) {
            var s = 0f
            for (k in 0..3) s += wx[i * 4 + k] * src[r * sw + fx[i] + k]
            rows[r * outW + i] = s
        }
        val out = FloatArray(outW * outH)
        for (j in 0 until outH) for (i in 0 until outW) {
            var s = 0f
            for (k in 0..3) s += wy[j * 4 + k] * rows[(fy[j] + k) * outW + i]
            out[j * outW + i] = s
        }
        return out
    }

    private fun weights(span: Int, size: Int): Pair<IntArray, FloatArray> {
        val first = IntArray(size)
        val weight = FloatArray(size * 4)
        for (i in 0 until size) {
            val p = (i + 0.5f) * span / size - 0.5f
            val f = floor(p)
            val t = p - f
            first[i] = f.toInt() + 1 // f - 1, shifted by the 2 pixel margin
            weight[i * 4] = (1 - t) * (1 - t) * (1 - t) / 6
            weight[i * 4 + 1] = (3 * t * t * t - 6 * t * t + 4) / 6
            weight[i * 4 + 2] = (-3 * t * t * t + 3 * t * t + 3 * t + 1) / 6
            weight[i * 4 + 3] = t * t * t / 6
        }
        return first to weight
    }
}
