#!/usr/bin/env python3
"""
Decode an Android btsnoop_hci.log into a readable picture of the BLE
conversation between the phone and the e-bike.

The point of this tool is protocol discovery. It answers three questions:

  1. Which GATT services and characteristics does the bike expose?
  2. Which of them actually carry traffic, in which direction, how often?
  3. Which byte positions inside those frames change, and how?

Question 3 is the one that cracks the protocol. A frame from a motor
controller is mostly constant: a header, a message id, a checksum. The
interesting payload is the handful of byte offsets that move when you
pedal, brake, or change the assist level. The per-offset report puts
those offsets in a table so they are obvious at a glance.

Usage:
    python snoop_decode.py btsnoop_hci.log
    python snoop_decode.py btsnoop_hci.log --csv out/frames.csv
    python snoop_decode.py btsnoop_hci.log --handle 0x0012 --timeline
"""

from __future__ import annotations

import argparse
import csv
import datetime as _dt
import struct
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from pathlib import Path

# btsnoop timestamps count microseconds from 0000-01-01; this is the offset
# to the Unix epoch.
EPOCH_OFFSET_US = 0x00E03AB44A676000

DATALINK_HCI_UNENCAPSULATED = 1001
DATALINK_HCI_UART_H4 = 1002
DATALINK_HCI_BSCP = 1003
DATALINK_HCI_SERIAL = 1004

L2CAP_CID_ATT = 0x0004

ATT_OPCODES = {
    0x01: "ERROR_RSP",
    0x02: "MTU_REQ",
    0x03: "MTU_RSP",
    0x04: "FIND_INFO_REQ",
    0x05: "FIND_INFO_RSP",
    0x06: "FIND_BY_TYPE_REQ",
    0x07: "FIND_BY_TYPE_RSP",
    0x08: "READ_BY_TYPE_REQ",
    0x09: "READ_BY_TYPE_RSP",
    0x0A: "READ_REQ",
    0x0B: "READ_RSP",
    0x0C: "READ_BLOB_REQ",
    0x0D: "READ_BLOB_RSP",
    0x0E: "READ_MULTI_REQ",
    0x0F: "READ_MULTI_RSP",
    0x10: "READ_BY_GROUP_REQ",
    0x11: "READ_BY_GROUP_RSP",
    0x12: "WRITE_REQ",
    0x13: "WRITE_RSP",
    0x16: "PREPARE_WRITE_REQ",
    0x17: "PREPARE_WRITE_RSP",
    0x18: "EXEC_WRITE_REQ",
    0x19: "EXEC_WRITE_RSP",
    0x1B: "NOTIFY",
    0x1D: "INDICATE",
    0x1E: "CONFIRM",
    0x52: "WRITE_CMD",
    0xD2: "SIGNED_WRITE_CMD",
}

# Opcodes that carry an attribute handle as the first two payload bytes and
# a value as the rest. These are the frames that hold the actual protocol.
VALUE_CARRYING = {0x12, 0x52, 0xD2, 0x1B, 0x1D}

BLUETOOTH_BASE_UUID_SUFFIX = "-0000-1000-8000-00805f9b34fb"

# A handful of adopted UUIDs, enough to recognise the standard plumbing and
# so tell it apart from the vendor's own service.
KNOWN_UUIDS = {
    "1800": "Generic Access",
    "1801": "Generic Attribute",
    "180a": "Device Information",
    "180f": "Battery Service",
    "1816": "Cycling Speed and Cadence",
    "1818": "Cycling Power",
    "181c": "User Data",
    "2a00": "Device Name",
    "2a19": "Battery Level",
    "2a24": "Model Number",
    "2a25": "Serial Number",
    "2a26": "Firmware Revision",
    "2a27": "Hardware Revision",
    "2a28": "Software Revision",
    "2a29": "Manufacturer Name",
    "2902": "Client Characteristic Config (CCCD)",
    "2803": "Characteristic Declaration",
    "2800": "Primary Service",
    "2801": "Secondary Service",
}

