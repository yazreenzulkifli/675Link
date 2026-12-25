// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min

/** Draws the ride overlay (stats, route line, app name) on a transparent bitmap for sharing. */
object TripShareOverlay {
    const val WIDTH = 1080
    private const val STAT_H = 200
    private const val DATE_H = 90
    private const val COLUMN_W = 480f
    private const val ROUTE_H = 540
    private const val BRAND_H = 160
    private const val LOGO_W = 300f
    internal const val CYAN = 0xFF00B4D8.toInt()
    internal const val SHADOW = 0xB3000000.toInt()

    /** Things the rider can show or hide. All of them come from the recorded track. */
    enum class Item(val label: Int, val onByDefault: Boolean) {
        DISTANCE(R.string.trip_distance, true),
        TIME(R.string.trips_stat_time, true),
        AVG(R.string.trip_avg_speed, true),
        MAX(R.string.trip_max_speed, true),
        RIDES(R.string.trip_share_rides, true),
        TOTAL(R.string.trip_share_total_time, false),
        STOPPED(R.string.trip_share_stopped, false),
        DATE(R.string.trip_share_date, false),
        TOP_POINT(R.string.trip_share_top_point, false),
        GRAPH(R.string.trip_share_graph, true);

        /** A plain number, as opposed to the date line or something drawn on the route. */
        val isStat get() = this != DATE && this != TOP_POINT && this != GRAPH
    }

    /** The text for [item], or null when this ride has no usable value for it. */
    fun valueOf(share: RideShare, item: Item): String? {
        val trip = share.total
        val totalMs = trip.end - trip.start
        return when (item) {
            Item.DISTANCE -> distanceText(trip)
            Item.TIME -> timeText(trip.movingTimeMs)
            Item.AVG -> trip.plausibleAvgKmh?.let { "$it km/h" }
            Item.MAX -> trip.maxKmh.takeIf { it > 0 }?.let { "$it km/h" }
            Item.RIDES -> share.rides.size.takeIf { it > 1 }?.toString()
            Item.TOTAL -> totalMs.takeIf { it >= trip.movingTimeMs && it > 0 }?.let(::timeText)
            Item.STOPPED -> (totalMs - trip.movingTimeMs).takeIf { it >= 0 }?.let(::timeText)
            Item.DATE -> "${trip.dateText()} · ${trip.timeRangeText()}"
            Item.TOP_POINT -> share.routes.flatten().maxOfOrNull { it.speedMs }
                ?.takeIf { it * 3.6f >= 1f }?.let { "${(it * 3.6f).toInt()} km/h" }
            Item.GRAPH -> if (speedCurve(share.routes).isEmpty()) null else ""
        }
    }

    /** Average speed over [bins] equal stretches of the ridden distance; empty when there is too little data. */
    fun speedCurve(routes: List<List<TrackPoint>>, bins: Int = 60): FloatArray {
        val along = ArrayList<Pair<Double, Float>>()
        var total = 0.0
        for (route in routes) route.forEachIndexed { i, p ->
            if (i > 0) total += GpxNav.haversineM(route[i - 1].lat, route[i - 1].lon, p.lat, p.lon)
            along.add(total to p.speedMs)
        }
        if (along.size < 10 || total <= 0 || along.all { it.second <= 0f }) return FloatArray(0)
        val sum = FloatArray(bins)
        val count = IntArray(bins)
        for ((d, v) in along) {
            val b = (d / total * bins).toInt().coerceIn(0, bins - 1)
            sum[b] += v
            count[b]++
        }
        var last = along.first().second
        return FloatArray(bins) { b -> if (count[b] > 0) last = sum[b] / count[b]; last }
    }

    fun render(ctx: Context, share: RideShare, layout: ShareLayout, shown: Set<Item>, title: String?): Bitmap =
        if (layout == ShareLayout.CLASSIC) renderClassic(ctx, share, shown)
        else TripShareCards(ctx, share, shown, title).render(layout)

    private fun renderClassic(ctx: Context, share: RideShare, shown: Set<Item>): Bitmap {
        val date = if (Item.DATE in shown) valueOf(share, Item.DATE) else null
        val stats = Item.entries
            .filter { it in shown && it.isStat }
            .mapNotNull { item -> valueOf(share, item)?.let { ctx.getString(item.label) to it } }
        // Up to three stats stack like a story sticker; more go side by side in pairs.
        val columns = if (stats.size > 3) 2 else 1
        val rows = stats.chunked(columns)
        val dateH = if (date != null) DATE_H else 0
        val routeH = if (share.routes.isNotEmpty()) ROUTE_H else 0
        val bmp = Bitmap.createBitmap(
            WIDTH, 20 + dateH + rows.size * STAT_H + routeH + BRAND_H, Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(bmp)
        val cx = WIDTH / 2f
        val label = textPaint(42f, Typeface.create("sans-serif-medium", Typeface.NORMAL))
        val value = textPaint(if (columns == 1) 108f else 92f, Typeface.create("sans-serif", Typeface.BOLD))

        var y = 20f
        if (date != null) {
            canvas.drawText(date, cx, y + 46f, label)
            y += dateH
        }
        for (row in rows) {
            row.forEachIndexed { i, (name, text) ->
                // A lone stat in the last row sits in the middle.
                val x = if (row.size == 1) cx else cx + (i - 0.5f) * COLUMN_W
                canvas.drawText(name, x, y + 46f, label)
                canvas.drawText(text, x, y + 146f, value)
            }
            y += STAT_H
        }
        if (routeH > 0) {
            val box = RectF(cx - 380f, y + 50f, cx + 380f, y + routeH - 50f)
            drawRoute(canvas, share.routes, box, 13f, if (Item.TOP_POINT in shown) valueOf(share, Item.TOP_POINT) else null)
        }
        drawLogo(ctx, canvas, cx - LOGO_W / 2, y + routeH + 24f, LOGO_W)
        return bmp
    }

    /** Draws the 675 logo [width] wide; its height is 0.37 of that. */
    internal fun drawLogo(ctx: Context, canvas: Canvas, left: Float, top: Float, width: Float) {
        val logo = BitmapFactory.decodeResource(ctx.resources, R.drawable.logo_675_white) ?: return
        val box = RectF(left, top, left + width, top + width * logo.height / logo.width)
        val shadow = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            color = SHADOW
            maskFilter = BlurMaskFilter(8f, BlurMaskFilter.Blur.NORMAL)
        }
        // An alpha-only bitmap takes the paint's colour and blur.
        val scaled = Bitmap.createScaledBitmap(logo, box.width().toInt(), box.height().toInt(), true)
        canvas.drawBitmap(scaled.extractAlpha(), box.left, box.top + 3f, shadow)
        canvas.drawBitmap(logo, null, box, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
    }

    private fun textPaint(size: Float, face: Typeface) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = size
        typeface = face
        textAlign = Paint.Align.CENTER
        setShadowLayer(14f, 0f, 3f, SHADOW)
    }

