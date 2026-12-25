package dev.zanderp.opencfmoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RideShareTest {
    private fun ride(start: Long, end: Long, meters: Double, movingMs: Long, max: Float) = Trip(
        id = "$start", start = start, end = end, distanceMeters = meters, movingTimeMs = movingMs, maxSpeedMs = max,
        points = listOf(TrackPoint(3.0, 101.0, start, 5f), TrackPoint(3.1, 101.1, end, max)),
    )

    @Test
    fun addsRidesTogetherInTimeOrderAndKeepsRoutesApart() {
        val late = ride(10_000_000, 13_600_000, 30_000.0, 3_000_000, 20f)
        val early = ride(1_000_000, 2_800_000, 10_000.0, 1_000_000, 25f)
        val share = RideShare.of(listOf(late, early))!!

        assertEquals(listOf(early, late), share.rides)
        assertEquals(1_000_000L, share.total.start)
        assertEquals(13_600_000L, share.total.end)
        assertEquals(36, share.total.avgKmh)
        assertEquals(90, share.total.maxKmh)
        assertEquals(2, share.routes.size)
        assertEquals("2", TripShareOverlay.valueOf(share, TripShareOverlay.Item.RIDES))
        assertEquals("1h 6m", TripShareOverlay.valueOf(share, TripShareOverlay.Item.TIME))
        assertEquals("3h 30m", TripShareOverlay.valueOf(share, TripShareOverlay.Item.TOTAL))
    }

    @Test
    fun singleRideHasNoRideCountAndEmptyDayHasNothing() {
        val share = RideShare.of(listOf(ride(0, 60_000, 500.0, 60_000, 10f)))!!
        assertNull(TripShareOverlay.valueOf(share, TripShareOverlay.Item.RIDES))
        assertNull(RideShare.of(emptyList()))
    }

    @Test
    fun rideStartingWhereTheLastEndedContinuesTheLine() {
        val a = ride(0, 60_000, 500.0, 60_000, 10f)
        val b = ride(600_000, 660_000, 500.0, 60_000, 10f)
        val back = b.copy(points = b.points.reversed())
        assertEquals(1, RideShare.of(listOf(a, back))!!.routes.size)
    }

    @Test
    fun speedCurveFollowsDistanceAndNeedsEnoughPoints() {
        val route = (0..100).map { TrackPoint(3.0 + it * 0.001, 101.0, it * 1000L, if (it < 50) 10f else 20f) }
        val curve = TripShareOverlay.speedCurve(listOf(route), 10)
        assertEquals(10f, curve.first(), 0.01f)
        assertEquals(20f, curve.last(), 0.01f)
        assertEquals(0, TripShareOverlay.speedCurve(listOf(route.take(2))).size)
    }
}
