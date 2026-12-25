// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import dev.zanderp.opencfmoto.TripShareOverlay.Item

/** The looks the rider can pick. [route], [graph] and [title] say whether the look shows them. */
enum class ShareLayout(val label: Int, val route: Boolean, val graph: Boolean, val title: Boolean) {
    CLASSIC(R.string.trip_share_layout_classic, true, false, false),
    HUD(R.string.trip_share_layout_hud, true, true, true),
    COMPACT(R.string.trip_share_layout_compact, true, false, false),
    RIBBON(R.string.trip_share_layout_ribbon, false, true, true),
    ROUTE(R.string.trip_share_layout_route, true, true, true),
    ;

    fun uses(item: Item) = when (item) {
        Item.TOP_POINT -> route
        Item.GRAPH -> graph
        else -> true
    }
}

/** Draws the card-style looks. Each one is laid out top to bottom, then cropped to its height. */
class TripShareCards(private val ctx: Context, private val share: RideShare, private val shown: Set<Item>, customTitle: String?) {
    private class Stat(val caption: String, val value: String, val unit: String)

    private val bmp = Bitmap.createBitmap(TripShareOverlay.WIDTH, MAX_H, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bmp)

    private val stats: List<Stat> = Item.entries.filter { it.isStat && it in shown }.mapNotNull { item ->
        val v = TripShareOverlay.valueOf(share, item) ?: return@mapNotNull null
        val hasUnit = item == Item.DISTANCE || item == Item.AVG || item == Item.MAX
        val caption = when (item) {
            Item.AVG -> R.string.trips_stat_avg
            Item.MAX -> R.string.trips_stat_max
            else -> item.label
        }
        Stat(
            ctx.getString(caption).uppercase(),
            if (hasUnit) v.substringBefore(' ') else v,
            if (hasUnit) v.substringAfter(' ') else "",
        )
    }
    private val title = customTitle ?: ctx.getString(share.titleRes()).uppercase()
    private val date = if (Item.DATE in shown) share.total.dateText().uppercase() else null
    private val dateAndTime = date?.let { "$it · ${share.total.timeRangeText()}" }
    private val curve = if (Item.GRAPH in shown) TripShareOverlay.speedCurve(share.routes) else FloatArray(0)
    private val topSpeed = if (Item.TOP_POINT in shown) TripShareOverlay.valueOf(share, Item.TOP_POINT) else null
    private val ends = ctx.getString(R.string.trip_start).uppercase() to ctx.getString(R.string.trip_share_finish).uppercase()

