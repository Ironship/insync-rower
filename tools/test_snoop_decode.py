#!/usr/bin/env python3
"""
Build a synthetic btsnoop capture with a known protocol inside it, then check
that snoop_decode recovers exactly what was encoded.

The capture deliberately contains the awkward cases that a naive parser gets
wrong: a 128-bit vendor UUID, an L2CAP PDU split across two ACL fragments,
and a notification stream whose byte offsets have distinct personalities
(constant header, wrapping counter, wide-range measurement).

Run:  python test_snoop_decode.py
"""

from __future__ import annotations

import struct
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).parent
sys.path.insert(0, str(HERE))

import snoop_decode as sd  # noqa: E402

EPOCH_OFFSET_US = sd.EPOCH_OFFSET_US

# Deliberately above 0xFF: an ACL handle is 12 bits, and a parser that masks
# it with 0xFF would still pass on a small value while corrupting real logs.
CONN = 0x0241
# A second device on the phone at the same time - a watch, say. It reuses the
# same low attribute handles, which is exactly what must not blend together.
CONN_OTHER = 0x0135

def uuid_le(canonical: str) -> bytes:
    """Canonical UUID string -> the little-endian bytes that go over the air."""
    return bytes.fromhex(canonical.replace("-", ""))[::-1]


# Nordic UART Service: a genuinely 128-bit vendor UUID (it does not collapse
# to a short form), and by far the most common transport in the cheap BLE
# modules that e-bike controllers are built on.
VENDOR_SVC = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
VENDOR_NOTIFY_UUID = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"
VENDOR_WRITE_UUID = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
VENDOR_SVC_RAW = uuid_le(VENDOR_SVC)
NOTIFY_HANDLE = 0x0012
WRITE_HANDLE = 0x0015
SVC_START, SVC_END = 0x0010, 0x0020


class Capture:
    def __init__(self) -> None:
        self.records: list[bytes] = []
        self.t = 1_700_000_000_000_000  # arbitrary unix microseconds

    def _record(self, payload: bytes, sent: bool, is_acl: bool = True) -> None:
        flags = 0 if sent else 1
        if not is_acl:
            flags |= 2
        ts = self.t + EPOCH_OFFSET_US
        self.t += 100_000
        hdr = struct.pack(">IIIIq", len(payload), len(payload), flags, 0, ts)
        self.records.append(hdr + payload)

    def att(self, pdu: bytes, sent: bool, conn: int = CONN) -> None:
        """One ATT PDU in a single ACL packet."""
        l2 = struct.pack("<HH", len(pdu), sd.L2CAP_CID_ATT) + pdu
        acl = struct.pack("<HH", conn | (0x02 << 12), len(l2)) + l2
        self._record(b"\x02" + acl, sent)

    def frag_start(self, pdu: bytes, sent: bool, split_at: int, conn: int = CONN) -> bytes:
        """Emit the first fragment of an ATT PDU; return the remainder."""
        l2 = struct.pack("<HH", len(pdu), sd.L2CAP_CID_ATT) + pdu
        first, rest = l2[:split_at], l2[split_at:]
        acl = struct.pack("<HH", conn | (0x02 << 12), len(first)) + first
        self._record(b"\x02" + acl, sent)
        return rest

    def frag_end(self, rest: bytes, sent: bool, conn: int = CONN) -> None:
        """Emit the continuing fragment that completes a PDU."""
        acl = struct.pack("<HH", conn | (0x01 << 12), len(rest)) + rest
        self._record(b"\x02" + acl, sent)

    def att_fragmented(self, pdu: bytes, sent: bool, split_at: int, conn: int = CONN) -> None:
        self.frag_end(self.frag_start(pdu, sent, split_at, conn), sent, conn)

    def adv_report(self, addr: str, ad: bytes, rssi: int = -55) -> None:
        """One LE Advertising Report, as the controller delivers it."""
        addr_bytes = bytes.fromhex(addr.replace(":", ""))[::-1]
        params = (
            bytes([0x01])           # num_reports
            + bytes([0x00])         # event_type: ADV_IND
            + bytes([0x00])         # address type: public
            + addr_bytes
            + bytes([len(ad)])
            + ad
            + struct.pack("b", rssi)
        )
        body = bytes([0x3E, 1 + len(params), 0x02]) + params
        self._record(b"\x04" + body, sent=False, is_acl=False)


    def write(self, path: Path) -> None:
        hdr = b"btsnoop\x00" + struct.pack(">II", 1, sd.DATALINK_HCI_UART_H4)
        path.write_bytes(hdr + b"".join(self.records))


