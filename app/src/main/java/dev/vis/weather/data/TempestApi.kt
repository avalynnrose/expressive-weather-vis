package dev.vis.weather.data

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId

/**
 * WeatherFlow Tempest (personal weather station) as the forecast source near home.
 * Only used when enabled in Settings → Data; any failure here falls back to Open-Meteo (see [ForecastRepo]).
 * The access token is only ever put in request URLs, never in log lines or exception messages.
 */
object TempestApi {
    private const val TAG = "TempestApi"
    private const val BASE = "https://swd.weatherflow.com/swd/rest"
    private val USER_AGENT = "ExpressiveWeather/${dev.vis.weather.BuildConfig.VERSION_NAME} (+${Updater.REPO_URL})"

    /** Tempest replaces Open-Meteo only for places within this distance of the station. */
    const val RADIUS_KM = 50.0

    data class Station(val lat: Double, val lon: Double, val elevation: Double)

    /** Small GET helper (WeatherApi.get is private). Errors carry the HTTP status only, never the URL. */
    private fun get(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept", "application/json")
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s.trim(), "UTF-8")

    /** Logs a failure without the exception message (which could echo a URL or response body). */
    internal fun logFailure(what: String, e: Throwable) {
        val detail = if (e is IOException && e.message?.startsWith("HTTP ") == true) e.message else e.javaClass.simpleName
        Log.w(TAG, "$what failed: $detail")
    }

    /** Station coordinates and elevation, or null when they can't be obtained. */
    suspend fun station(token: String, stationId: String): Station? = withContext(Dispatchers.IO) {
        try {
            val root = JSONObject(get("$BASE/stations/${enc(stationId)}?token=${enc(token)}"))
            val s = root.optJSONArray("stations")?.optJSONObject(0) ?: return@withContext null
            val lat = s.num("latitude")
            val lon = s.num("longitude")
            if (!lat.isFinite() || !lon.isFinite()) return@withContext null
            val elev = s.num("elevation").takeIf { it.isFinite() }
                ?: s.optJSONObject("station_meta")?.num("elevation") ?: Double.NaN
            Station(lat, lon, elev)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            logFailure("Station lookup", e)
            null
        }
    }

    /** Raw better_forecast JSON in the app's internal units (°C, km/h, hPa, mm, km). Throws on failure. */
    suspend fun forecastJson(token: String, stationId: String): String = withContext(Dispatchers.IO) {
        get(
            "$BASE/better_forecast?station_id=${enc(stationId)}&token=${enc(token)}" +
                "&units_temp=c&units_wind=kph&units_pressure=mb&units_precip=mm&units_distance=km"
        )
    }

    // ---- parsing

    private fun JSONObject.num(key: String): Double =
        if (!has(key) || isNull(key)) Double.NaN else optDouble(key, Double.NaN)

    private fun JSONObject.epoch(vararg keys: String): Long =
        keys.firstNotNullOfOrNull { k -> if (has(k) && !isNull(k)) optLong(k, 0L).takeIf { it > 0 } else null } ?: 0L

    private fun JSONObject.icon(): String = if (isNull("icon")) "" else optString("icon", "").trim().lowercase()

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun List<Double>.maxOk(): Double = filter { it.isFinite() }.maxOrNull() ?: Double.NaN
    private fun List<Double>.minOk(): Double = filter { it.isFinite() }.minOrNull() ?: Double.NaN
    private fun List<Double>.sumOk(): Double = filter { it.isFinite() }.takeIf { it.isNotEmpty() }?.sum() ?: Double.NaN

    private class RawDay(val o: JSONObject, val start: Long)

    /** The icon name without its "-day"/"-night" suffix. */
    private fun base(icon: String) = icon.removeSuffix("-day").removeSuffix("-night")