CHAR_PROPS = [
    (0x01, "BROADCAST"),
    (0x02, "READ"),
    (0x04, "WRITE_NO_RSP"),
    (0x08, "WRITE"),
    (0x10, "NOTIFY"),
    (0x20, "INDICATE"),
    (0x40, "SIGNED_WRITE"),
    (0x80, "EXTENDED"),
]


def props_to_str(props: int) -> str:
    names = [name for bit, name in CHAR_PROPS if props & bit]
    return "|".join(names) if names else "none"


def fmt_uuid(raw: bytes) -> str:
    """Render a 2-, 4- or 16-byte little-endian UUID the way tools print it."""
    if len(raw) == 2:
        return f"{struct.unpack('<H', raw)[0]:04x}"
    if len(raw) == 4:
        return f"{struct.unpack('<I', raw)[0]:08x}"
    if len(raw) == 16:
        b = raw[::-1]
        return (
            f"{b[0:4].hex()}-{b[4:6].hex()}-{b[6:8].hex()}-"
            f"{b[8:10].hex()}-{b[10:16].hex()}"
        )
    return raw.hex()


def shorten_uuid(uuid: str) -> str:
    """Collapse a 128-bit adopted UUID back to its 16-bit short form."""
    if len(uuid) == 36 and uuid.endswith(BLUETOOTH_BASE_UUID_SUFFIX):
        if uuid.startswith("0000"):
            return uuid[4:8]
    return uuid


def describe_uuid(uuid: str) -> str:
    short = shorten_uuid(uuid)
    name = KNOWN_UUIDS.get(short.lower())
    if name:
        return f"{short} ({name})"
    if len(short) > 8:
        return f"{short} <vendor-specific>"
    return short


@dataclass
class Frame:
    index: int
    ts: _dt.datetime
    conn: int           # ACL connection handle: which device this is
    sent: bool          # True = phone -> bike
    opcode: int
    handle: int | None
    value: bytes

    @property
    def op_name(self) -> str:
        return ATT_OPCODES.get(self.opcode, f"OP_{self.opcode:02X}")

    @property
    def direction(self) -> str:
        return "TX" if self.sent else "RX"


@dataclass
class CharInfo:
    value_handle: int
    uuid: str
    props: int = 0
    decl_handle: int | None = None
    service_uuid: str | None = None


@dataclass
class Stream:
    """All traffic on one attribute handle of one connection, one direction."""
    conn: int
    handle: int
    direction: str
    frames: list[Frame] = field(default_factory=list)

    def by_length(self) -> dict[int, list[Frame]]:
        out: dict[int, list[Frame]] = defaultdict(list)
        for f in self.frames:
            out[len(f.value)].append(f)
        return dict(out)


class BtsnoopError(Exception):
    pass


def read_btsnoop(path: Path):
    """Yield (timestamp, sent_flag, kind, payload, orig_len) for each record.

    kind is 'acl' (data), 'evt' (controller -> host event), 'cmd' (host ->
    controller command) or 'other'.
    """
    data = path.read_bytes()
    if len(data) < 16:
        raise BtsnoopError("file is too short to be a btsnoop capture")
    if data[:8] != b"btsnoop\x00":
        raise BtsnoopError(
            "missing the 'btsnoop' magic - this is not a btsnoop_hci.log "
            "(a bug report zip must be unpacked first)"
        )
    version, datalink = struct.unpack(">II", data[8:16])
    if version != 1:
        raise BtsnoopError(f"unsupported btsnoop version {version}")
    if datalink not in (
        DATALINK_HCI_UNENCAPSULATED,
        DATALINK_HCI_UART_H4,
        DATALINK_HCI_BSCP,
        DATALINK_HCI_SERIAL,
    ):
        raise BtsnoopError(f"unsupported datalink type {datalink}")

    off = 16
    while off + 24 <= len(data):
        orig_len, incl_len, flags, _drops, ts_us = struct.unpack(
            ">IIIIq", data[off:off + 24]
        )
        off += 24
        payload = data[off:off + incl_len]
        if len(payload) < incl_len:
            break  # truncated final record
        off += incl_len

        sent = (flags & 0x01) == 0
        is_cmd_evt = (flags & 0x02) != 0

        if datalink == DATALINK_HCI_UNENCAPSULATED:
            # No type prefix; infer from the flags.
            body = payload
            if is_cmd_evt:
                kind = "cmd" if sent else "evt"
            else:
                kind = "acl"
        else:
            if not payload:
                continue
            pkt_type = payload[0]
            body = payload[1:]
            kind = {0x01: "cmd", 0x02: "acl", 0x04: "evt"}.get(pkt_type, "other")

        ts = _dt.datetime.fromtimestamp(
            (ts_us - EPOCH_OFFSET_US) / 1_000_000, tz=_dt.timezone.utc
        )
        yield ts, sent, kind, body, orig_len