def ad(*parts: tuple[int, bytes]) -> bytes:
    """Assemble advertising data from (type, value) pairs."""
    out = b""
    for t, v in parts:
        out += bytes([1 + len(v), t]) + v
    return out


def ad_name(s: str) -> tuple[int, bytes]:
    return (0x09, s.encode())


def ad_uuid16(*shorts: int) -> tuple[int, bytes]:
    return (0x03, b"".join(struct.pack("<H", s) for s in shorts))


def ad_uuid128(canonical: str) -> tuple[int, bytes]:
    return (0x07, uuid_le(canonical))


def ad_mfr(hexstr: str) -> tuple[int, bytes]:
    return (0xFF, bytes.fromhex(hexstr))


def build_capture(path: Path) -> list[bytes]:
    cap = Capture()

    # --- service discovery -------------------------------------------------
    cap.att(struct.pack("<BHHH", 0x10, 0x0001, 0xFFFF, 0x2800), sent=True)
    entry = struct.pack("<HH", SVC_START, SVC_END) + VENDOR_SVC_RAW
    cap.att(bytes([0x11, len(entry)]) + entry, sent=False)

    # --- characteristic discovery -----------------------------------------
    cap.att(struct.pack("<BHHH", 0x08, SVC_START, SVC_END, 0x2803), sent=True)
    c1 = struct.pack("<HBH", 0x0011, 0x10, NOTIFY_HANDLE) + uuid_le(VENDOR_NOTIFY_UUID)
    c2 = struct.pack("<HBH", 0x0014, 0x04, WRITE_HANDLE) + uuid_le(VENDOR_WRITE_UUID)
    cap.att(bytes([0x09, len(c1)]) + c1 + c2, sent=False)

    # --- the phone enables notifications ----------------------------------
    cap.att(struct.pack("<BHH", 0x12, 0x0013, 0x0001), sent=True)

    # --- a stream of telemetry notifications -------------------------------
    # layout: A5 5A <counter> <speed_lo> <speed_hi> <battery> 00 <xor>
    expected_payloads = []
    for i in range(40):
        counter = i % 256
        speed = 400 + i * 37          # spans a wide range across two bytes
        battery = 98 - (i // 10)      # steps down slowly
        body = bytes([0xA5, 0x5A, counter, speed & 0xFF, (speed >> 8) & 0xFF, battery, 0x00])
        xor = 0
        for b in body:
            xor ^= b
        payload = body + bytes([xor])
        expected_payloads.append(payload)
        cap.att(struct.pack("<BH", 0x1B, NOTIFY_HANDLE) + payload, sent=False)

    # --- a fragmented notification, interrupted by the other device --------
    # The watch's own fragmented PDU lands between the bike's two fragments.
    # If reassembly keyed the buffer on anything but the full 12-bit ACL
    # handle, these two would splice into each other and both come out wrong.
    frag_body = bytes([0xA5, 0x5A, 0xFF, 0x11, 0x22, 0x55, 0x00])
    xor = 0
    for b in frag_body:
        xor ^= b
    frag_payload = frag_body + bytes([xor])
    expected_payloads.append(frag_payload)

    rest_bike = cap.frag_start(
        struct.pack("<BH", 0x1B, NOTIFY_HANDLE) + frag_payload, sent=False, split_at=7
    )
    other_payload = bytes([0xDE, 0xAD, 0xBE, 0xEF, 0x01, 0x02, 0x03, 0x04])
    rest_other = cap.frag_start(
        struct.pack("<BH", 0x1B, NOTIFY_HANDLE) + other_payload,
        sent=False, split_at=6, conn=CONN_OTHER,
    )
    cap.frag_end(rest_bike, sent=False)
    cap.frag_end(rest_other, sent=False, conn=CONN_OTHER)

    # --- more plain traffic from the other device on the SAME handle -------
    for i in range(5):
        cap.att(
            struct.pack("<BH", 0x1B, NOTIFY_HANDLE) + bytes([0xDE, 0xAD, i, 0x00]),
            sent=False, conn=CONN_OTHER,
        )

    # --- the phone writes an assist-level command --------------------------
    cap.att(struct.pack("<BH", 0x52, WRITE_HANDLE) + bytes([0xA5, 0x01, 0x03, 0xA7]), sent=True)
    cap.att(struct.pack("<BH", 0x52, WRITE_HANDLE) + bytes([0xA5, 0x01, 0x04, 0xA0]), sent=True)

    # --- rozgloszenia: cztery urzadzenia, trzy rozpoznawalne ---------------
    # TranzX: rozpoznawany po nazwie E-BIKE plus standardowej usludze 180a
    cap.adv_report("aa:bb:cc:00:00:01", ad(ad_name("E-BIKE"), ad_uuid16(0x180A, 0x180F)))
    # GPST BlueBox TranzX: znacznik 000080.. plus UUID z kodem producenta a9
    cap.adv_report("aa:bb:cc:00:00:02", ad(
        ad_name("INSYNC 1234"),
        # siodmy znak celowo != '0', zeby test odroznial prefiks
        # "000080" od przypadkowo weszszego "0000800"
        ad_uuid128("000080fa-0000-1000-8000-00805f9b34fb"),
        ad_uuid128("0000a901-0000-1000-8000-00805f9b34fb"),
    ))
    # Continental AC01: nazwa CEBS plus dane producenta 01ac
    cap.adv_report("aa:bb:cc:00:00:03", ad(ad_name("CEBS"), ad_mfr("ffff01ac")))
    # zwykly zegarek - nic nie powinien wykryc
    cap.adv_report("aa:bb:cc:00:00:04", ad(ad_name("Watch"), ad_uuid16(0x180D)))

    cap.write(path)
    return expected_payloads


def main() -> int:
    failures: list[str] = []

    def check(label: str, cond: bool, detail: str = "") -> None:
        if cond:
            print(f"  PASS  {label}")
        else:
            print(f"  FAIL  {label}  {detail}")
            failures.append(label)

    with tempfile.TemporaryDirectory() as td:
        log = Path(td) / "btsnoop_hci.log"
        expected = build_capture(log)

        frames = sd.extract_att(log)
        by_conn = sd.group_by_connection(frames)
        bike = by_conn.get(CONN, [])
        other = by_conn.get(CONN_OTHER, [])
        chars, handle_uuid, services = sd.build_gatt_map(bike)
        streams = sd.collect_streams(bike)
        other_streams = sd.collect_streams(other)

        print("parsing")
        check("capture parses into ATT frames", len(frames) > 0, f"got {len(frames)}")

        print("\nconnection separation")
        check(
            "both connections are seen, and only those two",
            set(by_conn) == {CONN, CONN_OTHER},
            f"got {[hex(c) for c in by_conn]}",
        )
        check(
            "a 12-bit ACL handle survives parsing",
            CONN in by_conn and CONN > 0xFF,
            f"0x{CONN:04x} missing - handle mask is too narrow",
        )
        check(
            "the other device's frames do not leak into the bike's stream",
            # the watch sends 5 plain notifications + 1 fragmented = 6
            all(f.conn == CONN for f in bike) and len(other) == 6,
            f"bike={len(bike)} other={len(other)}",
        )
        check(
            "the same handle on two devices stays separate",
            (NOTIFY_HANDLE, "RX") in streams
            and (NOTIFY_HANDLE, "RX") in other_streams
            and len(other_streams[(NOTIFY_HANDLE, "RX")].frames) == 6,
            f"other stream has "
            f"{len(other_streams[(NOTIFY_HANDLE, 'RX')].frames) if (NOTIFY_HANDLE, 'RX') in other_streams else 0}",
        )
        check(
            "the bike is ranked as the most likely bike",
            max(
                by_conn,
                key=lambda c: sd.score_connection(*sd.build_gatt_map(by_conn[c]), sd.collect_streams(by_conn[c])),
            ) == CONN,
            "heuristic picked the wrong connection",
        )

        print("\ngatt discovery")
        check(
            "vendor service recovered with correct handle range",
            services == [(SVC_START, SVC_END, VENDOR_SVC)],
            f"got {services}",
        )
        check(
            "notify characteristic found with its own uuid",
            NOTIFY_HANDLE in chars
            and chars[NOTIFY_HANDLE].props == 0x10
            and chars[NOTIFY_HANDLE].uuid == VENDOR_NOTIFY_UUID,
            f"got {chars.get(NOTIFY_HANDLE)}",
        )
        check(
            "write characteristic found with its own uuid",
            WRITE_HANDLE in chars
            and chars[WRITE_HANDLE].props == 0x04
            and chars[WRITE_HANDLE].uuid == VENDOR_WRITE_UUID,
            f"got {chars.get(WRITE_HANDLE)}",
        )
        check(
            "characteristics attach to their parent service",
            chars[NOTIFY_HANDLE].service_uuid == VENDOR_SVC,
            f"got {chars[NOTIFY_HANDLE].service_uuid}",
        )
        check(
            "properties render as names",
            sd.props_to_str(0x10) == "NOTIFY" and sd.props_to_str(0x04) == "WRITE_NO_RSP",
            sd.props_to_str(0x10),
        )
        check(
            "adopted uuid collapses to its short form",
            sd.shorten_uuid("0000180f-0000-1000-8000-00805f9b34fb") == "180f",
            sd.shorten_uuid("0000180f-0000-1000-8000-00805f9b34fb"),
        )
        check(
            "vendor uuid does NOT collapse",
            sd.shorten_uuid(VENDOR_SVC) == VENDOR_SVC,
            sd.shorten_uuid(VENDOR_SVC),
        )
        check(
            "vendor uuid is labelled vendor-specific",
            sd.describe_uuid(VENDOR_SVC) == f"{VENDOR_SVC} <vendor-specific>",
            sd.describe_uuid(VENDOR_SVC),
        )
        check(
            "adopted uuid is labelled by name",
            sd.describe_uuid("0000180f-0000-1000-8000-00805f9b34fb") == "180f (Battery Service)",
            sd.describe_uuid("0000180f-0000-1000-8000-00805f9b34fb"),
        )

        print("\ntraffic split")
        rx = streams.get((NOTIFY_HANDLE, "RX"))
        tx = streams.get((WRITE_HANDLE, "TX"))
        check("notifications land on the RX stream", rx is not None and len(rx.frames) == 41,
              f"got {len(rx.frames) if rx else None}")
        check("writes land on the TX stream", tx is not None and len(tx.frames) == 2,
              f"got {len(tx.frames) if tx else None}")
        check(
            "every notification payload is byte-exact",
            rx is not None and [f.value for f in rx.frames] == expected,
            "payload mismatch",
        )

        print("\nl2cap reassembly")
        # The fragmented frame is the last notification. If reassembly were
        # broken it would be missing, truncated, or spliced with the watch's
        # fragment that arrived between its two halves.
        check(
            "fragmented pdu reassembled to full length",
            rx is not None and len(rx.frames[-1].value) == 8,
            f"got {len(rx.frames[-1].value) if rx else None}",
        )
        check(
            "fragmented pdu has the right bytes",
            rx is not None and rx.frames[-1].value == expected[-1],
            rx.frames[-1].value.hex() if rx else "",
        )
        check(
            "no byte of the interleaved device bled into it",
            rx is not None and b"\xde\xad" not in rx.frames[-1].value,
            rx.frames[-1].value.hex() if rx else "",
        )
        other_rx = other_streams.get((NOTIFY_HANDLE, "RX"))
        check(
            "the interleaved device's own pdu also reassembled correctly",
            other_rx is not None
            and other_rx.frames[0].value == bytes([0xDE, 0xAD, 0xBE, 0xEF, 0x01, 0x02, 0x03, 0x04]),
            other_rx.frames[0].value.hex() if other_rx and other_rx.frames else "missing",
        )

        print("\noffset classification")
        import io
        buf = io.StringIO()
        # Exclude the odd fragmented frame so the counter column stays clean.
        clean = sd.Stream(CONN, NOTIFY_HANDLE, "RX", rx.frames[:40])
        sd.report_offsets(clean, out=buf)
        text = buf.getvalue()
        lines = {}
        for line in text.splitlines():
            parts = line.split()
            if len(parts) >= 5 and parts[0].isdigit():
                lines[int(parts[0])] = line
        check("offset 0 (header) reported constant", "constant" in lines.get(0, ""), lines.get(0, "missing"))
        check("offset 1 (header) reported constant", "constant" in lines.get(1, ""), lines.get(1, "missing"))
        check("offset 2 identified as a counter", "counter" in lines.get(2, ""), lines.get(2, "missing"))
        check("offset 5 (battery) seen as enum-like", "enum-like" in lines.get(5, ""), lines.get(5, "missing"))
        check("offset 6 (padding) reported constant", "constant" in lines.get(6, ""), lines.get(6, "missing"))

        print("\ncli end to end")
        r = subprocess.run(
            [sys.executable, str(HERE / "snoop_decode.py"), str(log), "--timeline"],
            capture_output=True, text=True,
        )
        check("cli exits cleanly", r.returncode == 0, r.stderr[:300])
        check("cli names the vendor service", VENDOR_SVC in r.stdout, "service uuid absent from output")
        check(
            "cli flags the vendor uuid as non-standard",
            "<vendor-specific>" in r.stdout,
            "vendor-specific marker absent",
        )
        check(
            "cli reports both handles with their direction",
            "phone -> bike" in r.stdout and "bike -> phone" in r.stdout,
            "direction labels absent",
        )
        check("cli prints a timeline row", "a5 5a" in r.stdout, "hex dump absent")
        check("cli lists both connections", "conn 0x0241" in r.stdout and "conn 0x0135" in r.stdout, "")

        # Scoped to the bike, every attribute should be named - the watch has
        # no discovery traffic, so its handles are legitimately unknown and
        # would mask a real regression here.
        rc = subprocess.run(
            [sys.executable, str(HERE / "snoop_decode.py"), str(log), "--conn", hex(CONN)],
            capture_output=True, text=True,
        )
        check("--conn filters to one connection", f"CONNECTION 0x{CONN_OTHER:04x}" not in rc.stdout, "")
        check(
            "cli names the CCCD instead of calling it unknown",
            "CCCD (notification switch)" in rc.stdout,
            "descriptor not inferred",
        )
        check(
            "no attribute of the bike is left unnamed",
            "<unknown attribute>" not in rc.stdout,
            "an attribute went unlabelled",
        )
        check(
            "cli reports the counter offset",
            "counter (monotonic +1)" in r.stdout,
            "counter classification absent",
        )

        print("\nrozgloszenia i rozpoznanie napedu")
        adv = sd.collect_advertisements(log)
        check("wszystkie cztery urzadzenia wykryte", len(adv) == 4, f"got {len(adv)}")

        tranzx = adv.get("aa:bb:cc:00:00:01")
        check(
            "nazwa i uslugi odczytane z reklamy",
            tranzx is not None and tranzx.name == "E-BIKE" and "180a" in tranzx.uuids,
            f"{tranzx.name if tranzx else None} {tranzx.uuids if tranzx else None}",
        )
        check(
            "TranzX rozpoznany po nazwie + usludze 180a",
            tranzx is not None and any("TranzX" in v for v in sd.identify_drive(tranzx)),
            str(sd.identify_drive(tranzx)) if tranzx else "brak",
        )

        gpst = adv.get("aa:bb:cc:00:00:02")
        vg = sd.identify_drive(gpst) if gpst else []
        check("znacznik GPST rozpoznany", any("GPST" in v for v in vg), str(vg))
        check("kod producenta a9 -> BlueBox TranzX", any("BlueBox TranzX" in v for v in vg), str(vg))

        conti = adv.get("aa:bb:cc:00:00:03")
        vc = sd.identify_drive(conti) if conti else []
        check("Continental AC01 rozpoznany", any("AC01" in v for v in vc), str(vc))

        watch = adv.get("aa:bb:cc:00:00:04")
        check(
            "zwykly zegarek NIE jest brany za rower",
            watch is not None and sd.identify_drive(watch) == [],
            str(sd.identify_drive(watch)) if watch else "brak",
        )

        check(
            "formatVendorId obcina wiodace zera",
            sd.format_vendor_id("0000a901-0000-1000-8000-00805f9b34fb") == "a901",
            sd.format_vendor_id("0000a901-0000-1000-8000-00805f9b34fb"),
        )
        check(
            "formatVendorId zostawia UUID bez paddingu",
            sd.format_vendor_id("da1a1500-d532-4285-be94-b07a3e11a098") == "da1a1500",
            sd.format_vendor_id("da1a1500-d532-4285-be94-b07a3e11a098"),
        )
        check(
            "rssi odczytany jako liczba ujemna",
            tranzx is not None and tranzx.rssi == -55,
            str(tranzx.rssi) if tranzx else "brak",
        )

        print("\nrejects junk")
        bad = Path(td) / "not_a_capture.log"
        bad.write_bytes(b"this is a bug report, not a btsnoop file" * 10)
        try:
            sd.extract_att(bad)
            check("non-btsnoop input is rejected", False, "no exception raised")
        except sd.BtsnoopError as e:
            check("non-btsnoop input is rejected", "btsnoop" in str(e).lower(), str(e))

    print()
    if failures:
        print(f"{len(failures)} FAILED: {', '.join(failures)}")
        return 1
    print("all checks passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
