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
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * AirGradient sensor near home: overrides the PM2.5/PM10 part of the Open-Meteo air quality.
 * Only used when enabled in Settings → Data; any failure keeps the original air quality.
 * The access token is only ever put in the request URL, never in log lines or exception messages.
 */
object AirGradient {
    private const val TAG = "AirGradient"
    private val USER_AGENT = "ExpressiveWeather/${dev.vis.weather.BuildConfig.VERSION_NAME} (+${Updater.REPO_URL})"

    data class Pm(val pm25: Double, val pm10: Double)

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

    /** Current PM readings for the configured location, or null (failure, no match, no usable values). */
    suspend fun current(token: String, locationId: String): Pm? = withContext(Dispatchers.IO) {
        try {
            val json = get(
                "https://api.airgradient.com/public/api/v1/locations/measures/current?token=" +
                    URLEncoder.encode(token.trim(), "UTF-8")
            )
            select(JSONArray(json), locationId)?.let { pm(it) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val detail = if (e is IOException && e.message?.startsWith("HTTP ") == true) e.message else e.javaClass.simpleName
            Log.w(TAG, "Current measures failed: $detail")
            null
        }
    }

    /** The entry whose locationId matches; with a blank/unmatched id, the only entry if there's exactly one. */
    internal fun select(arr: JSONArray, locationId: String): JSONObject? {
        val entries = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        val id = locationId.trim()
        if (id.isNotEmpty()) {
            entries.firstOrNull { !it.isNull("locationId") && it.optString("locationId").trim() == id }?.let { return it }
        }
        return entries.singleOrNull()
    }

    private fun JSONObject.ok(key: String): Double {
        val v = if (!has(key) || isNull(key)) Double.NaN else optDouble(key, Double.NaN)
        return if (v.isFinite() && v >= 0) v else Double.NaN
    }

    internal fun pm(o: JSONObject): Pm? {
        val pm25 = o.ok("pm02_corrected").takeIf { !it.isNaN() } ?: o.ok("pm02")
        val pm10 = o.ok("pm10_corrected").takeIf { !it.isNaN() } ?: o.ok("pm10")
        if (pm25.isNaN() && pm10.isNaN()) return null
        return Pm(pm25, pm10)
    }

    /**
     * Applies sensor readings to [old] (Open-Meteo). The sensor can only raise the PM-driven US AQI;
     * other pollutants, pollen, EU AQI and the hourly forecast stay from Open-Meteo.
     */
    fun applyTo(old: AirQuality?, pm: Pm): AirQuality {
        val aqi = usAqiFromPm(pm.pm25, pm.pm10)
        if (old == null) {
            return AirQuality(
                euAqi = Double.NaN,
                usAqi = aqi,
                pm25 = pm.pm25,
                pm10 = pm.pm10,
                co = Double.NaN,
                no2 = Double.NaN,
                so2 = Double.NaN,
                o3 = Double.NaN,
                pollen = emptyList(),
                hourly = emptyList(),
            )
        }
        return old.copy(
            pm25 = if (pm.pm25.isNaN()) old.pm25 else pm.pm25,
            pm10 = if (pm.pm10.isNaN()) old.pm10 else pm.pm10,
            usAqi = when {
                old.usAqi.isNaN() -> aqi
                aqi.isNaN() -> old.usAqi
                else -> maxOf(old.usAqi, aqi)
            },
        )
    }

    private class Bp(val cLo: Double, val cHi: Double, val iLo: Int, val iHi: Int)

    /** US EPA PM2.5 breakpoints (µg/m³, 2024 revision), concentration truncated to 0.1. */
    private val PM25 = listOf(
        Bp(0.0, 9.0, 0, 50),
        Bp(9.1, 35.4, 51, 100),
        Bp(35.5, 55.4, 101, 150),
        Bp(55.5, 125.4, 151, 200),
        Bp(125.5, 225.4, 201, 300),
        Bp(225.5, 325.4, 301, 500),
    )

    /** US EPA PM10 breakpoints (µg/m³), concentration truncated to an integer. */
    private val PM10 = listOf(
        Bp(0.0, 54.0, 0, 50),
        Bp(55.0, 154.0, 51, 100),
        Bp(155.0, 254.0, 101, 150),
        Bp(255.0, 354.0, 151, 200),
        Bp(355.0, 424.0, 201, 300),
        Bp(425.0, 604.0, 301, 500),
    )

    private fun aqi(c: Double, table: List<Bp>): Double {
        if (!c.isFinite() || c < 0) return Double.NaN
        val top = table.last()
        if (c > top.cHi) return top.iHi.toDouble()
        val bp = table.firstOrNull { c <= it.cHi } ?: top
        val lo = minOf(c, bp.cHi).coerceAtLeast(bp.cLo)
        return ((bp.iHi - bp.iLo) / (bp.cHi - bp.cLo) * (lo - bp.cLo) + bp.iLo).roundToInt().toDouble()
    }

    /** US AQI from PM2.5 and PM10 (EPA breakpoint interpolation, the higher of the two). NaN if both are missing. */
    fun usAqiFromPm(pm25: Double, pm10: Double): Double {
        // Tiny epsilon so e.g. 35.4 isn't truncated to 35.3 by binary floating point.
        val a = aqi(if (pm25.isFinite()) floor(pm25 * 10 + 1e-9) / 10 else Double.NaN, PM25)
        val b = aqi(if (pm10.isFinite()) floor(pm10 + 1e-9) else Double.NaN, PM10)
        return when {
            a.isNaN() -> b
            b.isNaN() -> a
            else -> maxOf(a, b)
        }
    }
}
