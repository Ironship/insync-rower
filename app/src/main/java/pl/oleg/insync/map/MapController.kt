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
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.layers.PropertyFactory.fillColor
import org.maplibre.android.style.layers.PropertyFactory.fillOpacity
import org.maplibre.android.style.layers.PropertyFactory.fillOutlineColor
import org.maplibre.android.style.layers.PropertyFactory.lineColor
import org.maplibre.android.style.layers.PropertyFactory.lineOpacity
import org.maplibre.android.style.layers.PropertyFactory.lineWidth
import org.maplibre.android.style.sources.GeoJsonSource
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

sealed class RegionUiState {
    object Checking : RegionUiState()
    object Locating : RegionUiState()
    data class NoRegion(val lat: Double, val lon: Double, val radiusM: Double) : RegionUiState()
    data class Downloading(val stage: String, val progress: Float?) : RegionUiState()
    data class TilesPending(val meta: RegionMeta) : RegionUiState()
    data class Ready(val meta: RegionMeta) : RegionUiState()
    data class OutsideRegion(val location: LatLon, val meta: RegionMeta) : RegionUiState()
    data class Error(val message: String, val center: LatLon?) : RegionUiState()
}

/**
 * Map feature state: GPS location, offline region download, road graph, battery-aware
 * range polygon and MapLibre source/layer updates.
 */
class MapController(context: Context) {
    private val appContext = context.applicationContext
    private val store = MapStore(appContext)
    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private val rangeExec = Executors.newSingleThreadExecutor()
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private var meta: RegionMeta? = null
    private var graph: RoadGraph? = null
    private var styleJson: String? = null
    private var storedChecked = false
    private var locationStarted = false
    private var lastErrorCenter: LatLon? = null

    private var map: MapLibreMap? = null
    private var mapGeneration = 0
    private var style: Style? = null
    private var styleReady = false
    private var didCenter = false

    private var rangeGeoJson: String? = null
    private var rangeGeneration = 0
    private var lastQueuedBudget = Double.NaN
    private var lastQueuedBase = Double.NaN
    private var lastQueuedLoc: LatLon? = null

    var regionState by mutableStateOf<RegionUiState>(RegionUiState.Checking)
    var location by mutableStateOf<LatLon?>(null)
    var packVersion by mutableStateOf(0)

    var rangeActive by mutableStateOf(false)
    var rangeAreaKm2 by mutableStateOf(0.0)
    var rangeClipped by mutableStateOf(false)
    var rangeComputing by mutableStateOf(false)

    var batteryPct by mutableStateOf(0)
    var batteryEffectiveWh by mutableStateOf(0.0)
    var batteryBudgetWh by mutableStateOf(0.0)
    var batteryBaseWhPerKm by mutableStateOf(DEFAULT_WH_PER_KM)
    var batteryHasData by mutableStateOf(false)
    var batteryFromBms by mutableStateOf(false)
    var batteryConnected by mutableStateOf(false)

