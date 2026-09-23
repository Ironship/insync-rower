package pl.oleg.insync

import com.pairlink.lib.NativeHelper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Szyfrowanie w czystej Javie musi liczyć bit w bit to samo, co dawna
 * biblioteka natywna. Wektory odniesienia policzone standardowym AES-128-ECB
 * na prawdziwych danych z logu jazdy — jeśli któryś się rozjedzie, apka nie
 * dogada się z rowerem.
 */
class CryptoTest {

    private val n = NativeHelper.getInstance()
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun fixed_key_matches_reference_vector() {
        // AES-ECB kluczem stałym "bafangOTAcontrol" na bloku 00..0f
        val blk = ByteArray(16) { it.toByte() }
        val ct = n.bafangEncryNoPadding(blk, blk.size, NativeHelper.BAFANG_KEY_TYPE_FIXED)!!
        assertArrayEquals(hex("5d6c30b04f709a105fa28f371ae80880"), ct)
    }

    @Test fun fixed_key_decrypts_handshake_response() {
        // Zaszyfrowana kluczem stałym odpowiedź roweru z logu (kanał CONTROL).
        val respPlain = hex("0288776655d7c92e7fc5ec")               // to chcemy odzyskać
        val ct = n.bafangEncry(respPlain, respPlain.size, NativeHelper.BAFANG_KEY_TYPE_FIXED)!!
        val back = n.bafangDecry(ct, ct.size, NativeHelper.BAFANG_KEY_TYPE_FIXED)!!
        assertArrayEquals(respPlain, back)                          // PKCS w obie strony
        // i z tej odpowiedzi buduje się poprawny klucz dynamiczny sesji
        val key = BafangProtocol.buildDynamicKey(back, hex("436b6f0f"))!!
        assertArrayEquals(hex("4388d76b77c96f662e0f557f55aac5ec"), key)
    }

    @Test fun dynamic_key_decrypts_real_telemetry_frame() {
        n.setDynamicKey(hex("4388d76b77c96f662e0f557f55aac5ec"))
        val ct = hex("e4ea1954e3eb1eb173d1b8488c94c784")            // surowa ramka RX z logu
        val pt = n.bafangDecryNoPadding(ct, ct.size, NativeHelper.BAFANG_KEY_TYPE_DYNAMIC)!!
        assertArrayEquals(hex("02983206011513986d02089502000000"), pt)
        assertEquals(0x32, pt[2].toInt() and 0xFF)                  // cmd telemetrii
    }

    @Test fun padded_decrypt_of_nonpkcs_data_returns_null() {
        // Dane telemetrii są dopełniane zerami, nie PKCS — wariant z
        // dopełnieniem musi zwrócić null (jak dawna .so), stąd NoPadding na RX.
        n.setDynamicKey(hex("4388d76b77c96f662e0f557f55aac5ec"))
        val ct = hex("e4ea1954e3eb1eb173d1b8488c94c784")
        assertNull(n.bafangDecry(ct, ct.size, NativeHelper.BAFANG_KEY_TYPE_DYNAMIC))
    }

    @Test fun roundtrip_dynamic_nopadding() {
        n.setDynamicKey(hex("000102030405060708090a0b0c0d0e0f"))
        val msg = ByteArray(16) { (it * 7).toByte() }
        val ct = n.bafangEncryNoPadding(msg, msg.size, NativeHelper.BAFANG_KEY_TYPE_DYNAMIC)!!
        val back = n.bafangDecryNoPadding(ct, ct.size, NativeHelper.BAFANG_KEY_TYPE_DYNAMIC)!!
        assertArrayEquals(msg, back)
        assertTrue(ct.size == 16)
    }
}
