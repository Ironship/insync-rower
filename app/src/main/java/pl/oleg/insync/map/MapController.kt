package pl.oleg.insync.map

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleOpacity
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.layers.PropertyFactory.fillColor
import org.maplibre.android.style.layers.PropertyFactory.fillOpacity
import org.maplibre.android.style.layers.PropertyFactory.lineColor
import org.maplibre.android.style.layers.PropertyFactory.lineOpacity
import org.maplibre.android.style.layers.PropertyFactory.lineWidth
import org.maplibre.android.style.sources.GeoJsonSource
import pl.oleg.insync.BafangProtocol
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import kotlin.math.abs

sealed class RegionUiState {
    object Checking : RegionUiState()
    object Locating : RegionUiState()
    data class Downloading(val stage: String, val progress: Float?) : RegionUiState()
    data class TilesPending(val meta: RegionMeta) : RegionUiState()
    data class Ready(val meta: RegionMeta) : RegionUiState()
    data class Error(val message: String, val center: LatLon?) : RegionUiState()
}

data class GeocodeResult(val displayName: String, val lat: Double, val lon: Double)

data class LevelRangeUi(
    val level: Int,
    val areaKm2: Double,
    val clipped: Boolean,
    val bandGeoJson: String?,
    val outlineGeoJson: String?,
    val whPerKm: Double,
)

/**
 * Map feature state: GPS location, address search, automatic offline region download,
 * road graph with elevation, multi-level battery range polygons and MapLibre layers.
 */
class MapController(context: Context) {
    private val appContext = context.applicationContext
    private val store = MapStore(appContext)
    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private val rangeExec = Executors.newSingleThreadExecutor()
    private val searchExec = Executors.newSingleThreadExecutor()
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private var meta: RegionMeta? = null
    private var graph: RoadGraph? = null
    private var styleJson: String? = null
    private var storedChecked = false
    private var mapVisible = false
    private var locationStarted = false
    private var lastErrorCenter: LatLon? = null
    private var tilesSetupRunning = false

    private var map: MapLibreMap? = null
    private var mapGeneration = 0
    private var style: Style? = null
    private var styleReady = false
    private var didCenter = false

    private val levelBandGeoJson = arrayOfNulls<String>(6)
    private val levelOutlineGeoJson = arrayOfNulls<String>(6)
    private var rangeGeneration = 0
    private var rangeRunning = false
    private var rangePending = false
    private var lastQueuedBudget = Double.NaN
    private var lastQueuedBase = Double.NaN
    private var lastQueuedLoc: LatLon? = null
    private var lastQueuedLevels: Map<Int, Double> = emptyMap()

    private var addressSearchGen = 0

    var regionState by mutableStateOf<RegionUiState>(RegionUiState.Checking)
    var mapPackReady by mutableStateOf(false)
    var location by mutableStateOf<LatLon?>(null)
    var selectedAddress by mutableStateOf<GeocodeResult?>(null)
    var addressResults by mutableStateOf<List<GeocodeResult>?>(null)
    var addressSearching by mutableStateOf(false)
    var addressError by mutableStateOf<String?>(null)
    var packVersion by mutableStateOf(0)

    var levelRanges by mutableStateOf<List<LevelRangeUi>>(emptyList())
    var rangeActive by mutableStateOf(false)
    var rangeClipped by mutableStateOf(false)
    var rangeComputing by mutableStateOf(false)
    var maxAssistLevel by mutableStateOf(5)
    var activeAssistLevel by mutableStateOf(0)

    var batteryPct by mutableStateOf(0)
    var batteryEffectiveWh by mutableStateOf(0.0)
    var batteryBudgetWh by mutableStateOf(0.0)
    var batteryBaseWhPerKm by mutableStateOf(DEFAULT_WH_PER_KM)
    var batteryHasData by mutableStateOf(false)
    var batteryFromBms by mutableStateOf(false)
    var batteryConnected by mutableStateOf(false)
    var batteryLevelWh by mutableStateOf<Map<Int, Double>>(emptyMap())

