// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import java.util.Calendar

/** What goes on one share picture: a single ride, or several rides added together. */
class RideShare private constructor(val rides: List<Trip>, val total: Trip) {
    /**
     * One line per ride, so separate rides are not joined by a straight line. A ride that starts
     * where the last one ended (a stop splits the recording) continues the same line.
     */
    val routes: List<List<TrackPoint>> = buildList<MutableList<TrackPoint>> {
        for (points in rides.map { it.points }.filter { it.size >= 2 }) {
            val end = lastOrNull()?.last()
            val start = points.first()
            if (end != null && GpxNav.haversineM(end.lat, end.lon, start.lat, start.lon) <= JOIN_M) {
                last().addAll(points)
            } else {
                add(points.toMutableList())
            }
        }
    }

    fun titleRes(): Int = if (rides.size > 1) R.string.trip_share_day_ride else total.titleRes()

    companion object {
        private const val JOIN_M = 200.0

        fun of(trips: List<Trip>): RideShare? {
            val rides = trips.sortedBy { it.start }
            val first = rides.firstOrNull() ?: return null
            if (rides.size == 1) return RideShare(rides, first)
            return RideShare(
                rides,
                Trip(
                    id = first.id,
                    start = first.start,
                    end = rides.maxOf { it.end },
                    distanceMeters = rides.sumOf { it.distanceMeters },
                    movingTimeMs = rides.sumOf { it.movingTimeMs },
                    maxSpeedMs = rides.maxOf { it.maxSpeedMs },
                    points = rides.flatMap { it.points },
                ),
            )
        }
    }
}

/** "Morning Ride" and so on, from the hour the ride started. */
fun Trip.titleRes(): Int = when (Calendar.getInstance().also { it.timeInMillis = start }.get(Calendar.HOUR_OF_DAY)) {
    in 5..11 -> R.string.trips_title_morning
    in 12..16 -> R.string.trips_title_afternoon
    in 17..20 -> R.string.trips_title_evening
    else -> R.string.trips_title_night
}
