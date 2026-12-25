package dev.zanderp.opencfmoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteBlendTest {
    private fun line(y: Float, from: Int = 0, to: Int = 400) =
        (if (from < to) (from..to step 5) else (from downTo to step 5)).map { RouteBlend.Pt(it.toFloat(), y) }

    @Test
    fun secondRideOnSameRoadLandsOnFirstLine() {
        val blend = RouteBlend(14f)
        blend.add(line(100f))
        assertTrue(blend.add(line(109f)).all { it.y == 100f })
    }

    @Test
    fun wayBackOnSameRoadLandsOnWayOut() {
        val out = RouteBlend(14f).add(line(100f) + line(108f, 400, 0))
        assertTrue(out.takeLast(40).all { it.y == 100f })
        assertEquals(0f, out.last().x, 5f)
    }

    @Test
    fun differentRoadKeepsItsOwnLine() {
        val blend = RouteBlend(14f)
        blend.add(line(100f))
        assertTrue(blend.add(line(130f)).all { it.y == 130f })
    }
}
