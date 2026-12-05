package dev.vis.weather.data

import android.content.Context
import dev.vis.weather.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * One place to get a forecast for any [Place] from anywhere (app, widgets, notifications, friends):
 * returns the cached copy when fresh enough, otherwise fetches and caches; falls back to the stale cache offline.
 */
object ForecastRepo {
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val memory = ConcurrentHashMap<String, Forecast>()

    fun cached(context: Context, place: Place): Forecast? {
        memory[place.key]?.let { return it }
        return parseCache(context, place)?.also { memory[place.key] = it }
    }

    /** Parse the disk cache for [place] (no memory cache). */
    fun parseCache(context: Context, place: Place): Forecast? {
        val prefs = Prefs(context)
        // Tempest places are only ever cached in the Tempest slots. Air is the raw cached air (no AirGradient
        // override, which stays fetch-time only, like the Open-Meteo cache). Any failure falls through.
        if (prefs.settings.value.tempestEnabled) {
            val t = prefs.loadTempestCache(place.key)
            val lat = prefs.tempestStationLat
            val lon = prefs.tempestStationLon
            if (t != null && lat.isFinite() && lon.isFinite()) {
                val station = TempestApi.Station(lat, lon, prefs.tempestStationElevation)
                runCatching { TempestApi.parseTempestForecast(t.first, t.second, t.third, station) }
                    .getOrNull()?.let { return it }
            }
        }
        val c = prefs.loadCache(place.key) ?: return null
        val (marine, metar) = prefs.loadExtras(place.key)
        return runCatching {
            WeatherApi.parse(c.first, c.second, c.third, marine, Observations.nearest(metar, place.lat, place.lon))
        }.getOrNull()
    }

    /** Remember a forecast the app just fetched so background work doesn't refetch it. */
    fun remember(place: Place, forecast: Forecast) {
        memory[place.key] = forecast
    }

    suspend fun get(context: Context, place: Place, maxAgeMs: Long = 20 * 60_000L): Forecast? {
        val lock = locks.getOrPut(place.key) { Mutex() }
        return lock.withLock {
            val cached = withContext(Dispatchers.Default) { cached(context, place) }
            if (cached != null && System.currentTimeMillis() - cached.fetchedAt < maxAgeMs) return@withLock cached
            runCatching { fetch(context, place) }.getOrNull() ?: cached
        }
    }

    /** Always hits the network; throws on failure. Uses the chosen model, sea data and the local station correction. */
    suspend fun fetch(context: Context, place: Place): Forecast {
        val prefs = Prefs(context)
        val settings = prefs.settings.value
        val station = homeStation(context, prefs, settings)
        val nearHome = station != null &&
            Observations.distanceKm(station.lat, station.lon, place.lat, place.lon) <= TempestApi.RADIUS_KM

        // Personal weather station near home: Tempest replaces Open-Meteo weather (not air). Cached in its own
        // Tempest slots (the Open-Meteo slots stay Open-Meteo-shaped); any failure falls through to the normal
        // pipeline below.
        if (nearHome && station != null && settings.tempestEnabled) {
            fetchTempest(settings, place, station)?.let { (f, tJson, aJson) ->
                withContext(Dispatchers.IO) { prefs.saveTempestCache(place.key, tJson, aJson, f.fetchedAt) }
                val out = withAirGradient(settings, f, nearHome)
                memory[place.key] = out
                return out
            }
        }

        val (fJson, aJson, extras) = coroutineScope {
            val f = async { WeatherApi.forecastJson(place.lat, place.lon, settings.forecastModel) }
            val a = async { WeatherApi.airJson(place.lat, place.lon) }
            val m = async { runCatching { WeatherApi.marineJson(place.lat, place.lon) }.getOrNull() }
            val o = async { if (settings.localCorrection) runCatching { WeatherApi.metarJson(place.lat, place.lon) }.getOrNull() else null }
            Triple(f.await(), a.await(), m.await() to o.await())
        }
        val (marine, metar) = extras
        val now = System.currentTimeMillis()
        val forecast = withContext(Dispatchers.Default) {
            WeatherApi.parse(fJson, aJson, now, marine, Observations.nearest(metar, place.lat, place.lon))
        }
        withContext(Dispatchers.IO) { prefs.saveCache(place.key, fJson, aJson, now, marine, metar) }
        val out = withAirGradient(settings, forecast, nearHome)
        memory[place.key] = out
        return out
    }

