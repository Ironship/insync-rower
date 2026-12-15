package pl.oleg.insync.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.maplibre.android.MapLibre
import org.maplibre.android.maps.MapView
import pl.oleg.insync.UiState
import pl.oleg.insync.map.MapController
import pl.oleg.insync.map.RegionUiState
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MapScreen(s: UiState, controller: MapController) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    var hasPermission by remember { mutableStateOf(MapController.hasLocationPermission(context)) }
    var query by rememberSaveable { mutableStateOf("") }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            result[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
            MapController.hasLocationPermission(context)
        hasPermission = granted
        if (granted) controller.startLocation()
    }

    LaunchedEffect(Unit) {
        controller.setMapVisible(true)
    }
    LaunchedEffect(hasPermission) {
        if (hasPermission) controller.startLocation()
    }
    DisposableEffect(Unit) {
        onDispose {
            controller.setMapVisible(false)
            controller.stopLocation()
        }
    }
    LaunchedEffect(s.connected, s.hasBattery, s.hasBms, s.batteryPct, s.remainWh, s.whPerKm, s.fullAh, s.whPerKmByLevel) {
        controller.updateBattery(
            s.batteryPct, s.remainWh, s.whPerKm, s.connected, s.hasBms, s.fullAh, s.whPerKmByLevel,
        )
    }
    LaunchedEffect(s.hasPas, s.pasIndex, s.pasNum) {
        controller.updateAssist(s.hasPas, s.pasIndex, s.pasNum)
    }

    val state = controller.regionState
    val showMap = state is RegionUiState.Ready ||
        (state is RegionUiState.Downloading && controller.mapPackReady)
    val addressResults = controller.addressResults
    val addressOverlayVisible = addressResults != null || controller.addressError != null

    Scaffold(
        topBar = {
            Column {
                TopAppBar(title = { Text("Mapa zasięgu") })
                AddressBar(controller, query, onQueryChange = { query = it })
            }
        },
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
                if (state is RegionUiState.Ready &&
                    !addressOverlayVisible &&
                    (controller.location != null || controller.selectedAddress != null)
                ) {
                    FilledTonalButton(
                        onClick = {
                            focusManager.clearFocus()
                            controller.goToMyLocation()
                            query = ""
                        },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp),
                    ) { Text("Moja pozycja") }
                }
            }

            if (addressOverlayVisible) {
                Card(
                    Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.98f),
                    ),
                ) {
                    Column(
                        Modifier
                            .padding(vertical = 4.dp)
                            .heightIn(max = 300.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        val err = controller.addressError
                        if (err != null) {
                            Text(
                                err,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(12.dp),
                            )
                        } else if (addressResults != null) {
                            addressResults.forEachIndexed { idx, res ->
                                if (idx > 0) HorizontalDivider()
                                Text(
                                    res.displayName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            focusManager.clearFocus()
                                            controller.selectAddress(res)
                                        }
                                        .padding(12.dp),
                                )
                            }
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val needPermission = !hasPermission && controller.selectedAddress == null
                when {
                    needPermission -> InfoCard(
                        title = "Dostęp do lokalizacji",
                        text = "Zezwól na lokalizację, aby mapa sama pobrała region wokół Ciebie i pokazywała Twoją pozycję. Możesz też wpisać adres u góry — wyszukiwanie adresu wymaga internetu.",
                        buttonText = "Zezwól na lokalizację",
                    ) {
                        permissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION,
                            )
                        )
                    }

                    state is RegionUiState.Checking -> LoadingCard("Sprawdzam mapę offline…")

                    state is RegionUiState.Locating -> LoadingCard(
                        if (controller.selectedAddress != null) "Przygotowuję mapę…"
                        else "Ustalanie pozycji GPS…"
                    )

                    state is RegionUiState.Downloading -> DownloadCard(state.stage, state.progress)

                    state is RegionUiState.TilesPending -> LoadingCard("Przygotowuję kafle mapy offline…")

                    state is RegionUiState.Error -> InfoCard(
                        title = "Nie udało się pobrać mapy",
                        text = state.message +
                            "\n\nMapa pobiera się automatycznie, gdy jest potrzebna; pobieranie wymaga chwilowego połączenia z internetem.",
                        buttonText = "Spróbuj ponownie",
                    ) { controller.retry() }

                    state is RegionUiState.Ready -> RangeLegendCard(controller)

                    else -> Unit
                }
            }
        }
    }
}

