package pl.oleg.insync

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat

/**
 * Kokpit: stan połączenia, prędkość, bateria/napięcie/moc, wspomaganie,
 * światła. Diagnostyka (podgląd ramek, test protokołu na logu) jest zwinięta
 * pod nagłówkiem na dole, żeby nie zasłaniać tego, co ważne podczas jazdy.
 */
@SuppressLint("MissingPermission")
class MainActivity : ComponentActivity(), BikeConnection.Listener {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var adapter: BluetoothAdapter
    private var connection: BikeConnection? = null
    private var connected = false

    private class Seen(val device: BluetoothDevice, var name: String, var rssi: Int, var bike: Boolean)
    private val found = LinkedHashMap<String, Seen>()
    private var scanning = false

    // stan sterowania
    private var pasIndex = 1          // 0=WALK, 1=off, 2..=poziomy
    private var pasNum = 5
    private var headlight = false

    private lateinit var tvStatusPill: TextView
    private lateinit var tvSpeed: TextView
    private lateinit var tvBattery: TextView
    private lateinit var pbBattery: ProgressBar
    private lateinit var tvVoltage: TextView
    private lateinit var tvPower: TextView
    private lateinit var tvRange: TextView
    private lateinit var tvRangeAdaptive: TextView
    private lateinit var tvBatteryInfo: TextView
    private lateinit var tvTrip: TextView
    private val range = RangeEstimator()
    private lateinit var tvCadence: TextView
    private lateinit var tvPasLevel: TextView
    private lateinit var tvPasDots: TextView
    private lateinit var btnLight: Button
    private lateinit var btnConnect: Button
    private lateinit var tvDiagToggle: TextView
    private lateinit var layoutDiag: View
    private lateinit var tvLog: TextView

