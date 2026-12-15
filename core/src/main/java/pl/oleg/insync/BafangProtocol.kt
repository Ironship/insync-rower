package pl.oleg.insync

import java.util.UUID

/**
 * Bafang CAN protocol tunneled over BLE (PairLink bridge).
 *
 * This file contains pure logic only: frame building, dynamic key assembly,
 * telemetry parsing and control command building. There is no Android code or
 * native call here, so everything can be tested on a plain JVM. The BLE layer
 * and encryption (NativeHelper) live separately.
 *
 * All constants and scalings come from the decompiled com.pairlink.lib.
 * Details and line numbers: docs/PROTOCOL.md.
 */
object BafangProtocol {

    // --- Service and characteristic UUIDs (com.pairlink.lib.PlBleService) ---
    val SERVICE: UUID = UUID.fromString("49d554a6-76b1-11e9-8f9e-2a86e4085a59")
    val CHAR_CAN_TX: UUID = UUID.fromString("49d5571c-76b1-11e9-8f9e-2a86e4085a59") // phone -> bike
    val CHAR_CAN_RX: UUID = UUID.fromString("49d5571d-76b1-11e9-8f9e-2a86e4085a59") // bike -> phone
    val CHAR_CAN_FW: UUID = UUID.fromString("49d55ce4-76b1-11e9-8f9e-2a86e4085a59") // OTA
    val CHAR_CAN_CONTROL: UUID = UUID.fromString("49d55e56-76b1-11e9-8f9e-2a86e4085a59")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // --- Protocol constants ------------------------------------------------
    const val AN: Byte = 0x13                 // app command header (aN = 19)
    const val CAN_SET_NAME: Byte = 0x10       // = 16, settings write command code
    const val CAN_RAND1: Byte = 0x01
    const val KEY_FIXED = 1
    const val KEY_DYNAMIC = 0

    /** Handshake seed from PlBleService.dyncRand1 = {68, 51, 17, 17}. */
    val DYNC_RAND1 = byteArrayOf(0x44, 0x33, 0x11, 0x11)

    /**
     * Tables mapping the assist level index to the value sent to the
     * controller. Index 0 = WALK, 1 = off, then the successive assist levels.
     * PlBleService.PAS_NUM_3/4/5/9.
     */
    val PAS_NUM_3 = intArrayOf(6, 0, 12, 2, 3)
    val PAS_NUM_4 = intArrayOf(6, 0, 1, 12, 21, 3)
    val PAS_NUM_5 = intArrayOf(6, 0, 11, 13, 21, 23, 3)
    val PAS_NUM_9 = intArrayOf(6, 0, 1, 11, 12, 13, 2, 21, 22, 23, 3)

    fun pasTable(pasNum: Int): IntArray = when (pasNum) {
        3 -> PAS_NUM_3
        4 -> PAS_NUM_4
        9 -> PAS_NUM_9
        else -> PAS_NUM_5
    }

    // --- Handshake ---------------------------------------------------------

    /** Step 1: first handshake command, sent on the CONTROL channel. */
    fun handshakeHello(): ByteArray = genCmd(CAN_RAND1, DYNC_RAND1)

    /** Step 3: confirmation after building the dynamic key. */
    fun handshakeConfirm(): ByteArray = genCmd(0x08, null)

    /**
     * gen_cmd_encry: [cmd, data...]. One command byte, then an optional
     * payload. Encryption is added by the transport layer.
     */
    fun genCmd(cmd: Byte, payload: ByteArray?): ByteArray {
        if (payload == null || payload.isEmpty()) return byteArrayOf(cmd)
        val out = ByteArray(payload.size + 1)
        out[0] = cmd
        System.arraycopy(payload, 0, out, 1, payload.size)
        return out
    }

