package dev.vis.weather.data

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("weather", Context.MODE_PRIVATE)
    private val cache = context.getSharedPreferences("weather_cache", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    private inline fun <reified T : Enum<T>> enumOf(key: String, default: T): T =
        sp.getString(key, null)?.let { v -> enumValues<T>().firstOrNull { it.name == v } } ?: default

    /**
     * A saved order of enum entries. Entries added in an update go right after the entry that
     * precedes them by default, so new cards/tiles appear in a sensible place.
     */
    private fun <E : Enum<E>> savedOrder(key: String, all: List<E>): List<E>? =
        sp.getString(key, null)?.split(',')?.mapNotNull { n -> all.firstOrNull { it.name == n } }?.distinct()
            ?.let { saved ->
                all.filter { it !in saved }.fold(saved) { order, e ->
                    val at = order.indexOf(all.getOrNull(e.ordinal - 1)) + 1
                    order.take(at) + e + order.drop(at)
                }
            }

    private fun <E : Enum<E>> savedSet(key: String, all: List<E>): Set<E>? =
        sp.getString(key, null)?.split(',')?.mapNotNull { n -> all.firstOrNull { it.name == n } }?.toSet()

    private fun loadSettings(): Settings {
        val d = Settings()
        return Settings(
            theme = enumOf("theme", d.theme),
            oled = sp.getBoolean("oled", d.oled),
            // 1.4 introduced the weather-reactive theme; the old "dynamic colour" switch isn't carried over so everyone sees it.
            colorSource = enumOf("color_source", d.colorSource),
            customSeed = sp.getInt("custom_seed", d.customSeed),
            paletteStyle = enumOf("palette_style", d.paletteStyle),
            secretTheme = sp.getString("secret_theme", null),
            fontStyle = enumOf("font_style_v2", d.fontStyle), // v2: Chunky became the default in 1.5
            fontEdges = enumOf("font_edges", d.fontEdges),
            readingFont = enumOf("reading_font", d.readingFont),
            heroBackground = sp.getBoolean("sky_backdrop", d.heroBackground),
            cardStyle = enumOf("card_style", d.cardStyle),
            monoIcons = sp.getBoolean("mono_icons", d.monoIcons),
            appIcon = enumOf("app_icon", d.appIcon),
            widgetOpacity = sp.getFloat("widget_opacity", d.widgetOpacity).coerceIn(0f, 1f),
            nowWidgetOpensHa = sp.getBoolean("now_widget_ha", d.nowWidgetOpensHa),
            nowWidgetHaPath = sp.getString("now_widget_ha_path", d.nowWidgetHaPath) ?: d.nowWidgetHaPath,
            animations = sp.getBoolean("animations", d.animations),
            pauseOnBatterySaver = sp.getBoolean("pause_battery_saver", d.pauseOnBatterySaver),
            haptics = sp.getBoolean("haptics", d.haptics),
            hourlyStyle = enumOf("hourly_style", d.hourlyStyle),
            showWetBulb = sp.getBoolean("show_wet_bulb", d.showWetBulb),
            dailyDays = sp.getInt("daily_days", d.dailyDays),
            cardOrder = savedOrder("card_order", HomeCard.entries) ?: d.cardOrder,
            hiddenCards = savedSet("hidden_cards", HomeCard.entries) ?: d.hiddenCards,
            tileOrder = savedOrder("tile_order", DetailTile.entries) ?: d.tileOrder,
            hiddenTiles = savedSet("hidden_tiles", DetailTile.entries) ?: d.hiddenTiles,
            tempUnit = enumOf("temp", d.tempUnit),
            windUnit = enumOf("wind", d.windUnit),
            precipUnit = enumOf("precip", d.precipUnit),
            pressureUnit = enumOf("pressure", d.pressureUnit),
            distanceUnit = enumOf("distance", if (sp.getString("temp", null) == "F") DistanceUnit.MI else d.distanceUnit),
            use24h = sp.getBoolean("24h", d.use24h),
            forecastModel = sp.getString("forecast_model", d.forecastModel) ?: d.forecastModel,
            localCorrection = sp.getBoolean("local_correction", d.localCorrection),
            showDataSource = sp.getBoolean("show_source", d.showDataSource),
            tempestEnabled = sp.getBoolean("tempest_enabled", d.tempestEnabled),
            tempestToken = sp.getString("tempest_token", d.tempestToken) ?: d.tempestToken,
            tempestStationId = sp.getString("tempest_station_id", d.tempestStationId) ?: d.tempestStationId,
            airGradientEnabled = sp.getBoolean("airgradient_enabled", d.airGradientEnabled),
            airGradientToken = sp.getString("airgradient_token", d.airGradientToken) ?: d.airGradientToken,
            airGradientLocationId = sp.getString("airgradient_location_id", d.airGradientLocationId) ?: d.airGradientLocationId,
            autoUpdate = sp.getBoolean("auto_update", d.autoUpdate),
        )
    }

    fun updateSettings(transform: (Settings) -> Settings) {
        val s = transform(_settings.value)
        _settings.value = s
        // Cached station coordinates belong to one station; forget them when the ID changes.
        val stationChanged = sp.getString("tempest_station_id", "").orEmpty() != s.tempestStationId
        // Cached Tempest forecasts came from the old station too.
        if (stationChanged) {
            val stale = cache.all.keys.filter { k -> TEMPEST_CACHE_PREFIXES.any { k.startsWith(it) } }
            if (stale.isNotEmpty()) cache.edit { stale.forEach { remove(it) } }
        }
        sp.edit {
            if (stationChanged) {
                remove("tempest_station_lat")
                remove("tempest_station_lon")
                remove("tempest_station_elevation")
            }
            putString("theme", s.theme.name)
            putBoolean("oled", s.oled)
            putString("color_source", s.colorSource.name)
            remove("dynamic")
            putInt("custom_seed", s.customSeed)
            putString("palette_style", s.paletteStyle.name)
            putString("secret_theme", s.secretTheme)
            putString("font_style_v2", s.fontStyle.name)
            putString("font_edges", s.fontEdges.name)
            putString("reading_font", s.readingFont.name)
            putBoolean("sky_backdrop", s.heroBackground)
            remove("hero_bg")
            putString("card_style", s.cardStyle.name)
            putBoolean("mono_icons", s.monoIcons)
            putString("app_icon", s.appIcon.name)
            putFloat("widget_opacity", s.widgetOpacity)
            putBoolean("now_widget_ha", s.nowWidgetOpensHa)
            putString("now_widget_ha_path", s.nowWidgetHaPath)
            putBoolean("animations", s.animations)
            putBoolean("pause_battery_saver", s.pauseOnBatterySaver)
            putBoolean("haptics", s.haptics)
            putString("hourly_style", s.hourlyStyle.name)
            putBoolean("show_wet_bulb", s.showWetBulb)
            putInt("daily_days", s.dailyDays)
            putString("card_order", s.cardOrder.joinToString(",") { it.name })
            putString("hidden_cards", s.hiddenCards.joinToString(",") { it.name })
            putString("tile_order", s.tileOrder.joinToString(",") { it.name })
            putString("hidden_tiles", s.hiddenTiles.joinToString(",") { it.name })
            putString("temp", s.tempUnit.name)
            putString("wind", s.windUnit.name)
            putString("precip", s.precipUnit.name)
            putString("pressure", s.pressureUnit.name)
            putString("distance", s.distanceUnit.name)
            putBoolean("24h", s.use24h)
            putString("forecast_model", s.forecastModel)
            putBoolean("local_correction", s.localCorrection)
            putBoolean("show_source", s.showDataSource)
            putBoolean("tempest_enabled", s.tempestEnabled)
            putString("tempest_token", s.tempestToken)
            putString("tempest_station_id", s.tempestStationId)
            putBoolean("airgradient_enabled", s.airGradientEnabled)
            putString("airgradient_token", s.airGradientToken)
            putString("airgradient_location_id", s.airGradientLocationId)
            putBoolean("auto_update", s.autoUpdate)
        }
    }

    // ---- Tempest station location (fetched once per station ID; NaN = unknown)

    private fun getDouble(key: String): Double =
        if (sp.contains(key)) Double.fromBits(sp.getLong(key, 0L)) else Double.NaN

    private fun putDouble(key: String, value: Double) = sp.edit {
        if (value.isNaN()) remove(key) else putLong(key, value.toRawBits())
    }

    var tempestStationLat: Double
        get() = getDouble("tempest_station_lat")
        set(value) = putDouble("tempest_station_lat", value)

    var tempestStationLon: Double
        get() = getDouble("tempest_station_lon")
        set(value) = putDouble("tempest_station_lon", value)

    var tempestStationElevation: Double
        get() = getDouble("tempest_station_elevation")
        set(value) = putDouble("tempest_station_elevation", value)

    var lastUpdateCheck: Long
        get() = sp.getLong("last_update_check", 0L)
        set(value) = sp.edit { putLong("last_update_check", value) }

    // ---- places

    private fun Place.toJson() = JSONObject().put("name", name).put("region", region).put("lat", lat).put("lon", lon)
    private fun JSONObject.toPlace() = Place(getString("name"), optString("region"), getDouble("lat"), getDouble("lon"))

    var places: List<Place>
        get() = runCatching {
            val arr = JSONArray(sp.getString("places", "[]"))
            (0 until arr.length()).map { arr.getJSONObject(it).toPlace() }
        }.getOrDefault(emptyList())
        set(value) = sp.edit { putString("places", JSONArray().apply { value.forEach { put(it.toJson()) } }.toString()) }

    var currentPlace: Place?
        get() = sp.getString("current_place", null)?.let { runCatching { JSONObject(it).toPlace() }.getOrNull() }
        set(value) = sp.edit { putString("current_place", value?.toJson()?.toString()) }

    /** "current" for device location, a place key for a saved place, or null if never chosen. */
    var selection: String?
        get() = sp.getString("selection", null)
        set(value) = sp.edit { putString("selection", value) }

    // ---- offline cache of the last successful response per place

    fun saveCache(key: String, forecast: String, air: String?, time: Long, marine: String? = null, metar: String? = null) = cache.edit {
        putString("f_$key", forecast)
        putString("a_$key", air)
        putLong("t_$key", time)
        putString("m_$key", marine)
        putString("o_$key", metar)
    }

    /** Marine and METAR JSON stored next to the forecast (either may be null). */
    fun loadExtras(key: String): Pair<String?, String?> = cache.getString("m_$key", null) to cache.getString("o_$key", null)

    fun loadCache(key: String): Triple<String, String?, Long>? {
        val f = cache.getString("f_$key", null) ?: return null
        return Triple(f, cache.getString("a_$key", null), cache.getLong("t_$key", 0L))
    }

    // ---- Tempest cache: raw better_forecast JSON + Open-Meteo air, kept apart from the Open-Meteo slots above
    // so Tempest JSON never reaches the Open-Meteo parser.

    fun saveTempestCache(key: String, forecast: String, air: String?, time: Long) = cache.edit {
        putString("tf_$key", forecast)
        putString("ta_$key", air)
        putLong("tt_$key", time)
    }

    fun loadTempestCache(key: String): Triple<String, String?, Long>? {
        val f = cache.getString("tf_$key", null) ?: return null
        return Triple(f, cache.getString("ta_$key", null), cache.getLong("tt_$key", 0L))
    }

    private companion object {
        val TEMPEST_CACHE_PREFIXES = listOf("tf_", "ta_", "tt_")
    }
}
