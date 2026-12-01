package com.jett.launcher

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Current NYC temperature + the next rain/snow in the coming hours, from the National Weather Service (free, no key). */
object Weather {
    data class Now(val tempF: Int, val icon: String, val heads: String?)

    @Volatile private var cached: Now? = null
    @Volatile private var fetchedAt = 0L

    /** A reading older than this isn't shown (a temperature from last night is worse than none). */
    private const val MAX_AGE_MS = 3 * 3600_000L

    /** The last reading if it's recent, without going online (for the phone app). */
    fun cachedOrNull(ctx: Context): Now? = cached?.takeIf { System.currentTimeMillis() - fetchedAt < MAX_AGE_MS }

    /** The weather service answered with an error code (or nonsense, code null). */
    private class Refused(val code: Int?) : Exception("HTTP $code")
    @Volatile private var failures = 0

    /** Network: call off the main thread. Cached for 20 minutes. */
    fun get(ctx: Context): Now? {
        if (System.currentTimeMillis() - fetchedAt < 20 * 60_000L) return cached
        val prefs = ctx.getSharedPreferences("weather", Context.MODE_PRIVATE)
        val key = "url_${Config.WEATHER_LAT},${Config.WEATHER_LON}"
        return try {
            val hourlyUrl = prefs.getString(key, null) ?: run {
                val p = JSONObject(get("https://api.weather.gov/points/${Config.WEATHER_LAT},${Config.WEATHER_LON}"))
                p.getJSONObject("properties").getString("forecastHourly").also { prefs.edit().putString(key, it).apply() }
            }
            val periods = try { JSONObject(get(hourlyUrl)).getJSONObject("properties").getJSONArray("periods") }
                catch (e: org.json.JSONException) { throw Refused(400) }   // not a forecast: as good as a wrong address
            failures = 0
            parse(periods).also { cached = it; fetchedAt = System.currentTimeMillis() }
        } catch (e: Exception) {
            // Gridpoint URLs occasionally change: look the address up again when the service says
            // it's wrong, or after 3 failures in a row. (Not on every failure: a Wi-Fi blip
            // shouldn't cost an extra lookup.)
            failures++
            if (Logic.forgetForecastUrl((e as? Refused)?.code, failures)) { prefs.edit().remove(key).apply(); failures = 0 }
            cachedOrNull(ctx)
        }
    }

    /** The hourly forecast's periods → now's temperature and icon, and the next rain/snow (no network: unit-tested). */
    fun parse(periods: org.json.JSONArray): Now {
        val first = periods.getJSONObject(0)
        val heads = (1 until minOf(periods.length(), 13)).asSequence().map { periods.getJSONObject(it) }.firstOrNull {
            (it.optJSONObject("probabilityOfPrecipitation")?.optInt("value") ?: 0) >= 50
        }?.let { p ->
            val f = p.optString("shortForecast").lowercase(Locale.US)
            val what = when { "snow" in f -> "Snow"; "thunder" in f -> "Storms"; else -> "Rain" }
            val t = OffsetDateTime.parse(p.getString("startTime")).atZoneSameInstant(Config.ZONE)
            "$what around ${DateTimeFormatter.ofPattern("h a", Locale.US).format(t).lowercase(Locale.US).replace(" ", "")}"
        }
        return Now(first.getInt("temperature"), icon(first.optString("shortForecast"), first.optBoolean("isDaytime", true)), heads)
    }

    private fun icon(forecast: String, day: Boolean): String {
        val f = forecast.lowercase(Locale.US)
        return when {
            "thunder" in f -> "storm"
            "snow" in f || "flurr" in f || "sleet" in f -> "snow"
            "rain" in f || "shower" in f || "drizzle" in f -> "rain"
            "fog" in f || "haze" in f -> "fog"
            "partly" in f || "mostly sunny" in f || "mostly clear" in f -> if (day) "partly-day" else "partly-night"
            "cloud" in f || "overcast" in f -> "cloud"
            else -> if (day) "sun" else "moon"
        }
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 6000; c.readTimeout = 8000
        c.setRequestProperty("User-Agent", "JettLauncher/1.0 (home TV)")
        c.setRequestProperty("Accept", "application/geo+json")
        return try {
            if (c.responseCode >= 400) throw Refused(c.responseCode)
            c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }
}