    /**
     * Build the 16-byte dynamic key from the seed sent in hello and the bike's
     * handshake response. Interleaving from PlBleService (lines 4560-4575):
     *
     *   for i in 0..3:
     *     key[3i]   = seed[i]        // 4 bytes sent in the hello command
     *     key[3i+1] = resp[1+i]
     *     key[3i+2] = resp[5+i]
     *   key[12..15] = 0x55, 0xAA, resp[9], resp[10]
     *
     * NOTE: the seed (dyncRand1) is randomized per session and sent in hello;
     * it is NOT a fixed constant. The key must use exactly the bytes that were
     * sent in hello. On a live connection we send [DYNC_RAND1] and pass the same
     * bytes here; when replaying a captured log, pass the seed captured from
     * that log's hello command.
     *
     * @return 16-byte key, or null when the response does not match.
     */
    fun buildDynamicKey(resp: ByteArray, seed: ByteArray = DYNC_RAND1): ByteArray? {
        if (resp.size < 11 || resp[0].toInt() != 2 || seed.size < 4) return null
        val key = ByteArray(16)
        for (i in 0 until 4) {
            key[i * 3] = seed[i]
            key[i * 3 + 1] = resp[1 + i]
            key[i * 3 + 2] = resp[5 + i]
        }
        key[12] = 0x55
        key[13] = 0xAA.toByte()
        key[14] = resp[9]
        key[15] = resp[10]
        return key
    }

    // --- Control commands --------------------------------------------------

    /**
     * Command that sets the assist level and headlight together
     * (PlBleService access$1400 / line 2694). Sent on the data channel (TX).
     *
     * @param pasLevelIndex index in the pasTable(pasNum) array: 0 = WALK,
     *        1 = off, 2.. successive assist levels.
     * @param headlightOn  headlight on (true) / off (false).
     * @param pasNum       number of assist levels on the bike (usually 5).
     * @param sportEco     0 = ECO, 1 = SPORT (high nibble of the first byte).
     * @param clsSingleMile "cls single mile" byte — passed through unchanged.
     */
    fun buildSetPasAndLight(
        pasLevelIndex: Int,
        headlightOn: Boolean,
        pasNum: Int = 5,
        sportEco: Int = 0,
        clsSingleMile: Int = 0,
    ): ByteArray {
        val table = pasTable(pasNum)
        val idx = pasLevelIndex.coerceIn(0, table.size - 1)
        return byteArrayOf(
            AN,
            CAN_SET_NAME,
            0x6D,               // sub = 109
            0x00,
            0x04,               // DLC = 4
            ((sportEco shl 4) or pasNum).toByte(),
            table[idx].toByte(),
            (if (headlightOn) 1 else 0).toByte(),
            clsSingleMile.toByte(),
        )
    }

    // --- Telemetry parsing -------------------------------------------------