    /**
     * Tempest icon → WMO code. Every code emitted here is handled by [WeatherInfo.sky] and [WeatherInfo.describe]:
     * 0, 2, 3, 45, 61, 63, 66, 71, 95, 96.
     */
    internal fun wmoCode(icon: String, precip: Double = Double.NaN): Int {
        val b = base(icon)
        return when {
            b == "clear" -> 0
            b == "partly-cloudy" -> 2
            b == "cloudy" -> 3
            b == "foggy" -> 45
            b == "windy" -> 2
            b.contains("hail") -> 96
            b.contains("thunderstorm") -> 95
            b.contains("sleet") -> 66
            b.contains("snow") -> 71
            b.contains("rain") -> if (precip.isFinite() && precip > 0 && precip < 2.5) 61 else 63
            else -> 3
        }
    }

    /** Tempest has no cloud cover; estimate it from the icon. */
    internal fun cloudCover(icon: String): Double {
        val b = base(icon)
        return when {
            b == "clear" -> 0.0
            b == "partly-cloudy" || b == "windy" -> 40.0
            b == "cloudy" -> 90.0
            b == "foggy" -> 100.0
            b.contains("rain") || b.contains("snow") || b.contains("sleet") || b.contains("thunder") || b.contains("hail") -> 100.0
            else -> Double.NaN
        }
    }

    /** Day/night from the icon suffix, else from the sunrise/sunset of the day [time] falls in. */
    private fun isDay(icon: String, time: Long, days: List<Day>, zone: ZoneId): Boolean {
        if (icon.endsWith("-day")) return true
        if (icon.endsWith("-night")) return false
        val date = Instant.ofEpochSecond(time).atZone(zone).toLocalDate()
        val d = days.firstOrNull { it.date == date && it.sunrise > 0 && it.sunset > 0 } ?: return true
        return time >= d.sunrise && time < d.sunset
    }

    /**
     * The single entry point for turning raw responses into a [Forecast], used by both the live fetch and the
     * disk-cache read in [ForecastRepo]: [json] is the raw better_forecast response, [airJson] the raw
     * Open-Meteo air response (null → no air data). Throws on a malformed response.
     */
    fun parseTempestForecast(json: String, airJson: String?, fetchedAt: Long, station: Station): Forecast =
        parse(json, station, airJson?.let { WeatherApi.parseAir(it) }, fetchedAt)

