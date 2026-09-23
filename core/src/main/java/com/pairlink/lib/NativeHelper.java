package com.pairlink.lib;

/**
 * Cienki most JNI do libnative-lib.so — oryginalnej biblioteki szyfrującej
 * mostka PairLink, dostarczonej z aplikacją INSYNC Bike.
 *
 * Nazwa pakietu i klasy MUSZĄ pozostać dokładnie takie: biblioteka natywna
 * eksportuje symbole postaci Java_com_pairlink_lib_NativeHelper_bafangDecry,
 * które JNI wiąże po pełnej nazwie klasy. Zmiana pakietu zerwałaby wiązanie.
 *
 * Biblioteka realizuje AES-128-ECB z dwoma kluczami:
 *   typ 1 (FIXED)   — klucz stały zaszyty w .so, kanał CONTROL i przed handshake
 *   typ 0 (DYNAMIC) — klucz ustawiany setDynamicKey(), kanały danych po handshake
 */
public class NativeHelper {
    public static final int BAFANG_KEY_TYPE_DYNAMIC = 0;
    public static final int BAFANG_KEY_TYPE_FIXED = 1;

    private static final NativeHelper instance;

    static {
        System.loadLibrary("native-lib");
        instance = new NativeHelper();
    }

    public static NativeHelper getInstance() {
        return instance;
    }

    /** Odszyfruj z dopełnieniem (zwraca pełne bloki). */
    public native byte[] bafangDecry(byte[] data, int len, int keyType);

    /** Odszyfruj bez zdejmowania dopełnienia. */
    public native byte[] bafangDecryNoPadding(byte[] data, int len, int keyType);

    /** Zaszyfruj z dopełnieniem do wielokrotności 16 bajtów. */
    public native byte[] bafangEncry(byte[] data, int len, int keyType);

    /** Zaszyfruj bez dopełnienia. */
    public native byte[] bafangEncryNoPadding(byte[] data, int len, int keyType);

    /** Ustaw 16-bajtowy klucz dynamiczny (używany przy keyType == 0). */
    public native void setDynamicKey(byte[] key);
}
