package pl.oleg.insync.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.maplibre.android.MapLibre
import org.maplibre.android.maps.MapView
import pl.oleg.insync.UiState
import pl.oleg.insync.map.MapController
import pl.oleg.insync.map.RangeEngine
import pl.oleg.insync.map.RegionUiState
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MapScreen(s: UiState, controller: MapController) {
    val context = LocalContext.current
    var hasPermission by remember { mutableStateOf(MapController.hasLocationPermission(context)) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            result[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
            MapController.hasLocationPermission(context)
        hasPermission = granted
        if (granted) controller.startLocation()
    }

    LaunchedEffect(hasPermission) {
        if (hasPermission) controller.startLocation()
    }
    DisposableEffect(Unit) {
        onDispose { controller.stopLocation() }
    }
    LaunchedEffect(s.connected, s.hasBattery, s.hasBms, s.batteryPct, s.remainWh, s.whPerKm) {
        controller.updateBattery(s.batteryPct, s.remainWh, s.whPerKm, s.connected, s.hasBms)
    }

    val state = controller.regionState
    val showMap = state is RegionUiState.Ready || state is RegionUiState.OutsideRegion

    Scaffold(
        topBar = { TopAppBar(title = { Text("Mapa zasięgu") }) },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { pad ->
        Box(
            Modifier
                .padding(pad)
                .fillMaxSize()
                .background(Color(0xFF0B1D30)),
        ) {
            if (showMap) {
                key(controller.packVersion) {
                    MapLibreView(controller, Modifier.fillMaxSize())
                }
                if (controller.location != null) {
                    FilledTonalButton(
                        onClick = { controller.centerMap() },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(10.dp),
                    ) { Text("Moja pozycja") }
                }
                Text(
                    text = "© OpenStreetMap contributors · OpenFreeMap · MapLibre · Elevation: AWS Terrain Tiles",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 10.dp, top = 10.dp, end = 128.dp)
                        .background(
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                            RoundedCornerShape(6.dp),
                        )
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }

            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when {
                    !hasPermission -> {
                        InfoCard(
                            title = "Dostęp do lokalizacji",
                            text = "Do pobrania regionu mapy wokół Ciebie i pokazania pozycji potrzebna jest zgoda na lokalizację. Mapa działa offline po jednorazowym pobraniu regionu.",
                            buttonText = "Zezwól na lokalizację",
                        ) {
                            permissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION,
                                )
                            )
                        }
                    }

                    state is RegionUiState.Checking -> LoadingCard("Sprawdzam mapę offline…")
                    state is RegionUiState.Locating -> LoadingCard("Ustalanie pozycji GPS…")

                    state is RegionUiState.NoRegion -> {
                        val loc = controller.location
                        InfoCard(
                            title = "Mapa offline wokół Ciebie",
                            text = "Pobierz region w promieniu ok. %.0f km wokół bieżącej lokalizacji: drogi, wysokości i kafle mapy. Po pobraniu mapa, zasięg i obliczenia działają bez internetu.".format(
                                state.radiusM / 1000.0
                            ),
                            buttonText = if (loc != null) "Pobierz mapę offline" else "Czekam na GPS…",
                            enabled = loc != null,
                        ) {
                            loc?.let { controller.downloadRegion(it) }
                        }
                    }

                    state is RegionUiState.Downloading -> {
                        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f))) {
                            Column(Modifier.padding(14.dp)) {
                                Text("Pobieram mapę offline", style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(6.dp))
                                Text(state.stage, style = MaterialTheme.typography.bodyMedium)
                                Spacer(Modifier.height(10.dp))
                                val p = state.progress
                                if (p != null) {
                                    LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                                    Text(
                                        "${(p * 100).roundToInt()}%",
                                        style = MaterialTheme.typography.labelMedium,
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                } else {
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                }
                            }
                        }
                    }

                    state is RegionUiState.TilesPending -> InfoCard(
                        title = "Mapa offline",
                        text = "Drogi i wysokości są już pobrane. Dokończ pobieranie kafli mapy offline (wymaga internetu).",
                        buttonText = "Dokończ pobieranie",
                    ) { controller.retry() }

                    state is RegionUiState.Error -> InfoCard(
                        title = "Nie udało się pobrać mapy",
                        text = state.message + "\n\nPobieranie wymaga jednorazowego połączenia z internetem.",
                        buttonText = "Spróbuj ponownie",
                    ) { controller.retry() }

                    state is RegionUiState.OutsideRegion -> {
                        val loc = controller.location
                        val distKm = loc?.let {
                            RangeEngine.distanceM(it.lat, it.lon, state.meta.centerLat, state.meta.centerLon) / 1000.0
                        } ?: 0.0
                        InfoCard(
                            title = "Poza pobranym regionem",
                            text = "Jesteś %.1f km od centrum zapisanego regionu (%.0f km). Pobierz nowy region wokół bieżącej lokalizacji.".format(
                                distKm, state.meta.radiusM / 1000.0
                            ),
                            buttonText = if (loc != null) "Pobierz nowy region" else "Czekam na GPS…",
                            enabled = loc != null,
                        ) {
                            loc?.let { controller.downloadRegion(it) }
                        }
                    }

                    state is RegionUiState.Ready -> {
                        if (controller.location == null) {
                            Card(
                                Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)),
                            ) {
                                Text(
                                    "Ustalanie pozycji GPS… Zasięg pojawi się po odebraniu lokalizacji.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(12.dp),
                                )
                            }
                        }
                        RangeLegendCard(controller, s)
                    }
                }
            }
        }
    }
}

