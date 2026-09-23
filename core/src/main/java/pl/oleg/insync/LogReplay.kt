package pl.oleg.insync

import com.pairlink.lib.NativeHelper

/** Jedna ramka wartości z zapisanego logu (wyeksportowanego do CSV). */
data class LogFrame(val uuid: String, val isRx: Boolean, val bytes: ByteArray)

/** Wynik odtworzenia sesji z logu — używany do weryfikacji protokołu. */
class ReplayReport {
    var controlFrames = 0
    var handshakeResponseSeen = false
    var dynamicKeySet = false
    var dynamicKeyHex: String = ""
    var rxFrames = 0
    var canFramesParsed = 0
    var telemetryFrames = 0
    var maxSpeed = 0.0
    var minBattery = 101
    var maxBattery = -1
    var minVoltage = Double.MAX_VALUE
    var maxVoltage = 0.0
    val samples = ArrayList<String>()
    val diag = ArrayList<String>()

    fun summary(): String = buildString {
        appendLine("ramki CONTROL:            $controlFrames")
        appendLine("odpowiedź handshake:      ${if (handshakeResponseSeen) "TAK" else "nie"}")
        appendLine("klucz dynamiczny:         ${if (dynamicKeySet) "ustawiony" else "NIE"}")
        if (dynamicKeySet) appendLine("  = $dynamicKeyHex")
        appendLine("ramki RX (surowe):        $rxFrames")
        appendLine("ramki CAN po deszyfr.:    $canFramesParsed")
        appendLine("rozpoznana telemetria:    $telemetryFrames")
        if (maxSpeed > 0) appendLine("maks. prędkość:           %.1f km/h".format(maxSpeed))
        if (maxBattery >= 0) appendLine("bateria:                  $minBattery–$maxBattery %")
        if (maxVoltage > 0) appendLine("napięcie:                 %.1f–%.1f V".format(minVoltage, maxVoltage))
        appendLine()
        appendLine("--- próbki odszyfrowanych ramek CAN ---")
        samples.take(12).forEach { appendLine(it) }
        if (diag.isNotEmpty()) {
            appendLine()
            appendLine("--- diagnostyka RX ---")
            diag.forEach { appendLine(it) }
        }
    }
}

/**
 * Odtwarza sesję z listy ramek dokładnie tak, jak robiłoby to połączenie na
 * żywo: CONTROL rozszyfrowuje kluczem stałym i buduje z odpowiedzi klucz
 * dynamiczny, kanał RX rozszyfrowuje kluczem dynamicznym i parsuje jako CAN.
 *
 * Jeśli to przejdzie na prawdziwym logu, mamy dowód, że biblioteka .so,
 * handshake i parser są poprawne — bez wsiadania na rower.
 */
object LogReplay {

    fun run(frames: List<LogFrame>, native: NativeHelper = NativeHelper.getInstance()): ReplayReport {
        val r = ReplayReport()
        val t = Telemetry()
        var dynamicReady = false
        var dynKey: ByteArray? = null
        var seed: ByteArray = BafangProtocol.DYNC_RAND1

        for (f in frames) {
            when {
                f.uuid.equals(BafangProtocol.CHAR_CAN_CONTROL.toString(), true) -> {
                    if (f.bytes.size % 16 != 0) continue
                    r.controlFrames++
                    val pt = native.bafangDecry(f.bytes, f.bytes.size, BafangProtocol.KEY_FIXED) ?: continue
                    if (r.diag.size < 20) r.diag.add("CTRL ${if (f.isRx) "RX" else "TX"} dec: ${pt.hex()}")
                    // Hello (cmd 0x01) niesie ziarno klucza — przechwyć je.
                    if (!f.isRx && pt.size >= 5 && pt[0].toInt() == 1) {
                        seed = pt.copyOfRange(1, 5)
                    }
                    if (f.isRx && pt.isNotEmpty() && pt[0].toInt() == 2) {
                        r.handshakeResponseSeen = true
                        val key = BafangProtocol.buildDynamicKey(pt, seed)
                        if (key != null) {
                            native.setDynamicKey(key)
                            dynKey = key
                            dynamicReady = true
                            r.dynamicKeySet = true
                            r.dynamicKeyHex = key.joinToString(" ") { "%02x".format(it) }
                        }
                    }
                }
                f.isRx && f.uuid.equals(BafangProtocol.CHAR_CAN_RX.toString(), true) -> {
                    r.rxFrames++
                    if (!dynamicReady || f.bytes.size % 16 != 0) continue
                    // Oryginał wywołuje setDynamicKey przed KAŻDYM decrypt — powtarzamy to.
                    // Dane to strumień ramek CAN dopełniony zerami (nie PKCS) → NoPadding.
                    dynKey?.let { native.setDynamicKey(it) }
                    val bytes = native.bafangDecryNoPadding(f.bytes, f.bytes.size, BafangProtocol.KEY_DYNAMIC) ?: continue
                    var i = 0
                    while (i + 5 <= bytes.size) {
                        val dlc = bytes[i + 4].toInt() and 0xFF
                        val len = dlc + 5
                        if (dlc > 8 || i + len > bytes.size) break
                        val frame = bytes.copyOfRange(i, i + len)
                        r.canFramesParsed++
                        if (BafangProtocol.parseFrame(t, frame)) {
                            r.telemetryFrames++
                            if (t.hasLive) {
                                if (t.speedKmh > r.maxSpeed) r.maxSpeed = t.speedKmh
                                if (t.voltageV in 1.0..120.0) {
                                    r.minVoltage = minOf(r.minVoltage, t.voltageV)
                                    r.maxVoltage = maxOf(r.maxVoltage, t.voltageV)
                                }
                            }
                            if (t.hasBattery && t.batteryPercent in 0..100) {
                                r.minBattery = minOf(r.minBattery, t.batteryPercent)
                                r.maxBattery = maxOf(r.maxBattery, t.batteryPercent)
                            }
                            if (r.samples.size < 12) {
                                r.samples.add(frame.joinToString(" ") { "%02x".format(it) })
                            }
                        }
                        i += len
                        if (i < bytes.size && bytes.copyOfRange(i, bytes.size).all { it.toInt() == 0 }) break
                    }
                }
            }
        }
        return r
    }

    /** Wczytaj ramki z CSV wyeksportowanego przez tools/snoop_decode.py --csv. */
    fun parseCsv(text: String): List<LogFrame> {
        val out = ArrayList<LogFrame>()
        val lines = text.lineSequence().iterator()
        if (!lines.hasNext()) return out
        val header = lines.next().split(",")
        val iDir = header.indexOf("direction")
        val iUuid = header.indexOf("uuid")
        val iHex = header.indexOf("hex")
        if (iDir < 0 || iUuid < 0 || iHex < 0) return out
        for (line in lines) {
            if (line.isBlank()) continue
            val cols = line.split(",")
            if (cols.size <= maxOf(iDir, iUuid, iHex)) continue
            val hex = cols[iHex].trim()
            if (hex.isEmpty()) continue
            out.add(LogFrame(cols[iUuid].trim(), cols[iDir].trim() == "RX", hex.hexToBytes()))
        }
        return out
    }
}

private fun ByteArray.hex(): String = joinToString(" ") { "%02x".format(it) }

private fun String.hexToBytes(): ByteArray {
    val clean = filter { !it.isWhitespace() }
    return ByteArray(clean.length / 2) {
        clean.substring(it * 2, it * 2 + 2).toInt(16).toByte()
    }
}
