#!/usr/bin/env python3
"""
Odzyskuje staly klucz AES-128 mostka PairLink i odszyfrowuje log.

Metoda: klucz staly jest gdzies w libnative-lib.so. Biblioteka jest malutka
(17 KB), wiec zamiast analizowac kod ARM64 probujemy PO KOLEI kazde
16-bajtowe okno pliku jako klucz AES-128-ECB i sprawdzamy, czy odszyfrowany
handshake ma sens.

Sygnatury poprawnego odszyfrowania (z kodu PlBleService):
  1. pierwsza komenda handshake niesie dyncRand1 = 44 33 11 11
     (PlBleService.dyncRand1, wysylane przez gen_cmd_encry) - known plaintext,
  2. ramka CAN spelnia: odszyfrowane[4] + 5 <= dlugosc  (bajt 4 to DLC).

Uzycie:
    python find_key.py ..\\so\\libnative-lib.so ..\\capture\\btsnoop_hci.log
"""

from __future__ import annotations

import sys
from pathlib import Path

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

sys.path.insert(0, str(Path(__file__).parent))
import snoop_decode as sd  # noqa: E402

CONTROL_HANDLE = 0x0017
RX_HANDLE = 0x0012
TX_HANDLE = 0x0010
KNOWN = bytes([0x44, 0x33, 0x11, 0x11])  # dyncRand1


def aes_ecb_decrypt(key: bytes, data: bytes) -> bytes:
    d = Cipher(algorithms.AES(key), modes.ECB()).decryptor()
    return d.update(data) + d.finalize()


def looks_like_can(pt: bytes) -> bool:
    """Czy odszyfrowany blok wyglada jak ramka CAN Bafang."""
    if len(pt) < 5:
        return False
    dlc = pt[4]
    return 0 <= dlc <= 8 and dlc + 5 <= len(pt)


def frames_on(log: Path, handle: int, direction: str, limit: int) -> list[bytes]:
    frames = sd.extract_att(log)
    out = []
    for f in frames:
        if f.handle == handle and f.direction == direction and f.opcode in sd.VALUE_CARRYING:
            out.append(f.value)
            if len(out) >= limit:
                break
    return out


def key_windows(blob: bytes):
    """Kazde 16-bajtowe okno pliku, z deduplikacja."""
    seen = set()
    for i in range(len(blob) - 16 + 1):
        k = blob[i:i + 16]
        if k not in seen:
            seen.add(k)
            yield i, k


def main() -> int:
    if len(sys.argv) < 3:
        print(__doc__)
        return 1
    so = Path(sys.argv[1])
    log = Path(sys.argv[2])
    for p in (so, log):
        if not p.exists():
            print(f"brak pliku: {p}", file=sys.stderr)
            return 1

    blob = so.read_bytes()

    # Zbierz probki handshake (CONTROL, oba kierunki) - zawsze staly klucz.
    tx_ctrl = frames_on(log, CONTROL_HANDLE, "TX", 8)
    rx_ctrl = frames_on(log, CONTROL_HANDLE, "RX", 8)
    print(f"ramek CONTROL TX: {len(tx_ctrl)}, RX: {len(rx_ctrl)}")
    if tx_ctrl:
        print("pierwsze CONTROL TX (zaszyfrowane):")
        for f in tx_ctrl[:3]:
            print("   ", f.hex(" "))

    samples = [f for f in (tx_ctrl + rx_ctrl) if len(f) % 16 == 0 and len(f) >= 16]
    if not samples:
        print("Brak ramek CONTROL o dlugosci wielokrotnej 16 - nie ma czego probowac.",
              file=sys.stderr)
        return 1

    # --- Faza 1: known-plaintext 44 33 11 11 w dowolnej ramce CONTROL ------
    print("\n[1] szukam klucza po known-plaintext 44 33 11 11 ...")
    hits = []
    for off, key in key_windows(blob):
        for s in samples:
            try:
                pt = aes_ecb_decrypt(key, s[:16])
            except Exception:
                break
            if KNOWN in pt:
                hits.append((off, key, pt))
                break
    if hits:
        for off, key, pt in hits[:5]:
            print(f"  TRAFIENIE @ .so offset 0x{off:04x}")
            print(f"    klucz : {key.hex()}")
            print(f"    plain : {pt.hex(' ')}")
        best = hits[0][1]
        verify_and_dump(best, log)
        return 0

    # --- Faza 2: slabsza sygnatura - struktura CAN na wielu ramkach --------
    print("  brak known-plaintext; probuje sygnatury strukturalnej CAN ...")
    best = None
    best_score = 0
    for off, key in key_windows(blob):
        score = 0
        for s in samples:
            try:
                pt = aes_ecb_decrypt(key, s[:16])
            except Exception:
                score = -1
                break
            if looks_like_can(pt):
                score += 1
        if score > best_score:
            best_score = score
            best = (off, key)
    if best and best_score >= max(2, len(samples) // 2):
        off, key = best
        print(f"  najlepszy kandydat @ 0x{off:04x} (sygnatura CAN {best_score}/{len(samples)})")
        print(f"    klucz: {key.hex()}")
        verify_and_dump(key, log)
        return 0

    print("\nNie znalazlem klucza jako ciaglych 16 bajtow w .so.")
    print("Klucz jest prawdopodobnie wyliczany albo trzymany jako rozszerzony")
    print("harmonogram (key schedule). Kolejny krok: uruchomic sama .so na")
    print("telefonie (ARM64) i wywolac bafangDecry przez JNI.")
    return 2


def verify_and_dump(key: bytes, log: Path) -> None:
    """Odszyfruj probki fixed-key i pokaz, ze wychodza sensowne ramki CAN."""
    print("\n[weryfikacja] odszyfrowane ramki CONTROL (staly klucz):")
    for f in frames_on(log, CONTROL_HANDLE, "TX", 4) + frames_on(log, CONTROL_HANDLE, "RX", 4):
        if len(f) % 16:
            continue
        pt = aes_ecb_decrypt(key, f)
        dlc = pt[4] if len(pt) >= 5 else "?"
        print(f"   {f[:16].hex(' ')}  ->  {pt.hex(' ')}   (DLC={dlc})")


if __name__ == "__main__":
    sys.exit(main())