def extract_att(path: Path) -> list[Frame]:
    """Walk the capture and pull out every ATT PDU, reassembling L2CAP."""
    frames: list[Frame] = []
    # conn handle -> (bytes_still_expected, buffer, sent, ts)
    pending: dict[int, tuple[int, bytearray, bool, _dt.datetime]] = {}
    idx = 0

    for ts, sent, kind, body, _orig in read_btsnoop(path):
        if kind != "acl" or len(body) < 4:
            continue
        hdr, acl_len = struct.unpack("<HH", body[:4])
        conn = hdr & 0x0FFF
        pb = (hdr >> 12) & 0x03
        acl_payload = body[4:4 + acl_len]

        if pb == 0x01:  # continuing fragment
            entry = pending.get(conn)
            if not entry:
                continue
            need, buf, s0, t0 = entry
            buf.extend(acl_payload)
            need -= len(acl_payload)
            if need > 0:
                pending[conn] = (need, buf, s0, t0)
                continue
            del pending[conn]
            l2_payload, l2_sent, l2_ts = bytes(buf), s0, t0
            cid = struct.unpack("<H", l2_payload[2:4])[0]
            l2_body = l2_payload[4:]
        else:  # first fragment of a new L2CAP PDU
            if len(acl_payload) < 4:
                continue
            l2_len, cid = struct.unpack("<HH", acl_payload[:4])
            l2_body = acl_payload[4:]
            if len(l2_body) < l2_len:
                pending[conn] = (
                    l2_len - len(l2_body),
                    bytearray(acl_payload),
                    sent,
                    ts,
                )
                continue
            l2_body = l2_body[:l2_len]
            l2_sent, l2_ts = sent, ts

        if cid != L2CAP_CID_ATT or not l2_body:
            continue

        opcode = l2_body[0]
        rest = l2_body[1:]
        handle = None
        value = rest
        if opcode in VALUE_CARRYING and len(rest) >= 2:
            handle = struct.unpack("<H", rest[:2])[0]
            value = rest[2:]
        elif opcode in (0x0A, 0x0C) and len(rest) >= 2:  # read requests
            handle = struct.unpack("<H", rest[:2])[0]
            value = b""

        idx += 1
        frames.append(Frame(idx, l2_ts, conn, l2_sent, opcode, handle, value))

    return frames


def group_by_connection(frames: list[Frame]) -> dict[int, list[Frame]]:
    """Split the capture per device.

    A phone in normal use holds several BLE links at once - a watch, earbuds,
    the bike. They reuse the same low attribute handles, so anything that
    analysed handles globally would blend unrelated devices together.
    """
    out: dict[int, list[Frame]] = defaultdict(list)
    for f in frames:
        out[f.conn].append(f)
    return dict(out)