@Composable
private fun LoadingCard(text: String) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f)),
    ) {
        Row(
            Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator(Modifier.width(22.dp).height(22.dp), strokeWidth = 2.5.dp)
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun InfoCard(
    title: String,
    text: String,
    buttonText: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f)),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                Text(buttonText)
            }
        }
    }
}

@Composable
private fun RangeLegendCard(controller: MapController, s: UiState) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text("Zasięg na mapie", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            if (!controller.batteryHasData) {
                Text(
                    "Połącz z rowerem, aby zobaczyć zasięg na mapie. Mapa offline jest gotowa.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                val source = when {
                    controller.batteryConnected && controller.batteryFromBms -> "BMS (na żywo)"
                    controller.batteryConnected -> "kontroler / szacunek"
                    else -> "ostatni odczyt (rower rozłączony)"
                }
                Text(
                    "Bateria %d%% · %d Wh (rezerwa 10%%) · %s".format(
                        controller.batteryPct,
                        controller.batteryEffectiveWh.roundToInt(),
                        source,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(2.dp))
                if (controller.rangeActive) {
                    Text(
                        "Obszar osiągalny po drogach: %.0f km²".format(controller.rangeAreaKm2),
                        style = MaterialTheme.typography.titleSmall,
                    )
                } else if (controller.rangeComputing) {
                    Text("Liczę obszar zasięgu…", style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text("Brak obszaru do pokazania (sprawdź połączenie z rowerem).", style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    "Model: %.1f Wh/km + podjazd %.0f Wh/100 m, bez rekuperacji".format(
                        controller.batteryBaseWhPerKm,
                        100.0 * MapController.CLIMB_WH_PER_M,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (controller.rangeClipped) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Obszar dochodzi do krawędzi pobranego regionu (%.0f km). Pobierz nowy/większy region, jeśli chcesz zobaczyć cały zasięg.".format(
                            controller.regionState.let { (it as? RegionUiState.Ready)?.meta?.radiusM ?: 0.0 } / 1000.0
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = { controller.location?.let { controller.downloadRegion(it) } },
                    enabled = controller.location != null,
                ) { Text("Pobierz nowy region") }
            }
        }
    }
}

@Composable
private fun MapLibreView(controller: MapController, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var mapError by remember { mutableStateOf<String?>(null) }
    val mapView: MapView? = remember {
        try {
            MapLibre.getInstance(context.applicationContext)
            MapView(context).apply {
                onCreate(null)
                getMapAsync { map -> controller.onMapReady(map) }
            }
        } catch (t: Throwable) {
            mapError = t.message ?: t.javaClass.simpleName
            null
        }
    }
    if (mapView == null) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(
                "Nie udało się uruchomić mapy: ${mapError ?: "błąd"}",
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(24.dp),
            )
        }
        return
    }
    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        mapView.onStart()
        mapView.onResume()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onPause()
            mapView.onStop()
            controller.onMapDestroyed()
            mapView.onDestroy()
        }
    }
    AndroidView(factory = { mapView }, modifier = modifier)
}