    /**
     * Tempest station location when Tempest or AirGradient is enabled and the token and station ID are set.
     * Looked up once per station ID and kept in [Prefs]; null when it can't be obtained.
     */
    private suspend fun homeStation(context: Context, prefs: Prefs, settings: Settings): TempestApi.Station? {
        if (!settings.tempestEnabled && !settings.airGradientEnabled) return null
        val token = settings.tempestToken.trim()
        val id = settings.tempestStationId.trim()
        if (token.isEmpty() || id.isEmpty()) return null
        return try {
            val lat = prefs.tempestStationLat
            val lon = prefs.tempestStationLon
            if (lat.isFinite() && lon.isFinite()) return TempestApi.Station(lat, lon, prefs.tempestStationElevation)
            val s = TempestApi.station(token, id) ?: return null
            // Only keep it if the station ID wasn't changed while we were looking it up.
            if (Prefs(context).settings.value.tempestStationId.trim() == id) {
                withContext(Dispatchers.IO) {
                    prefs.tempestStationLat = s.lat
                    prefs.tempestStationLon = s.lon
                    prefs.tempestStationElevation = s.elevation
                }
            }
            s
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TempestApi.logFailure("Station location", e)
            null
        }
    }

    /**
     * Tempest forecast + Open-Meteo air, with the raw Tempest and air JSON it was built from (for the disk cache),
     * or null on any failure (logged without the token).
     */
    private suspend fun fetchTempest(
        settings: Settings,
        place: Place,
        station: TempestApi.Station,
    ): Triple<Forecast, String, String?>? = try {
        val (tJson, aJson) = coroutineScope {
            val t = async { TempestApi.forecastJson(settings.tempestToken, settings.tempestStationId) }
            val a = async { WeatherApi.airJson(place.lat, place.lon) }
            t.await() to a.await()
        }
        val now = System.currentTimeMillis()
        val f = withContext(Dispatchers.Default) { TempestApi.parseTempestForecast(tJson, aJson, now, station) }
        Triple(f, tJson, aJson)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        TempestApi.logFailure("Tempest forecast", e)
        null
    }

    /** Applies the AirGradient PM override near home; returns [f] unchanged when off or on any failure. */
    private suspend fun withAirGradient(settings: Settings, f: Forecast, nearHome: Boolean): Forecast {
        if (!nearHome || !settings.airGradientEnabled) return f
        val token = settings.airGradientToken.trim()
        if (token.isEmpty()) return f
        val pm = AirGradient.current(token, settings.airGradientLocationId) ?: return f
        return f.copy(air = AirGradient.applyTo(f.air, pm))
    }

    /** Forget in-memory copies (e.g. after the forecast model changed). */
    fun clearMemory() = memory.clear()

    /** Resolve "auto" / "current" / place key to a Place using what the app knows. */
    fun resolve(context: Context, location: String): Place? {
        val prefs = Prefs(context)
        val key = if (location == "auto") prefs.selection else location
        return when (key) {
            null -> prefs.currentPlace ?: prefs.places.firstOrNull()
            "current" -> prefs.currentPlace
            else -> prefs.places.firstOrNull { it.key == key } ?: Friends.all(context).firstOrNull { it.place.key == key }?.place
        }
    }

    fun label(context: Context, location: String): String = when (location) {
        "auto" -> context.getString(R.string.d_loc_selected_place)
        "current" -> context.getString(R.string.d_loc_current_location)
        else -> resolve(context, location)?.name ?: context.getString(R.string.d_loc_saved_place)
    }
}