def build_gatt_map(frames: list[Frame]) -> tuple[dict[int, CharInfo], dict[int, str], list[tuple[int, int, str]]]:
    """Reconstruct the attribute table from the discovery responses."""
    chars: dict[int, CharInfo] = {}
    handle_uuid: dict[int, str] = {}
    services: list[tuple[int, int, str]] = []
    pending_read_type: str | None = None

    for f in frames:
        # Remember what type the phone asked for, so we know how to read
        # the response that follows.
        if f.opcode == 0x08 and len(f.value) >= 6:
            pending_read_type = fmt_uuid(f.value[4:])

        elif f.opcode == 0x11 and len(f.value) >= 1:  # services
            entry_len = f.value[0]
            body = f.value[1:]
            for i in range(0, len(body) - entry_len + 1, entry_len):
                e = body[i:i + entry_len]
                if len(e) < 4:
                    continue
                start, end = struct.unpack("<HH", e[:4])
                services.append((start, end, fmt_uuid(e[4:])))

        elif f.opcode == 0x09 and len(f.value) >= 1:  # read-by-type response
            entry_len = f.value[0]
            body = f.value[1:]
            if pending_read_type and shorten_uuid(pending_read_type).lower() != "2803":
                pending_read_type = None
                continue
            for i in range(0, len(body) - entry_len + 1, entry_len):
                e = body[i:i + entry_len]
                if len(e) < 5:
                    continue
                decl = struct.unpack("<H", e[:2])[0]
                props = e[2]
                vhandle = struct.unpack("<H", e[3:5])[0]
                uuid = fmt_uuid(e[5:])
                chars[vhandle] = CharInfo(vhandle, uuid, props, decl)
                handle_uuid[vhandle] = uuid

        elif f.opcode == 0x05 and len(f.value) >= 1:  # find-info response
            fmt = f.value[0]
            body = f.value[1:]
            size = 4 if fmt == 0x01 else 18
            for i in range(0, len(body) - size + 1, size):
                e = body[i:i + size]
                h = struct.unpack("<H", e[:2])[0]
                handle_uuid.setdefault(h, fmt_uuid(e[2:]))

    # Attach each characteristic to the service whose handle range covers it.
    for c in chars.values():
        for start, end, suuid in services:
            if start <= c.value_handle <= end:
                c.service_uuid = suuid
                break

    return chars, handle_uuid, services


def collect_streams(frames: list[Frame]) -> dict[tuple[int, str], Stream]:
    """Group one connection's frames by attribute handle and direction."""
    streams: dict[tuple[int, str], Stream] = {}
    for f in frames:
        if f.handle is None or f.opcode not in VALUE_CARRYING:
            continue
        key = (f.handle, f.direction)
        st = streams.get(key)
        if st is None:
            st = streams[key] = Stream(f.conn, f.handle, f.direction)
        st.frames.append(f)
    return streams


def label_for(handle: int, chars: dict[int, CharInfo], handle_uuid: dict[int, str]) -> str:
    c = chars.get(handle)
    if c:
        return describe_uuid(c.uuid)
    u = handle_uuid.get(handle)
    if u:
        return describe_uuid(u)
    # A descriptor sits directly after its characteristic's value. The CCCD
    # is worth naming: the write that enables notifications is what starts
    # the telemetry stream, so it marks where the session really begins.
    owner = chars.get(handle - 1)
    if owner:
        return f"CCCD (notification switch) for {describe_uuid(owner.uuid)}"
    return "<unknown attribute>"


# ---------------------------------------------------------------------------
# Advertising reports: enough to name the drive system without connecting.
#
# The tables below are transcribed from the INSYNC app's own detection code
# (DeviceType.create / BleHelper), so that this tool reaches the same verdict
# the original app would.
# ---------------------------------------------------------------------------

AD_FLAGS = 0x01
AD_UUID16_PART, AD_UUID16_ALL = 0x02, 0x03
AD_UUID128_PART, AD_UUID128_ALL = 0x06, 0x07
AD_NAME_SHORT, AD_NAME_FULL = 0x08, 0x09
AD_MANUFACTURER = 0xFF

