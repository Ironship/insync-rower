package pl.oleg.insync

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.pairlink.lib.NativeHelper
import java.util.ArrayDeque

/**
 * Zarządza jednym połączeniem BLE z rowerem: odkrycie usług, włączenie
 * powiadomień, handshake szyfrowania i wymianę ramek CAN.
 *
 * Operacje GATT muszą być serializowane — Android pozwala na jedną naraz.
 * Dlatego wszystkie zapisy/odczyty i włączanie powiadomień idą przez prostą
 * kolejkę [ops], a następna rusza dopiero z callbacku poprzedniej.
 */
@SuppressLint("MissingPermission")
class BikeConnection(
    private val context: Context,
    private val listener: Listener,
) {

    interface Listener {
        fun onState(state: State, detail: String? = null)
        fun onTelemetry(t: Telemetry)
        /** Każda odszyfrowana ramka — do podglądu i kalibracji. */
        fun onFrame(direction: String, frame: ByteArray)
        fun onLog(message: String)
    }

    enum class State { CONNECTING, DISCOVERING, HANDSHAKE, READY, DISCONNECTED }

    private val main = Handler(Looper.getMainLooper())
    private val native = NativeHelper.getInstance()
    private val telemetry = Telemetry()

    private var gatt: BluetoothGatt? = null
    private val ops = ArrayDeque<() -> Unit>()
    private var opInFlight = false

    // Kanał szyfrowania negocjowany w handshake. Przed handshake dane nie są
    // deszyfrowane; po nim kanały danych używają klucza dynamicznego.
    private var dynamicReady = false
    private var dynKey: ByteArray? = null

    fun connect(device: BluetoothDevice) {
        listener.onState(State.CONNECTING, device.address)
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(context, false, callback)
        }
    }

    fun disconnect() {
        runOnGatt { it.disconnect() }
    }

    // --- komendy wysokiego poziomu -----------------------------------------

    /** Ustaw poziom wspomagania (indeks tablicy PAS) i światła. */
    fun setPasAndLight(pasLevelIndex: Int, headlightOn: Boolean, pasNum: Int = 5) {
        val plain = BafangProtocol.buildSetPasAndLight(pasLevelIndex, headlightOn, pasNum)
        sendOnData(plain)
        listener.onFrame("TX", plain)
    }

    // --- kolejka operacji GATT ---------------------------------------------

    private fun enqueue(op: () -> Unit) {
        ops.add(op)
        drain()
    }

    private fun drain() {
        if (opInFlight) return
        val next = ops.poll() ?: return
        opInFlight = true
        next()
    }

    private fun opDone() {
        opInFlight = false
        drain()
    }

    private inline fun runOnGatt(block: (BluetoothGatt) -> Unit) {
        gatt?.let(block)
    }

    // --- szyfrowanie + wysyłka ---------------------------------------------

    private fun sendControl(plain: ByteArray) {
        val enc = native.bafangEncry(plain, plain.size, BafangProtocol.KEY_FIXED) ?: return
        writeChar(BafangProtocol.CHAR_CAN_CONTROL, enc)
    }

    private fun sendOnData(plain: ByteArray) {
        val enc = if (dynamicReady) {
            dynKey?.let { native.setDynamicKey(it) }
            native.bafangEncry(plain, plain.size, BafangProtocol.KEY_DYNAMIC) ?: return
        } else plain
        writeChar(BafangProtocol.CHAR_CAN_TX, enc)
    }

    private fun writeChar(uuid: java.util.UUID, value: ByteArray) {
        enqueue {
            val svc = gatt?.getService(BafangProtocol.SERVICE)
            val ch = svc?.getCharacteristic(uuid)
            if (ch == null) {
                listener.onLog("brak charakterystyki $uuid")
                opDone()
                return@enqueue
            }
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt?.writeCharacteristic(
                    ch, value,
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                )
            } else {
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                ch.value = value
                gatt?.writeCharacteristic(ch)
            }
        }
    }

    private fun enableNotify(uuid: java.util.UUID) {
        enqueue {
            val svc = gatt?.getService(BafangProtocol.SERVICE)
            val ch = svc?.getCharacteristic(uuid)
            val cccd = ch?.getDescriptor(BafangProtocol.CCCD)
            if (ch == null || cccd == null) {
                listener.onLog("brak CCCD dla $uuid")
                opDone()
                return@enqueue
            }
            gatt?.setCharacteristicNotification(ch, true)
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt?.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                gatt?.writeDescriptor(cccd)
            }
        }
    }

    // --- callback GATT ------------------------------------------------------

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                listener.onState(State.DISCOVERING)
                main.post { g.discoverServices() }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                dynamicReady = false
                ops.clear()
                opInFlight = false
                listener.onState(State.DISCONNECTED, "status=$status")
                g.close()
                gatt = null
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(BafangProtocol.SERVICE)
            if (svc == null) {
                listener.onLog("Usługa PairLink nie znaleziona — to nie ten rower?")
                listener.onState(State.DISCONNECTED, "brak usługi")
                return
            }
            listener.onState(State.HANDSHAKE)
            // Najpierw powiadomienia na obu kanałach, potem hello handshake.
            enableNotify(BafangProtocol.CHAR_CAN_CONTROL)
            enableNotify(BafangProtocol.CHAR_CAN_RX)
            enqueue { sendControl(BafangProtocol.handshakeHello()); }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            opDone()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            opDone()
        }

        @Deprecated("kompatybilność < API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            handleNotify(c.uuid, c.value ?: return)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray
        ) {
            handleNotify(c.uuid, value)
        }
    }

    // --- obsługa przychodzących ramek --------------------------------------

    private fun handleNotify(uuid: java.util.UUID, raw: ByteArray) {
        when (uuid) {
            BafangProtocol.CHAR_CAN_CONTROL -> handleControl(raw)
            BafangProtocol.CHAR_CAN_RX -> handleData(raw)
        }
    }

    private fun handleControl(raw: ByteArray) {
        if (raw.size % 16 != 0) return
        val pt = native.bafangDecry(raw, raw.size, BafangProtocol.KEY_FIXED) ?: return
        listener.onFrame("CTRL", pt)
        if (pt.isEmpty()) return
        when (pt[0].toInt()) {
            2 -> { // rower przysłał losowość -> zbuduj klucz dynamiczny
                // Ziarno = to, które wysłaliśmy w hello (DYNC_RAND1).
                val key = BafangProtocol.buildDynamicKey(pt, BafangProtocol.DYNC_RAND1)
                if (key != null) {
                    native.setDynamicKey(key)
                    dynKey = key
                    dynamicReady = true
                    listener.onLog("klucz dynamiczny ustawiony")
                    enqueue { sendControl(BafangProtocol.handshakeConfirm()) }
                } else {
                    listener.onLog("odpowiedź handshake nie pasuje: ${pt.toHex()}")
                }
            }
            9 -> { // READY
                listener.onState(State.READY)
                listener.onLog("rower gotowy")
            }
            19 -> listener.onLog("kanał szyfrowania potwierdzony")
        }
    }

    private fun handleData(raw: ByteArray) {
        if (!dynamicReady || raw.size % 16 != 0) return
        // Dane to strumień ramek CAN dopełniony zerami (nie PKCS) — dlatego
        // NoPadding. setDynamicKey powtarzamy przed każdą ramką, jak oryginał.
        dynKey?.let { native.setDynamicKey(it) }
        val bytes = native.bafangDecryNoPadding(raw, raw.size, BafangProtocol.KEY_DYNAMIC) ?: return
        // Odszyfrowany bufor może zawierać kilka ramek CAN sklejonych po sobie:
        // każda ma długość bajt[4] + 5, reszta to dopełnienie.
        var i = 0
        while (i + 5 <= bytes.size) {
            val dlc = bytes[i + 4].toInt() and 0xFF
            val len = dlc + 5
            if (len < 5 || i + len > bytes.size) break
            val frame = bytes.copyOfRange(i, i + len)
            listener.onFrame("RX", frame)
            if (BafangProtocol.parseFrame(telemetry, frame)) {
                main.post { listener.onTelemetry(telemetry) }
            }
            i += len
            // reszta bloku po ostatniej ramce to zera (padding) — przerwij.
            if (dlc == 0 && bytes[i - len].toInt() == 0) break
        }
    }
}

private fun ByteArray.toHex(): String = joinToString(" ") { "%02x".format(it) }
