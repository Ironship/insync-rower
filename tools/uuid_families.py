#!/usr/bin/env python3
"""
Extracts every BLE UUID from an APK and groups them into families.

Hardware vendors notoriously embed the company name directly in UUID bytes -
usually reversed, because UUIDs travel over the air little-endian. That means
the UUID list alone reveals which drive systems the app supports, even before
looking at any code.

Usage:
    python uuid_families.py ..\\capture\\apk\\base.apk
"""

from __future__ import annotations

import collections
import re
import sys
import zipfile
from pathlib import Path

UUID_RE = re.compile(
    rb"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
)
BT_BASE = "-0000-1000-8000-00805f9b34fb"


def printable(bs: bytes, minlen: int = 4) -> str:
    """A run of printable ASCII characters, if long enough."""
    s = "".join(chr(b) if 32 <= b < 127 else "" for b in bs)
    return s if len(s) >= minlen else ""


def collect(apk: Path) -> set[str]:
    out: set[str] = set()
    with zipfile.ZipFile(apk) as z:
        for name in z.namelist():
            if name.endswith(".dex"):
                for m in UUID_RE.findall(z.read(name)):
                    out.add(m.decode("ascii").lower())
    return out


def main() -> int:
    if len(sys.argv) < 2:
        print(__doc__)
        return 1
    apk = Path(sys.argv[1])
    if not apk.exists():
        print(f"file not found: {apk}", file=sys.stderr)
        return 1

    found = collect(apk)
    vendor = sorted(u for u in found if not u.endswith(BT_BASE))
    adopted = sorted(u for u in found if u.endswith(BT_BASE))

    print(f"UUIDs: {len(found)}   standard Bluetooth: {len(adopted)}   vendor: {len(vendor)}\n")

    # Family = everything after the first 4 bytes; those encode the
    # service/characteristic number within one protocol.
    fam: dict[str, list[str]] = collections.defaultdict(list)
    for u in vendor:
        fam[u[9:]].append(u)

    rows = []
    for suffix, members in fam.items():
        tail = bytes.fromhex(suffix.replace("-", ""))
        whole = bytes.fromhex(members[0].replace("-", ""))
        cands = {
            "tail":         printable(tail),
            "tail-reversed": printable(tail[::-1]),
            "whole-reversed": printable(whole[::-1]),
            "whole":        printable(whole),
        }
        mode, name = max(cands.items(), key=lambda kv: len(kv[1]))
        rows.append((len(members), suffix, name, mode, sorted(members)))

    rows.sort(key=lambda r: -r[0])

    print(f"{'n':>4}  {'UUID family (tail)':<30} {'hidden name':<24} mode")
    print("-" * 86)
    for cnt, suf, name, mode, _ in rows:
        print(f"{cnt:>4}  {suf:<30} {name:<24} {mode if name else ''}")

    print("\n\nFAMILIES WITH A RECOGNISED NAME - full lists")
    print("=" * 86)
    for cnt, suf, name, mode, members in rows:
        if not name:
            continue
        print(f"\n{name}   ({cnt} UUIDs, tail {suf})")
        for m in members[:40]:
            print(f"    {m}")
        if cnt > 40:
            print(f"    ... and {cnt - 40} more")
    return 0


if __name__ == "__main__":
    sys.exit(main())