    /**
     * Builds a [Forecast] from a better_forecast response. [air] is the Open-Meteo air quality parsed by
     * [WeatherApi.parseAir]. No local correction, minutely nowcast or sea data. Throws on a malformed response.
     */
    fun parse(json: String, station: Station, air: AirQuality?, fetchedAt: Long): Forecast {
        val root = JSONObject(json)
        val zone = try {
            ZoneId.of(root.optString("timezone", "UTC"))
        } catch (_: Exception) {
            ZoneId.of("UTC")
        }
        val fc = root.getJSONObject("forecast")
        val hourlyJson = fc.optJSONArray("hourly").objects()
        val dailyJson = fc.optJSONArray("daily").objects()

        // Days first (without hourly aggregates) so hours can use their sunrise/sunset for isDay.
        val rawDays = dailyJson.mapNotNull { o -> o.epoch("day_start_local").takeIf { it > 0 }?.let { RawDay(o, it) } }
        val sunDays = rawDays.map { r ->
            Day(
                date = Instant.ofEpochSecond(r.start).atZone(zone).toLocalDate(),
                code = 0, max = Double.NaN, min = Double.NaN, feelsMax = Double.NaN, feelsMin = Double.NaN,
                sunrise = r.o.epoch("sunrise"), sunset = r.o.epoch("sunset"),
                daylight = Double.NaN, sunshine = Double.NaN, uvMax = Double.NaN, precipSum = Double.NaN,
                precipHours = Double.NaN, precipProbMax = Double.NaN, windMax = Double.NaN, gustMax = Double.NaN,
                windDir = Double.NaN,
            )
        }

        val hourly = hourlyJson.mapNotNull { o ->
            val time = o.epoch("time", "time_epoch").takeIf { it > 0 } ?: return@mapNotNull null
            val icon = o.icon()
            val temp = o.num("air_temperature")
            val rh = o.num("relative_humidity")
            val precip = o.num("precip")
            Hour(
                time = time,
                temp = temp,
                feelsLike = o.num("feels_like"),
                humidity = rh,
                dewPoint = o.num("dew_point"),
                precipProb = o.num("precip_probability"),
                precip = precip,
                code = wmoCode(icon, precip),
                isDay = isDay(icon, time, sunDays, zone),
                windSpeed = o.num("wind_avg"),
                windDir = o.num("wind_direction"),
                windGust = o.num("wind_gust"),
                uv = o.num("uv"),
                pressure = o.num("sea_level_pressure"),
                visibility = Double.NaN,
                cloudCover = cloudCover(icon),
                wetBulb = Indices.wetBulb(temp, rh),
            )
        }

        val c = root.getJSONObject("current_conditions")
        val cTime = c.epoch("time", "time_epoch").takeIf { it > 0 } ?: (fetchedAt / 1000)
        val cIcon = c.icon()
        val cPrecip = c.num("precip_accum_last_1hr").takeIf { it.isFinite() } ?: c.num("precip")
        val current = Current(
            time = cTime,
            temp = c.num("air_temperature"),
            feelsLike = c.num("feels_like"),
            humidity = c.num("relative_humidity"),
            dewPoint = c.num("dew_point"),
            precipitation = cPrecip,
            code = wmoCode(cIcon, cPrecip),
            isDay = isDay(cIcon, cTime, sunDays, zone),
            cloudCover = cloudCover(cIcon),
            pressure = c.num("sea_level_pressure"),
            windSpeed = c.num("wind_avg"),
            windDir = c.num("wind_direction"),
            windGust = c.num("wind_gust"),
            visibility = Double.NaN,
            uv = c.num("uv"),
        )
        if (current.temp.isNaN()) throw IllegalStateException("No current temperature")

        // Daily fields Tempest doesn't send are filled from that day's hourly forecast where possible
        // (for today that covers only the remaining hours).
        val daily = rawDays.mapIndexed { i, r ->
            val o = r.o
            val end = rawDays.getOrNull(i + 1)?.start ?: (r.start + 86_400)
            val hrs = hourly.filter { it.time >= r.start && it.time < end }
            val icon = o.icon()
            val precipSum = o.num("precip").takeIf { it.isFinite() } ?: hrs.map { it.precip }.sumOk()
            val sunrise = sunDays[i].sunrise
            val sunset = sunDays[i].sunset
            Day(
                date = sunDays[i].date,
                code = wmoCode(icon), // a daily total says little about intensity: rain icons → 63
                max = o.num("air_temp_high"),
                min = o.num("air_temp_low"),
                feelsMax = o.num("feels_like_high").takeIf { it.isFinite() } ?: hrs.map { it.feelsLike }.maxOk(),
                feelsMin = o.num("feels_like_low").takeIf { it.isFinite() } ?: hrs.map { it.feelsLike }.minOk(),
                sunrise = sunrise,
                sunset = sunset,
                daylight = if (sunrise > 0 && sunset > sunrise) (sunset - sunrise).toDouble() else Double.NaN,
                sunshine = Double.NaN,
                uvMax = o.num("uv").takeIf { it.isFinite() } ?: hrs.map { it.uv }.maxOk(),
                precipSum = precipSum,
                precipHours = Double.NaN,
                precipProbMax = o.num("precip_probability").takeIf { it.isFinite() } ?: hrs.map { it.precipProb }.maxOk(),
                windMax = o.num("wind_avg_max").takeIf { it.isFinite() } ?: hrs.map { it.windSpeed }.maxOk(),
                gustMax = o.num("wind_gust_max").takeIf { it.isFinite() } ?: hrs.map { it.windGust }.maxOk(),
                windDir = o.num("wind_direction"),
            )
        }.dropLastWhile { it.max.isNaN() && it.min.isNaN() }

        if (hourly.isEmpty() || daily.isEmpty()) throw IllegalStateException("Empty Tempest forecast")

        return Forecast(
            zone = zone,
            latitude = station.lat,
            longitude = station.lon,
            elevation = station.elevation,
            current = current,
            hourlyAll = hourly,
            daily = daily,
            minutely = emptyList(),
            air = air,
            fetchedAt = fetchedAt,
            model = ForecastModels.AUTO,
            marine = null,
            observation = null,
        )
    }
}
