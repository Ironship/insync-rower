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
    private var ready = false
    private var dynKey: ByteArray? = null
    private var mtuDone = false

    private fun gattStatusName(s: Int) = when (s) {
        0 -> "OK"; 5 -> "INSUFFICIENT_AUTHENTICATION"; 8 -> "INSUFFICIENT_AUTHORIZATION"
        13 -> "INVALID_ATTRIBUTE_LENGTH"; 15 -> "INSUFFICIENT_ENCRYPTION"; 133 -> "GATT_ERROR"
        143 -> "CONNECTION_CONGESTED"; else -> "?"
    }

    fun connect(device: BluetoothDevice) {
        listener.onState(State.CONNECTING, device.address)
        gatt = device.connectGatt(
            context, false, callback, BluetoothDevice.TRANSPORT_LE,
            BluetoothDevice.PHY_LE_1M_MASK, main
        )
        main.postDelayed({
            if (!ready) {
                listener.onLog("Połączenie nie jest gotowe po 20 s — ponawiam")
                disconnect()
            }
        }, 20_000)
    }

    fun disconnect(notify: Boolean = true) {
        val old = gatt
        gatt = null
        main.removeCallbacksAndMessages(null)
        dynamicReady = false
        ready = false
        dynKey = null
        ops.clear()
        opInFlight = false
        old?.close()
        if (notify) listener.onState(State.DISCONNECTED, "zamknięto")
    }

    // --- komendy wysokiego poziomu -----------------------------------------

    /** Ustaw poziom wspomagania (indeks tablicy PAS), światła i tryb ECO(0)/SPORT(1). */
    fun setPasAndLight(pasLevelIndex: Int, headlightOn: Boolean, pasNum: Int = 5, sportEco: Int = 0) {
        if (!ready) {
            listener.onLog("Komenda pominięta — rower nie jest gotowy")
            return
        }
        val plain = BafangProtocol.buildSetPasAndLight(pasLevelIndex, headlightOn, pasNum, sportEco)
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
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt?.writeCharacteristic(
                    ch, value,
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                ) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                ch.value = value
                gatt?.writeCharacteristic(ch) == true
            }
            // Gdy stos odrzuci zapis od razu, callback nie przyjdzie — nie
            // wolno wtedy zostawić kolejki w stanie "w toku".
            if (!ok) {
                listener.onLog("zapis ${uuid.toString().take(8)} odrzucony przez stos BT")
                opDone()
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
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt?.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                gatt?.writeDescriptor(cccd) == true
            }
            if (!ok) {
                listener.onLog("włączenie powiadomień ${uuid.toString().take(8)} odrzucone przez stos BT")
                opDone()
            }
        }
    }

    // --- callback GATT ------------------------------------------------------

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                listener.onState(State.DISCOVERING)
                listener.onLog("połączono (status=$status), negocjuję MTU…")
                // Ramki telemetrii mają do 240 B — bez większego MTU przyszłyby
                // obcięte do 20 B. Oryginał też negocjuje MTU przed odkryciem usług.
                mtuDone = false
                main.post { g.requestMtu(247) }
                main.postDelayed({ if (!mtuDone) { mtuDone = true; listener.onLog("brak odpowiedzi MTU — odkrywam usługi mimo to"); g.discoverServices() } }, 2500)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                disconnect(notify = false)
                listener.onState(State.DISCONNECTED, "status=$status")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            val svc = g.getService(BafangProtocol.SERVICE)
            if (status != BluetoothGatt.GATT_SUCCESS || svc == null) {
                listener.onLog("Nie udało się odkryć usługi PairLink (status=$status)")
                disconnect(notify = false)
                listener.onState(State.DISCONNECTED, "brak usługi")
                return
            }
            listener.onState(State.HANDSHAKE)
            // Najpierw powiadomienia na obu kanałach, potem hello handshake.
            // UWAGA: sendControl sam kolejkuje zapis — nie wolno go opakować
            // w enqueue{}, bo zewnętrzna operacja nigdy by się nie skończyła
            // i kolejka GATT stanęłaby na zawsze (objaw: "uzgadniam szyfrowanie"
            // bez końca).
            enableNotify(BafangProtocol.CHAR_CAN_CONTROL)
            enableNotify(BafangProtocol.CHAR_CAN_RX)
            sendControl(BafangProtocol.handshakeHello())
            listener.onLog("hello wysłane, czekam na odpowiedź roweru…")
            main.postDelayed({
                if (!ready && gatt != null) {
                    listener.onLog("brak odpowiedzi na hello po 8 s — sprawdź, czy rower jest włączony i nie połączony z inną apką")
                    disconnect()
                }
            }, 8000)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g !== gatt) return
            if (mtuDone) return
            mtuDone = true
            listener.onLog("MTU=$mtu (status=$status), odkrywam usługi…")
            main.post { g.discoverServices() }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) listener.onLog("CCCD write status=$status (${gattStatusName(status)})")
            opDone()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) listener.onLog("write ${c.uuid.toString().take(8)} status=$status (${gattStatusName(status)})")
            opDone()
        }

        @Deprecated("kompatybilność < API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (g !== gatt) return
            @Suppress("DEPRECATION")
            handleNotify(c.uuid, c.value ?: return)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray
        ) {
            if (g !== gatt) return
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
                    sendControl(BafangProtocol.handshakeConfirm())
                } else {
                    listener.onLog("odpowiedź handshake nie pasuje: ${pt.toHex()}")
                }
            }
            9 -> { // READY
                if (!dynamicReady) {
                    listener.onLog("READY bez uzgodnionego klucza — zamykam połączenie")
                    disconnect()
                    return
                }
                ready = true
                listener.onState(State.READY)
                listener.onLog("rower gotowy")
                // Jak oryginał: zapytaj o tryb szyfrowania kanału (odp. 0x13 xx).
                sendControl(BafangProtocol.genCmd(0x12, null))
            }
            19 -> listener.onLog("kanał szyfrowania: tryb ${if (pt.size > 1) pt[1].toInt() else -1}")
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