# vendor-code prefix -> drive system, from DeviceType.create(String)
GPST_VENDORS = [
    ("a4", "Bafang (SDK)"), ("bc", "Bafang (SDK)"), ("be", "Bafang (SDK)"),
    ("a6", "Ansmann"),
    ("a701", "TQ"), ("a702", "Haibike"),
    ("a8", "BlueBox Panasonic"),
    ("a9", "BlueBox TranzX"),
    ("aa", "Etrotek KingMeter"),
    ("ab", "APT"),
    ("ac", "BlueBox Continental"),
    ("ad", "Topology"),
    ("ae", "Lishui (Neomouv)"),
    ("af", "BlueBox BMZ"),
    ("b201", "Sigma"), ("bf", "Sigma"),
    ("b501", "Fantic 01"), ("b502", "Fantic 02"),
    ("b701", "KingMeter"),
    ("b8", "Brose (SDK)"), ("b9", "Brose (SDK)"), ("bd", "Brose (SDK)"),
    ("ba", "Trek TQ"),
    ("bb01", "Sachs"),
    ("c0", "Ananda"),
    ("c1", "Alexandria"),
    ("c2", "LMX"),
]


@dataclass
class Advertisement:
    ts: _dt.datetime
    addr: str
    rssi: int | None
    name: str | None
    uuids: list[str] = field(default_factory=list)
    mfr: list[str] = field(default_factory=list)
    count: int = 1


def parse_ad_structures(data: bytes) -> tuple[str | None, list[str], list[str]]:
    """Walk the length/type/value chain of an advertising payload."""
    name: str | None = None
    uuids: list[str] = []
    mfr: list[str] = []
    i = 0
    while i < len(data):
        ln = data[i]
        if ln == 0 or i + 1 + ln > len(data):
            break
        ad_type = data[i + 1]
        val = data[i + 2:i + 1 + ln]
        if ad_type in (AD_NAME_SHORT, AD_NAME_FULL):
            name = val.decode("utf-8", "replace").rstrip("\x00")
        elif ad_type in (AD_UUID16_PART, AD_UUID16_ALL):
            for j in range(0, len(val) - 1, 2):
                uuids.append(f"{struct.unpack('<H', val[j:j+2])[0]:04x}")
        elif ad_type in (AD_UUID128_PART, AD_UUID128_ALL):
            for j in range(0, len(val) - 15, 16):
                uuids.append(fmt_uuid(val[j:j + 16]))
        elif ad_type == AD_MANUFACTURER:
            mfr.append(val.hex())
        i += 1 + ln
    return name, uuids, mfr


def collect_advertisements(path: Path) -> dict[str, Advertisement]:
    """Pull LE Advertising Reports out of the HCI event stream."""
    seen: dict[str, Advertisement] = {}

    def add(ts, addr, rssi, payload):
        name, uuids, mfr = parse_ad_structures(payload)
        a = seen.get(addr)
        if a is None:
            seen[addr] = Advertisement(ts, addr, rssi, name, uuids, mfr)
            return
        a.count += 1
        # A device often splits its data between the advertisement and the
        # scan response, so merge rather than overwrite.
        if name and not a.name:
            a.name = name
        for u in uuids:
            if u not in a.uuids:
                a.uuids.append(u)
        for m in mfr:
            if m not in a.mfr:
                a.mfr.append(m)
        if rssi is not None:
            a.rssi = rssi

    for ts, _sent, kind, body, _orig in read_btsnoop(path):
        if kind != "evt" or len(body) < 4:
            continue
        if body[0] != 0x3E:  # LE Meta event
            continue
        sub = body[2]
        p = body[3:]
        if not p:
            continue
        num = p[0]
        if num != 1:
            continue  # batched reports are rare; skip rather than mis-parse
        try:
            if sub == 0x02:  # LE Advertising Report
                addr = p[3:9][::-1].hex(":")
                dlen = p[9]
                data = p[10:10 + dlen]
                rssi = struct.unpack("b", p[10 + dlen:11 + dlen])[0]
                add(ts, addr, rssi, data)
            elif sub == 0x0D:  # LE Extended Advertising Report
                addr = p[4:10][::-1].hex(":")
                rssi = struct.unpack("b", p[14:15])[0]
                dlen = p[23]
                data = p[24:24 + dlen]
                add(ts, addr, rssi, data)
        except (IndexError, struct.error):
            continue

    return seen