    /**
     * Update [t] from one decrypted CAN frame.
     *
     * Frame: [node, b1, cmd, sub, dlc, d0..d7]. We are interested in telemetry
     * frames from the controller: cmd (byte 2) and sub (byte 3) together form
     * the field group id. Data starts at byte 5.
     *
     * @return true if the frame was recognized telemetry.
     */
    fun parseFrame(t: Telemetry, frame: ByteArray): Boolean {
        if (frame.size < 6) return false
        val cmd = frame[2].toInt() and 0xFF
        val sub = frame[3].toInt() and 0xFF
        val group = (cmd shl 8) or sub
        fun d(i: Int): Int = if (5 + i < frame.size) frame[5 + i].toInt() and 0xFF else 0
        fun le16(i: Int): Int = d(i) or (d(i + 1) shl 8)

        when (group) {
            0x3201 -> { // speed / current / voltage / temperatures
                t.speedKmh = le16(0) * 0.01
                t.currentA = le16(2) * 0.01
                t.voltageV = le16(4) * 0.01
                t.hasLive = true
            }
            0x3200 -> { // battery % / trip / cadence / range (PlBleService 1020, 1683, 1691)
                t.batteryPercent = d(0)
                t.tripKm = le16(1) * 0.01        // numArr[6]|numArr[7]<<8
                t.cadenceRpm = d(3)              // numArr[8]
                // 0xFFFF = the controller has no estimate yet (e.g. stopped
                // right after power-on) — live it showed up as "655 km".
                val rawRange = le16(6)           // numArr[11]|numArr[12]<<8
                t.rangeValid = rawRange != 0xFFFF
                t.rangeKm = if (t.rangeValid) rawRange * 0.01 else 0.0
                t.hasBattery = true
            }
            0x3206 -> { // assist level (raw controller value)
                t.pasRaw = d(0)
            }
            0x320c -> {
                val count = d(0)
                if (count !in listOf(3, 4, 5, 9)) return false
                t.pasNum = count
            }
            0x3202 -> { // boost / walking
                t.boost = d(0)
            }
            // --- BMS (battery node); offsets from PlBleService 1330-1350, 1723-1770 ---
            0x3400 -> { // full/remaining capacity, %, SOH
                if (frame.size < 12) return false
                t.bmsFullMah = le16(0)
                t.bmsRemainMah = le16(2)
                t.bmsRelPercent = d(4)
                t.bmsAbsPercent = d(5)
                t.bmsSoh = d(6)
                t.hasBms = true
            }
            0x3401 -> { // signed current, voltage, temperature (offset -40)
                if (frame.size < 10) return false
                t.bmsCurrentA = le16(0).toShort() * 0.01
                t.bmsVoltageV = le16(2) * 0.01
                t.bmsTempC = d(4) - 40
            }
            0x6400 -> { // series / parallel cells, design capacity
                if (frame.size < 9) return false
                t.bmsSeries = d(0)
                t.bmsParallel = d(1)
                t.bmsDesignMah = le16(2)
            }
            0x6401 -> { // cycle counter, charging intervals (h)
                if (frame.size < 11) return false
                t.bmsCycles = le16(0)
            }
            else -> return false
        }
        return true
    }
}

/** Current bike telemetry state — fields filled in as frames arrive. */
class Telemetry {
    var speedKmh: Double = 0.0
    var currentA: Double = 0.0
    var voltageV: Double = 0.0
    var batteryPercent: Int = 0
    var rangeKm: Double = 0.0      // estimated range from the controller
    var rangeValid: Boolean = false // false when the controller sent 0xFFFF (no estimate)
    var tripKm: Double = 0.0       // current trip distance
    var cadenceRpm: Int = 0
    var pasRaw: Int = -1
    var pasNum: Int = 5
    val pasIndex: Int get() = BafangProtocol.pasTable(pasNum).indexOf(pasRaw)
    var boost: Int = 0
    var hasLive: Boolean = false
    var hasBattery: Boolean = false

    // BMS
    var bmsFullMah: Int = 0        // learned (full) capacity — decreases with age
    var bmsRemainMah: Int = 0
    var bmsRelPercent: Int = 0
    var bmsAbsPercent: Int = 0
    var bmsSoh: Int = 0            // battery health in %
    var bmsCurrentA: Double = 0.0
    var bmsVoltageV: Double = 0.0
    var bmsTempC: Int = 0
    var bmsSeries: Int = 0         // series cells (10 -> 36 V pack)
    var bmsParallel: Int = 0
    var bmsDesignMah: Int = 0      // design capacity
    var bmsCycles: Int = 0
    var hasBms: Boolean = false

    /** Prefer BMS remaining/full capacity; controller percentage is only a fallback. */
    val stateOfChargePercent: Int
        get() = when {
            hasBms && bmsFullMah > 0 && bmsRemainMah in 0..bmsFullMah ->
                (bmsRemainMah * 100 + bmsFullMah / 2) / bmsFullMah
            hasBms && bmsRelPercent in 0..100 -> bmsRelPercent
            else -> batteryPercent
        }

    /** Nominal pack voltage: 3.6 V per series cell (36 V for 10S). */
    val nominalV: Double get() = if (bmsSeries > 0) bmsSeries * 3.6 else 36.0

    /** Remaining energy in Wh, from remaining BMS capacity and nominal voltage. */
    val remainWh: Double get() = bmsRemainMah / 1000.0 * nominalV
}
