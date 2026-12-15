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
 * Manages a single BLE connection to the bike: service discovery, enabling
 * notifications, the encryption handshake and CAN frame exchange.
 *
 * GATT operations must be serialized — Android allows only one at a time.
 * That is why every write/read and notification enable goes through a simple
 * [ops] queue, and the next one starts only from the previous one's callback.
 */
@SuppressLint("MissingPermission")
class BikeConnection(
    private val context: Context,
    private val listener: Listener,
) {

    interface Listener {
        fun onState(state: State, detail: String? = null)
        fun onTelemetry(t: Telemetry)
        /** Every decrypted frame — for diagnostics and calibration. */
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

    // Encryption channel negotiated in the handshake. Before the handshake,
    // data is not decrypted; afterwards the data channels use the dynamic key.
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
                listener.onLog("Connection not ready after 20 s — retrying")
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
        if (notify) listener.onState(State.DISCONNECTED, "closed")
    }

    // --- High-level commands -----------------------------------------------

    /** Set the assist level (PAS table index), headlight and ECO(0)/SPORT(1) mode. */
    fun setPasAndLight(pasLevelIndex: Int, headlightOn: Boolean, pasNum: Int = 5, sportEco: Int = 0) {
        if (!ready) {
            listener.onLog("Command skipped — bike is not ready")
            return
        }
        val plain = BafangProtocol.buildSetPasAndLight(pasLevelIndex, headlightOn, pasNum, sportEco)
        sendOnData(plain)
        listener.onFrame("TX", plain)
    }

    // --- GATT operation queue ----------------------------------------------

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

    // --- Encryption + sending ----------------------------------------------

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
                listener.onLog("missing characteristic $uuid")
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
            // If the stack rejects the write immediately, no callback arrives —
            // the queue must not stay stuck in the "in flight" state.
            if (!ok) {
                listener.onLog("write ${uuid.toString().take(8)} rejected by BT stack")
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
                listener.onLog("missing CCCD for $uuid")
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
                listener.onLog("enable notifications ${uuid.toString().take(8)} rejected by BT stack")
                opDone()
            }
        }
    }

    // --- GATT callbacks -----------------------------------------------------

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                listener.onState(State.DISCOVERING)
                listener.onLog("connected (status=$status), negotiating MTU…")
                // Telemetry frames are up to 240 B — without a larger MTU they
                // would be truncated to 20 B. The original app negotiates MTU
                // before service discovery too.
                mtuDone = false
                main.post { g.requestMtu(247) }
                main.postDelayed({ if (!mtuDone) { mtuDone = true; listener.onLog("no MTU response — discovering services anyway"); g.discoverServices() } }, 2500)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                disconnect(notify = false)
                listener.onState(State.DISCONNECTED, "status=$status")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            val svc = g.getService(BafangProtocol.SERVICE)
            if (status != BluetoothGatt.GATT_SUCCESS || svc == null) {
                listener.onLog("Failed to discover the PairLink service (status=$status)")
                disconnect(notify = false)
                listener.onState(State.DISCONNECTED, "service missing")
                return
            }
            listener.onState(State.HANDSHAKE)
            // Enable notifications on both channels first, then send hello.
            // NOTE: sendControl enqueues the write itself — do not wrap it in
            // enqueue{}, or the outer operation would never finish and the GATT
            // queue would stall forever (symptom: "negotiating encryption"
            // without end).
            enableNotify(BafangProtocol.CHAR_CAN_CONTROL)
            enableNotify(BafangProtocol.CHAR_CAN_RX)
            sendControl(BafangProtocol.handshakeHello())
            listener.onLog("hello sent, waiting for the bike's response…")
            main.postDelayed({
                if (!ready && gatt != null) {
                    listener.onLog("no hello response after 8 s — check that the bike is on and not connected to another app")
                    disconnect()
                }
            }, 8000)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g !== gatt) return
            if (mtuDone) return
            mtuDone = true
            listener.onLog("MTU=$mtu (status=$status), discovering services…")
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

        @Deprecated("compatibility < API 33")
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

    // --- Incoming frame handling -------------------------------------------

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
            2 -> { // the bike sent randomness -> build the dynamic key
                // Seed = the one we sent in hello (DYNC_RAND1).
                val key = BafangProtocol.buildDynamicKey(pt, BafangProtocol.DYNC_RAND1)
                if (key != null) {
                    native.setDynamicKey(key)
                    dynKey = key
                    dynamicReady = true
                    listener.onLog("dynamic key set")
                    sendControl(BafangProtocol.handshakeConfirm())
                } else {
                    listener.onLog("handshake response mismatch: ${pt.toHex()}")
                }
            }
            9 -> { // READY
                if (!dynamicReady) {
                    listener.onLog("READY without an agreed key — closing the connection")
                    disconnect()
                    return
                }
                ready = true
                listener.onState(State.READY)
                listener.onLog("bike ready")
                // Like the original: query the channel encryption mode (reply 0x13 xx).
                sendControl(BafangProtocol.genCmd(0x12, null))
            }
            19 -> listener.onLog("encryption channel: mode ${if (pt.size > 1) pt[1].toInt() else -1}")
        }
    }

    private fun handleData(raw: ByteArray) {
        if (!dynamicReady || raw.size % 16 != 0) return
        // Data is a stream of CAN frames zero-padded to the block size (not PKCS),
        // hence NoPadding. Like the original, setDynamicKey is repeated before
        // every frame.
        dynKey?.let { native.setDynamicKey(it) }
        val bytes = native.bafangDecryNoPadding(raw, raw.size, BafangProtocol.KEY_DYNAMIC) ?: return
        // The decrypted buffer may contain several CAN frames glued together:
        // each has length byte[4] + 5, and the rest is padding.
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
            // The rest of the block after the last frame is zeros (padding) — stop.
            if (dlc == 0 && bytes[i - len].toInt() == 0) break
        }
    }
}

private fun ByteArray.toHex(): String = joinToString(" ") { "%02x".format(it) }