def format_vendor_id(uuid: str) -> str:
    """Faithful port of DeviceType.formatVendorId.

    Takes the first group of the UUID and, if it is zero-padded, strips the
    leading zeros: 0000a901-... -> a901, which is what the prefix table below
    is keyed on.
    """
    first = uuid.lower().split("-")[0]
    if first.startswith("0000"):
        stripped = first.lstrip("0")
        return stripped if stripped else first
    return first


def identify_drive(adv: Advertisement) -> list[str]:
    """Name the drive system, mirroring the app's own detection order."""
    verdicts: list[str] = []
    name = (adv.name or "").upper()
    uuids = [u.lower() for u in adv.uuids]

    if name == "CEBS":
        variant = "Continental"
        for m in adv.mfr:
            if m.endswith("01ac") or "01ac" in m:
                variant = "Continental AC01"
            elif m.endswith("02ac") or "02ac" in m:
                variant = "Continental AC02"
        verdicts.append(f"{variant}  (device name CEBS)")
    if name.startswith("TEASI CORE"):
        verdicts.append("Teasi Core  (device name)")
    if name.startswith("INSPIDER") or name.startswith("INPOWER"):
        verdicts.append("Rotor sensor  (device name)")

    for m in adv.mfr:
        if "5000401f" in m:
            verdicts.append("Bafang  (manufacturer data 5000401f)")

    # TranzX advertises no vendor code - it is recognised by name plus the
    # standard Device Information service.
    if name == "E-BIKE" and any(u.startswith("0000180a") or u == "180a" for u in uuids):
        verdicts.append("TranzX  (name E-BIKE + service 180a)")

    is_gpst = any(u.startswith("000080") for u in uuids)
    if is_gpst:
        verdicts.append("GPS Tuner protocol (GPST)  - the brand is carried by the second UUID")
    for u in uuids:
        vid = format_vendor_id(u)
        for prefix, brand in GPST_VENDORS:
            if vid.startswith(prefix):
                verdicts.append(f"{brand}  (vendor code '{vid[:4]}' from {u})")
                break

    return verdicts


def report_advertisements(adverts: dict[str, Advertisement], out=sys.stdout) -> None:
    print("\n" + "=" * 78, file=out)
    print("BLE ADVERTISEMENTS  -  which devices were in range", file=out)
    print("=" * 78, file=out)
    if not adverts:
        print("  No advertising packets in this capture.", file=out)
        print("  (The log started after scanning - not an error; naming the", file=out)
        print("   drive system requires a capture that starts before scanning.)", file=out)
        return

    ranked = sorted(adverts.values(), key=lambda a: -len(identify_drive(a)))
    for a in ranked:
        verdicts = identify_drive(a)
        star = "  <== BIKE" if verdicts else ""
        print(f"\n  {a.addr}   {a.name or '(unnamed)'}   rssi={a.rssi}   x{a.count}{star}", file=out)
        if a.uuids:
            for u in a.uuids:
                print(f"      service {describe_uuid(u)}", file=out)
        for m in a.mfr:
            print(f"      manufacturer data {m}", file=out)
        for v in verdicts:
            print(f"      RECOGNIZED: {v}", file=out)


def score_connection(chars, handle_uuid, services, streams) -> float:
    """Rank how much a connection looks like the e-bike rather than a watch.

    Purely a heuristic to order the report - it never hides a connection.
    The signature we are looking for: a proprietary service that both
    streams telemetry inbound and accepts commands outbound.
    """
    score = 0.0
    vendor_services = [u for _, _, u in services if len(shorten_uuid(u)) > 8]
    score += 10.0 * len(vendor_services)

    inbound = sum(len(s.frames) for k, s in streams.items() if k[1] == "RX")
    outbound = sum(len(s.frames) for k, s in streams.items() if k[1] == "TX")
    score += min(inbound, 500) / 10.0

    # Two-way traffic on a vendor characteristic is the strongest tell.
    vendor_handles = {
        c.value_handle for c in chars.values() if len(shorten_uuid(c.uuid)) > 8
    }
    if vendor_handles and inbound and outbound:
        two_way = any(
            (h, "RX") in streams and any((x, "TX") in streams for x in vendor_handles)
            for h in vendor_handles
        )
        if two_way:
            score += 20.0
    return score


