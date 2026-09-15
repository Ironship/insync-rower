package pl.oleg.insync

import java.util.UUID

/**
 * Protokół Bafang CAN tunelowany przez BLE (mostek PairLink).
 *
 * Ten plik zawiera wyłącznie czystą logikę: budowanie ramek, składanie klucza
 * dynamicznego, parsowanie telemetrii i budowanie komend sterujących. Nie ma
 * tu Androida ani wywołań natywnych, dzięki czemu całość jest testowalna na
 * zwykłej JVM. Warstwa BLE i szyfrowanie (NativeHelper) żyją osobno.
 *
 * Wszystkie stałe i skalowania pochodzą z dekompilacji com.pairlink.lib.
 * Szczegóły i numery linii: docs/PROTOKOL.md.
 */
object BafangProtocol {

    // --- UUID usługi i charakterystyk (com.pairlink.lib.PlBleService) -------
    val SERVICE: UUID = UUID.fromString("49d554a6-76b1-11e9-8f9e-2a86e4085a59")
    val CHAR_CAN_TX: UUID = UUID.fromString("49d5571c-76b1-11e9-8f9e-2a86e4085a59") // telefon -> rower
    val CHAR_CAN_RX: UUID = UUID.fromString("49d5571d-76b1-11e9-8f9e-2a86e4085a59") // rower -> telefon
    val CHAR_CAN_FW: UUID = UUID.fromString("49d55ce4-76b1-11e9-8f9e-2a86e4085a59") // OTA
    val CHAR_CAN_CONTROL: UUID = UUID.fromString("49d55e56-76b1-11e9-8f9e-2a86e4085a59")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // --- stałe protokołu ---------------------------------------------------
    const val AN: Byte = 0x13                 // nagłówek komendy aplikacji (aN = 19)
    const val CAN_SET_NAME: Byte = 0x10       // = 16, kod komendy zapisu ustawień
    const val CAN_RAND1: Byte = 0x01
    const val KEY_FIXED = 1
    const val KEY_DYNAMIC = 0

    /** Ziarno handshake: PlBleService.dyncRand1 = {68, 51, 17, 17}. */
    val DYNC_RAND1 = byteArrayOf(0x44, 0x33, 0x11, 0x11)

    /**
     * Tablice mapujące indeks poziomu wspomagania na wartość wysyłaną do
     * kontrolera. Indeks 0 = WALK, 1 = wyłączone, dalej kolejne poziomy.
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

    // --- handshake ---------------------------------------------------------

    /** Krok 1: pierwsza komenda handshake, wysyłana na kanał CONTROL. */
    fun handshakeHello(): ByteArray = genCmd(CAN_RAND1, DYNC_RAND1)

    /** Krok 3: potwierdzenie po zbudowaniu klucza dynamicznego. */
    fun handshakeConfirm(): ByteArray = genCmd(0x08, null)

    /**
     * gen_cmd_encry: [cmd, dane...]. Jeden bajt komendy, potem opcjonalny
     * ładunek. Szyfrowanie dokłada warstwa transportu.
     */
    fun genCmd(cmd: Byte, payload: ByteArray?): ByteArray {
        if (payload == null || payload.isEmpty()) return byteArrayOf(cmd)
        val out = ByteArray(payload.size + 1)
        out[0] = cmd
        System.arraycopy(payload, 0, out, 1, payload.size)
        return out
    }

    /**
     * Zbuduj 16-bajtowy klucz dynamiczny z ziarna wysłanego w hello oraz
     * odpowiedzi roweru na handshake. Przeplot z PlBleService (linie
     * 4560-4575):
     *
     *   for i in 0..3:
     *     key[3i]   = seed[i]        // 4 bajty wysłane w komendzie hello
     *     key[3i+1] = resp[1+i]
     *     key[3i+2] = resp[5+i]
     *   key[12..15] = 0x55, 0xAA, resp[9], resp[10]
     *
     * UWAGA: ziarno (dyncRand1) jest losowane per sesja i wysyłane w hello —
     * NIE jest stałą. Klucz musi używać dokładnie tych bajtów, które poszły
     * w hello. Na żywo wysyłamy [DYNC_RAND1] i tu też je podajemy; przy
     * odtwarzaniu cudzego logu trzeba podać ziarno przechwycone z jego hello.
     *
     * @return 16-bajtowy klucz albo null, gdy odpowiedź nie pasuje.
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

    // --- komendy sterujące -------------------------------------------------

    /**
     * Komenda ustawiająca jednocześnie poziom wspomagania i światła
     * (PlBleService access$1400 / linia 2694). Wysyłana na kanał danych (TX).
     *
     * @param pasLevelIndex indeks w tablicy pasTable(pasNum): 0 = WALK,
     *        1 = wyłączone, 2.. kolejne poziomy wspomagania.
     * @param headlightOn  światło włączone (true) / wyłączone (false).
     * @param pasNum       liczba poziomów wspomagania roweru (zwykle 5).
     * @param sportEco     0 = ECO, 1 = SPORT (górne 4 bity pierwszego bajtu).
     * @param clsSingleMile bajt "cls single mile" — przekazywany bez zmian.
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

    // --- parsowanie telemetrii ---------------------------------------------

    /**
     * Zaktualizuj [t] jedną odszyfrowaną ramką CAN.
     *
     * Ramka: [node, b1, cmd, sub, dlc, d0..d7]. Interesują nas ramki
     * telemetrii od kontrolera: cmd (bajt 2) i sub (bajt 3) razem tworzą
     * identyfikator grupy pól. Dane zaczynają się od bajtu 5.
     *
     * @return true, jeśli ramka była rozpoznaną telemetrią.
     */
    fun parseFrame(t: Telemetry, frame: ByteArray): Boolean {
        if (frame.size < 6) return false
        val cmd = frame[2].toInt() and 0xFF
        val sub = frame[3].toInt() and 0xFF
        val group = (cmd shl 8) or sub
        fun d(i: Int): Int = if (5 + i < frame.size) frame[5 + i].toInt() and 0xFF else 0
        fun le16(i: Int): Int = d(i) or (d(i + 1) shl 8)

        when (group) {
            0x3201 -> { // prędkość / prąd / napięcie / temperatury
                t.speedKmh = le16(0) * 0.01
                t.currentA = le16(2) * 0.01
                t.voltageV = le16(4) * 0.01
                t.hasLive = true
            }
            0x3200 -> { // bateria % / trip / kadencja / zasięg
                t.batteryPercent = d(0)
                t.hasBattery = true
            }
            0x3206 -> { // poziom wspomagania (surowa wartość kontrolera)
                t.pasRaw = d(0)
            }
            0x3202 -> { // boost / walking
                t.boost = d(0)
            }
            else -> return false
        }
        return true
    }
}

/** Bieżący stan telemetrii roweru — pola wypełniane w miarę napływu ramek. */
class Telemetry {
    var speedKmh: Double = 0.0
    var currentA: Double = 0.0
    var voltageV: Double = 0.0
    var batteryPercent: Int = 0
    var pasRaw: Int = 0
    var boost: Int = 0
    var hasLive: Boolean = false
    var hasBattery: Boolean = false
}
