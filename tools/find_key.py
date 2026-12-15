#!/usr/bin/env python3
"""
Recovers the PairLink bridge's fixed AES-128 key and decrypts the log.

Method: the fixed key is somewhere in libnative-lib.so. The library is tiny
(17 KB), so instead of analysing ARM64 code we try EVERY 16-byte window of the
file as an AES-128-ECB key in turn and check whether the decrypted handshake
makes sense.

Signatures of correct decryption (from the PlBleService code):
  1. the first handshake command carries dyncRand1 = 44 33 11 11
     (PlBleService.dyncRand1, sent by gen_cmd_encry) - known plaintext,
  2. a CAN frame satisfies: decrypted[4] + 5 <= length  (byte 4 is DLC).

Usage:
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
    """Does the decrypted block look like a Bafang CAN frame?"""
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
    """Every 16-byte window of the file, deduplicated."""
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
            print(f"file not found: {p}", file=sys.stderr)
            return 1

    blob = so.read_bytes()

    # Collect handshake samples (CONTROL, both directions) - always the fixed key.
    tx_ctrl = frames_on(log, CONTROL_HANDLE, "TX", 8)
    rx_ctrl = frames_on(log, CONTROL_HANDLE, "RX", 8)
    print(f"CONTROL frames TX: {len(tx_ctrl)}, RX: {len(rx_ctrl)}")
    if tx_ctrl:
        print("first CONTROL TX (encrypted):")
        for f in tx_ctrl[:3]:
            print("   ", f.hex(" "))

    samples = [f for f in (tx_ctrl + rx_ctrl) if len(f) % 16 == 0 and len(f) >= 16]
    if not samples:
        print("No CONTROL frames with a length that is a multiple of 16 - nothing to try.",
              file=sys.stderr)
        return 1

    # --- Phase 1: known-plaintext 44 33 11 11 in any CONTROL frame ---------
    print("\n[1] searching for the key via known-plaintext 44 33 11 11 ...")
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
            print(f"  HIT @ .so offset 0x{off:04x}")
            print(f"    key   : {key.hex()}")
            print(f"    plain : {pt.hex(' ')}")
        best = hits[0][1]
        verify_and_dump(best, log)
        return 0

    # --- Phase 2: weaker signature - CAN structure across several frames --
    print("  no known-plaintext hit; trying the structural CAN signature ...")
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
        print(f"  best candidate @ 0x{off:04x} (CAN signature {best_score}/{len(samples)})")
        print(f"    key: {key.hex()}")
        verify_and_dump(key, log)
        return 0

    print("\nNo key found as 16 contiguous bytes in the .so.")
    print("The key is probably computed or kept as an expanded key schedule.")
    print("Next step: run the .so itself on the phone (ARM64) and call")
    print("bafangDecry through JNI.")
    return 2


def verify_and_dump(key: bytes, log: Path) -> None:
    """Decrypt fixed-key samples and show that sensible CAN frames come out."""
    print("\n[verification] decrypted CONTROL frames (fixed key):")
    for f in frames_on(log, CONTROL_HANDLE, "TX", 4) + frames_on(log, CONTROL_HANDLE, "RX", 4):
        if len(f) % 16:
            continue
        pt = aes_ecb_decrypt(key, f)
        dlc = pt[4] if len(pt) >= 5 else "?"
        print(f"   {f[:16].hex(' ')}  ->  {pt.hex(' ')}   (DLC={dlc})")


if __name__ == "__main__":
    sys.exit(main())
