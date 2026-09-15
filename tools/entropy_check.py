#!/usr/bin/env python3
"""
Rozstrzyga, czy ladunek ramek jest szyfrowany, i jesli tak - w jakim trybie.

Trzy pomiary, kazdy odpowiada na inne pytanie:

  entropia      czy dane w ogole wygladaja losowo (szyfr ~8.00 bitow/bajt,
                zwykly protokol binarny zwykle 3-6)
  chi-kwadrat   czy rozklad bajtow jest rowny; entropia bywa myląca przy
                malej probce, chi-kwadrat lapie subtelniejsze odchylenia
  powtorzenia   czy te same 16-bajtowe bloki wystepuja wielokrotnie; to
                odroznia ECB (powtarza) od CBC/CTR (nie powtarza)

Punkt odniesienia: ten sam pomiar na danych z os.urandom, zeby bylo widac,
jak wyglada gorna granica.

Uzycie:
    python entropy_check.py ..\\capture\\btsnoop_hci.log
"""

from __future__ import annotations

import collections
import math
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import snoop_decode as sd  # noqa: E402

BLOCK = 16


def entropy(data: bytes) -> float:
    if not data:
        return 0.0
    counts = collections.Counter(data)
    n = len(data)
    return -sum((c / n) * math.log2(c / n) for c in counts.values())


def chi_square(data: bytes) -> float:
    """Chi-kwadrat wzgledem rozkladu rownomiernego (255 stopni swobody).

    Dla danych losowych oczekujemy ~255. Wartosci rzedu tysiecy oznaczaja
    wyrazna strukture.
    """
    if not data:
        return 0.0
    counts = collections.Counter(data)
    expected = len(data) / 256
    return sum((counts.get(b, 0) - expected) ** 2 / expected for b in range(256))


def block_stats(payloads: list[bytes]) -> tuple[int, int, int]:
    """(blokow razem, blokow unikalnych, najwieksza liczba powtorzen)."""
    blocks = collections.Counter()
    for p in payloads:
        for i in range(0, len(p) - BLOCK + 1, BLOCK):
            blocks[p[i:i + BLOCK]] += 1
    if not blocks:
        return 0, 0, 0
    return sum(blocks.values()), len(blocks), max(blocks.values())


def analyse(label: str, payloads: list[bytes]) -> None:
    data = b"".join(payloads)
    if not data:
        print(f"\n{label}: brak danych")
        return
    total, uniq, top = block_stats(payloads)
    h = entropy(data)
    x2 = chi_square(data)

    print(f"\n{label}")
    print(f"  ramek                  : {len(payloads)}")
    print(f"  bajtow                 : {len(data):,}")
    print(f"  entropia               : {h:.4f} bitow/bajt   (max 8.0)")
    print(f"  chi-kwadrat            : {x2:,.0f}            (losowe ~255)")
    print(f"  blokow 16B             : {total:,}")
    print(f"  blokow unikalnych      : {uniq:,}  ({100*uniq/total:.2f}%)")
    print(f"  najczestszy blok       : {top}x")
    if len(data) % BLOCK == 0:
        print("  dlugosc               : wielokrotnosc 16 - zgodne ze szyfrem blokowym")


def main() -> int:
    if len(sys.argv) < 2:
        print(__doc__)
        return 1
    log = Path(sys.argv[1])
    if not log.exists():
        print(f"brak pliku: {log}", file=sys.stderr)
        return 1

    frames = sd.extract_att(log)
    by_conn = sd.group_by_connection(frames)

    for conn, cframes in by_conn.items():
        streams = sd.collect_streams(cframes)
        for (handle, direction), st in sorted(streams.items()):
            if len(st.frames) < 50:
                continue
            arrow = "telefon -> rower" if direction == "TX" else "rower -> telefon"
            analyse(
                f"conn 0x{conn:04x}  handle 0x{handle:04x}  {arrow}",
                [f.value for f in st.frames],
            )

    # Punkt odniesienia - jak wyglada naprawde losowy strumien tej samej wielkosci
    print("\n" + "-" * 60)
    ref = [os.urandom(16) for _ in range(5000)]
    analyse("ODNIESIENIE: os.urandom (czysty szum)", ref)

    # I drugie odniesienie - typowy jawny protokol binarny
    print("\n" + "-" * 60)
    plain = []
    for i in range(5000):
        speed = 300 + (i % 400)
        plain.append(bytes([0xA5, 0x5A, i % 256, speed & 0xFF, speed >> 8,
                            90 - i // 500, 0x00, 0x00,
                            0, 0, 0, 0, 0, 0, 0, 0]))
    analyse("ODNIESIENIE: typowy jawny protokol binarny", plain)
    return 0


if __name__ == "__main__":
    sys.exit(main())
