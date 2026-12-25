// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import kotlin.math.floor
import kotlin.math.hypot

/**
 * Merges stretches of the same road into one line. GPS drifts a few metres between passes, so two
 * rides on one road would otherwise draw as a double line. Works in picture pixels: anything closer
 * than [snap] to a line that is already there is moved onto it.
 */
class RouteBlend(private val snap: Float) {
    class Pt(val x: Float, val y: Float)

    private class Kept(val x: Float, val y: Float, val route: Int, val along: Float)

    private val grid = HashMap<Long, MutableList<Kept>>()
    private var routeNo = 0

    /** Returns [route] thinned and moved onto roads from earlier calls or from earlier in itself. */
    fun add(route: List<Pt>): List<Pt> {
        val out = ArrayList<Pt>()
        var last: Pt? = null
        var along = 0f
        route.forEachIndexed { i, p ->
            val prev = last
            val step = if (prev == null) 0f else hypot(p.x - prev.x, p.y - prev.y)
            if (prev != null && step < MIN_STEP && i != route.lastIndex) return@forEachIndexed
            // Fill long gaps, so a sparse track still offers points to snap to.
            val n = if (prev == null) 1 else (step / FILL_STEP).toInt() + 1
            for (k in 1..n) {
                val x = if (prev == null) p.x else prev.x + (p.x - prev.x) * k / n
                val y = if (prev == null) p.y else prev.y + (p.y - prev.y) * k / n
                along += step / n
                val hit = nearest(x, y, along)
                if (hit != null) {
                    if (out.lastOrNull()?.let { it.x == hit.x && it.y == hit.y } != true) out.add(Pt(hit.x, hit.y))
                } else {
                    out.add(Pt(x, y))
                    grid.getOrPut(key(cell(x), cell(y))) { ArrayList() }.add(Kept(x, y, routeNo, along))
                }
            }
            last = p
        }
        routeNo++
        return out
    }

    private fun nearest(x: Float, y: Float, along: Float): Kept? {
        var best: Kept? = null
        var bestD = snap
        for (cx in cell(x) - 1..cell(x) + 1) for (cy in cell(y) - 1..cell(y) + 1) {
            for (k in grid[key(cx, cy)] ?: continue) {
                // The stretch just ridden is always close; only snap to it after coming back around.
                if (k.route == routeNo && along - k.along < snap * 6) continue
                val d = hypot(k.x - x, k.y - y)
                if (d < bestD) { bestD = d; best = k }
            }
        }
        return best
    }

    private fun cell(v: Float) = floor(v / snap).toInt()
    private fun key(cx: Int, cy: Int) = (cx.toLong() shl 32) or (cy.toLong() and 0xFFFFFFFFL)

    private companion object {
        const val MIN_STEP = 2f
        const val FILL_STEP = 4f
    }
}