@Composable
private fun AddressBar(
    controller: MapController,
    query: String,
    onQueryChange: (String) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = {
                    onQueryChange(it)
                    if (it.isBlank()) controller.dismissAddressResults()
                },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text("Wpisz adres…") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    if (query.isNotBlank()) {
                        focusManager.clearFocus()
                        controller.searchAddress(query)
                    }
                }),
            )
            Button(
                onClick = {
                    focusManager.clearFocus()
                    controller.searchAddress(query)
                },
                enabled = query.isNotBlank() && !controller.addressSearching,
            ) { Text(if (controller.addressSearching) "…" else "Szukaj") }
        }
        val sel = controller.selectedAddress
        if (sel != null) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Start: ${sel.displayName}",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = {
                    focusManager.clearFocus()
                    controller.clearAddress()
                    onQueryChange("")
                }) { Text("Wróć do GPS") }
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
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun DownloadCard(stage: String, progress: Float?) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f)),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text("Pobieram mapę offline", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text("Mapa pobiera się automatycznie wokół potrzebnego miejsca.", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            Text(stage, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(10.dp))
            if (progress != null) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Text(
                    "${(progress * 100).roundToInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(top = 4.dp),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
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
private fun RangeLegendCard(controller: MapController) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val maxLevel = controller.maxAssistLevel
    val active = controller.activeAssistLevel
    val ranges = controller.levelRanges.filter { it.level <= maxLevel }.sortedBy { it.level }
    val waitingGps = controller.location == null && controller.selectedAddress == null
    val sel = controller.selectedAddress
    val detailsMaxHeight = (LocalConfiguration.current.screenHeightDp * 0.32f).dp.coerceAtLeast(150.dp)
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Zasięg na mapie" + if (active > 0) " · poziom $active" else "",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val summary = when {
                        waitingGps -> "Ustalanie pozycji GPS…"
                        controller.batteryHasData -> {
                            val source = when {
                                controller.batteryConnected && controller.batteryFromBms -> "BMS"
                                controller.batteryConnected -> "kontroler"
                                else -> "ostatni odczyt"
                            }
                            "Bateria %d%% · %d Wh · %s".format(
                                controller.batteryPct,
                                controller.batteryEffectiveWh.roundToInt(),
                                source,
                            )
                        }

                        else -> "Połącz z rowerem, aby zobaczyć zasięg."
                    }
                    Text(
                        summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(
                    onClick = { expanded = !expanded },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(if (expanded) "Zwiń" else "Szczegóły", style = MaterialTheme.typography.labelMedium)
                }
            }
            if (controller.batteryHasData) {
                if (ranges.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        ranges.forEach { r ->
                            val isActive = r.level == active
                            val col = levelColor(r.level, maxLevel)
                            val shape = RoundedCornerShape(6.dp)
                            Column(
                                Modifier
                                    .weight(1f)
                                    .background(
                                        if (isActive) col.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.06f),
                                        shape,
                                    )
                                    .then(if (isActive) Modifier.border(1.5.dp, col, shape) else Modifier)
                                    .padding(vertical = 3.dp, horizontal = 2.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Box(Modifier.size(7.dp).background(col, CircleShape))
                                    Text(
                                        r.level.toString(),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                                    )
                                }
                                Text(
                                    "%.0f km²".format(r.areaKm2),
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                } else if (controller.rangeComputing) {
                    Text("Liczę obszar zasięgu…", style = MaterialTheme.typography.bodySmall)
                } else if (!waitingGps) {
                    Text("Brak obszaru do pokazania (sprawdź połączenie z rowerem).", style = MaterialTheme.typography.bodySmall)
                }
            }
            if (expanded) {
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = detailsMaxHeight)
                        .verticalScroll(rememberScrollState()),
                ) {
                if (sel != null) {
                    Text(
                        "Punkt startowy: ${sel.displayName}",
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                }
                if (controller.batteryHasData) {
                    val source = when {
                        controller.batteryConnected && controller.batteryFromBms -> "BMS (na żywo)"
                        controller.batteryConnected -> "kontroler / szacunek"
                        else -> "ostatni odczyt (rower rozłączony)"
                    }
                    Text(
                        "Bateria: %d%% · %d Wh · rezerwa 10%% · %s".format(
                            controller.batteryPct,
                            controller.batteryEffectiveWh.roundToInt(),
                            source,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (ranges.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        ranges.forEach { r ->
                            val isActive = r.level == active
                            val col = levelColor(r.level, maxLevel)
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.size(10.dp).background(col, CircleShape))
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "Wspomaganie ${r.level}" + if (isActive) " — aktywne" else "",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                                    )
                                    Text(
                                        "%.0f km² · %.1f Wh/km".format(r.areaKm2, r.whPerKm),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (isActive) Text("●", color = col, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    if (ranges.isNotEmpty() && active == 0) {
                        Text(
                            "Wspomaganie wyłączone / brak odczytu — aktywny poziom podświetli się po ustawieniu wspomagania w kokpicie.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    } else if (ranges.isNotEmpty()) {
                        val factor = controller.effectiveFactor(active)
                        Text(
                            "Aktywny poziom %d: %.1f Wh/km, %.0f Wh na 100 m podjazdu; bez rekuperacji.".format(
                                active,
                                controller.batteryBaseWhPerKm * factor,
                                100.0 * MapController.CLIMB_WH_PER_M * factor,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    if (controller.rangeClipped) {
                        Text(
                            "Najdłuższy zasięg dochodzi do krawędzi pobranego regionu — mapa sama dociągnie nowy region po przesunięciu pozycji.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    if (controller.rangeComputing) {
                        Text(
                            "Przeliczam zasięg…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    Text(
                        "Połącz z rowerem, aby zobaczyć zasięg. Mapa offline jest gotowa i pobiera się automatycznie wokół potrzebnego miejsca.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                }
            }
            Text(
                "© OpenStreetMap · OpenFreeMap · MapLibre · AWS Terrain Tiles",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

private fun levelColor(level: Int, maxLevel: Int): Color =
    Color(android.graphics.Color.parseColor(MapController.levelColorHex(level, maxLevel)))

@Composable
private fun MapLibreView(controller: MapController, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val creation: Pair<MapView?, String?> = remember {
        try {
            MapLibre.getInstance(context.applicationContext)
            val view = MapView(context).apply {
                onCreate(null)
                getMapAsync { map -> controller.onMapReady(map) }
            }
            Pair(view, null)
        } catch (t: Throwable) {
            Pair(null, t.message ?: t.javaClass.simpleName)
        }
    }
    val mapView = creation.first
    if (mapView == null) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(
                "Nie udało się uruchomić mapy: ${creation.second ?: "błąd"}",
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
