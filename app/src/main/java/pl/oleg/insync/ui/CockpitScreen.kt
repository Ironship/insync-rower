package pl.oleg.insync.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.oleg.insync.BafangProtocol
import pl.oleg.insync.DeviceRow
import pl.oleg.insync.StatusKind
import pl.oleg.insync.UiState

/** Zdarzenia z ekranu — obsługuje je MainActivity. */
interface CockpitActions {
    fun onConnect()
    fun onDisconnect()
    fun onPas(index: Int)
    fun onLight(on: Boolean)
    fun onSport(on: Boolean)
    fun onDeviceChosen(address: String)
    fun onRescan()
    fun onDismissDevices()
    fun onTestLog()
    fun onBatteryOpt()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CockpitScreen(s: UiState, a: CockpitActions) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("InSync Rower") },
            )
        },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { pad ->
        Column(
            Modifier
                .padding(pad)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
        ) {
            StatusRow(s)
            SpeedBlock(s)
            Spacer(Modifier.height(16.dp))
            BatteryCard(s)
            Spacer(Modifier.height(12.dp))
            ReadoutsRow(s)
            Spacer(Modifier.height(12.dp))
            AssistCard(s, a)
            Spacer(Modifier.height(12.dp))
            LightsCard(s, a)
            Spacer(Modifier.height(20.dp))
            ConnectButton(s, a)
            Spacer(Modifier.height(4.dp))
            DiagnosticsSection(s, a)
            Spacer(Modifier.height(16.dp))
        }
    }

    s.devices?.let { DevicePickerDialog(it, a) }
    s.replayReport?.let { report ->
        AlertDialog(
            onDismissRequest = { s.replayReport = null },
            confirmButton = { TextButton(onClick = { s.replayReport = null }) { Text("OK") } },
            title = { Text("Test protokołu na logu") },
            text = {
                Text(
                    report, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
        )
    }
}

@Composable
private fun StatusRow(s: UiState) {
    val c = MaterialTheme.colorScheme
    val color = when (s.statusKind) {
        StatusKind.Ok -> c.primary
        StatusKind.Busy -> c.tertiary
        StatusKind.Error -> c.error
        StatusKind.Idle -> c.outline
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Text(s.status, style = MaterialTheme.typography.bodyMedium, color = color)
    }
}

@Composable
private fun SpeedBlock(s: UiState) {
    val c = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = if (s.hasLive && s.connected) "%.1f".format(s.speedKmh) else "—",
            style = MaterialTheme.typography.displayLarge.copy(fontSize = 104.sp, fontWeight = FontWeight.Medium),
            color = c.onSurface,
            textAlign = TextAlign.Center,
        )
        Text("km/h", style = MaterialTheme.typography.titleMedium, color = c.onSurfaceVariant)
        Spacer(Modifier.height(18.dp))
        Text("Zasięg", style = MaterialTheme.typography.labelLarge, color = c.onSurfaceVariant)
        Text(
            text = if (s.connected && s.hasBattery && s.rangeValid) "%.0f km".format(s.rangeKm) else "— km",
            style = MaterialTheme.typography.headlineLarge,
            color = c.onSurface,
        )
        if (s.connected && s.hasBms) {
            Text(s.rangeAdaptive, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        }
    }
}

