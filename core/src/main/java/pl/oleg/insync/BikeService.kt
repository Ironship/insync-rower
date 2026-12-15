package pl.oleg.insync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Usługa pierwszoplanowa, która jest właścicielem połączenia z rowerem.
 *
 * Dzięki temu sesja przeżywa zablokowanie ekranu i schowanie telefonu do
 * kieszeni: Android nie ubija procesu z aktywną usługą pierwszoplanową,
 * a połączenie BLE nie jest przywiązane do cyklu życia ekranu. Stan
 * (telemetria, estymator zasięgu) mieszka tutaj, więc po powrocie do apki
 * kokpit od razu pokazuje aktualne wartości.
 *
 * Gdy łącze padnie (zasięg, zakłócenia), usługa sama próbuje połączyć się
 * ponownie z rosnącym odstępem, dopóki użytkownik nie kliknie „Rozłącz".
 */
class BikeService : Service(), BikeConnection.Listener {

    companion object {
        const val ACTION_CONNECT = "pl.oleg.insync.CONNECT"
        const val ACTION_DISCONNECT = "pl.oleg.insync.DISCONNECT"
        const val EXTRA_ADDRESS = "address"
        private const val CHANNEL = "bike"
        private const val NOTIF_ID = 1
    }

    inner class LocalBinder : Binder() {
        val service: BikeService get() = this@BikeService
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())

    /** Ekran, jeśli jest podpięty — dostaje te same zdarzenia co usługa. */
    @Volatile var ui: BikeConnection.Listener? = null

    var connection: BikeConnection? = null
        private set
    var state: BikeConnection.State = BikeConnection.State.DISCONNECTED
        private set
    var telemetry: Telemetry? = null
        private set
    val range = RangeEstimator()

    private var address: String? = null
    private var wantConnected = false
    val sessionActive: Boolean get() = wantConnected
    private var retryDelayMs = 3000L
    private var lastNotifMs = 0L

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL, "Połączenie z rowerem", NotificationManager.IMPORTANCE_LOW)
        ch.description = "Stałe powiadomienie, gdy apka jest połączona z rowerem"
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val addr = intent.getStringExtra(EXTRA_ADDRESS)
                if (addr == null || !BluetoothAdapter.checkBluetoothAddress(addr)) {
                    onLog("Nieprawidłowy adres roweru")
                    stopSession("nieprawidłowy adres")
                    return START_NOT_STICKY
                }
                val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                    Manifest.permission.BLUETOOTH_CONNECT else Manifest.permission.BLUETOOTH
                if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                    onLog("Brak uprawnienia Bluetooth — otwórz aplikację i przyznaj zgodę")
                    stopSession("brak uprawnienia Bluetooth")
                    return START_NOT_STICKY
                }
                address = addr
                wantConnected = true
                retryDelayMs = 3000L
                goForeground(build("Łączę z rowerem…", null))
                connectNow()
            }
            ACTION_DISCONNECT -> stopSession("na żądanie")
            null -> {
                if (!wantConnected) stopSelf()
            }
        }
        // ponytail: Android odtwarza polecenie z adresem po ubiciu procesu, bez własnego magazynu sesji.
        return if (wantConnected) START_REDELIVER_INTENT else START_NOT_STICKY
    }

    private fun stopSession(detail: String) {
        wantConnected = false
        main.removeCallbacksAndMessages(null)
        connection?.disconnect(notify = false)
        connection = null
        telemetry = null
        range.reset()
        state = BikeConnection.State.DISCONNECTED
        ui?.onState(state, detail)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun goForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun connectNow() {
        main.removeCallbacksAndMessages(null)
        val addr = address ?: return
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) {
            onLog("Bluetooth wyłączony — czekam")
            scheduleReconnect()
            return
        }
        val dev = adapter.getRemoteDevice(addr)
        connection?.disconnect(notify = false)
        telemetry = null
        connection = BikeConnection(applicationContext, this).also { it.connect(dev) }
    }

    private fun scheduleReconnect() {
        if (!wantConnected) return
        val delay = retryDelayMs
        onLog("ponowna próba połączenia za ${delay / 1000} s")
        main.postDelayed({ if (wantConnected) connectNow() }, delay)
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(15_000L)
    }

    fun setPasAndLight(pasLevelIndex: Int, headlightOn: Boolean, pasNum: Int, sport: Boolean) {
        if (telemetry?.pasIndex?.let { it >= 0 } != true) {
            onLog("Komenda pominięta — czekam na odczyt wspomagania")
            return
        }
        connection?.setPasAndLight(pasLevelIndex, headlightOn, pasNum, if (sport) 1 else 0)
    }

    // --- zdarzenia z połączenia ----------------------------------------------

    override fun onState(state: BikeConnection.State, detail: String?) {
        if (!wantConnected) return
        this.state = state
        ui?.onState(state, detail)
        when (state) {
            BikeConnection.State.READY -> {
                main.removeCallbacksAndMessages(null)
                retryDelayMs = 3000L
                updateNotification(force = true)
            }
            BikeConnection.State.DISCONNECTED -> {
                telemetry = null
                range.reset()
                if (wantConnected) { updateNotification(force = true, title = "Utracono połączenie"); scheduleReconnect() }
            }
            else -> updateNotification(force = true)
        }
    }

    override fun onTelemetry(t: Telemetry) {
        if (!wantConnected) return
        telemetry = t
        if (t.hasLive) {
            val assistLevel = if (t.pasIndex >= 2) t.pasIndex - 1 else 0
            range.feed(t.speedKmh, t.voltageV * t.currentA, System.currentTimeMillis(), assistLevel)
        }
        ui?.onTelemetry(t)
        updateNotification(force = false)
    }

    override fun onFrame(direction: String, frame: ByteArray) { ui?.onFrame(direction, frame) }

    override fun onLog(message: String) {
        android.util.Log.i("INSYNC", message)
        ui?.onLog(message)
    }

    // --- powiadomienie -------------------------------------------------------

    private fun updateNotification(force: Boolean, title: String? = null) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotifMs < 2000) return
        lastNotifMs = now
        val t = telemetry
        val text = when (state) {
            BikeConnection.State.READY -> if (t != null) {
                val rng = when {
                    t.hasBattery && t.rangeValid -> " · zasięg %.0f km".format(t.rangeKm)
                    else -> ""
                }
                "%.1f km/h · %d %%%s".format(t.speedKmh, t.stateOfChargePercent, rng)
            } else "Połączono"
            BikeConnection.State.CONNECTING, BikeConnection.State.DISCOVERING,
            BikeConnection.State.HANDSHAKE -> "Łączę z rowerem…"
            BikeConnection.State.DISCONNECTED -> "Rozłączono"
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, build(text, title))
    }

    private fun build(text: String, title: String?): Notification {
        // Rdzeń nie zna ekranu (telefon/zegarek mają inne) — otwieramy to, co
        // launcher uznaje za główną aktywność pakietu.
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: Intent()
        val open = PendingIntent.getActivity(
            this, 0, launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val disconnect = PendingIntent.getService(
            this, 1, Intent(this, BikeService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(pl.oleg.insync.core.R.drawable.ic_notif)
            .setContentTitle(title ?: "InSync Rower")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Rozłącz", disconnect).build())
            .build()
    }

    override fun onDestroy() {
        wantConnected = false
        main.removeCallbacksAndMessages(null)
        connection?.disconnect(notify = false)
        connection = null
        super.onDestroy()
    }
}