    init {
        try {
            MapLibre.getInstance(appContext)
        } catch (_: Throwable) {
        }
        store.migrateIfNeeded()
        checkStoredPack()
    }

    private fun effectivePoint(): LatLon? =
        selectedAddress?.let { LatLon(it.lat, it.lon) } ?: location

    /** True while the Map tab is on screen; start automatic downloads only when needed. */
    fun setMapVisible(visible: Boolean) {
        mapVisible = visible
        if (visible) evaluateRegion()
    }

    private fun checkStoredPack() {
        bg.execute {
            val m = store.loadMeta()
            val g = if (m != null) store.loadGraph() else null
            val s = store.loadStyleJson()
            main.post {
                storedChecked = true
                if (m != null && g != null) {
                    meta = m
                    graph = g
                    styleJson = s
                    if (s != null && store.tilesReady) {
                        packVersion++
                        mapPackReady = true
                        regionState = RegionUiState.Ready(m)
                    } else {
                        regionState = RegionUiState.TilesPending(m)
                    }
                } else {
                    meta = null
                    graph = null
                    styleJson = null
                    regionState = RegionUiState.Locating
                }
                evaluateRegion()
                requestRangeRecompute(force = true)
            }
        }
    }

    // ---- location -------------------------------------------------------

    @SuppressLint("MissingPermission")
    fun startLocation() {
        if (locationStarted) return
        if (!hasLocationPermission(appContext)) return
        locationStarted = true
        var best: Location? = null
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            val enabled = try {
                locationManager.isProviderEnabled(provider)
            } catch (_: Throwable) {
                false
            }
            try {
                val last = locationManager.getLastKnownLocation(provider)
                if (last != null && (best == null || last.time > best.time)) best = last
            } catch (_: Throwable) {
            }
            if (enabled) requestUpdatesFor(provider)
        }
        if (best != null) onLocation(best)
    }

    @SuppressLint("MissingPermission")
    private fun requestUpdatesFor(provider: String) {
        if (!hasLocationPermission(appContext)) return
        try {
            locationManager.requestLocationUpdates(
                provider, 1500L, 3f, locationListener, Looper.getMainLooper(),
            )
        } catch (_: Throwable) {
        }
    }

    fun stopLocation() {
        if (!locationStarted) return
        locationStarted = false
        try {
            locationManager.removeUpdates(locationListener)
        } catch (_: Throwable) {
        }
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            this@MapController.onLocation(location)
        }

        override fun onProviderEnabled(provider: String) {
            if (locationStarted) requestUpdatesFor(provider)
        }
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private fun onLocation(loc: Location) {
        val ll = LatLon(loc.latitude, loc.longitude)
        val prev = location
        if (prev != null && RangeEngine.distanceM(prev.lat, prev.lon, ll.lat, ll.lon) < 2.0) return
        val firstFix = prev == null
        location = ll
        applyUserSource()
        if (selectedAddress == null) {
            val errCenter = lastErrorCenter
            if (regionState is RegionUiState.Error && errCenter != null &&
                RangeEngine.distanceM(errCenter.lat, errCenter.lon, ll.lat, ll.lon) > 1000.0
            ) {
                regionState = RegionUiState.Locating
            }
            evaluateRegion()
            if (regionState is RegionUiState.Ready) {
                if (firstFix) centerOnEffective(false)
                requestRangeRecompute()
            }
        }
    }

    private fun inside(m: RegionMeta, loc: LatLon): Boolean =
        RangeEngine.distanceM(m.centerLat, m.centerLon, loc.lat, loc.lon) <= m.radiusM * 1.02

    // ---- automatic region management ------------------------------------

    /** Makes sure the offline pack exists and covers the current start point; downloads when needed. */
    private fun evaluateRegion() {
        if (!storedChecked || !mapVisible) return
        if (regionState is RegionUiState.Downloading || tilesSetupRunning) return
        val m = meta
        val g = graph
        val p = effectivePoint()
        if (m != null && g != null) {
            // The saved style contains a dated provider tile URL; after a week the pack
            // is refreshed in the background (fresh style + tiles) while the previous map stays visible.
            val stale = m.createdAt > 0 && System.currentTimeMillis() - m.createdAt > STALE_PACK_MS
            val needTiles = styleJson == null || !store.tilesReady || stale
            if (needTiles) {
                if (p != null && !inside(m, p)) {
                    if (regionState is RegionUiState.Error) return
                    downloadRegion(p)
                } else {
                    if (regionState is RegionUiState.Error) return
                    autoDownloadTiles(m, forceStyleRefresh = stale)
                }
                return
            }
            if (p == null) {
                if (regionState !is RegionUiState.Error) regionState = RegionUiState.Ready(m)
                return
            }
            if (inside(m, p)) {
                regionState = RegionUiState.Ready(m)
                return
            }
            if (regionState is RegionUiState.Error) return
            downloadRegion(p)
            return
        }
        if (p == null) {
            if (regionState !is RegionUiState.Error) regionState = RegionUiState.Locating
            return
        }
        if (regionState is RegionUiState.Error) return
        downloadRegion(p)
    }

    private fun autoDownloadTiles(m: RegionMeta, forceStyleRefresh: Boolean = false) {
        if (tilesSetupRunning || regionState is RegionUiState.Downloading) return
        tilesSetupRunning = true
        val needStyle = styleJson == null || forceStyleRefresh
        regionState = RegionUiState.Downloading(
            if (needStyle) "Downloading map style…" else "Downloading offline map tiles…", 0f,
        )
        if (!needStyle) {
            tilesSetupRunning = false
            startMapTilesDownload(m)
            return
        }
        bg.execute {
            try {
                val styleText = RegionBuilder.fetchStyleJson()
                store.saveStyleJson(styleText)
                val refreshedMeta = m.copy(createdAt = System.currentTimeMillis())
                store.saveMeta(refreshedMeta)
                main.post {
                    tilesSetupRunning = false
                    meta = refreshedMeta
                    styleJson = styleText
                    startMapTilesDownload(refreshedMeta)
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                main.post {
                    tilesSetupRunning = false
                    store.tilesReady = false
                    val c = LatLon(m.centerLat, m.centerLon)
                    lastErrorCenter = c
                    regionState = RegionUiState.Error("Failed to download map style: $msg", c)
                }
            }
        }
    }

    private fun downloadRegion(center: LatLon) {
        if (regionState is RegionUiState.Downloading) return
        lastErrorCenter = center
        val radius = suggestedRadiusM()
        regionState = RegionUiState.Downloading("Downloading roads (OpenStreetMap)…", null)
        bg.execute {
            try {
                val (newGraph, newMeta) = RegionBuilder.build(center.lat, center.lon, radius) { stage ->
                    main.post {
                        if (regionState is RegionUiState.Downloading) {
                            regionState = RegionUiState.Downloading(stage, null)
                        }
                    }
                }
                store.saveGraph(newGraph)
                store.saveMeta(newMeta)
                store.tilesReady = false
                main.post {
                    meta = newMeta
                    graph = newGraph
                    styleJson = null
                    clearRange()
                    if (regionState is RegionUiState.Downloading) {
                        regionState = RegionUiState.Downloading("Downloading map style…", null)
                    }
                }
                val styleText = RegionBuilder.fetchStyleJson()
                store.saveStyleJson(styleText)
                main.post {
                    styleJson = styleText
                    startMapTilesDownload(newMeta)
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                main.post {
                    lastErrorCenter = center
                    regionState = RegionUiState.Error("Failed to download region: $msg", center)
                }
            }
        }
    }

    fun retry() {
        if (regionState is RegionUiState.Downloading || tilesSetupRunning) return
        regionState = RegionUiState.Locating
        evaluateRegion()
    }

    private fun startMapTilesDownload(m: RegionMeta) {
        regionState = RegionUiState.Downloading("Downloading offline map tiles…", 0f)
        try {
            startMapTilesDownloadInner(m)
        } catch (t: Throwable) {
            store.tilesReady = false
            val c = LatLon(m.centerLat, m.centerLon)
            lastErrorCenter = c
            regionState = RegionUiState.Error(
                "Failed to download map tiles: ${t.message ?: t.javaClass.simpleName}", c,
            )
        }
    }

    private fun startMapTilesDownloadInner(m: RegionMeta) {
        OfflineMapManager(appContext).download(
            m,
            onProgress = { p ->
                main.post {
                    if (regionState is RegionUiState.Downloading) {
                        regionState = RegionUiState.Downloading("Downloading offline map tiles…", p)
                    }
                }
            },
            onDone = {
                main.post {
                    store.tilesReady = true
                    packVersion++
                    mapPackReady = true
                    regionState = RegionUiState.Ready(m)
                    evaluateRegion()
                    requestRangeRecompute(force = true)
                }
            },
            onError = { msg ->
                main.post {
                    store.tilesReady = false
                    val c = LatLon(m.centerLat, m.centerLon)
                    lastErrorCenter = c
                    regionState = RegionUiState.Error("Failed to download map tiles: $msg", c)
                }
            },
        )
    }

    // ---- address search / selection -------------------------------------

    fun searchAddress(query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        val gen = ++addressSearchGen
        addressSearching = true
        addressError = null
        addressResults = null
        searchExec.execute {
            try {
                val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=5&accept-language=en&q=" +
                    URLEncoder.encode(q, "UTF-8")
                val text = httpGetText(url)
                val arr = org.json.JSONArray(text)
                val list = ArrayList<GeocodeResult>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val lat = o.optString("lat").toDoubleOrNull() ?: continue
                    val lon = o.optString("lon").toDoubleOrNull() ?: continue
                    val name = o.optString("display_name").ifBlank { q }
                    list.add(GeocodeResult(name, lat, lon))
                }
                main.post {
                    if (gen != addressSearchGen) return@post
                    addressSearching = false
                    addressResults = list
                    if (list.isEmpty()) addressError = "Address not found"
                }
            } catch (t: Throwable) {
                main.post {
                    if (gen != addressSearchGen) return@post
                    addressSearching = false
                    addressError = "Address search failed (requires internet): ${t.message ?: t.javaClass.simpleName}"
                    addressResults = null
                }
            }
        }
    }

    fun dismissAddressResults() {
        addressSearchGen++
        addressSearching = false
        addressResults = null
        addressError = null
    }

    fun selectAddress(result: GeocodeResult) {
        selectedAddress = result
        addressResults = null
        addressError = null
        applyAddressSource()
        if (regionState is RegionUiState.Error) regionState = RegionUiState.Locating
        evaluateRegion()
        requestRangeRecompute(force = true)
        if (regionState is RegionUiState.Ready) centerOnEffective(true)
    }

    fun clearAddress() {
        if (selectedAddress == null) {
            goToMyLocation()
            return
        }
        selectedAddress = null
        addressResults = null
        addressError = null
        applyAddressSource()
        if (regionState is RegionUiState.Error) regionState = RegionUiState.Locating
        evaluateRegion()
        requestRangeRecompute(force = true)
        if (regionState is RegionUiState.Ready) centerOnEffective(true)
    }

    fun goToMyLocation() {
        val hadAddress = selectedAddress != null
        if (hadAddress) {
            selectedAddress = null
            addressResults = null
            addressError = null
            applyAddressSource()
            if (regionState is RegionUiState.Error) regionState = RegionUiState.Locating
            requestRangeRecompute(force = true)
        }
        val loc = location
        if (loc == null) {
            startLocation()
            return
        }
        evaluateRegion()
        if (regionState is RegionUiState.Ready) centerOnEffective(true)
    }

    // ---- battery / assist -----------------------------------------------

    fun updateBattery(
        pct: Int,
        remainWh: Double,
        whPerKm: Double?,
        connected: Boolean,
        hasBms: Boolean,
        fullAh: Double = 0.0,
        levelWhPerKm: Map<Int, Double> = emptyMap(),
    ) {
        val saneLevels = levelWhPerKm.filter { (lvl, v) ->
            lvl in 1..5 && v.isFinite() && v in 2.0..30.0
        }
        val packWh = if (fullAh in 5.0..30.0) fullAh * NOMINAL_VOLTAGE else DEFAULT_PACK_WH
        val effective = when {
            remainWh > 0.5 -> remainWh
            pct > 0 -> pct / 100.0 * packWh
            else -> 0.0
        }
        val hasData = effective > 0.5 && pct > 0
        val base = whPerKm?.takeIf { it.isFinite() && it in 2.0..30.0 } ?: DEFAULT_WH_PER_KM
        val budget = if (hasData) effective * (1.0 - RESERVE_FRACTION) else 0.0
        val changed = batteryHasData != hasData ||
            abs(batteryBudgetWh - budget) > 0.2 ||
            abs(batteryBaseWhPerKm - base) > 0.01 ||
            batteryConnected != connected ||
            batteryLevelWh != saneLevels
        batteryPct = pct.coerceIn(0, 100)
        batteryEffectiveWh = effective
        batteryBudgetWh = budget
        batteryBaseWhPerKm = base
        batteryHasData = hasData
        batteryFromBms = hasBms && remainWh > 0.5
        batteryConnected = connected
        batteryLevelWh = saneLevels
        if (changed) requestRangeRecompute()
    }

    /** Assist-level consumption multiplier relative to the base model: learned per level when available. */
    fun effectiveFactor(level: Int): Double {
        val lvl = level.coerceIn(1, 5)
        val learned = batteryLevelWh[lvl]
        return if (learned != null && batteryBaseWhPerKm > 0.0) {
            (learned / batteryBaseWhPerKm).coerceIn(0.30, 2.50)
        } else {
            assistFactor(lvl)
        }
    }

    fun updateAssist(hasPas: Boolean, pasIndex: Int, pasNum: Int) {
        val levels = (BafangProtocol.pasTable(pasNum).size - 2).coerceIn(1, 5)
        val active = if (hasPas && pasIndex >= 2) (pasIndex - 1).coerceIn(1, levels) else 0
        val levelsChanged = levels != maxAssistLevel
        maxAssistLevel = levels
        activeAssistLevel = active
        if (levelsChanged) {
            requestRangeRecompute(force = true)
        }
        applyRangeSources()
        updateRangeLayerStyles()
    }

    private fun suggestedRadiusM(): Double {
        val fullRangeKm = if (batteryHasData && batteryPct >= 5) {
            val currentFlat = (batteryEffectiveWh * (1.0 - RESERVE_FRACTION)) / batteryBaseWhPerKm
            (currentFlat / (batteryPct / 100.0)).coerceIn(10.0, 90.0)
        } else {
            38.0
        }
        return (fullRangeKm * 550.0).coerceIn(9000.0, 25000.0)
    }

    // ---- multi-level range computation ----------------------------------

    private fun clearRange() {
        rangeGeneration++
        rangePending = false
        levelRanges = emptyList()
        for (i in levelBandGeoJson.indices) {
            levelBandGeoJson[i] = null
            levelOutlineGeoJson[i] = null
        }
        rangeActive = false
        rangeClipped = false
        rangeComputing = false
        lastQueuedBudget = Double.NaN
        lastQueuedBase = Double.NaN
        lastQueuedLoc = null
        lastQueuedLevels = emptyMap()
        applyRangeSources()
        updateRangeLayerStyles()
    }

    private fun requestRangeRecompute(force: Boolean = false) {
        val g = graph
        val m = meta
        val p = effectivePoint()
        if (g == null || m == null || p == null || !inside(m, p) || !batteryHasData || batteryBudgetWh <= 1.0) {
            if (levelRanges.isNotEmpty() || rangeActive || rangeComputing) clearRange()
            return
        }
        val budgetQ = Math.round(batteryBudgetWh).toDouble()
        val baseQ = Math.round(batteryBaseWhPerKm * 20.0) / 20.0
        val moved = lastQueuedLoc == null ||
            RangeEngine.distanceM(lastQueuedLoc!!.lat, lastQueuedLoc!!.lon, p.lat, p.lon) >= 40.0
        if (!force && budgetQ == lastQueuedBudget && baseQ == lastQueuedBase && !moved &&
            batteryLevelWh == lastQueuedLevels
        ) return
        lastQueuedBudget = budgetQ
        lastQueuedBase = baseQ
        lastQueuedLoc = p
        lastQueuedLevels = batteryLevelWh
        if (rangeRunning) {
            rangePending = true
            return
        }
        startRangeJob(g, m, p, batteryBudgetWh, batteryBaseWhPerKm, maxAssistLevel)
    }

    private fun startRangeJob(
        g: RoadGraph,
        m: RegionMeta,
        p: LatLon,
        budget: Double,
        base: Double,
        levels: Int,
    ) {
        rangeRunning = true
        rangeComputing = true
        val gen = ++rangeGeneration
        val factors = DoubleArray(levels) { effectiveFactor(it + 1) }
        // Zones must be nested: enforce non-decreasing multipliers (learned values from
        // ride noise could otherwise reverse the order of adjacent levels).
        for (i in 1 until levels) {
            if (factors[i] < factors[i - 1]) factors[i] = factors[i - 1]
        }
        rangeExec.execute {
            val raw = try {
                RangeEngine.computeLevels(
                    g, m, p.lat, p.lon, budget, base, CLIMB_WH_PER_M, factors,
                )
            } catch (_: Throwable) {
                emptyList()
            }
            val results = raw.map { r ->
                LevelRangeUi(
                    level = r.level,
                    areaKm2 = r.reachableAreaKm2,
                    clipped = r.clipped,
                    bandGeoJson = r.bandGeoJson,
                    outlineGeoJson = r.reachableGeoJson,
                    whPerKm = base * factors[(r.level - 1).coerceIn(0, factors.lastIndex)],
                )
            }
            val clippedAny = raw.any { it.clipped }
            val activeAny = raw.any { it.bandGeoJson != null }
            main.post {
                rangeRunning = false
                if (gen == rangeGeneration) {
                    levelRanges = results
                    for (i in levelBandGeoJson.indices) {
                        levelBandGeoJson[i] = null
                        levelOutlineGeoJson[i] = null
                    }
                    for (r in results) {
                        if (r.level in 1..5) {
                            levelBandGeoJson[r.level] = r.bandGeoJson
                            levelOutlineGeoJson[r.level] = r.outlineGeoJson
                        }
                    }
                    rangeClipped = clippedAny
                    rangeActive = activeAny
                    rangeComputing = false
                    applyRangeSources()
                    updateRangeLayerStyles()
                }
                if (rangePending) {
                    rangePending = false
                    requestRangeRecompute(force = true)
                }
            }
        }
    }

    // ---- MapLibre map ---------------------------------------------------

    fun onMapReady(m: MapLibreMap) {
        val gen = ++mapGeneration
        map = m
        style = null
        styleReady = false
        didCenter = false
        try {
            m.uiSettings?.setCompassEnabled(true)
            m.uiSettings?.setAttributionEnabled(false)
            m.uiSettings?.setLogoEnabled(false)
            m.uiSettings?.setRotateGesturesEnabled(true)
            m.uiSettings?.setTiltGesturesEnabled(true)
            val json = styleJson ?: store.loadStyleJson()
            val builder = if (json != null) {
                Style.Builder().fromJson(json)
            } else {
                Style.Builder().fromUri(RegionBuilder.STYLE_URL)
            }
            m.setStyle(builder, object : Style.OnStyleLoaded {
                override fun onStyleLoaded(st: Style) {
                    if (gen != mapGeneration || map !== m) return
                    try {
                        onStyleLoaded(st)
                    } catch (t: Throwable) {
                        Log.e(TAG, "style setup failed", t)
                        styleReady = false
                    }
                }
            })
        } catch (t: Throwable) {
            Log.e(TAG, "map style load failed", t)
            styleReady = false
            // A corrupted saved style must not block the map forever: reject it
            // and let the automatic download replace it with a fresh one.
            styleJson = null
            store.tilesReady = false
            evaluateRegion()
        }
    }

    private fun onStyleLoaded(st: Style) {
        style = st
        styleReady = true
        for (lvl in 1..5) {
            try {
                val color = levelColorHex(lvl, maxAssistLevel)
                val fillSrc = "range-src-$lvl"
                val outlineSrc = "range-outline-src-$lvl"
                st.addSource(GeoJsonSource(fillSrc, EMPTY_FC))
                st.addLayer(
                    FillLayer("range-fill-$lvl", fillSrc).withProperties(
                        fillColor(color),
                        fillOpacity(0.34f),
                    ),
                )
                st.addSource(GeoJsonSource(outlineSrc, EMPTY_FC))
                st.addLayer(
                    LineLayer("range-line-$lvl", outlineSrc).withProperties(
                        lineColor(color),
                        lineWidth(1.8f),
                        lineOpacity(0.9f),
                    ),
                )
            } catch (t: Throwable) {
                Log.e(TAG, "adding range layers $lvl failed", t)
            }
        }
        try {
            st.addSource(GeoJsonSource("address-source", EMPTY_FC))
            st.addLayer(
                CircleLayer("address-dot", "address-source").withProperties(
                    circleRadius(8.5f),
                    circleColor("#FFD166"),
                    circleStrokeWidth(2.5f),
                    circleStrokeColor("#071326"),
                ),
            )
        } catch (t: Throwable) {
            Log.e(TAG, "adding address layer failed", t)
        }
        try {
            st.addSource(GeoJsonSource("user-source", EMPTY_FC))
            st.addLayer(
                CircleLayer("user-halo", "user-source").withProperties(
                    circleRadius(14f),
                    circleColor("#2EA8FF"),
                    circleOpacity(0.22f),
                ),
            )
            st.addLayer(
                CircleLayer("user-dot", "user-source").withProperties(
                    circleRadius(7.5f),
                    circleColor("#FFFFFF"),
                    circleStrokeWidth(2.5f),
                    circleStrokeColor("#0B1D30"),
                ),
            )
        } catch (t: Throwable) {
            Log.e(TAG, "adding user layer failed", t)
        }
        applyRangeSources()
        applyAddressSource()
        applyUserSource()
        updateRangeLayerStyles()
        if (!didCenter) {
            didCenter = true
            centerOnEffective(false)
        }
    }

    fun onMapDestroyed() {
        mapGeneration++
        map = null
        style = null
        styleReady = false
        didCenter = false
    }

    fun centerMap() {
        centerOnEffective(true)
    }

    private fun centerOnEffective(animate: Boolean) {
        val m = map ?: return
        val p = effectivePoint()
        val metaNow = meta
        val target: LatLon
        val zoom: Double
        if (p != null && (metaNow == null || inside(metaNow, p))) {
            target = p
            zoom = if (selectedAddress != null) 13.0 else 12.0
        } else if (metaNow != null) {
            target = LatLon(metaNow.centerLat, metaNow.centerLon)
            zoom = 10.0
        } else {
            return
        }
        val update = CameraUpdateFactory.newLatLngZoom(LatLng(target.lat, target.lon), zoom)
        try {
            if (animate) m.animateCamera(update, 600) else m.moveCamera(update)
        } catch (_: Throwable) {
        }
    }

    private fun applyRangeSources() {
        if (!styleReady) return
        val st = style ?: return
        for (lvl in 1..5) {
            val available = lvl <= maxAssistLevel
            val bandSrc = st.getSource("range-src-$lvl") as? GeoJsonSource
            try {
                bandSrc?.setGeoJson(if (available) levelBandGeoJson[lvl] ?: EMPTY_FC else EMPTY_FC)
            } catch (_: Throwable) {
            }
            val lineSrc = st.getSource("range-outline-src-$lvl") as? GeoJsonSource
            try {
                lineSrc?.setGeoJson(if (available) levelOutlineGeoJson[lvl] ?: EMPTY_FC else EMPTY_FC)
            } catch (_: Throwable) {
            }
        }
    }

    private fun applyAddressSource() {
        if (!styleReady) return
        val src = style?.getSource("address-source") as? GeoJsonSource ?: return
        val a = selectedAddress
        val json = if (a == null) {
            EMPTY_FC
        } else {
            pointGeoJson(a.lat, a.lon)
        }
        try {
            src.setGeoJson(json)
        } catch (_: Throwable) {
        }
    }

    private fun applyUserSource() {
        if (!styleReady) return
        val loc = location ?: return
        val src = style?.getSource("user-source") as? GeoJsonSource ?: return
        try {
            src.setGeoJson(pointGeoJson(loc.lat, loc.lon))
        } catch (_: Throwable) {
        }
    }

    private fun pointGeoJson(lat: Double, lon: Double): String =
        "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"properties\":{},\"geometry\":{\"type\":\"Point\",\"coordinates\":[$lon,$lat]}}]}"

    private fun updateRangeLayerStyles() {
        if (!styleReady) return
        val st = style ?: return
        val active = activeAssistLevel
        for (lvl in 1..5) {
            val color = levelColorHex(lvl, maxAssistLevel)
            val isActive = lvl == active
            val available = lvl <= maxAssistLevel
            val fillOpacity = when {
                !available -> 0f
                isActive -> 0.62f
                active == 0 -> 0.42f
                else -> 0.36f
            }
            try {
                (st.getLayer("range-fill-$lvl") as? FillLayer)?.setProperties(
                    fillColor(color),
                    fillOpacity(fillOpacity),
                )
                (st.getLayer("range-line-$lvl") as? LineLayer)?.setProperties(
                    lineColor(color),
                    lineWidth(if (isActive) 4.8f else 2.0f),
                    lineOpacity(if (!available) 0f else if (isActive) 1.0f else 0.9f),
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun httpGetText(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 20000
            setRequestProperty("User-Agent", "InSyncRower/2.11 (https://github.com/Ironship/insync-rower)")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            if (code != 200) throw java.io.IOException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    fun dispose() {
        stopLocation()
        addressSearchGen++
        main.removeCallbacksAndMessages(null)
        bg.shutdownNow()
        rangeExec.shutdownNow()
        searchExec.shutdownNow()
    }

    companion object {
        private const val TAG = "InSyncMap"
        const val RESERVE_FRACTION = 0.10
        const val DEFAULT_WH_PER_KM = 9.0

        // 10S5P: nominal 36 V (3.6 V per cell). When the BMS does not report energy,
        // convert the controller percentage using the learned pack capacity (fullAh);
        // without it, assume the design 10 Ah x 36 V.
        const val NOMINAL_VOLTAGE = 36.0
        const val DEFAULT_PACK_WH = 360.0
        const val STALE_PACK_MS = 7L * 24L * 3600L * 1000L
        const val CLIMB_WH_PER_M = 100.0 * 9.81 / 3600.0 / 0.72
        private const val EMPTY_FC = "{\"type\":\"FeatureCollection\",\"features\":[]}"

        // relative battery consumption per assist level (level 1 = green / longest range)
        private val ASSIST_FACTORS = doubleArrayOf(0.0, 0.55, 0.72, 0.92, 1.18, 1.50)

        fun assistFactor(level: Int): Double = ASSIST_FACTORS[level.coerceIn(1, 5)]

        private val LEVEL_COLORS = arrayOf("#2ECC71", "#B8E22E", "#FFD93D", "#FF9F1C", "#FF4D4D")

        fun levelColorHex(level: Int, maxLevel: Int = 5): String {
            val max = maxLevel.coerceIn(1, 5)
            val lvl = level.coerceIn(1, max)
            if (max == 1) return LEVEL_COLORS[0]
            val stop = Math.round((lvl - 1).toDouble() * 4.0 / (max - 1).toDouble()).toInt().coerceIn(0, 4)
            return LEVEL_COLORS[stop]
        }

        fun hasLocationPermission(context: Context): Boolean {
            val fine = ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
            val coarse = ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_COARSE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
            return fine || coarse
        }
    }
}
