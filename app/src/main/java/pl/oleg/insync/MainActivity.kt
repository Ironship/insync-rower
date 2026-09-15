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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat

/**
 * Ekran główny: skanowanie, połączenie, kokpit na żywo i sterowanie.
 *
 * v1 świadomie prosta — jeden ekran. Kokpit pokazuje prędkość, baterię i
 * napięcie; sterowanie obejmuje poziom wspomagania i światła. Na dole biegnie
 * podgląd surowych ramek — służy do kalibracji parsera na prawdziwym rowerze.
 */
@SuppressLint("MissingPermission")
class MainActivity : ComponentActivity(), BikeConnection.Listener {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var adapter: BluetoothAdapter
    private var connection: BikeConnection? = null

    private val found = LinkedHashMap<String, BluetoothDevice>()
    private var scanning = false

    // stan sterowania
    private var pasIndex = 1          // 0=WALK, 1=off, 2..=poziomy
    private var pasNum = 5
    private var headlight = false

    private lateinit var tvStatus: TextView
    private lateinit var tvSpeed: TextView
    private lateinit var tvBattery: TextView
    private lateinit var tvVoltage: TextView
    private lateinit var tvPas: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnScan: Button
    private lateinit var btnLight: Button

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

        tvStatus = findViewById(R.id.tvStatus)
        tvSpeed = findViewById(R.id.tvSpeed)
        tvBattery = findViewById(R.id.tvBattery)
        tvVoltage = findViewById(R.id.tvVoltage)
        tvPas = findViewById(R.id.tvPas)
        tvLog = findViewById(R.id.tvLog)
        btnScan = findViewById(R.id.btnScan)
        btnLight = findViewById(R.id.btnLight)

        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        adapter = bm.adapter

        btnScan.setOnClickListener { ensurePermissionsThenScan() }
        findViewById<Button>(R.id.btnTestLog).setOnClickListener { testLogReplay() }
        findViewById<Button>(R.id.btnPasUp).setOnClickListener { changePas(+1) }
        findViewById<Button>(R.id.btnPasDown).setOnClickListener { changePas(-1) }
        btnLight.setOnClickListener { toggleLight() }

        updatePasLabel()
        updateLightLabel()
        cryptoSelfTest()
    }

    /**
     * Sprawdza, czy natywna biblioteka szyfrująca ładuje się i działa na tym
     * telefonie POZA oryginalną aplikacją. Roundtrip zaszyfruj→odszyfruj
     * kluczem stałym musi zwrócić wejście. Wynik ląduje w podglądzie — daje
     * natychmiastową odpowiedź, zanim w ogóle dotkniemy roweru.
     */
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
        // Jeśli wgrany jest log, od razu zweryfikuj cały protokół (bez dialogu).
        if (java.io.File(getExternalFilesDir(null), "frames.csv").exists()) {
            report("znaleziono frames.csv — auto-weryfikacja protokołu…")
            runReplay(showDialog = false)
        }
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
            val name = dev.name ?: return
            if (found.put(dev.address, dev) == null) {
                log("znaleziono: $name  ${dev.address}  rssi=${result.rssi}")
            }
        }
    }

    private fun startScan() {
        if (!adapter.isEnabled) { toast("Włącz Bluetooth"); return }
        if (scanning) return
        found.clear()
        scanning = true
        setStatus("Szukam rowerów…")
        adapter.bluetoothLeScanner?.startScan(scanCallback)
        main.postDelayed({ stopScanAndPick() }, 6000)
    }

    private fun stopScanAndPick() {
        if (!scanning) return
        scanning = false
        adapter.bluetoothLeScanner?.stopScan(scanCallback)
        if (found.isEmpty()) { setStatus("Nie znaleziono urządzeń"); return }
        val devices = found.values.toList()
        val names = devices.map { "${it.name}\n${it.address}" }
        AlertDialog.Builder(this)
            .setTitle("Wybierz rower")
            .setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, names)) { _, i ->
                connectTo(devices[i])
            }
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
        val label = when (pasIndex) { 0 -> "WALK"; 1 -> "0 (off)"; else -> "${pasIndex - 1}" }
        tvPas.text = "Wspomaganie: $label"
    }

    private fun updateLightLabel() {
        btnLight.text = if (headlight) "Światła: WŁ" else "Światła: WYŁ"
    }

    /**
     * Wczytuje wyeksportowany log (frames.csv) i odtwarza z niego całą sesję
     * przez .so — weryfikacja handshake i parsera na prawdziwych danych, bez
     * jazdy. Plik wgrywa się na telefon do katalogu prywatnego aplikacji.
     */
    private fun testLogReplay() = runReplay(showDialog = true)

    private fun runReplay(showDialog: Boolean) {
        val f = java.io.File(getExternalFilesDir(null), "frames.csv")
        if (!f.exists()) {
            report("brak pliku: ${f.absolutePath}")
            if (showDialog) toast("Wgraj frames.csv do:\n${f.parent}")
            return
        }
        setStatus("Odtwarzam log…")
        Thread {
            try {
                val frames = LogReplay.parseCsv(f.readText())
                val rep = LogReplay.run(frames)
                main.post {
                    setStatus("Test logu zakończony")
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
            val text = when (state) {
                BikeConnection.State.CONNECTING -> "Łączę… ${detail ?: ""}"
                BikeConnection.State.DISCOVERING -> "Odkrywam usługi…"
                BikeConnection.State.HANDSHAKE -> "Uzgadniam szyfrowanie…"
                BikeConnection.State.READY -> "Połączono ✓"
                BikeConnection.State.DISCONNECTED -> "Rozłączono ${detail ?: ""}"
            }
            setStatus(text)
        }
    }

    override fun onTelemetry(t: Telemetry) {
        main.post {
            if (t.hasLive) {
                tvSpeed.text = "%.1f".format(t.speedKmh)
                tvVoltage.text = "%.1f V".format(t.voltageV)
            }
            if (t.hasBattery) tvBattery.text = "${t.batteryPercent} %"
        }
    }

    override fun onFrame(direction: String, frame: ByteArray) {
        val hex = frame.joinToString(" ") { "%02x".format(it) }
        main.post { log("$direction  $hex") }
    }

    override fun onLog(message: String) {
        main.post { log(message) }
    }

    // --- pomocnicze UI ------------------------------------------------------

    private fun setStatus(s: String) { tvStatus.text = s }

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
