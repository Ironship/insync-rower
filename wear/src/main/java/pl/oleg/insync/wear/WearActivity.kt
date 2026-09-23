package pl.oleg.insync.wear

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import pl.oleg.insync.BafangProtocol
import pl.oleg.insync.BikeConnection
import pl.oleg.insync.BikeService
import pl.oleg.insync.DeviceRow
import pl.oleg.insync.StatusKind
import pl.oleg.insync.Telemetry
import pl.oleg.insync.UiState

/**
 * Kokpit na zegarek. Ten sam rdzeń co na telefonie (usługa pierwszoplanowa
 * jest właścicielem połączenia); ekran robi tylko dwie rzeczy: wybór roweru
 * i kokpit. Koronka zmienia poziom wspomagania, przycisk przełącza światła.
 */
@SuppressLint("MissingPermission")
class WearActivity : ComponentActivity(), BikeConnection.Listener {

    private val main = Handler(Looper.getMainLooper())
    private val state = UiState()
    private lateinit var adapter: BluetoothAdapter
    private var service: BikeService? = null
    private var bound = false
    private val found = LinkedHashMap<String, DeviceRow>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { r -> if (r.values.all { it }) startScan() }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val svc = (binder as BikeService.LocalBinder).service
            service = svc; bound = true
            svc.ui = this@WearActivity
            onState(svc.state, null)
            svc.telemetry?.let { onTelemetry(it) }
        }
        override fun onServiceDisconnected(name: ComponentName) { service?.ui = null; service = null; bound = false }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        setContent {
            MaterialTheme {
                AppScaffold {
                    // Po wybraniu roweru zostajemy na kokpicie — nawet gdy łącze
                    // chwilowo padnie i usługa je wznawia. Do listy wracamy tylko
                    // przyciskiem „Rozłącz".
                    if (state.sessionActive) Cockpit(
                        s = state,
                        onLevel = { d -> changeLevel(d) },
                        onLight = { light(!state.headlight) },
                        onDisconnect = { disconnect() },
                    ) else DevicesScreen(
                        s = state,
                        onScan = { ensurePermissionsThenScan() },
                        onPick = { connectTo(it) },
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, BikeService::class.java), serviceConn, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        if (bound) { service?.ui = null; unbindService(serviceConn); bound = false }
    }

    // --- skanowanie ---------------------------------------------------------

    private fun ensurePermissionsThenScan() {
        val need = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) startScan() else permissionLauncher.launch(need.toTypedArray())
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device
            val name = result.scanRecord?.deviceName ?: dev.name ?: return
            val bike = result.scanRecord?.serviceUuids?.any { it.uuid == BafangProtocol.SERVICE } == true ||
                Regex("insync|bafang|e-?bike|pairlink|inpocket", RegexOption.IGNORE_CASE).containsMatchIn(name)
            found[dev.address] = DeviceRow(dev.address, name, result.rssi, bike || (found[dev.address]?.bike ?: false))
            state.devices = found.values.sortedWith(compareByDescending<DeviceRow> { it.bike }.thenByDescending { it.rssi })
        }
    }

    private fun startScan() {
        if (!adapter.isEnabled || state.scanning) return
        found.clear(); state.devices = emptyList(); state.scanning = true
        state.status = "Szukam…"; state.statusKind = StatusKind.Busy
        adapter.bluetoothLeScanner?.startScan(scanCallback)
        main.postDelayed({
            state.scanning = false
            adapter.bluetoothLeScanner?.stopScan(scanCallback)
            if (found.isEmpty()) { state.status = "Nie znaleziono"; state.statusKind = StatusKind.Error }
            else { state.status = "Wybierz rower"; state.statusKind = StatusKind.Idle }
        }, 6000)
    }

    private fun connectTo(address: String) {
        if (state.scanning) { state.scanning = false; adapter.bluetoothLeScanner?.stopScan(scanCallback) }
        state.sessionActive = true
        val i = Intent(this, BikeService::class.java)
            .setAction(BikeService.ACTION_CONNECT)
            .putExtra(BikeService.EXTRA_ADDRESS, address)
        ContextCompat.startForegroundService(this, i)
        state.status = "Łączę…"; state.statusKind = StatusKind.Busy
    }

    private fun disconnect() {
        state.sessionActive = false
        startService(Intent(this, BikeService::class.java).setAction(BikeService.ACTION_DISCONNECT))
    }

    // --- sterowanie ---------------------------------------------------------

    private fun changeLevel(delta: Int) {
        val max = BafangProtocol.pasTable(state.pasNum).size - 1
        state.pasIndex = (state.pasIndex + delta).coerceIn(0, max)
        service?.setPasAndLight(state.pasIndex, state.headlight, state.pasNum, state.sport)
    }

    private fun light(on: Boolean) {
        state.headlight = on
        service?.setPasAndLight(state.pasIndex, state.headlight, state.pasNum, state.sport)
    }

    // --- zdarzenia z usługi -------------------------------------------------

    override fun onState(s: BikeConnection.State, detail: String?) {
        android.util.Log.i("INSYNC", "stan: $s ${detail ?: ""}")
        main.post {
            state.connected = s == BikeConnection.State.READY
            when (s) {
                BikeConnection.State.READY -> { state.status = "Połączono"; state.statusKind = StatusKind.Ok }
                BikeConnection.State.DISCONNECTED -> {
                    state.hasLive = false; state.speedKmh = 0.0
                    // W trwającej sesji rozłączenie jest przejściowe — usługa wznawia.
                    if (state.sessionActive) { state.status = "Wznawiam…"; state.statusKind = StatusKind.Busy }
                    else { state.status = "Rozłączono"; state.statusKind = StatusKind.Idle }
                }
                else -> { state.status = "Łączę…"; state.statusKind = StatusKind.Busy }
            }
        }
    }

    override fun onTelemetry(t: Telemetry) {
        main.post {
            if (t.hasLive) { state.hasLive = true; state.speedKmh = t.speedKmh; state.powerW = t.voltageV * t.currentA }
            if (t.hasBattery) { state.hasBattery = true; state.batteryPct = t.batteryPercent; state.rangeValid = t.rangeValid; state.rangeKm = t.rangeKm }
        }
    }

    override fun onFrame(direction: String, frame: ByteArray) {}
    override fun onLog(message: String) {}
}