    /**
     * Draws the routes as large as fits in [box], which should leave room for the line itself.
     * [ends] adds start and finish dots, for a picture with one route.
     */
    internal fun drawRoute(
        canvas: Canvas, routes: List<List<TrackPoint>>, box: RectF, lineWidth: Float,
        topSpeed: String?, glow: Boolean = false, ends: Pair<String, String>? = null,
    ) {
        val pts = routes.flatten()
        if (pts.isEmpty()) return
        val minLat = pts.minOf { it.lat }
        val maxLat = pts.maxOf { it.lat }
        val minLon = pts.minOf { it.lon }
        val maxLon = pts.maxOf { it.lon }
        val cosLat = cos(Math.toRadians((minLat + maxLat) / 2)).coerceAtLeast(0.2)
        val spanX = ((maxLon - minLon) * cosLat).coerceAtLeast(1e-7)
        val spanY = (maxLat - minLat).coerceAtLeast(1e-7)
        val scale = min(box.width() / spanX, box.height() / spanY)
        val left = box.centerX() - spanX * scale / 2
        val y0 = box.centerY() - spanY * scale / 2

        fun xOf(p: TrackPoint) = (left + (p.lon - minLon) * cosLat * scale).toFloat()
        fun yOf(p: TrackPoint) = (y0 + (maxLat - p.lat) * scale).toFloat()

        val path = Path()
        val blend = RouteBlend(snap = lineWidth * 1.1f)
        for (route in routes) {
            blend.add(route.map { RouteBlend.Pt(xOf(it), yOf(it)) }).forEachIndexed { i, p ->
                if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
            }
        }
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = lineWidth * if (glow) 2.2f else 1.4f
            color = if (glow) 0x9900B4D8.toInt() else 0x80000000.toInt()
            maskFilter = BlurMaskFilter(lineWidth * if (glow) 1.3f else 0.8f, BlurMaskFilter.Blur.NORMAL)
        }
        canvas.drawPath(path, line)
        line.maskFilter = null
        line.color = CYAN
        line.strokeWidth = lineWidth
        canvas.drawPath(path, line)
        if (glow) {
            line.color = 0xFF9BE7F7.toInt()
            line.strokeWidth = lineWidth * 0.3f
            canvas.drawPath(path, line)
        }

        val k = lineWidth / 13f
        fun dot(x: Float, y: Float, rim: Int, core: Int) {
            val fill = Paint(Paint.ANTI_ALIAS_FLAG)
            fill.color = rim
            canvas.drawCircle(x, y, 20f * k, fill)
            fill.color = core
            canvas.drawCircle(x, y, 13f * k, fill)
        }
        val tag = textPaint((40f * k).coerceAtLeast(24f), Typeface.create("sans-serif", Typeface.BOLD))
        if (ends != null && routes.size == 1) {
            val a = routes[0].first()
            val b = routes[0].last()
            dot(xOf(a), yOf(a), CYAN, Color.WHITE)
            dot(xOf(b), yOf(b), Color.WHITE, CYAN)
            val small = textPaint(24f, Typeface.create("sans-serif-medium", Typeface.NORMAL))
            canvas.drawText(ends.first, xOf(a), yOf(a) + 20f * k + 28f, small)
            canvas.drawText(ends.second, xOf(b), yOf(b) - 20f * k - 10f, small)
        }
        if (topSpeed != null) {
            val fastest = pts.maxBy { it.speedMs }
            dot(xOf(fastest), yOf(fastest), Color.WHITE, 0xFF10B981.toInt())
            canvas.drawText(topSpeed, xOf(fastest), yOf(fastest) - 32f * k, tag)
        }
    }

    private fun distanceText(trip: Trip) =
        String.format(Locale.US, if (trip.distanceKm < 10) "%.2f km" else "%.1f km", trip.distanceKm)

    fun timeText(ms: Long): String {
        val sec = (ms / 1000).coerceAtLeast(0)
        return when {
            sec >= 3600 -> "${sec / 3600}h ${sec % 3600 / 60}m"
            sec >= 60 -> "${sec / 60}m ${sec % 60}s"
            else -> "${sec}s"
        }
    }
}
