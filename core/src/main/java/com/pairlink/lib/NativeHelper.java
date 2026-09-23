package com.pairlink.lib;

import java.nio.charset.StandardCharsets;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * Szyfrowanie transportu Bafang/PairLink — czysta implementacja w Javie,
 * bez biblioteki natywnej.
 *
 * Dawniej ta klasa była mostem JNI do libnative-lib.so (arm64). Biblioteka
 * robiła zwykłe AES-128-ECB z dwoma kluczami; jej klucz stały składał się w
 * kodzie do ciągu ASCII "bafangOTAcontrol". Odtworzenie tego pozwala liczyć
 * to samo standardowym AES z javax.crypto — dzięki czemu apka działa też na
 * 32-bitowym Wear OS (Pixel Watch 3), gdzie 64-bitowej .so nie dało się wgrać,
 * jest mniejsza i nie zależy od cudzego pliku binarnego.
 *
 * Zachowuje dokładnie kontrakt dawnych metod natywnych:
 *   keyType 1 = klucz stały, 0 = klucz dynamiczny (setDynamicKey);
 *   warianty z dopełnieniem = PKCS#7 (zły padding przy deszyfracji → null);
 *   warianty NoPadding = dopełnienie zerami do wielokrotności 16.
 */
public class NativeHelper {
    public static final int BAFANG_KEY_TYPE_DYNAMIC = 0;
    public static final int BAFANG_KEY_TYPE_FIXED = 1;

    private static final byte[] FIXED_KEY =
            "bafangOTAcontrol".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] dynamicKey = new byte[16];

    private static final NativeHelper instance = new NativeHelper();

    public static NativeHelper getInstance() {
        return instance;
    }

    public void setDynamicKey(byte[] key) {
        if (key != null && key.length >= 16) {
            System.arraycopy(key, 0, dynamicKey, 0, 16);
        }
    }

    public byte[] bafangEncry(byte[] data, int len, int keyType) {
        return run(Cipher.ENCRYPT_MODE, "AES/ECB/PKCS5Padding", data, len, keyType);
    }

    public byte[] bafangDecry(byte[] data, int len, int keyType) {
        return run(Cipher.DECRYPT_MODE, "AES/ECB/PKCS5Padding", data, len, keyType);
    }

    public byte[] bafangEncryNoPadding(byte[] data, int len, int keyType) {
        return run(Cipher.ENCRYPT_MODE, "AES/ECB/NoPadding", data, len, keyType);
    }

    public byte[] bafangDecryNoPadding(byte[] data, int len, int keyType) {
        return run(Cipher.DECRYPT_MODE, "AES/ECB/NoPadding", data, len, keyType);
    }

    private static byte[] keyFor(int keyType) {
        return keyType == BAFANG_KEY_TYPE_FIXED ? FIXED_KEY : dynamicKey;
    }

    private static byte[] run(int mode, String transform, byte[] data, int len, int keyType) {
        try {
            byte[] in = data;
            if (len != data.length) {
                in = new byte[len];
                System.arraycopy(data, 0, in, 0, len);
            }
            // NoPadding + szyfrowanie: dopełnij zerami do pełnego bloku 16 B.
            if (transform.endsWith("NoPadding") && mode == Cipher.ENCRYPT_MODE && in.length % 16 != 0) {
                byte[] t = new byte[in.length + (16 - in.length % 16)];
                System.arraycopy(in, 0, t, 0, in.length);
                in = t;
            }
            Cipher c = Cipher.getInstance(transform);
            c.init(mode, new SecretKeySpec(keyFor(keyType), "AES"));
            return c.doFinal(in);
        } catch (Exception e) {
            // Zły padding, zła długość itd. — jak dawna .so, zwracamy null.
            return null;
        }
    }
}
