#!/usr/bin/env python3
"""
Wyciaga z APK-a wszystkie UUID-y BLE i grupuje je w rodziny.

Producenci sprzetu notorycznie zaszywaja nazwe firmy wprost w bajtach UUID-a
- najczesciej w odwroconej kolejnosci, bo UUID idzie po eterze little-endian.
Dzieki temu z samej listy UUID-ow da sie odczytac, jakie systemy napedowe
aplikacja w ogole obsluguje, jeszcze zanim zajrzy sie do kodu.

Uzycie:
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
    """Ciag drukowalnych znakow ASCII, jesli jest wystarczajaco dlugi."""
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
        print(f"brak pliku: {apk}", file=sys.stderr)
        return 1

    found = collect(apk)
    vendor = sorted(u for u in found if not u.endswith(BT_BASE))
    adopted = sorted(u for u in found if u.endswith(BT_BASE))

    print(f"UUID-ow: {len(found)}   standardowych BT: {len(adopted)}   wlasnych: {len(vendor)}\n")

    # Rodzina = wszystko poza pierwszymi 4 bajtami; te koduja numer
    # uslugi/charakterystyki wewnatrz jednego protokolu.
    fam: dict[str, list[str]] = collections.defaultdict(list)
    for u in vendor:
        fam[u[9:]].append(u)

    rows = []
    for suffix, members in fam.items():
        tail = bytes.fromhex(suffix.replace("-", ""))
        whole = bytes.fromhex(members[0].replace("-", ""))
        cands = {
            "ogon":            printable(tail),
            "ogon-odwrotnie":  printable(tail[::-1]),
            "calosc-odwrotnie": printable(whole[::-1]),
            "calosc":          printable(whole),
        }
        mode, name = max(cands.items(), key=lambda kv: len(kv[1]))
        rows.append((len(members), suffix, name, mode, sorted(members)))

    rows.sort(key=lambda r: -r[0])

    print(f"{'szt':>4}  {'rodzina UUID (ogon)':<30} {'ukryta nazwa':<24} tryb")
    print("-" * 86)
    for cnt, suf, name, mode, _ in rows:
        print(f"{cnt:>4}  {suf:<30} {name:<24} {mode if name else ''}")

    print("\n\nRODZINY Z ROZPOZNANA NAZWA - pelne listy")
    print("=" * 86)
    for cnt, suf, name, mode, members in rows:
        if not name:
            continue
        print(f"\n{name}   ({cnt} UUID, ogon {suf})")
        for m in members[:40]:
            print(f"    {m}")
        if cnt > 40:
            print(f"    ... i {cnt - 40} wiecej")
    return 0


if __name__ == "__main__":
    sys.exit(main())
