package com.pairlink.lib;

import java.nio.charset.StandardCharsets;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * Bafang/PairLink transport encryption — a pure Java implementation with no
 * native library.
 *
 * This class used to be a JNI bridge to libnative-lib.so (arm64). The library
 * performed plain AES-128-ECB with two keys; its fixed key was assembled in
 * code from the ASCII string "bafangOTAcontrol". Reproducing that lets us
 * compute the same result with standard javax.crypto AES — so the app also
 * runs on 32-bit Wear OS (Pixel Watch 3), where the 64-bit .so could not be
 * loaded, is smaller, and does not depend on a third-party binary.
 *
 * It preserves the exact contract of the former native methods:
 *   keyType 1 = fixed key, 0 = dynamic key (setDynamicKey);
 *   padded variants = PKCS#7 (bad padding on decrypt -> null);
 *   NoPadding variants = zero padding to a multiple of 16.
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
            // NoPadding + encryption: zero-pad to a full 16-byte block.
            if (transform.endsWith("NoPadding") && mode == Cipher.ENCRYPT_MODE && in.length % 16 != 0) {
                byte[] t = new byte[in.length + (16 - in.length % 16)];
                System.arraycopy(in, 0, t, 0, in.length);
                in = t;
            }
            Cipher c = Cipher.getInstance(transform);
            c.init(mode, new SecretKeySpec(keyFor(keyType), "AES"));
            return c.doFinal(in);
        } catch (Exception e) {
            // Bad padding, wrong length, etc. — like the old .so, return null.
            return null;
        }
    }
}