@Composable
private fun BatteryCard(s: UiState) {
    val c = MaterialTheme.colorScheme
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Bateria", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                Text(
                    if (s.hasBattery) "${s.batteryPct} %" else "— %",
                    style = MaterialTheme.typography.titleLarge,
                )
            }
            val pct = if (s.hasBattery) s.batteryPct.coerceIn(0, 100) / 100f else 0f
            LinearProgressIndicator(
                progress = { pct },
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp).height(8.dp),
                color = if (s.hasBattery && s.batteryPct <= 15) c.error else c.primary,
            )
            if (s.hasBms) {
                val parts = buildList {
                    add("zdrowie ${s.soh} %")
                    if (s.cycles > 0) add("${s.cycles} cykli")
                    add("${s.tempC} °C")
                    if (s.fullAh > 0) add("%.1f Ah".format(s.fullAh))
                }
                Text(
                    parts.joinToString("  ·  "),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (s.soh in 1..69) c.error else c.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun Readout(label: String, value: String, modifier: Modifier = Modifier) {
    OutlinedCard(modifier) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

@Composable
private fun ReadoutsRow(s: UiState) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Readout("Napięcie", if (s.hasLive) "%.1f V".format(s.voltageV) else "—", Modifier.weight(1f))
        Readout("Moc", if (s.hasLive) "%.0f W".format(s.powerW) else "—", Modifier.weight(1f))
        Readout("Kadencja", if (s.hasBattery) "${s.cadence}" else "—", Modifier.weight(1f))
    }
}

@Composable
private fun AssistCard(s: UiState, a: CockpitActions) {
    val levels = BafangProtocol.pasTable(s.pasNum).size - 2       // bez WALK i "0"
    val options = listOf("W") + (0..levels).map { it.toString() }   // indeks = pasIndex
    val label = if (!s.connected || !s.hasPas) "—" else when (s.pasIndex) {
        0 -> "WALK"; 1 -> "wyłączone"; else -> "poziom ${s.pasIndex - 1}"
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Wspomaganie", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                Text(label, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            }
            // Wysokie segmenty: to jest dotykane w jeździe, w rękawiczkach.
            SingleChoiceSegmentedButtonRow(
                Modifier.fillMaxWidth().padding(top = 14.dp)
                    .horizontalScroll(rememberScrollState()).height(64.dp),
            ) {
                options.forEachIndexed { i, text ->
                    SegmentedButton(
                        selected = s.hasPas && i == s.pasIndex,
                        onClick = { a.onPas(i) },
                        enabled = s.connected && s.hasPas,
                        shape = SegmentedButtonDefaults.itemShape(index = i, count = options.size),
                        icon = {},
                        modifier = Modifier.width(48.dp).height(64.dp),
                    ) { Text(text, style = MaterialTheme.typography.titleLarge) }
                }
            }
            // Tryb ECO/SPORT — bit w tej samej komendzie co poziom i światła.
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Tryb", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                SingleChoiceSegmentedButtonRow(Modifier.height(44.dp)) {
                    SegmentedButton(
                        selected = !s.sport,
                        onClick = { a.onSport(false) },
                        enabled = s.connected && s.hasPas,
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        modifier = Modifier.width(96.dp),
                    ) { Text("Eco") }
                    SegmentedButton(
                        selected = s.sport,
                        onClick = { a.onSport(true) },
                        enabled = s.connected && s.hasPas,
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        modifier = Modifier.width(96.dp),
                    ) { Text("Sport") }
                }
            }
        }
    }
}

@Composable
private fun LightsCard(s: UiState, a: CockpitActions) {
    Card(Modifier.fillMaxWidth()) {
        ListItem(
            headlineContent = { Text("Światła") },
            supportingContent = {
                Text(
                    if (!s.connected) "Brak połączenia"
                    else if (!s.hasPas) "Czekam na odczyt wspomagania"
                    else if (s.headlight) "Włączone" else "Wyłączone"
                )
            },
            trailingContent = {
                Switch(checked = s.headlight, onCheckedChange = null, enabled = s.connected && s.hasPas)
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.toggleable(
                value = s.headlight, enabled = s.connected && s.hasPas, role = Role.Switch,
                onValueChange = a::onLight,
            ),
        )
    }
}

@Composable
private fun ConnectButton(s: UiState, a: CockpitActions) {
    if (s.sessionActive || s.connected) {
        OutlinedButton(onClick = a::onDisconnect, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text("Rozłącz")
        }
    } else {
        Button(onClick = a::onConnect, enabled = !s.scanning, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text(if (s.scanning) "Szukam…" else "Szukaj roweru")
        }
    }
}

@Composable
private fun DiagnosticsSection(s: UiState, a: CockpitActions) {
    TextButton(onClick = { s.diagOpen = !s.diagOpen }) {
        Text(if (s.diagOpen) "Diagnostyka  ▾" else "Diagnostyka  ▸")
    }
    if (!s.diagOpen) return
    Column {
        if (s.showBatteryButton) {
            OutlinedButton(onClick = a::onBatteryOpt, modifier = Modifier.fillMaxWidth()) {
                Text("Zezwól na pracę w tle (bateria)")
            }
            Spacer(Modifier.height(8.dp))
        }
        OutlinedButton(onClick = a::onTestLog, modifier = Modifier.fillMaxWidth()) {
            Text("Test protokołu na zapisanym logu")
        }
        Spacer(Modifier.height(12.dp))
        OutlinedCard(Modifier.fillMaxWidth()) {
            Text(
                text = if (s.log.isEmpty()) "—" else s.log.joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(12.dp),
            )
        }
    }
}

@Composable
private fun DevicePickerDialog(list: List<DeviceRow>, a: CockpitActions) {
    AlertDialog(
        onDismissRequest = a::onDismissDevices,
        title = { Text("Wybierz rower (${list.size})") },
        text = {
            LazyColumn(Modifier.heightIn(max = 380.dp)) {
                items(list, key = { it.address }) { d ->
                    ListItem(
                        headlineContent = { Text(d.name) },
                        supportingContent = { Text("${d.address}   ${d.rssi} dBm") },
                        leadingContent = if (d.bike) {
                            { Text("ROWER", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary) }
                        } else null,
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable { a.onDeviceChosen(d.address) },
                    )
                    HorizontalDivider()
                }
            }
        },
        confirmButton = { TextButton(onClick = a::onRescan) { Text("Skanuj ponownie") } },
        dismissButton = { TextButton(onClick = a::onDismissDevices) { Text("Anuluj") } },
    )
}
