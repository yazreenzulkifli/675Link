// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RainForecastTest {
    @Test fun smoothingKeepsLevelsAndTileEdges() {
        // Every level is drawn in the colour it was read from, except light rain (15-24, green).
        for (v in (RainPalette.NONE + 1..65) - (15..24)) assertEquals(v, RainPalette.level(RainPalette.color(v.toFloat())))
        assertEquals(RainPalette.NONE, RainPalette.level(0))
        // Flat rain keeps its exact colour; dry stays fully transparent.
        assertTrue(RainSmoother.render(0, 0, 8, 32) { _, _ -> 40 }.all { it == RainPalette.color(40f) })
        assertTrue(RainSmoother.render(0, 0, 8, 32) { _, _ -> RainPalette.NONE }.all { it == 0 })
        // Two neighbouring tiles are the same picture as one big tile: no seam.
        val at = { x: Int, y: Int -> (x * 7 + y * 13) % 50 }
        val big = RainSmoother.render(0, 0, 16, 64, at)
        val right = RainSmoother.render(8, 0, 8, 32, at)
        for (y in 0 until 32) for (x in 0 until 32) assertEquals(big[y * 64 + 32 + x], right[y * 32 + x])
    }

    private val lat = 3.14
    private val lon = 101.69
    private val cx = RainForecaster.pxX(lon).toInt()
    private val cy = RainForecaster.pxY(lat).toInt()
    private val km = RainForecaster.kmPerPx(lat)
    private val still = RainForecaster.Motion(0.0, 0.0)

    /** A lopsided storm whose top-left corner is [dx],[dy] pixels from the rider. */
    private fun storm(dx: Int, dy: Int, dbz: Int = 30, w: Int = 8, h: Int = 5): RainGrid {
        val size = 192
        val cells = IntArray(size * size)
        for (y in 0 until h) for (x in 0 until w) {
            val c = size / 2 + dx + x
            val r = size / 2 + dy + y
            if (c in 0 until size && r in 0 until size && x + y < w) cells[r * size + c] = dbz
        }
        return RainGrid(cx - size / 2, cy - size / 2, size, cells)
    }

    @Test fun paletteReadsRainAndIgnoresFaintEcho() {
        assertEquals(20, RainPalette.dbz(0xFF00A3E0.toInt()))
        assertEquals(35, RainPalette.dbz(0xFFFFEE00.toInt()))
        assertEquals(45, RainPalette.dbz(0xFFFF4400.toInt()))
        assertEquals(0, RainPalette.dbz(0x82C2B482.toInt()))
        assertEquals(0, RainPalette.dbz(0))
    }

    @Test fun projectionMatchesTheTileGrid() {
        // KL is on zoom-7 tile 100/62.
        assertEquals(100, cx / RainForecaster.TILE_PX)
        assertEquals(62, cy / RainForecaster.TILE_PX)
        assertEquals(1.22, km, 0.01)
    }

    @Test fun findsStormMovement() {
        val m = RainForecaster.motion(storm(20, 0), storm(12, 4), 20.0, lat)
        assertEquals(-8 / 20.0, m.dx, 1e-9)
        assertEquals(4 / 20.0, m.dy, 1e-9)
    }

    @Test fun unrelatedImagesGiveNoMovement() {
        assertEquals(still, RainForecaster.motion(storm(-80, -80), storm(12, 4), 20.0, lat))
    }

    @Test fun ridingIntoParkedStorm() {
        // East at 60 km/h towards a storm 12 px (~14.7 km) away.
        val hit = RainForecaster.forecast(storm(12, -2), still, 5.0, RainForecaster.rider(lat, lon, 60.0, 90.0))!!
        assertTrue("minutes=${hit.minutes}", hit.minutes in 11..15)
        assertEquals(hit.minutes * 1000.0, hit.distanceM!!, 1.0)
        assertFalse(hit.heavy)
    }

    @Test fun ridingAwayFromStormIsDry() {
        assertNull(RainForecaster.forecast(storm(6, -2), still, 5.0, RainForecaster.rider(lat, lon, 60.0, 270.0)))
    }

    @Test fun stormReachesParkedRider() {
        // 0.4 px/min west from 12 px: 30 min of travel, 10 already gone by the image's age.
        val hit = RainForecaster.forecast(storm(12, -2), RainForecaster.Motion(-0.4, 0.0), 10.0, RainRider(lat, lon))!!
        assertTrue("minutes=${hit.minutes}", hit.minutes in 15..20)
        assertNull(hit.distanceM)
    }

    @Test fun parkedStormBesideParkedRiderIsNoHit() {
        assertNull(RainForecaster.forecast(storm(12, -2), still, 10.0, RainRider(lat, lon)))
    }

    @Test
    fun rainHereNowFollowsTheMovedImage() {
        // Moving west 0.6 px/min: 12 px away in the image, overhead 20-odd minutes later.
        val west = RainForecaster.Motion(-0.6, 0.0)
        val here = RainRider(lat, lon)
        assertNotNull(RainForecaster.forecast(storm(12, -2), west, 22.0, here, horizonMin = 0))
        assertNull(RainForecaster.forecast(storm(12, -2), west, 0.0, here, horizonMin = 0))
        assertNull(RainForecaster.forecast(storm(-1, -1, w = 4, h = 4), west, 30.0, here, horizonMin = 0))
    }

    @Test
    fun estimateEndsTheReplayAndImagesTellTheirRealTime() {
        val frames = (0..12).map { RainRadar.Frame(600L * it, "/v2/radar/$it") }
        val now = frames.last().copy(shiftX = -9, shiftY = 4, estimate = true)
        val ix = RainRadar.Index("https://tilecache.rainviewer.com", frames, RainRadar.lagSec(4.26, 103.42), now)
        // Half hours only: the rain at 0:00, 0:30, 1:00 and 1:30, then now.
        assertEquals(listOf(0L, 1800L, 3600L, 5400L), ix.replay.dropLast(1).map { ix.seenAtSec(it) })
        assertEquals(ix.latest, ix.copy(now = null).replay.last())
        assertEquals(now, ix.replay.last())
        assertEquals(now, ix.live)
        assertEquals(7200L - 600L, ix.seenAtSec(ix.latest))
        assertEquals(5, ix.replay.map { it.key }.toSet().size)
        assertEquals(0L, RainRadar.lagSec(50.1, 8.7))
        assertTrue(RainSmoother.urlTemplate(ix.host, now).endsWith("/v2/radar/12/smooth3/-9_4/{z}/{x}/{y}.png"))
    }

    @Test fun rainHereNowAndHeavy() {
        val hit = RainForecaster.forecast(storm(-1, -1, dbz = 47), still, 5.0, RainRider(lat, lon))!!
        assertEquals(0, hit.minutes)
        assertTrue(hit.heavy)
    }

    @Test fun singlePixelIsNoise() {
        assertNull(RainForecaster.forecast(storm(0, 0, w = 1, h = 1), still, 5.0, RainRider(lat, lon)))
    }

    @Test fun oneAlertPerShower() {
        val gate = RainAlertGate()
        val light = RainHit(15, 12_000.0, false)
        val min = 60_000L
        assertFalse(gate.shouldAlert(null, 0))
        assertTrue(gate.shouldAlert(light, 1 * min))
        assertFalse(gate.shouldAlert(light, 2 * min))
        assertFalse(gate.shouldAlert(null, 3 * min))
        assertFalse(gate.shouldAlert(light, 10 * min))
        // Getting heavy is worth a second warning, once.
        assertTrue(gate.shouldAlert(light.copy(heavy = true), 11 * min))
        assertFalse(gate.shouldAlert(light.copy(heavy = true), 12 * min))
        // A new shower after a dry spell.
        assertTrue(gate.shouldAlert(light, 40 * min))
    }

    @Test fun kmPerPixelShrinksTowardsThePoles() {
        assertTrue(RainForecaster.kmPerPx(50.0) < km)
        assertNotNull(RainForecaster.forecast(storm(-1, -1), still, 0.0, RainRider(lat, lon)))
    }

    @Test fun hourlyForecastShowsTheNextFourFullHours() {
        val hours = (0L..7L).map { HourWeather(it * 3600, 25.0, 50, 61, true) }
        assertEquals(listOf(7200L, 10800L, 14400L, 18000L), HourlyForecast.upcoming(hours, 5400).map { it.timeSec })
        assertEquals("4.3,103.4", HourlyForecast.key(4.26, 103.42))
        assertEquals("-0.3,-101.0", HourlyForecast.key(-0.26, -101.0))
        assertEquals(R.drawable.ic_wx_moon, HourlyForecast.look(0, false).first)
        assertEquals(R.drawable.ic_wx_storm, HourlyForecast.look(95, true).first)
        assertEquals(R.drawable.ic_wx_rain, HourlyForecast.look(80, true).first)
    }
}