def report_offsets(stream: Stream, out=sys.stdout) -> None:
    """For each frame length, show what each byte offset does over time.

    Constant offsets are framing. Offsets that step by one are counters.
    Offsets with a wide spread are the measurements worth chasing.
    """
    groups = stream.by_length()
    for length in sorted(groups):
        group = groups[length]
        if length == 0:
            continue
        print(f"\n  payload length {length} bytes  ({len(group)} frames)", file=out)
        print(f"    {'off':>4}  {'distinct':>8}  {'min':>5}  {'max':>5}  values / note", file=out)
        for off in range(length):
            col = [f.value[off] for f in group]
            uniq = sorted(set(col))
            note = ""
            if len(uniq) == 1:
                note = "constant"
            elif len(uniq) <= 8:
                note = "enum-like: " + " ".join(f"{v:02x}" for v in uniq)
            else:
                # A byte that mostly moves by +-1 between consecutive frames
                # is a counter or a smoothly varying measurement.
                steps = [
                    (col[i + 1] - col[i]) % 256 for i in range(len(col) - 1)
                ]
                if steps and sum(1 for s in steps if s in (0, 1)) / len(steps) > 0.9:
                    note = "counter (monotonic +1)"
                else:
                    note = f"varies, {len(uniq)} distinct"
            print(
                f"    {off:>4}  {len(uniq):>8}  {min(col):>5}  {max(col):>5}  {note}",
                file=out,
            )


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("log", type=Path, help="path to btsnoop_hci.log")
    ap.add_argument("--csv", type=Path, help="write every value-carrying frame to this CSV")
    ap.add_argument("--conn", help="restrict the report to one connection handle, e.g. 0x0241")
    ap.add_argument("--handle", help="restrict the detail sections to one handle, e.g. 0x0012")
    ap.add_argument("--timeline", action="store_true", help="print every frame as a hex dump")
    ap.add_argument("--max-timeline", type=int, default=60, help="cap timeline rows per stream (default 60)")
    args = ap.parse_args()

    if not args.log.exists():
        print(f"error: {args.log} does not exist", file=sys.stderr)
        return 1

    try:
        frames = extract_att(args.log)
    except BtsnoopError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1

    adverts = collect_advertisements(args.log)

    if not frames:
        # Identification only needs advertising, so this is still useful.
        report_advertisements(adverts)
        print(
            "\nNo ATT traffic in this capture - the app was not connected to\n"
            "the bike, or the log was started after connecting. The ads above\n"
            "may be enough to name the drive system; decoding the meaning of\n"
            "the bytes requires a session with a connection.",
            file=sys.stderr,
        )
        return 0 if adverts else 1

    only = int(args.handle, 0) if args.handle else None
    only_conn = int(args.conn, 0) if args.conn else None

    by_conn = group_by_connection(frames)
    op_counts = Counter(f.op_name for f in frames)
    span = frames[-1].ts - frames[0].ts

    # Per-connection analysis, kept strictly separate.
    analysis: dict[int, tuple] = {}
    for conn, cframes in by_conn.items():
        chars, handle_uuid, services = build_gatt_map(cframes)
        analysis[conn] = (chars, handle_uuid, services, collect_streams(cframes))

    print("=" * 78)
    print("CAPTURE SUMMARY")
    print("=" * 78)
    print(f"  ATT frames      : {len(frames)}")
    print(f"  time span       : {span}")
    print(f"  first frame     : {frames[0].ts:%Y-%m-%d %H:%M:%S}")
    print(f"  connections     : {len(by_conn)}")
    print("  opcodes         : " + ", ".join(f"{k}={v}" for k, v in op_counts.most_common()))

    report_advertisements(adverts)

    ranked = sorted(by_conn, key=lambda c: -score_connection(*analysis[c]))
    print("\n  which connection is the bike?")
    for conn in ranked:
        chars, handle_uuid, services, streams = analysis[conn]
        notif = sum(len(s.frames) for k, s in streams.items() if k[1] == "RX")
        vendor = sum(1 for _, _, u in services if len(shorten_uuid(u)) > 8)
        tag = "  <-- most likely the bike" if conn == ranked[0] else ""
        print(
            f"    conn 0x{conn:04x}: {len(by_conn[conn]):>5} frames, "
            f"{len(services)} services ({vendor} vendor-specific), "
            f"{notif} inbound value frames{tag}"
        )

    for conn in ranked:
        if only_conn is not None and conn != only_conn:
            continue
        chars, handle_uuid, services, streams = analysis[conn]

        print("\n" + "=" * 78)
        print(f"CONNECTION 0x{conn:04x}  -  GATT TABLE")
        print("=" * 78)
        if not services and not chars:
            print("  No discovery traffic captured for this connection. Handles")
            print("  will be shown raw. Tip: start the log BEFORE opening the app,")
            print("  so service discovery is captured - that is what names them.")
        for start, end, suuid in services:
            print(f"\n  service {describe_uuid(suuid)}   handles 0x{start:04x}-0x{end:04x}")
            members = [c for c in chars.values() if start <= c.value_handle <= end]
            if not members:
                print("      (no characteristic declarations captured)")
            for c in sorted(members, key=lambda x: x.value_handle):
                traffic = sum(
                    len(streams[(c.value_handle, d)].frames)
                    for d in ("TX", "RX")
                    if (c.value_handle, d) in streams
                )
                mark = f"  <-- {traffic} frames" if traffic else ""
                print(
                    f"      handle 0x{c.value_handle:04x}  {props_to_str(c.props):<28} "
                    f"{describe_uuid(c.uuid)}{mark}"
                )

        print("\n" + "=" * 78)
        print(f"CONNECTION 0x{conn:04x}  -  TRAFFIC BY ATTRIBUTE")
        print("=" * 78)
        if not streams:
            print("  No reads, writes or notifications carried a value.")
        for (handle, direction), st in sorted(streams.items()):
            if only is not None and handle != only:
                continue
            lengths = Counter(len(f.value) for f in st.frames)
            arrow = "phone -> bike" if direction == "TX" else "bike -> phone"
            print(
                f"\n  handle 0x{handle:04x}  {arrow}  {len(st.frames)} frames  "
                f"lengths={dict(sorted(lengths.items()))}"
            )
            print(f"    {label_for(handle, chars, handle_uuid)}")
            report_offsets(st)

            if args.timeline:
                print("\n    timeline:")
                for f in st.frames[: args.max_timeline]:
                    print(f"      {f.ts:%H:%M:%S.%f}  {f.op_name:<12} {f.value.hex(' ')}")
                if len(st.frames) > args.max_timeline:
                    print(f"      ... {len(st.frames) - args.max_timeline} more (raise --max-timeline)")

    if args.csv:
        args.csv.parent.mkdir(parents=True, exist_ok=True)
        with args.csv.open("w", newline="", encoding="utf-8") as fh:
            w = csv.writer(fh)
            w.writerow(["index", "timestamp", "conn", "direction", "opcode", "handle", "uuid", "len", "hex"])
            for f in frames:
                if f.handle is None or f.opcode not in VALUE_CARRYING:
                    continue
                handle_uuid = analysis[f.conn][1]
                w.writerow([
                    f.index,
                    f.ts.isoformat(),
                    f"0x{f.conn:04x}",
                    f.direction,
                    f.op_name,
                    f"0x{f.handle:04x}",
                    shorten_uuid(handle_uuid.get(f.handle, "")),
                    len(f.value),
                    f.value.hex(),
                ])
        print(f"\nwrote {args.csv}")

    return 0


if __name__ == "__main__":
    sys.exit(main())