    fun render(layout: ShareLayout): Bitmap {
        val bottom = when (layout) {
            ShareLayout.COMPACT -> compact()
            ShareLayout.RIBBON -> ribbon()
            ShareLayout.ROUTE -> routeFocus()
            else -> hud()
        }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, (bottom + PAD).toInt().coerceIn(1, MAX_H))
    }

    // Small map, then one box with the title over the stats.
    private fun hud(): Float {
        var y = PAD

        if (share.routes.isNotEmpty() || curve.isNotEmpty()) {
            val h = (if (share.routes.isNotEmpty()) 330f else 0f) + (if (curve.isNotEmpty()) 110f else 0f)
            val box = RectF(L, y, L + 440f, y + h)
            card(box)
            grid(box)
            TripShareOverlay.drawRoute(
                canvas, share.routes, RectF(box.left + 66f, y + 66f, box.right - 66f, y + 264f), 8f, topSpeed, true, ends,
            )
            graph(RectF(box.left + 28f, box.bottom - 100f, box.right - 28f, box.bottom - 24f))
            y += h + 24f
        }

        val main = stats.take(4)
        val rest = stats.drop(4)
        val h = if (main.isEmpty()) 0f else if (rest.isEmpty()) 160f else 236f
        card(RectF(L, y, R_, y + 136f + h))
        logo(L + 32f, y + 68f, 160f)
        val textX = L + 226f
        val textW = R_ - 32f - textX
        if (dateAndTime == null) {
            text(title, textX, y + 82f, 40f, maxW = textW)
        } else {
            text(title, textX, y + 62f, 38f, maxW = textW)
            text(dateAndTime, textX, y + 104f, 28f, GREY, bold = false, maxW = textW)
        }
        y += 136f
        if (main.isEmpty()) return y
        rule(L + 28f, y, R_ - 28f, y)
        val col = (R_ - L) / main.size
        val size = 62f * main.minOf { (col - 36f) / paint(62f, Color.WHITE, true).measureText(it.value) }.coerceAtMost(1f)
        main.forEachIndexed { i, s ->
            val cx = L + col * (i + 0.5f)
            text(s.value, cx, y + 84f, size, align = Paint.Align.CENTER)
            text(s.captionWithUnit(), cx, y + 126f, 26f, GREY, false, Paint.Align.CENTER, col - 24f)
            if (i > 0) rule(L + col * i, y + 36f, L + col * i, y + 126f)
        }
        if (rest.isNotEmpty()) {
            rule(L + 28f, y + 158f, R_ - 28f, y + 158f)
            text(rest.joinToString("   •   ") { it.sentence() }, W / 2, y + 208f, 30f, align = Paint.Align.CENTER, maxW = R_ - L - 56f)
        }
        return y + h
    }

    // Everything in one lower-third bar.
    private fun compact(): Float {
        val main = stats.take(4)
        val rest = stats.drop(4)
        val footer = rest.isNotEmpty() || date != null
        val h = if (footer) 240f else 190f
        val box = RectF(L, PAD, R_, PAD + h)
        card(box, CYAN_EDGE)
        logo(L + 28f, box.centerY(), 150f)
        var x = L + 206f
        if (share.routes.isNotEmpty()) {
            TripShareOverlay.drawRoute(canvas, share.routes, RectF(x + 12f, PAD + 44f, x + 168f, box.bottom - 36f), 6f, topSpeed)
            x += 196f
        }
        rule(x, PAD + 32f, x, box.bottom - 32f)
        x += 26f
        val right = R_ - 28f
        if (main.isNotEmpty()) {
            val top = if (footer) PAD else PAD + 6f
            val size = 50f
            val capSize = 22f
            // Columns are as wide as their text, and all numbers shrink together when it gets tight.
            val widths = main.map { maxOf(valueWidth(it, size), paint(capSize, GREY, false).measureText(it.caption)) }
            val k = ((right - x - 20f * (main.size - 1)) / widths.sum()).coerceAtMost(1f)
            val gap = if (main.size > 1) ((right - x - widths.sum() * k) / (main.size - 1)).coerceAtMost(60f) else 0f
            var sx = x
            main.forEachIndexed { i, s ->
                text(s.caption, sx, top + 56f, capSize, GREY, false, maxW = widths[i] * k)
                valueWithUnit(s, sx, top + 112f, size * k, Float.MAX_VALUE)
                sx += widths[i] * k + gap
            }
        }
        if (footer) {
            rule(x, PAD + 142f, right, PAD + 142f)
            var pillX = x
            for (s in rest) pillX = pill(s.sentence(), pillX, PAD + 162f, 48f, 23f) + 12f
            // The date gives way when the pills need the room.
            val room = right - pillX
            if (date != null && room > 150f) {
                text(date, right, PAD + 195f, 24f, GREY, false, Paint.Align.RIGHT, room)
            }
        }
        return box.bottom
    }

    // Slim pills, with the speed graph loose underneath.
    private fun ribbon(): Float {
        val first = stats.firstOrNull()
        val head = title + (first?.let { "  •  ${it.value} ${it.unit}".trimEnd().uppercase() } ?: "")
        val headSize = 34f
        val headW = paint(headSize, Color.WHITE, true).measureText(head).coerceAtMost(780f)
        ribbonBox(L, PAD, L + 34f + 130f + 28f + headW + 38f)
        logo(L + 34f, PAD + 42f, 130f)
        text(head, L + 192f, PAD + 54f, headSize, maxW = headW)
        var y = PAD + 84f + 22f

        for (row in stats.drop(1).chunked(4)) {
            val size = 32f
            val cap = paint(24f, LIGHT_CYAN, true)
            val value = paint(size, Color.WHITE, true)
            val widths = row.map { cap.measureText(it.caption) + 12f + value.measureText(it.plain()) }
            val gap = 48f
            val full = widths.sum() + gap * (row.size - 1) + 76f
            val k = ((R_ - L) / full).coerceAtMost(1f)
            ribbonBox(L, y, L + full * k)
            canvas.save()
            canvas.translate(L, y + 42f)
            canvas.scale(k, k)
            var x = 38f
            row.forEachIndexed { i, s ->
                canvas.drawText(s.caption, x, 10f, cap)
                canvas.drawText(s.plain(), x + cap.measureText(s.caption) + 12f, 12f, value)
                x += widths[i]
                if (i < row.lastIndex) canvas.drawCircle(x + gap / 2, 0f, 4f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF })
                x += gap
            }
            canvas.restore()
            y += 84f + 22f
        }
        if (dateAndTime != null) {
            val w = paint(28f, GREY, false).measureText(dateAndTime).coerceAtMost(900f)
            ribbonBox(L, y, L + w + 76f, 68f)
            text(dateAndTime, L + 38f, y + 44f, 28f, 0xFFD5DCE5.toInt(), false, maxW = w)
            y += 68f + 22f
        }
        if (curve.isNotEmpty()) {
            graph(RectF(L + 30f, y + 14f, R_ - 30f, y + 144f))
            y += 144f + 22f
        }
        return y - 22f
    }

    // Big glowing route beside a stats panel, with a footer bar.
    private fun routeFocus(): Float {
        val hero = stats.firstOrNull()
        val rows = stats.drop(1).chunked(2)
        val content = (if (hero != null) 150f else 24f) + rows.size * 104f + (if (curve.isNotEmpty()) 150f else 0f) + 16f
        val h = content.coerceAtLeast(560f)
        val hasPanel = hero != null || curve.isNotEmpty()
        val panelLeft = R_ - 384f
        val mapRight = if (hasPanel) panelLeft - 20f else R_

        if (share.routes.isNotEmpty()) {
            val box = RectF(L, PAD, mapRight, PAD + h)
            card(box)
            grid(box)
            TripShareOverlay.drawRoute(
                canvas, share.routes, RectF(L + 56f, PAD + 72f, mapRight - 56f, PAD + h - 72f), 13f, topSpeed, true, ends,
            )
        }

        if (hasPanel) {
            card(RectF(panelLeft, PAD, R_, PAD + h))
            val x = panelLeft + 30f
            val inner = R_ - 30f - x
            var y = PAD
            if (hero != null) {
                text(hero.caption, x, y + 54f, 26f, GREY, false, maxW = inner)
                valueWithUnit(hero, x, y + 122f, 70f, inner, TripShareOverlay.CYAN)
                y += 150f
            } else {
                y += 24f
            }
            for (row in rows) {
                row.forEachIndexed { i, s ->
                    val sx = x + i * (inner / 2 + 8f)
                    text(s.caption, sx, y + 32f, 24f, GREY, false, maxW = inner / 2 - 12f)
                    valueWithUnit(s, sx, y + 78f, 42f, inner / 2 - 12f)
                }
                if (row.size == 2) rule(x + inner / 2 - 6f, y + 14f, x + inner / 2 - 6f, y + 80f)
                y += 104f
            }
            if (curve.isNotEmpty()) {
                text(ctx.getString(R.string.trip_share_speed).uppercase(), x, PAD + h - 132f, 24f, GREY, false)
                graph(RectF(x, PAD + h - 116f, R_ - 30f, PAD + h - 30f))
            }
        }

        val fy = PAD + h + 24f
        card(RectF(L, fy, R_, fy + 88f))
        logo(L + 30f, fy + 44f, 130f)
        val dateW = date?.let { paint(28f, GREY, false).measureText(it) } ?: 0f
        text(title, L + 184f, fy + 56f, 34f, maxW = R_ - 60f - dateW - (L + 184f))
        if (date != null) text(date, R_ - 30f, fy + 54f, 28f, GREY, false, Paint.Align.RIGHT)
        return fy + 88f
    }

    private fun Stat.plain() = if (unit.isEmpty()) value else "$value $unit"
    private fun Stat.sentence() = "$caption ${plain()}".uppercase()
    private fun Stat.captionWithUnit() = when {
        unit.isEmpty() -> caption
        unit == "km" -> "KM"
        else -> "$caption ${unit.uppercase()}"
    }

    private fun paint(size: Float, color: Int, bold: Boolean) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        this.color = color
        typeface = if (bold) BOLD else MEDIUM
    }

    /** Draws one line, shrinking it when it is wider than [maxW]. */
    private fun text(
        s: String, x: Float, y: Float, size: Float, color: Int = Color.WHITE, bold: Boolean = true,
        align: Paint.Align = Paint.Align.LEFT, maxW: Float = Float.MAX_VALUE,
    ) {
        val p = paint(size, color, bold)
        val w = p.measureText(s)
        if (w > maxW) p.textSize = size * maxW.coerceAtLeast(1f) / w
        p.textAlign = align
        canvas.drawText(s, x, y, p)
    }

    private fun valueWidth(s: Stat, size: Float) = paint(size, Color.WHITE, true).measureText(s.value) +
        (if (s.unit.isEmpty()) 0f else size * 0.14f + paint(size * 0.5f, GREY, true).measureText(s.unit))

    private fun valueWithUnit(s: Stat, x: Float, y: Float, size: Float, maxW: Float, color: Int = Color.WHITE) {
        val big = paint(size, color, true)
        val small = paint(size * 0.5f, if (color == Color.WHITE) GREY else color, true)
        val gap = if (s.unit.isEmpty()) 0f else size * 0.14f
        val k = (maxW / (big.measureText(s.value) + gap + small.measureText(s.unit))).coerceAtMost(1f)
        big.textSize *= k
        small.textSize *= k
        canvas.drawText(s.value, x, y, big)
        canvas.drawText(s.unit, x + big.measureText(s.value) + gap * k, y, small)
    }

    private fun card(r: RectF, edge: Int = 0x33FFFFFF, radius: Float = 26f) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = 0x4D000000
        p.maskFilter = BlurMaskFilter(14f, BlurMaskFilter.Blur.NORMAL)
        // The box is see-through, so keep its shadow outside it.
        canvas.save()
        canvas.clipOutPath(Path().apply { addRoundRect(r, radius, radius, Path.Direction.CW) })
        canvas.drawRoundRect(RectF(r.left, r.top + 6f, r.right, r.bottom + 6f), radius, radius, p)
        canvas.restore()
        p.maskFilter = null
        p.color = Color.BLACK
        p.shader = LinearGradient(0f, r.top, 0f, r.bottom, 0xA60B1016.toInt(), 0xBF06090D.toInt(), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(r, radius, radius, p)
        p.shader = null
        p.style = Paint.Style.STROKE
        p.strokeWidth = 2f
        p.color = edge
        canvas.drawRoundRect(r, radius, radius, p)
    }

    /** Faint square map lines, centred in a [card] and cut off at its rounded corners. */
    private fun grid(r: RectF, radius: Float = 26f) {
        val p = Paint().apply { color = 0x24FFFFFF; strokeWidth = 2f }
        canvas.save()
        canvas.clipPath(Path().apply { addRoundRect(r, radius, radius, Path.Direction.CW) })
        var d = GRID / 2
        while (d < maxOf(r.width(), r.height()) / 2) {
            for (side in intArrayOf(-1, 1)) {
                val x = r.centerX() + side * d
                val y = r.centerY() + side * d
                if (x > r.left && x < r.right) canvas.drawLine(x, r.top, x, r.bottom, p)
                if (y > r.top && y < r.bottom) canvas.drawLine(r.left, y, r.right, y, p)
            }
            d += GRID
        }
        canvas.restore()
    }

    private fun ribbonBox(left: Float, top: Float, right: Float, height: Float = 84f) =
        card(RectF(left, top, right, top + height), radius = height / 2)

    /** Returns the right edge. */
    private fun pill(s: String, x: Float, y: Float, h: Float, size: Float): Float {
        val r = RectF(x, y, x + paint(size, Color.WHITE, true).measureText(s) + 36f, y + h)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = 0x3300B4D8
        canvas.drawRoundRect(r, h / 2, h / 2, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 2f
        p.color = CYAN_EDGE
        canvas.drawRoundRect(r, h / 2, h / 2, p)
        text(s, x + 18f, y + h / 2 + size * 0.36f, size)
        return r.right
    }

    private fun rule(x1: Float, y1: Float, x2: Float, y2: Float) =
        canvas.drawLine(x1, y1, x2, y2, Paint().apply { color = 0x40FFFFFF; strokeWidth = 2f })

    private fun logo(left: Float, centerY: Float, width: Float) =
        TripShareOverlay.drawLogo(ctx, canvas, left, centerY - width * 0.185f, width)

    /** Speed over the ride: a line with a fade below it. */
    private fun graph(r: RectF) {
        if (curve.isEmpty()) return
        val max = curve.max().coerceAtLeast(0.1f)
        val stepX = r.width() / (curve.size - 1)
        fun y(i: Int) = r.bottom - r.height() * curve[i] / max
        val line = Path()
        line.moveTo(r.left, y(0))
        for (i in 1 until curve.size) {
            val x0 = r.left + stepX * (i - 1)
            val mid = x0 + stepX / 2
            line.cubicTo(mid, y(i - 1), mid, y(i), x0 + stepX, y(i))
        }
        val area = Path(line).apply { lineTo(r.right, r.bottom); lineTo(r.left, r.bottom); close() }
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, r.top, 0f, r.bottom, 0x8000B4D8.toInt(), 0x0000B4D8, Shader.TileMode.CLAMP)
        canvas.drawPath(area, p)
        p.shader = null
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = 5f
        p.color = TripShareOverlay.CYAN
        canvas.drawPath(line, p)
    }

    private companion object {
        const val MAX_H = 1700
        const val W = TripShareOverlay.WIDTH.toFloat()
        const val PAD = 28f
        const val GRID = 72f
        const val L = 28f
        const val R_ = W - 28f
        const val GREY = 0xFFD3DAE2.toInt()
        const val CYAN_EDGE = 0x9900B4D8.toInt()
        const val LIGHT_CYAN = 0xFF7FE0F5.toInt()
        val BOLD: Typeface = Typeface.create("sans-serif", Typeface.BOLD)
        val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
}
