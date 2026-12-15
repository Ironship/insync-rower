package pl.oleg.insync

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import pl.oleg.insync.ui.AppRoot
import pl.oleg.insync.ui.CockpitActions
import pl.oleg.insync.ui.InsyncTheme

/**
 * Cockpit screen (Compose, Material 3). The connection is owned by [BikeService]
 * (a foreground service) — this screen binds to it and mirrors its state in
 * [UiState].
 */
@SuppressLint("MissingPermission")
class MainActivity : ComponentActivity(), BikeConnection.Listener, CockpitActions {

    private val main = Handler(Looper.getMainLooper())
    private val state = UiState()
    private lateinit var adapter: BluetoothAdapter
    private var service: BikeService? = null
    private var bound = false

    private class Seen(val device: BluetoothDevice, var name: String, var rssi: Int, var bike: Boolean)
    private val found = LinkedHashMap<String, Seen>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.all { it }) startScan()
        else toast("Bluetooth permission is required to connect to the bike")
    }

    // Foreground service notification — the service still works without consent,
    // but the user would not see its status in the status bar. Ask once, do not block.
    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val svc = (binder as BikeService.LocalBinder).service
            service = svc
            bound = true
            svc.ui = this@MainActivity
            onState(svc.state, null)
            svc.telemetry?.let { onTelemetry(it) }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service?.ui = null
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        adapter = bm.adapter

        setContent { InsyncTheme { AppRoot(state, this) } }

        setStatus(BikeConnection.State.DISCONNECTED)
        state.showBatteryButton = !isIgnoringBatteryOptimizations()
        cryptoSelfTest()
        handleConnectExtra(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleConnectExtra(intent)
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, BikeService::class.java), serviceConn, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        if (bound) {
            service?.ui = null
            unbindService(serviceConn)
            bound = false
        }
    }

    override fun onResume() {
        super.onResume()
        state.showBatteryButton = !isIgnoringBatteryOptimizations()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (state.scanning) adapter.bluetoothLeScanner?.stopScan(scanCallback)
        // We do NOT close the connection — it belongs to the service and must survive screen close.
    }

    /**
     * Diagnostic hook: `adb shell am start -n pl.oleg.insync/.MainActivity
     * --es connect AA:BB:CC:DD:EE:FF` requests a connection to the given address —
     * lets you test the background service without scanning and without a bike in range.
     */
    private fun handleConnectExtra(intent: Intent?) {
        val addr = intent?.getStringExtra("connect") ?: return
        if (!BluetoothAdapter.checkBluetoothAddress(addr)) { log("invalid address: $addr"); return }
        log("connecting to $addr (from intent)")
        connectTo(addr)
    }

    // --- permissions --------------------------------------------------------

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun ensurePermissionsThenScan() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startScan() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    // --- scanning -----------------------------------------------------------

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device
            val name = result.scanRecord?.deviceName ?: dev.name ?: return
            val advertisesService = result.scanRecord?.serviceUuids
                ?.any { it.uuid == BafangProtocol.SERVICE } == true
            val bikeName = Regex("insync|bafang|e-?bike|pairlink|inpocket", RegexOption.IGNORE_CASE)
                .containsMatchIn(name)
            val seen = found[dev.address]
            if (seen == null) {
                found[dev.address] = Seen(dev, name, result.rssi, advertisesService || bikeName)
                log("found: $name  ${dev.address}  ${result.rssi} dBm")
            } else {
                seen.rssi = result.rssi
                if (advertisesService) seen.bike = true
            }
        }
    }

    private fun startScan() {
        if (!adapter.isEnabled) { toast("Turn on Bluetooth"); return }
        if (state.scanning) return
        found.clear()
        state.devices = null
        state.scanning = true
        setStatus("Searching…", StatusKind.Busy)
        adapter.bluetoothLeScanner?.startScan(scanCallback)
        main.postDelayed({ stopScanAndPick() }, 6000)
    }

    private fun stopScanAndPick() {
        if (!state.scanning) return
        state.scanning = false
        adapter.bluetoothLeScanner?.stopScan(scanCallback)
        if (found.isEmpty()) {
            setStatus("Not found", StatusKind.Error)
            toast("No devices found — turn on the bike and try again")
            return
        }
        // Bike first, then by signal strength (closest first).
        state.devices = found.values
            .sortedWith(compareByDescending<Seen> { it.bike }.thenByDescending { it.rssi })
            .map { DeviceRow(it.device.address, it.name, it.rssi, it.bike) }
        setStatus(BikeConnection.State.DISCONNECTED)
    }

    /** Asks the foreground service to connect — it owns the connection. */
    private fun connectTo(address: String) {
        ensureNotificationPermission()
        val i = Intent(this, BikeService::class.java)
            .setAction(BikeService.ACTION_CONNECT)
            .putExtra(BikeService.EXTRA_ADDRESS, address)
        ContextCompat.startForegroundService(this, i)
        setStatus(BikeConnection.State.CONNECTING)
    }

    // --- screen actions -----------------------------------------------------

    override fun onConnect() = ensurePermissionsThenScan()

    override fun onDisconnect() {
        startService(Intent(this, BikeService::class.java).setAction(BikeService.ACTION_DISCONNECT))
    }

    override fun onPas(index: Int) {
        val max = BafangProtocol.pasTable(state.pasNum).size - 1
        state.pasIndex = index.coerceIn(0, max)
        sendControl()
    }

    override fun onLight(on: Boolean) {
        state.headlight = on
        sendControl()
    }

    override fun onSport(on: Boolean) {
        state.sport = on
        log("mode: ${if (on) "SPORT" else "ECO"}")
        sendControl()
    }

    /** One command carries level, lights and mode — always send the full set. */
    private fun sendControl() {
        service?.setPasAndLight(state.pasIndex, state.headlight, state.pasNum, state.sport)
    }

    override fun onDeviceChosen(address: String) {
        state.devices = null
        connectTo(address)
    }

    override fun onRescan() { state.devices = null; startScan() }

    override fun onDismissDevices() { state.devices = null }

    override fun onTestLog() = runReplay(showDialog = true)

    override fun onBatteryOpt() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (t: Throwable) {
            toast("Could not open battery settings")
        }
    }

    // --- self-test and log replay verification --------------------------------

    private fun cryptoSelfTest() {
        try {
            val n = com.pairlink.lib.NativeHelper.getInstance()
            val plain = ByteArray(16) { (it * 17).toByte() }
            val enc = n.bafangEncryNoPadding(plain, plain.size, BafangProtocol.KEY_FIXED)
            if (enc == null || enc.size < 16) { report("crypto: encryption returned no result"); return }
            val dec = n.bafangDecryNoPadding(enc, enc.size, BafangProtocol.KEY_FIXED)
            val ok = dec != null && dec.copyOf(16).contentEquals(plain)
            report(if (ok) "crypto: OK - AES roundtrip passed" else "crypto: ERROR - roundtrip mismatch")
        } catch (t: Throwable) {
            report("crypto: FAILED - ${t.javaClass.simpleName}: ${t.message}")
        }
        if (java.io.File(getExternalFilesDir(null), "frames.csv").exists()) {
            report("found frames.csv - running automatic protocol replay.")
            runReplay(showDialog = false)
        }
    }

    private fun runReplay(showDialog: Boolean) {
        val f = java.io.File(getExternalFilesDir(null), "frames.csv")
        if (!f.exists()) {
            report("missing file: ${f.absolutePath}")
            if (showDialog) toast("Push frames.csv to:\n${f.parent}")
            return
        }
        Thread {
            try {
                val frames = LogReplay.parseCsv(f.readText())
                val rep = LogReplay.run(frames)
                main.post {
                    rep.summary().lines().forEach { report(it) }
                    if (showDialog) state.replayReport = "Frames: ${frames.size}\n\n" + rep.summary()
                }
            } catch (t: Throwable) {
                main.post { report("replay error: ${t.javaClass.simpleName}: ${t.message}") }
            }
        }.start()
    }

    // --- connection callbacks (forwarded by the service) ----------------------

    override fun onState(s: BikeConnection.State, detail: String?) {
        main.post {
            state.sessionActive = service?.sessionActive == true
            state.connected = s == BikeConnection.State.READY
            setStatus(s)
            if (s == BikeConnection.State.DISCONNECTED) {
                state.hasLive = false
                state.hasPas = false
                state.hasBattery = false
                state.hasBms = false
                state.rangeAdaptive = ""
                state.speedKmh = 0.0
                if (state.sessionActive) setStatus("Resuming connection…", StatusKind.Busy)
                if (detail != null) log("disconnected: $detail")
            }
        }
    }

    override fun onTelemetry(t: Telemetry) {
        main.post {
            if (!state.connected) return@post
            state.pasNum = t.pasNum
            state.hasPas = t.pasIndex >= 0
            if (state.hasPas) state.pasIndex = t.pasIndex
            val range = service?.range
            state.whPerKm = range?.whPerKm
            state.whPerKmByLevel = range?.whPerKmByLevel ?: emptyMap()
            if (t.hasLive) {
                state.hasLive = true
                state.speedKmh = t.speedKmh
                state.voltageV = t.voltageV
                state.powerW = t.voltageV * t.currentA
            }
            if (t.hasBattery) {
                state.hasBattery = true
                state.batteryPct = t.stateOfChargePercent
                state.rangeValid = t.rangeValid
                state.rangeKm = t.rangeKm
                state.tripKm = t.tripKm
                state.cadence = t.cadenceRpm
            }
            if (t.hasBms) {
                state.hasBms = true
                state.remainWh = t.remainWh
                state.soh = t.bmsSoh
                state.cycles = t.bmsCycles
                state.tempC = t.bmsTempC
                state.fullAh = t.bmsFullMah / 1000.0
                val c = range?.whPerKm
                val est = range?.estimateKm(t.remainWh)
                val dist = range?.distanceKm ?: 0.0
                state.rangeAdaptive = when {
                    est != null && c != null -> "by ride ~%.0f km  ·  %.1f Wh/km  ·  trip %.1f km".format(est, c, t.tripKm)
                    dist > 0.0 -> "by ride after 300 m (%.0f m)  ·  trip %.1f km".format(dist * 1000, t.tripKm)
                    else -> "by ride after 300 m  ·  %.0f Wh in battery".format(t.remainWh)
                }
            }
        }
    }

    override fun onFrame(direction: String, frame: ByteArray) {
        val hex = frame.joinToString(" ") { "%02x".format(it) }
        main.post { log("$direction  $hex") }
    }

    override fun onLog(message: String) {
        main.post { log(message) }
    }

    // --- helpers ------------------------------------------------------------

    private fun setStatus(s: BikeConnection.State) {
        when (s) {
            BikeConnection.State.CONNECTING -> setStatus("Connecting…", StatusKind.Busy)
            BikeConnection.State.DISCOVERING -> setStatus("Discovering services…", StatusKind.Busy)
            BikeConnection.State.HANDSHAKE -> setStatus("Negotiating encryption…", StatusKind.Busy)
            BikeConnection.State.READY -> setStatus("Connected", StatusKind.Ok)
            BikeConnection.State.DISCONNECTED -> setStatus("Disconnected", StatusKind.Idle)
        }
    }

    private fun setStatus(text: String, kind: StatusKind) {
        state.status = text
        state.statusKind = kind
    }

    private fun log(line: String) {
        state.log.add(line)
        while (state.log.size > 200) state.log.removeAt(0)
    }

    /** To the UI and logcat (tag INSYNC) — lets you verify remotely over adb. */
    private fun report(line: String) {
        android.util.Log.i("INSYNC", line)
        log(line)
    }

    private fun toast(s: String) =
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()
}