    init {
        try {
            MapLibre.getInstance(appContext)
        } catch (_: Throwable) {
        }
        checkStoredPack()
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
                        regionState = RegionUiState.Ready(m)
                    } else {
                        regionState = RegionUiState.TilesPending(m)
                    }
                } else {
                    regionState = RegionUiState.Locating
                }
                location?.let { updateRegionForLocation(it) }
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
            if (enabled) {
                try {
                    locationManager.requestLocationUpdates(
                        provider, 1500L, 3f, locationListener, Looper.getMainLooper(),
                    )
                } catch (_: Throwable) {
                }
            }
        }
        if (best != null) onLocation(best)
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

        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private fun onLocation(loc: Location) {
        val ll = LatLon(loc.latitude, loc.longitude)
        val prev = location
        if (prev != null && RangeEngine.distanceM(prev.lat, prev.lon, ll.lat, ll.lon) < 2.0) return
        location = ll
        applyUserSource()
        updateRegionForLocation(ll)
        if (regionState is RegionUiState.Ready || regionState is RegionUiState.OutsideRegion) {
            requestRangeRecompute()
        }
    }

    private fun updateRegionForLocation(loc: LatLon) {
        if (!storedChecked) return
        val m = meta
        val g = graph
        if (m != null && g != null) {
            if (styleJson != null && store.tilesReady) {
                regionState = if (inside(m, loc)) RegionUiState.Ready(m) else RegionUiState.OutsideRegion(loc, m)
            } else if (regionState !is RegionUiState.Downloading && regionState !is RegionUiState.Error) {
                regionState = RegionUiState.TilesPending(m)
            }
        } else if (regionState !is RegionUiState.Downloading && regionState !is RegionUiState.Error) {
            regionState = RegionUiState.NoRegion(loc.lat, loc.lon, suggestedRadiusM())
        }
    }

    private fun inside(m: RegionMeta, loc: LatLon): Boolean =
        RangeEngine.distanceM(m.centerLat, m.centerLon, loc.lat, loc.lon) <= m.radiusM * 1.02

    // ---- battery --------------------------------------------------------

    fun updateBattery(pct: Int, remainWh: Double, whPerKm: Double?, connected: Boolean, hasBms: Boolean) {
        val effective = when {
            remainWh > 0.5 -> remainWh
            pct > 0 -> pct / 100.0 * DEFAULT_PACK_WH
            else -> 0.0
        }
        val hasData = effective > 0.5 && pct > 0
        val base = whPerKm?.takeIf { it.isFinite() && it in 2.0..30.0 } ?: DEFAULT_WH_PER_KM
        val budget = if (hasData) effective * (1.0 - RESERVE_FRACTION) else 0.0
        val changed = batteryHasData != hasData ||
            abs(batteryBudgetWh - budget) > 0.2 ||
            abs(batteryBaseWhPerKm - base) > 0.01 ||
            batteryConnected != connected
        batteryPct = pct.coerceIn(0, 100)
        batteryEffectiveWh = effective
        batteryBudgetWh = budget
        batteryBaseWhPerKm = base
        batteryHasData = hasData
        batteryFromBms = hasBms && remainWh > 0.5
        batteryConnected = connected
        updateRangeLayerColors()
        if (changed) requestRangeRecompute()
    }

    private fun suggestedRadiusM(): Double {
        val fullRangeKm = if (batteryHasData && batteryPct >= 5) {
            val currentFlat = (batteryEffectiveWh * (1.0 - RESERVE_FRACTION)) / batteryBaseWhPerKm
            (currentFlat / (batteryPct / 100.0)).coerceIn(10.0, 90.0)
        } else {
            38.0
        }
        return (fullRangeKm * 480.0).coerceIn(9000.0, 20000.0)
    }

    // ---- download -------------------------------------------------------

    fun downloadRegion(center: LatLon) {
        if (regionState is RegionUiState.Downloading) return
        lastErrorCenter = center
        val radius = suggestedRadiusM()
        regionState = RegionUiState.Downloading("Pobieram drogi (OpenStreetMap)…", null)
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
                }
                val style = RegionBuilder.fetchStyleJson()
                store.saveStyleJson(style)
                main.post {
                    styleJson = style
                    startMapTilesDownload(newMeta)
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                main.post {
                    lastErrorCenter = center
                    regionState = RegionUiState.Error("Nie udało się pobrać regionu: $msg", center)
                }
            }
        }
    }

    fun retry() {
        if (regionState is RegionUiState.Downloading) return
        val m = meta
        val g = graph
        if (m != null && g != null && (!store.tilesReady || regionState is RegionUiState.TilesPending)) {
            if (styleJson == null) {
                regionState = RegionUiState.Downloading("Pobieram styl mapy…", null)
                bg.execute {
                    try {
                        val style = RegionBuilder.fetchStyleJson()
                        store.saveStyleJson(style)
                        main.post {
                            styleJson = style
                            startMapTilesDownload(m)
                        }
                    } catch (t: Throwable) {
                        main.post {
                            regionState = RegionUiState.Error(
                                "Nie udało się pobrać stylu mapy: ${t.message ?: t.javaClass.simpleName}",
                                LatLon(m.centerLat, m.centerLon),
                            )
                        }
                    }
                }
            } else {
                startMapTilesDownload(m)
            }
        } else {
            val c = lastErrorCenter ?: location
            if (c != null) downloadRegion(c) else {
                regionState = RegionUiState.Error("Brak lokalizacji do pobrania regionu", null)
            }
        }
    }

    private fun startMapTilesDownload(m: RegionMeta) {
        regionState = RegionUiState.Downloading("Pobieram kafle mapy offline…", 0f)
        try {
            startMapTilesDownloadInner(m)
        } catch (t: Throwable) {
            store.tilesReady = false
            val c = LatLon(m.centerLat, m.centerLon)
            lastErrorCenter = c
            regionState = RegionUiState.Error(
                "Nie udało się pobrać kafli mapy: ${t.message ?: t.javaClass.simpleName}", c,
            )
        }
    }

    private fun startMapTilesDownloadInner(m: RegionMeta) {
        OfflineMapManager(appContext).download(
            m,
            onProgress = { p ->
                main.post {
                    if (regionState is RegionUiState.Downloading) {
                        regionState = RegionUiState.Downloading("Pobieram kafle mapy offline…", p)
                    }
                }
            },
            onDone = {
                main.post {
                    store.tilesReady = true
                    packVersion++
                    val loc = location
                    regionState = if (loc != null && !inside(m, loc)) {
                        RegionUiState.OutsideRegion(loc, m)
                    } else {
                        RegionUiState.Ready(m)
                    }
                    requestRangeRecompute(force = true)
                }
            },
            onError = { msg ->
                main.post {
                    store.tilesReady = false
                    val c = LatLon(m.centerLat, m.centerLon)
                    lastErrorCenter = c
                    regionState = RegionUiState.Error("Nie udało się pobrać kafli mapy: $msg", c)
                }
            },
        )
    }

    // ---- range computation ---------------------------------------------

    private fun clearRange() {
        rangeGeneration++
        rangeGeoJson = null
        rangeActive = false
        rangeAreaKm2 = 0.0
        rangeClipped = false
        rangeComputing = false
        lastQueuedBudget = Double.NaN
        lastQueuedBase = Double.NaN
        lastQueuedLoc = null
        applyRangeSource()
    }

    private fun requestRangeRecompute(force: Boolean = false) {
        val g = graph
        val m = meta
        val loc = location
        if (g == null || m == null || loc == null || !inside(m, loc) || !batteryHasData || batteryBudgetWh <= 1.0) {
            if (rangeGeoJson != null || rangeActive || rangeComputing) clearRange()
            return
        }
        val budgetQ = Math.round(batteryBudgetWh).toDouble()
        val baseQ = Math.round(batteryBaseWhPerKm * 20.0) / 20.0
        if (!force && !lastQueuedBudget.isNaN() &&
            budgetQ == lastQueuedBudget && baseQ == lastQueuedBase &&
            lastQueuedLoc != null && RangeEngine.distanceM(lastQueuedLoc!!.lat, lastQueuedLoc!!.lon, loc.lat, loc.lon) < 15.0
        ) {
            return
        }
        lastQueuedBudget = budgetQ
        lastQueuedBase = baseQ
        lastQueuedLoc = loc
        val gen = ++rangeGeneration
        val budget = batteryBudgetWh
        val base = batteryBaseWhPerKm
        rangeComputing = true
        rangeExec.execute {
            val result = try {
                RangeEngine.compute(g, m, loc.lat, loc.lon, budget, base, CLIMB_WH_PER_M)
            } catch (_: Throwable) {
                null
            }
            main.post {
                if (gen != rangeGeneration) return@post
                rangeComputing = false
                if (result == null) {
                    rangeGeoJson = null
                    rangeActive = false
                    rangeAreaKm2 = 0.0
                    rangeClipped = false
                } else {
                    rangeGeoJson = result.geoJson
                    rangeActive = result.geoJson != null
                    rangeAreaKm2 = result.areaKm2
                    rangeClipped = result.clipped
                }
                applyRangeSource()
                updateRangeLayerColors()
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
                    } catch (_: Throwable) {
                        styleReady = false
                    }
                }
            })
        } catch (_: Throwable) {
            styleReady = false
        }
    }

    private fun onStyleLoaded(st: Style) {
        style = st
        styleReady = true
        st.addSource(GeoJsonSource("range-source", EMPTY_FC))
        st.addSource(GeoJsonSource("user-source", EMPTY_FC))
        val color = rangeColor(batteryPct)
        st.addLayer(
            FillLayer("range-fill", "range-source").withProperties(
                fillColor(color),
                fillOpacity(0.30f),
                fillOutlineColor(color),
            ),
        )
        st.addLayer(
            LineLayer("range-outline", "range-source").withProperties(
                lineColor(color),
                lineWidth(2.4f),
                lineOpacity(0.95f),
            ),
        )
        st.addLayer(
            CircleLayer("user-dot", "user-source").withProperties(
                circleRadius(7f),
                circleColor("#FFFFFF"),
                circleStrokeWidth(2.5f),
                circleStrokeColor("#071326"),
            ),
        )
        applyRangeSource()
        applyUserSource()
        updateRangeLayerColors()
        if (!didCenter) {
            didCenter = true
            val target = centerTarget()
            if (target != null) {
                map?.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(target.first, target.second), target.third))
            }
        }
    }

    private fun centerTarget(): Triple<Double, Double, Double>? {
        val loc = location
        val m = meta
        if (m != null && loc != null && inside(m, loc)) return Triple(loc.lat, loc.lon, 11.0)
        if (m != null) return Triple(m.centerLat, m.centerLon, 10.0)
        if (loc != null) return Triple(loc.lat, loc.lon, 11.0)
        return null
    }

    fun onMapDestroyed() {
        mapGeneration++
        map = null
        style = null
        styleReady = false
        didCenter = false
    }

    fun centerMap() {
        val loc = location
        val m = meta
        val target = if (loc != null && (m == null || inside(m, loc))) {
            LatLng(loc.lat, loc.lon)
        } else if (m != null) {
            LatLng(m.centerLat, m.centerLon)
        } else {
            null
        } ?: return
        map?.animateCamera(CameraUpdateFactory.newLatLngZoom(target, 11.5), 600)
    }

    private fun applyRangeSource() {
        if (!styleReady) return
        val src = style?.getSource("range-source") as? GeoJsonSource ?: return
        src.setGeoJson(rangeGeoJson ?: EMPTY_FC)
    }

    private fun applyUserSource() {
        if (!styleReady) return
        val loc = location ?: return
        val src = style?.getSource("user-source") as? GeoJsonSource ?: return
        val json = "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"properties\":{},\"geometry\":{\"type\":\"Point\",\"coordinates\":[${loc.lon},${loc.lat}]}}]}"
        src.setGeoJson(json)
    }

    private fun rangeColor(pct: Int): String = when {
        pct <= 15 -> "#FF6B6B"
        pct <= 35 -> "#FFC857"
        else -> "#2ED3B7"
    }

    private fun updateRangeLayerColors() {
        if (!styleReady) return
        val color = rangeColor(batteryPct)
        (style?.getLayer("range-fill") as? FillLayer)?.setProperties(
            fillColor(color),
            fillOpacity(0.30f),
            fillOutlineColor(color),
        )
        (style?.getLayer("range-outline") as? LineLayer)?.setProperties(
            lineColor(color),
            lineWidth(2.4f),
            lineOpacity(0.95f),
        )
    }

    fun dispose() {
        stopLocation()
        main.removeCallbacksAndMessages(null)
        bg.shutdownNow()
        rangeExec.shutdownNow()
    }

    companion object {
        const val RESERVE_FRACTION = 0.10
        const val DEFAULT_WH_PER_KM = 9.0
        const val DEFAULT_PACK_WH = 420.0
        const val CLIMB_WH_PER_M = 100.0 * 9.81 / 3600.0 / 0.72
        private const val EMPTY_FC = "{\"type\":\"FeatureCollection\",\"features\":[]}"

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