    private val logLines = ArrayDeque<String>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.all { it }) startScan()
        else toast("Bez uprawnień Bluetooth nie połączę się z rowerem")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Android 15+ rysuje aplikację pod belką statusu i nawigacji
        // (edge-to-edge). Odsuwamy treść o wysokość pasków systemowych,
        // inaczej zegar i ikony zasłaniają nagłówek.
        val root = findViewById<View>(R.id.root)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        tvStatusPill = findViewById(R.id.tvStatusPill)
        tvSpeed = findViewById(R.id.tvSpeed)
        tvBattery = findViewById(R.id.tvBattery)
        pbBattery = findViewById(R.id.pbBattery)
        tvVoltage = findViewById(R.id.tvVoltage)
        tvPower = findViewById(R.id.tvPower)
        tvRange = findViewById(R.id.tvRange)
        tvRangeAdaptive = findViewById(R.id.tvRangeAdaptive)
        tvBatteryInfo = findViewById(R.id.tvBatteryInfo)
        tvTrip = findViewById(R.id.tvTrip)
        tvCadence = findViewById(R.id.tvCadence)
        tvPasLevel = findViewById(R.id.tvPasLevel)
        tvPasDots = findViewById(R.id.tvPasDots)
        btnLight = findViewById(R.id.btnLight)
        btnConnect = findViewById(R.id.btnConnect)
        tvDiagToggle = findViewById(R.id.tvDiagToggle)
        layoutDiag = findViewById(R.id.layoutDiag)
        tvLog = findViewById(R.id.tvLog)

        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        adapter = bm.adapter

        btnConnect.setOnClickListener {
            if (connected) connection?.disconnect() else ensurePermissionsThenScan()
        }
        findViewById<Button>(R.id.btnPasUp).setOnClickListener { changePas(+1) }
        findViewById<Button>(R.id.btnPasDown).setOnClickListener { changePas(-1) }
        btnLight.setOnClickListener { toggleLight() }
        findViewById<Button>(R.id.btnTestLog).setOnClickListener { runReplay(showDialog = true) }
        tvDiagToggle.setOnClickListener {
            val open = layoutDiag.visibility != View.VISIBLE
            layoutDiag.visibility = if (open) View.VISIBLE else View.GONE
            tvDiagToggle.text = if (open) "Diagnostyka  ▾" else "Diagnostyka  ▸"
        }

        setPill(BikeConnection.State.DISCONNECTED)
        updatePasLabel()
        updateLightLabel()
        cryptoSelfTest()
    }

    // --- uprawnienia --------------------------------------------------------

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

    // --- skanowanie ---------------------------------------------------------

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device
            val name = result.scanRecord?.deviceName ?: dev.name ?: return
            // Rower rozgłasza usługę PairLink albo ma nazwę z rodziny Bafang/INSYNC.
            val advertisesService = result.scanRecord?.serviceUuids
                ?.any { it.uuid == BafangProtocol.SERVICE } == true
            val bikeName = Regex("insync|bafang|e-?bike|pairlink|inpocket", RegexOption.IGNORE_CASE)
                .containsMatchIn(name)
            val seen = found[dev.address]
            if (seen == null) {
                found[dev.address] = Seen(dev, name, result.rssi, advertisesService || bikeName)
                log("znaleziono: $name  ${dev.address}  ${result.rssi} dBm")
            } else {
                seen.rssi = result.rssi
                if (advertisesService) seen.bike = true
            }
        }
    }

    private fun startScan() {
        if (!adapter.isEnabled) { toast("Włącz Bluetooth"); return }
        if (scanning) return
        found.clear()
        scanning = true
        setPillText("Szukam…", R.color.amber)
        btnConnect.isEnabled = false
        adapter.bluetoothLeScanner?.startScan(scanCallback)
        main.postDelayed({ stopScanAndPick() }, 6000)
    }

    private fun stopScanAndPick() {
        if (!scanning) return
        scanning = false
        btnConnect.isEnabled = true
        adapter.bluetoothLeScanner?.stopScan(scanCallback)
        if (found.isEmpty()) {
            setPillText("Nie znaleziono", R.color.red)
            toast("Nie znaleziono urządzeń — włącz rower i spróbuj ponownie")
            return
        }
        // Rower na górze, potem wg siły sygnału (najbliższe najpierw). Lista
        // w dialogu przewija się sama, więc dziesiątki urządzeń nie przeszkadzają.
        val devices = found.values.sortedWith(compareByDescending<Seen> { it.bike }.thenByDescending { it.rssi })
        val labels = devices.map { s ->
            val tag = if (s.bike) "🚲 " else ""
            "$tag${s.name}   ${s.rssi} dBm\n${s.device.address}"
        }
        AlertDialog.Builder(this)
            .setTitle("Wybierz rower (${devices.size})")
            .setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)) { _, i ->
                connectTo(devices[i].device)
            }
            .setNeutralButton("Skanuj ponownie") { _, _ -> startScan() }
            .setOnCancelListener { setPill(BikeConnection.State.DISCONNECTED) }
            .show()
    }

    private fun connectTo(device: BluetoothDevice) {
        connection?.disconnect()
        connection = BikeConnection(this, this).also { it.connect(device) }
    }

    // --- sterowanie ---------------------------------------------------------

    private fun changePas(delta: Int) {
        val max = BafangProtocol.pasTable(pasNum).size - 1
        pasIndex = (pasIndex + delta).coerceIn(0, max)
        updatePasLabel()
        connection?.setPasAndLight(pasIndex, headlight, pasNum)
    }

    private fun toggleLight() {
        headlight = !headlight
        updateLightLabel()
        connection?.setPasAndLight(pasIndex, headlight, pasNum)
    }

    private fun updatePasLabel() {
        val levels = BafangProtocol.pasTable(pasNum).size - 2   // bez WALK i "off"
        tvPasLevel.text = when (pasIndex) { 0 -> "WALK"; 1 -> "0"; else -> "${pasIndex - 1}" }
        val filled = (pasIndex - 1).coerceIn(0, levels)
        tvPasDots.text = buildString {
            for (i in 1..levels) {
                if (i > 1) append(' ')
                append(if (i <= filled) '●' else '○')
            }
        }
        tvPasDots.setTextColor(ContextCompat.getColor(this, if (filled > 0) R.color.accent else R.color.muted))
    }

    private fun updateLightLabel() {
        if (headlight) {
            btnLight.text = "Światła włączone"
            btnLight.background = ContextCompat.getDrawable(this, R.drawable.btn_light_on)
            btnLight.setTextColor(ContextCompat.getColor(this, R.color.ink))
        } else {
            btnLight.text = "Światła wyłączone"
            btnLight.background = ContextCompat.getDrawable(this, R.drawable.btn_secondary)
            btnLight.setTextColor(ContextCompat.getColor(this, R.color.text))
        }
    }

    // --- self-test i weryfikacja na logu -------------------------------------

    private fun cryptoSelfTest() {
        try {
            val n = com.pairlink.lib.NativeHelper.getInstance()
            val plain = ByteArray(16) { (it * 17).toByte() }
            val enc = n.bafangEncryNoPadding(plain, plain.size, BafangProtocol.KEY_FIXED)
            if (enc == null || enc.size < 16) { report("krypto .so: brak wyniku szyfrowania"); return }
            val dec = n.bafangDecryNoPadding(enc, enc.size, BafangProtocol.KEY_FIXED)
            val ok = dec != null && dec.copyOf(16).contentEquals(plain)
            report(if (ok) "krypto .so: OK — biblioteka dziala" else "krypto .so: BLAD roundtrip")
        } catch (t: Throwable) {
            report("krypto .so: NIE DZIALA — ${t.javaClass.simpleName}: ${t.message}")
        }
        if (java.io.File(getExternalFilesDir(null), "frames.csv").exists()) {
            report("znaleziono frames.csv — auto-weryfikacja protokołu…")
            runReplay(showDialog = false)
        }
    }

    private fun runReplay(showDialog: Boolean) {
        val f = java.io.File(getExternalFilesDir(null), "frames.csv")
        if (!f.exists()) {
            report("brak pliku: ${f.absolutePath}")
            if (showDialog) toast("Wgraj frames.csv do:\n${f.parent}")
            return
        }
        Thread {
            try {
                val frames = LogReplay.parseCsv(f.readText())
                val rep = LogReplay.run(frames)
                main.post {
                    rep.summary().lines().forEach { report(it) }
                    if (showDialog) {
                        AlertDialog.Builder(this)
                            .setTitle("Test protokołu na logu (${frames.size} ramek)")
                            .setMessage(rep.summary())
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            } catch (t: Throwable) {
                main.post { report("replay błąd: ${t.javaClass.simpleName}: ${t.message}") }
            }
        }.start()
    }

    // --- callbacki połączenia ----------------------------------------------

    override fun onState(state: BikeConnection.State, detail: String?) {
        main.post {
            android.util.Log.i("INSYNC", "stan: $state ${detail ?: ""}")
            connected = state == BikeConnection.State.READY
            btnConnect.text = if (connected) "Rozłącz" else "Szukaj roweru"
            btnConnect.background = ContextCompat.getDrawable(
                this, if (connected) R.drawable.btn_secondary else R.drawable.btn_primary
            )
            setPill(state)
            if (state == BikeConnection.State.DISCONNECTED) {
                tvSpeed.text = "0.0"
                tvPower.text = "—"
                range.reset()
                if (detail != null) log("rozłączono: $detail")
            }
        }
    }

    override fun onTelemetry(t: Telemetry) {
        main.post {
            if (t.hasLive) {
                val powerW = t.voltageV * t.currentA
                tvSpeed.text = "%.1f".format(t.speedKmh)
                tvVoltage.text = "%.1f".format(t.voltageV)
                tvPower.text = "%.0f".format(powerW)
                range.feed(t.speedKmh, powerW, System.currentTimeMillis())
            }
            if (t.hasBattery) {
                tvBattery.text = "${t.batteryPercent} %"
                pbBattery.progress = t.batteryPercent.coerceIn(0, 100)
                tvRange.text = if (t.rangeValid) "%.0f km".format(t.rangeKm) else "— km"
                tvTrip.text = "%.1f km".format(t.tripKm)
                tvCadence.text = "${t.cadenceRpm}"
                val c = when {
                    t.batteryPercent <= 15 -> R.color.red
                    t.batteryPercent <= 35 -> R.color.amber
                    else -> R.color.green
                }
                tvBattery.setTextColor(ContextCompat.getColor(this, c))
                pbBattery.progressTintList = ColorStateList.valueOf(ContextCompat.getColor(this, c))
            }
            if (t.hasBms) {
                // Zasięg z własnego pomiaru zużycia; zanim uzbiera się dystans,
                // pokazujemy postęp, żeby było wiadomo, że liczy.
                val c = range.whPerKm
                val est = range.estimateKm(t.remainWh)
                tvRangeAdaptive.text = when {
                    est != null && c != null -> "wg jazdy: ~%.0f km · %.1f Wh/km".format(est, c)
                    range.distanceKm > 0.0 -> "wg jazdy: po 300 m (%.0f m)".format(range.distanceKm * 1000)
                    else -> "wg jazdy: po 300 m · %.0f Wh".format(t.remainWh)
                }
                val sohColor = when {
                    t.bmsSoh in 1..69 -> R.color.red
                    t.bmsSoh in 70..84 -> R.color.amber
                    else -> R.color.muted
                }
                tvBatteryInfo.text = buildString {
                    append("zdrowie ${t.bmsSoh}%")
                    if (t.bmsCycles > 0) append(" · ${t.bmsCycles} cykli")
                    append(" · ${t.bmsTempC} °C")
                    if (t.bmsFullMah > 0) append(" · %.1f Ah".format(t.bmsFullMah / 1000.0))
                }
                tvBatteryInfo.setTextColor(ContextCompat.getColor(this, sohColor))
            }
        }
    }

    override fun onFrame(direction: String, frame: ByteArray) {
        val hex = frame.joinToString(" ") { "%02x".format(it) }
        main.post { log("$direction  $hex") }
    }

    override fun onLog(message: String) {
        // Także do logcat — pozwala zdiagnozować sesję na żywo przez adb.
        main.post { report(message) }
    }

    // --- pomocnicze UI ------------------------------------------------------

    private fun setPill(state: BikeConnection.State) {
        when (state) {
            BikeConnection.State.CONNECTING -> setPillText("Łączę…", R.color.amber)
            BikeConnection.State.DISCOVERING -> setPillText("Odkrywam usługi…", R.color.amber)
            BikeConnection.State.HANDSHAKE -> setPillText("Uzgadniam szyfrowanie…", R.color.amber)
            BikeConnection.State.READY -> setPillText("Połączono", R.color.green)
            BikeConnection.State.DISCONNECTED -> setPillText("Rozłączono", R.color.muted)
        }
    }

    private fun setPillText(text: String, colorRes: Int) {
        val c = ContextCompat.getColor(this, colorRes)
        tvStatusPill.text = "●  $text"
        tvStatusPill.setTextColor(c)
    }

    private fun log(line: String) {
        logLines.addLast(line)
        while (logLines.size > 200) logLines.removeFirst()
        tvLog.text = logLines.joinToString("\n")
    }

    /** Do UI i do logcat (tag INSYNC) — pozwala zweryfikować zdalnie przez adb. */
    private fun report(line: String) {
        android.util.Log.i("INSYNC", line)
        log(line)
    }

    private fun toast(s: String) =
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        super.onDestroy()
        if (scanning) adapter.bluetoothLeScanner?.stopScan(scanCallback)
        connection?.disconnect()
    }
}
