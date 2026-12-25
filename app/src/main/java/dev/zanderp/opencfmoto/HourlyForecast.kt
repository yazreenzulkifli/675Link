package dev.zanderp.opencfmoto

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** One hour of weather for the radar card. [rainPct] is the chance of rain, or null when unknown. */
data class HourWeather(val timeSec: Long, val tempC: Double, val rainPct: Int?, val code: Int, val day: Boolean)

/**
 * The next few hours of weather from Open-Meteo (free for non-commercial use, no key, CC BY 4.0:
 * the credit on the card is required). Only a position rounded to about 11 km is sent, which is
 * also roughly the size of one forecast square.
 */
object HourlyForecast {
    const val SITE_URL = "https://open-meteo.com/"
    const val HOURS = 4
    private const val FRESH_MS = 15 * 60_000L

    val io: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hourly-forecast").apply { isDaemon = true }
    }

    private class Entry(val hours: List<HourWeather>, val atMs: Long)
    private val cache = ConcurrentHashMap<String, Entry>()

    /** The square a position falls in; the same key means the same forecast. */
    fun key(lat: Double, lon: Double): String = "${tenths(lat)},${tenths(lon)}"

    private fun tenths(v: Double): String {
        val t = (v * 10).roundToInt()
        return "${if (t < 0) "-" else ""}${Math.abs(t) / 10}.${Math.abs(t) % 10}"
    }

    /** Blocking. The next [HOURS] full hours, or empty when there is nothing usable. */
    fun load(key: String): List<HourWeather> {
        val now = System.currentTimeMillis()
        val old = cache[key]
        if (old != null && now - old.atMs < FRESH_MS) return upcoming(old.hours, now / 1000)
        return try {
            val (lat, lon) = key.split(',')
            val hours = parse(
                AppHttp.getText(
                    "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                        "&hourly=temperature_2m,precipitation_probability,weather_code,is_day" +
                        "&forecast_hours=${HOURS + 3}&timeformat=unixtime",
                ),
            )
            if (cache.size > 20) cache.clear()
            cache[key] = Entry(hours, now)
            upcoming(hours, now / 1000)
        } catch (e: Exception) {
            LogBus.log("[RAIN] hourly forecast failed: $e")
            upcoming(old?.hours.orEmpty(), now / 1000)
        }
    }

    internal fun upcoming(hours: List<HourWeather>, nowSec: Long): List<HourWeather> =
        hours.filter { it.timeSec > nowSec }.take(HOURS)

    private fun parse(json: String): List<HourWeather> {
        val h = JSONObject(json).getJSONObject("hourly")
        val time = h.getJSONArray("time")
        val temp = h.getJSONArray("temperature_2m")
        val rain = h.optJSONArray("precipitation_probability")
        val code = h.getJSONArray("weather_code")
        val day = h.getJSONArray("is_day")
        return (0 until time.length()).mapNotNull { i ->
            if (temp.isNull(i) || code.isNull(i)) return@mapNotNull null
            HourWeather(
                time.getLong(i), temp.getDouble(i),
                if (rain == null || rain.isNull(i)) null else rain.getInt(i),
                code.getInt(i), day.optInt(i, 1) == 1,
            )
        }
    }

    /** Icon and spoken name of a WMO weather code. */
    fun look(code: Int, day: Boolean): Pair<Int, Int> = when (code) {
        0, 1 -> (if (day) R.drawable.ic_wx_sun else R.drawable.ic_wx_moon) to R.string.wx_clear
        2 -> (if (day) R.drawable.ic_wx_sun_cloud else R.drawable.ic_wx_moon_cloud) to R.string.wx_partly
        3 -> R.drawable.ic_wx_cloud to R.string.wx_cloudy
        45, 48 -> R.drawable.ic_wx_cloud to R.string.wx_fog
        71, 73, 75, 77, 85, 86 -> R.drawable.ic_wx_snow to R.string.wx_snow
        95, 96, 99 -> R.drawable.ic_wx_storm to R.string.wx_storm
        in 51..82 -> R.drawable.ic_wx_rain to R.string.wx_rain
        else -> R.drawable.ic_wx_cloud to R.string.wx_cloudy
    }
}