// --- ekrany ---------------------------------------------------------------

@Composable
private fun DevicesScreen(s: UiState, onScan: () -> Unit, onPick: (String) -> Unit) {
    val listState = rememberScalingLazyListState()
    ScreenScaffold(scrollState = listState) {
        ScalingLazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            item {
                Text(s.status, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            }
            item {
                Button(onClick = onScan, enabled = !s.scanning, modifier = Modifier.fillMaxWidth()) {
                    Text(if (s.scanning) "Szukam…" else "Szukaj roweru")
                }
            }
            items(s.devices ?: emptyList()) { d ->
                Button(onClick = { onPick(d.address) }, modifier = Modifier.fillMaxWidth()) {
                    Column {
                        Text((if (d.bike) "ROWER · " else "") + d.name, style = MaterialTheme.typography.labelMedium)
                        Text("${d.rssi} dBm", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun Cockpit(s: UiState, onLevel: (Int) -> Unit, onLight: () -> Unit, onDisconnect: () -> Unit) {
    // Koronka: obrót o próg = jeden poziom w górę/dół.
    val focus = remember { FocusRequester() }
    var acc = remember { floatArrayOf(0f) }
    LaunchedEffect(Unit) { focus.requestFocus() }
    ScreenScaffold {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .onRotaryScrollEvent { ev ->
                    acc[0] += ev.verticalScrollPixels
                    if (acc[0] > 60f) { onLevel(+1); acc[0] = 0f }
                    if (acc[0] < -60f) { onLevel(-1); acc[0] = 0f }
                    true
                }
                .focusRequester(focus)
                .focusable()
                .padding(horizontal = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            // Stan sesji: „Połączono" znika, gdy łącze padnie — wtedy „Wznawiam…".
            Text(
                s.status,
                style = MaterialTheme.typography.labelSmall,
                color = if (s.connected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                "%.1f".format(s.speedKmh),
                style = MaterialTheme.typography.displayLarge.copy(fontSize = 54.sp, fontWeight = FontWeight.Medium),
            )
            Text("km/h", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (s.hasBattery) "${s.batteryPct} %" else "— %", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.width(12.dp))
                Text(if (s.hasBattery && s.rangeValid) "%.0f km".format(s.rangeKm) else "— km",
                    style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(6.dp))
            val level = when (s.pasIndex) { 0 -> "WALK"; 1 -> "0"; else -> "${s.pasIndex - 1}" }
            Text("wspomaganie $level", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(8.dp))
            Row {
                Button(onClick = onLight) { Text(if (s.headlight) "Światła: wł" else "Światła: wył") }
                Spacer(Modifier.width(6.dp))
                Button(onClick = onDisconnect) { Text("Rozłącz") }
            }
        }
    }
}
