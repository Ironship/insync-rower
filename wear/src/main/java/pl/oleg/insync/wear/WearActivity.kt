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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalConfiguration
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
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.delay
import pl.oleg.insync.BafangProtocol
import pl.oleg.insync.BikeConnection
import pl.oleg.insync.BikeService
import pl.oleg.insync.DeviceRow
import pl.oleg.insync.StatusKind
import pl.oleg.insync.Telemetry
import pl.oleg.insync.UiState

/**
 * Watch cockpit. Same core as the phone (the foreground service owns the
 * connection); the screen only does two things: bike selection and the cockpit.
 * The crown changes the assist level, the button toggles the headlight.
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
    ) { r ->
        if (r.values.all { it }) startScan()
        else {
            state.status = "Bluetooth permission missing"
            state.statusKind = StatusKind.Error
            android.util.Log.i("INSYNC", state.status)
        }
    }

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
                    // After choosing a bike we stay on the cockpit — even if the link
                    // drops briefly and the service resumes it. We return to the list
                    // only via the "Disconnect" button.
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
        handleConnectExtra(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleConnectExtra(intent)
    }

    /**
     * Diagnostic hook: `adb shell am start -n pl.oleg.insync/.wear.WearActivity
     * --es connect AA:BB:CC:DD:EE:FF` opens the cockpit and requests a connection —
     * lets you inspect the screen layout and test the service without a bike in range.
     */
    private fun handleConnectExtra(intent: Intent?) {
        val addr = intent?.getStringExtra("connect") ?: return
        if (BluetoothAdapter.checkBluetoothAddress(addr)) connectTo(addr)
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, BikeService::class.java), serviceConn, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        if (bound) { service?.ui = null; unbindService(serviceConn); bound = false }
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        if (state.scanning) adapter.bluetoothLeScanner?.stopScan(scanCallback)
        super.onDestroy()
    }

    // --- scanning -----------------------------------------------------------

    private fun ensurePermissionsThenScan() {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val need = required.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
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
        if (!adapter.isEnabled) {
            state.status = "Turn on Bluetooth"; state.statusKind = StatusKind.Error
            return
        }
        if (state.scanning) return
        main.removeCallbacks(stopScan)
        found.clear(); state.devices = emptyList(); state.scanning = true
        state.status = "Scanning…"; state.statusKind = StatusKind.Busy
        adapter.bluetoothLeScanner?.startScan(scanCallback)
        main.postDelayed(stopScan, 6000)
    }

    private val stopScan = Runnable {
        if (state.scanning) {
            state.scanning = false
            adapter.bluetoothLeScanner?.stopScan(scanCallback)
            if (found.isEmpty()) { state.status = "Not found"; state.statusKind = StatusKind.Error }
            else { state.status = "Choose bike"; state.statusKind = StatusKind.Idle }
        }
    }

    private fun connectTo(address: String) {
        main.removeCallbacks(stopScan)
        if (state.scanning) { state.scanning = false; adapter.bluetoothLeScanner?.stopScan(scanCallback) }
        state.sessionActive = true
        val i = Intent(this, BikeService::class.java)
            .setAction(BikeService.ACTION_CONNECT)
            .putExtra(BikeService.EXTRA_ADDRESS, address)
        ContextCompat.startForegroundService(this, i)
        state.status = "Connecting…"; state.statusKind = StatusKind.Busy
    }

    private fun disconnect() {
        state.sessionActive = false
        startService(Intent(this, BikeService::class.java).setAction(BikeService.ACTION_DISCONNECT))
    }

    // --- controls -----------------------------------------------------------

    private fun changeLevel(delta: Int) {
        val max = BafangProtocol.pasTable(state.pasNum).size - 1
        state.pasIndex = (state.pasIndex + delta).coerceIn(0, max)
        service?.setPasAndLight(state.pasIndex, state.headlight, state.pasNum, state.sport)
    }

    private fun light(on: Boolean) {
        state.headlight = on
        service?.setPasAndLight(state.pasIndex, state.headlight, state.pasNum, state.sport)
    }

    // --- service events -----------------------------------------------------

    override fun onState(s: BikeConnection.State, detail: String?) {
        android.util.Log.i("INSYNC", "state: $s ${detail ?: ""}")
        main.post {
            state.sessionActive = service?.sessionActive == true
            state.connected = s == BikeConnection.State.READY
            when (s) {
                BikeConnection.State.READY -> { state.status = "Connected"; state.statusKind = StatusKind.Ok }
                BikeConnection.State.DISCONNECTED -> {
                    state.hasLive = false; state.speedKmh = 0.0
                    state.hasPas = false
                    state.hasBattery = false; state.rangeValid = false
                    // During an active session a disconnect is temporary — the service resumes.
                    if (state.sessionActive) { state.status = "Resuming…"; state.statusKind = StatusKind.Busy }
                    else { state.status = "Disconnected"; state.statusKind = StatusKind.Idle }
                }
                else -> { state.status = "Connecting…"; state.statusKind = StatusKind.Busy }
            }
        }
    }

    override fun onTelemetry(t: Telemetry) {
        main.post {
            if (!state.connected) return@post
            state.pasNum = t.pasNum
            state.hasPas = t.pasIndex >= 0
            if (state.hasPas) state.pasIndex = t.pasIndex
            if (t.hasLive) { state.hasLive = true; state.speedKmh = t.speedKmh; state.powerW = t.voltageV * t.currentA }
            if (t.hasBattery) { state.hasBattery = true; state.batteryPct = t.stateOfChargePercent; state.rangeValid = t.rangeValid; state.rangeKm = t.rangeKm }
        }
    }

    override fun onFrame(direction: String, frame: ByteArray) {}
    override fun onLog(message: String) {}
}

