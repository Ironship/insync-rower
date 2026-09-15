package pl.oleg.insync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Testy czystej logiki protokołu — kodowanie komend, składanie klucza
 * dynamicznego, skalowanie telemetrii. Uruchamiane na JVM (bez Androida,
 * bez .so). Chronią przed pomyłkami w kolejności bajtów i offsetach; samą
 * zgodność ze sprzętem weryfikuje się na prawdziwym rowerze.
 */
class BafangProtocolTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun hello_carries_seed() {
        assertArrayEquals(bytes(0x01, 0x44, 0x33, 0x11, 0x11), BafangProtocol.handshakeHello())
    }

    @Test fun confirm_is_single_byte() {
        assertArrayEquals(bytes(0x08), BafangProtocol.handshakeConfirm())
    }

    @Test fun genCmd_without_payload() {
        assertArrayEquals(bytes(0x05), BafangProtocol.genCmd(0x05, null))
        assertArrayEquals(bytes(0x05), BafangProtocol.genCmd(0x05, ByteArray(0)))
    }

    @Test fun dynamicKey_interleaves_seed_and_response() {
        // resp: [02, A1 A2 A3 A4, B1 B2 B3 B4 B5 B6]
        val resp = bytes(0x02, 0xA1, 0xA2, 0xA3, 0xA4, 0xB1, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6)
        val key = BafangProtocol.buildDynamicKey(resp)!!
        val expected = bytes(
            0x44, 0xA1, 0xB1,
            0x33, 0xA2, 0xB2,
            0x11, 0xA3, 0xB3,
            0x11, 0xA4, 0xB4,
            0x55, 0xAA, 0xB5, 0xB6,
        )
        assertArrayEquals(expected, key)
    }

    @Test fun dynamicKey_uses_provided_seed() {
        val resp = bytes(0x02, 0xA1, 0xA2, 0xA3, 0xA4, 0xB1, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6)
        val seed = bytes(0x43, 0x6B, 0x6F, 0x0F)   // losowane per sesja, nie stałe
        val key = BafangProtocol.buildDynamicKey(resp, seed)!!
        val expected = bytes(
            0x43, 0xA1, 0xB1,
            0x6B, 0xA2, 0xB2,
            0x6F, 0xA3, 0xB3,
            0x0F, 0xA4, 0xB4,
            0x55, 0xAA, 0xB5, 0xB6,
        )
        assertArrayEquals(expected, key)
    }

    @Test fun dynamicKey_matches_real_session() {
        // Zweryfikowane na prawdziwym logu: hello seed 43 6b 6f 0f, odpowiedź
        // 02 88 77 66 55 d7 c9 2e 7f c5 ec dają klucz, który poprawnie
        // odszyfrowuje telemetrię (bateria 85%, napięcie ~40 V).
        val seed = bytes(0x43, 0x6B, 0x6F, 0x0F)
        val resp = bytes(0x02, 0x88, 0x77, 0x66, 0x55, 0xD7, 0xC9, 0x2E, 0x7F, 0xC5, 0xEC)
        val key = BafangProtocol.buildDynamicKey(resp, seed)!!
        assertArrayEquals(
            bytes(0x43, 0x88, 0xD7, 0x6B, 0x77, 0xC9, 0x6F, 0x66, 0x2E, 0x0F, 0x55, 0x7F, 0x55, 0xAA, 0xC5, 0xEC),
            key,
        )
    }

    @Test fun dynamicKey_rejects_bad_response() {
        assertNull(BafangProtocol.buildDynamicKey(bytes(0x09, 0x01, 0x02)))        // zły typ
        assertNull(BafangProtocol.buildDynamicKey(bytes(0x02, 0x01)))               // za krótkie
    }

    @Test fun setPasAndLight_matches_original_layout() {
        // pasNum=5, poziom index 3 -> PAS_NUM_5[3]=13 (0x0d), światło wł, ECO
        val cmd = BafangProtocol.buildSetPasAndLight(3, headlightOn = true, pasNum = 5)
        assertArrayEquals(
            bytes(0x13, 0x10, 0x6D, 0x00, 0x04, 0x05, 0x0D, 0x01, 0x00),
            cmd,
        )
    }

    @Test fun setPasAndLight_light_off_and_sport() {
        val cmd = BafangProtocol.buildSetPasAndLight(2, headlightOn = false, pasNum = 5, sportEco = 1)
        // pierwszy bajt danych: (1<<4)|5 = 0x15; PAS_NUM_5[2]=11=0x0b; światło 0
        assertArrayEquals(
            bytes(0x13, 0x10, 0x6D, 0x00, 0x04, 0x15, 0x0B, 0x00, 0x00),
            cmd,
        )
    }

    @Test fun setPasAndLight_clamps_index() {
        // indeks poza zakresem nie może wyjść poza tablicę
        val cmd = BafangProtocol.buildSetPasAndLight(99, headlightOn = true, pasNum = 5)
        val last = BafangProtocol.PAS_NUM_5.last() and 0xFF
        assertEquals(last, cmd[6].toInt() and 0xFF)
    }

    @Test fun parse_speed_current_voltage() {
        val t = Telemetry()
        // cmd=0x32 sub=0x01, DLC=8; speed 2500 (25.00), current 150 (1.50), volt 3600 (36.00)
        val frame = bytes(0x00, 0x00, 0x32, 0x01, 0x08, 0xC4, 0x09, 0x96, 0x00, 0x10, 0x0E, 0x00, 0x00)
        assertTrue(BafangProtocol.parseFrame(t, frame))
        assertEquals(25.0, t.speedKmh, 0.001)
        assertEquals(1.50, t.currentA, 0.001)
        assertEquals(36.0, t.voltageV, 0.001)
        assertTrue(t.hasLive)
    }

    @Test fun parse_battery_percent() {
        val t = Telemetry()
        val frame = bytes(0x00, 0x00, 0x32, 0x00, 0x08, 0x55, 0, 0, 0, 0, 0, 0, 0)
        assertTrue(BafangProtocol.parseFrame(t, frame))
        assertEquals(85, t.batteryPercent)   // 0x55 = 85
        assertTrue(t.hasBattery)
    }

    @Test fun parse_ignores_unknown_group() {
        val t = Telemetry()
        val frame = bytes(0x00, 0x00, 0x77, 0x77, 0x08, 1, 2, 3, 4, 5, 6, 7, 8)
        assertFalse(BafangProtocol.parseFrame(t, frame))
    }

    @Test fun parse_rejects_short_frame() {
        assertFalse(BafangProtocol.parseFrame(Telemetry(), bytes(0x00, 0x01, 0x02)))
    }

    @Test fun replay_csv_parser_reads_columns() {
        val csv = "index,timestamp,conn,direction,opcode,handle,uuid,len,hex\n" +
            "1,t,0x41,RX,NOTIFY,0x0012,49d5571d-76b1-11e9-8f9e-2a86e4085a59,4,a5 5a 01 02\n" +
            "2,t,0x41,TX,WRITE_CMD,0x0010,49d5571c-76b1-11e9-8f9e-2a86e4085a59,2,0807\n"
        val frames = LogReplay.parseCsv(csv)
        assertEquals(2, frames.size)
        assertTrue(frames[0].isRx)
        assertEquals("49d5571d-76b1-11e9-8f9e-2a86e4085a59", frames[0].uuid)
        assertArrayEquals(bytes(0xA5, 0x5A, 0x01, 0x02), frames[0].bytes)
        assertFalse(frames[1].isRx)
        assertArrayEquals(bytes(0x08, 0x07), frames[1].bytes)
    }

    @Test fun replay_csv_tolerates_blank_and_headerless() {
        assertTrue(LogReplay.parseCsv("").isEmpty())
        assertTrue(LogReplay.parseCsv("no,useful,columns\n1,2,3").isEmpty())
    }
}
