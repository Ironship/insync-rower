#!/usr/bin/env python3
"""
Decides whether frame payloads are encrypted and, if so, in which mode.

Three measurements, each answering a different question:

  entropy      does the data look random at all (cipher ~8.00 bits/byte,
               ordinary binary protocol usually 3-6)
  chi-square   is the byte distribution uniform; entropy can be misleading on
               small samples, chi-square catches subtler deviations
  repeats      do the same 16-byte blocks occur many times; this tells
               ECB (repeats) from CBC/CTR (does not repeat)

Reference point: the same measurement on os.urandom data, to show the upper
bound.

Usage:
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
    """Chi-square against a uniform distribution (255 degrees of freedom).

    For random data we expect ~255. Values in the thousands indicate
    clear structure.
    """
    if not data:
        return 0.0
    counts = collections.Counter(data)
    expected = len(data) / 256
    return sum((counts.get(b, 0) - expected) ** 2 / expected for b in range(256))


def block_stats(payloads: list[bytes]) -> tuple[int, int, int]:
    """(total blocks, unique blocks, highest repeat count)."""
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
        print(f"\n{label}: no data")
        return
    total, uniq, top = block_stats(payloads)
    h = entropy(data)
    x2 = chi_square(data)

    print(f"\n{label}")
    print(f"  frames                 : {len(payloads)}")
    print(f"  bytes                  : {len(data):,}")
    print(f"  entropy                : {h:.4f} bits/byte   (max 8.0)")
    print(f"  chi-square             : {x2:,.0f}            (random ~255)")
    print(f"  16-byte blocks         : {total:,}")
    print(f"  unique blocks          : {uniq:,}  ({100*uniq/total:.2f}%)")
    print(f"  most frequent block    : {top}x")
    if len(data) % BLOCK == 0:
        print("  length                 : multiple of 16 - consistent with a block cipher")


def main() -> int:
    if len(sys.argv) < 2:
        print(__doc__)
        return 1
    log = Path(sys.argv[1])
    if not log.exists():
        print(f"file not found: {log}", file=sys.stderr)
        return 1

    frames = sd.extract_att(log)
    by_conn = sd.group_by_connection(frames)

    for conn, cframes in by_conn.items():
        streams = sd.collect_streams(cframes)
        for (handle, direction), st in sorted(streams.items()):
            if len(st.frames) < 50:
                continue
            arrow = "phone -> bike" if direction == "TX" else "bike -> phone"
            analyse(
                f"conn 0x{conn:04x}  handle 0x{handle:04x}  {arrow}",
                [f.value for f in st.frames],
            )

    # Reference point - what a truly random stream of the same size looks like
    print("\n" + "-" * 60)
    ref = [os.urandom(16) for _ in range(5000)]
    analyse("REFERENCE: os.urandom (pure noise)", ref)

    # Second reference - a typical plaintext binary protocol
    print("\n" + "-" * 60)
    plain = []
    for i in range(5000):
        speed = 300 + (i % 400)
        plain.append(bytes([0xA5, 0x5A, i % 256, speed & 0xFF, speed >> 8,
                            90 - i // 500, 0x00, 0x00,
                            0, 0, 0, 0, 0, 0, 0, 0]))
    analyse("REFERENCE: typical plaintext binary protocol", plain)
    return 0


if __name__ == "__main__":
    sys.exit(main())