// --- screens --------------------------------------------------------------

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
                    Text(if (s.scanning) "Scanning…" else "Find bike")
                }
            }
            items(s.devices ?: emptyList()) { d ->
                Button(onClick = { onPick(d.address) }, modifier = Modifier.fillMaxWidth()) {
                    Column {
                        Text((if (d.bike) "BIKE · " else "") + d.name, style = MaterialTheme.typography.labelMedium)
                        Text("${d.rssi} dBm", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

/**
 * Cockpit laid out for a round screen (41 and 45 mm):
 *  - the top band is left for the system clock,
 *  - speed and unit on one line, sized from screen width,
 *  - battery · range and level across the widest band of the circle,
 *  - lights as an EdgeButton that fits the bottom curve by itself,
 *  - disconnect: tap the status label, confirmed by a second tap within
 *    3 s (so you do not disconnect by accident while riding).
 */
@Composable
private fun Cockpit(s: UiState, onLevel: (Int) -> Unit, onLight: () -> Unit, onDisconnect: () -> Unit) {
    // Crown: rotation past a threshold = one level up/down.
    val focus = remember { FocusRequester() }
    val acc = remember { floatArrayOf(0f) }
    LaunchedEffect(Unit) { focus.requestFocus() }

    // Scale from screen width: 41 mm ≈ 204 dp, 45 mm ≈ 228 dp.
    val w = LocalConfiguration.current.screenWidthDp.toFloat()
    val speedSp = (w * 0.23f).sp
    val unitSp = (w * 0.058f).sp
    val lineSp = (w * 0.075f).sp

    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(confirm) { if (confirm) { delay(3000); confirm = false } }

    ScreenScaffold {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onRotaryScrollEvent { ev ->
                    if (!s.connected || !s.hasPas) { acc[0] = 0f; return@onRotaryScrollEvent true }
                    acc[0] += ev.verticalScrollPixels
                    if (acc[0] > 60f) { onLevel(+1); acc[0] = 0f }
                    if (acc[0] < -60f) { onLevel(-1); acc[0] = 0f }
                    true
                }
                .focusRequester(focus)
                .focusable(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    // top: room for the system clock; bottom: room for the EdgeButton
                    .padding(top = (w * 0.13f).dp, bottom = (w * 0.27f).dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                // Status — also the disconnect button (two taps).
                Text(
                    text = if (confirm) "Disconnect?" else s.status,
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        confirm -> MaterialTheme.colorScheme.error
                        s.connected -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier
                        .clickable { if (confirm) { confirm = false; onDisconnect() } else confirm = true }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        if (s.connected && s.hasLive) "%.1f".format(s.speedKmh) else "—",
                        style = MaterialTheme.typography.displayLarge.copy(fontSize = speedSp, fontWeight = FontWeight.Medium),
                        maxLines = 1,
                    )
                    Text(
                        " km/h",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = unitSp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = (w * 0.03f).dp),
                    )
                }
                Text(
                    (if (s.hasBattery) "${s.batteryPct} %" else "— %") + "  ·  " +
                        (if (s.hasBattery && s.rangeValid) "%.0f km".format(s.rangeKm) else "— km"),
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = lineSp),
                    maxLines = 1,
                )
                val level = if (!s.connected || !s.hasPas) "—" else when (s.pasIndex) {
                    0 -> "WALK"; 1 -> "0"; else -> "${s.pasIndex - 1}"
                }
                Text(
                    "assist $level",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            EdgeButton(
                onClick = onLight,
                enabled = s.connected && s.hasPas,
                buttonSize = EdgeButtonSize.Small,
                colors = if (s.headlight) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                Text(if (s.headlight) "Lights on" else "Lights")
            }
        }
    }
}
