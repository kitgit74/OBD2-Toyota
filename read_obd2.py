#!/usr/bin/env python3
"""Read-only OBD-II scanner for ELM327 Bluetooth/Serial adapters (Toyota-friendly)."""

import json
import re
import sys
import time
from datetime import datetime
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import serial

PORT = "/dev/cu.OBDII"
BAUD = 38400
OUTPUT_FILE = Path(__file__).parent / "obd2_dump.json"


class ELM327:
    def __init__(self, port: str = PORT, baud: int = BAUD, timeout: float = 4.0):
        self.ser = serial.Serial(port, baudrate=baud, timeout=0.2, write_timeout=2.0)
        self.default_timeout = timeout
        time.sleep(0.3)
        self.ser.reset_input_buffer()

    def close(self):
        if self.ser and self.ser.is_open:
            self.ser.close()

    def send(self, cmd: str, timeout: Optional[float] = None) -> str:
        t = timeout or self.default_timeout
        self.ser.reset_input_buffer()
        self.ser.write((cmd + "\r").encode("ascii"))
        self.ser.flush()
        buf = bytearray()
        deadline = time.time() + t
        while time.time() < deadline:
            chunk = self.ser.read(self.ser.in_waiting or 1)
            if chunk:
                buf.extend(chunk)
                if b">" in buf:
                    break
            else:
                time.sleep(0.03)
        text = buf.decode("ascii", errors="replace")
        text = text.replace(">", "").replace("\r", "\n")
        lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
        # Strip echoed command if present
        if lines and lines[0].upper() == cmd.upper():
            lines = lines[1:]
        return "\n".join(lines)

    def init(self) -> Dict[str, str]:
        info = {}
        time.sleep(0.6)
        self.ser.write(b"\r")
        self.ser.flush()
        time.sleep(0.3)
        # Try gentle ATI first (avoids hanging ELM327 v1.5 clones on ATZ)
        info["ATI"] = self.send("ATI", timeout=3.0)
        if not info["ATI"]:
            info["ATZ"] = self.send("ATZ", timeout=4.0)
            info["ATI"] = self.send("ATI", timeout=3.0)
        else:
            info["ATZ"] = "(skipped to keep link alive)"
        self.send("ATE0")  # echo off
        self.send("ATL0")  # linefeeds off
        self.send("ATS1")  # spaces on
        self.send("ATH1")  # headers on (shows responding ECUs)
        self.send("ATST64")  # reasonable timeout (~400ms)
        self.send("ATSP0")  # auto protocol
        info["ATRV"] = self.send("ATRV", timeout=3.0)
        # Trigger protocol detection with 0100
        info["0100_init"] = self.send("0100", timeout=10.0)
        info["ATDP"] = self.send("ATDP", timeout=3.0)
        info["ATDPN"] = self.send("ATDPN", timeout=3.0)
        return info


def parse_can_lines(raw: str, expected_mode: int, expected_pid: Optional[int] = None) -> Dict[str, List[int]]:
    """Parse ELM327 responses with headers ON (ATH1) into {ecu_header: payload_bytes}.

    Handles ISO 15765-4 (CAN) single-frame and multi-frame (ISO-TP) responses,
    as well as simple non-CAN responses.
    """
    if not raw or any(err in raw.upper() for err in ("NO DATA", "UNABLE TO CONNECT", "STOPPED", "ERROR", "?")):
        return {}

    lines = [ln.strip() for ln in raw.splitlines() if ln.strip()]
    # Ignore status lines like SEARCHING...
    lines = [ln for ln in lines if not ln.upper().startswith("SEARCHING")]

    ecus: Dict[str, List[int]] = {}
    multi: Dict[str, Tuple[int, List[int]]] = {}

    for ln in lines:
        tokens = ln.split()
        if not tokens:
            continue
        # Detect 11-bit CAN header (e.g. 7E8) or 29-bit CAN header (e.g. 18DAF110)
        hdr = tokens[0].upper()
        if re.fullmatch(r"[0-9A-F]{3}", hdr) or re.fullmatch(r"[0-9A-F]{8}", hdr):
            try:
                data = [int(t, 16) for t in tokens[1:] if re.fullmatch(r"[0-9A-F]{2}", t.upper())]
            except ValueError:
                continue
            if not data:
                continue
            pci = data[0]
            frame_type = pci >> 4
            if frame_type == 0:
                # Single frame
                length = pci & 0x0F
                payload = data[1 : 1 + length]
                if payload and payload[0] == expected_mode:
                    if expected_pid is None or (len(payload) > 1 and payload[1] == expected_pid):
                        ecus[hdr] = payload
            elif frame_type == 1:
                # First frame of multi-frame ISO-TP
                total_len = ((pci & 0x0F) << 8) | data[1]
                multi[hdr] = (total_len, data[2:])
            elif frame_type == 2:
                # Consecutive frame
                if hdr in multi:
                    total_len, buf = multi[hdr]
                    buf.extend(data[1:])
                    if len(buf) >= total_len:
                        payload = buf[:total_len]
                        del multi[hdr]
                        if payload and payload[0] == expected_mode:
                            if expected_pid is None or (len(payload) > 1 and payload[1] == expected_pid):
                                ecus[hdr] = payload
        else:
            # Non-CAN fallback (e.g., ISO 9141-2 / KWP2000: 48 6B 10 41 00 ...)
            try:
                data = [int(t, 16) for t in tokens if re.fullmatch(r"[0-9A-F]{2}", t.upper())]
            except ValueError:
                continue
            if len(data) >= 4 and data[3] == expected_mode:
                hdr_key = f"{data[0]:02X}{data[1]:02X}{data[2]:02X}"
                payload = data[3:-1] if len(data) > 4 else data[3:]
                if expected_pid is None or (len(payload) > 1 and payload[1] == expected_pid):
                    ecus[hdr_key] = payload

    # Flush any multi-frame buffers that arrived completely enough
    for hdr, (total_len, buf) in multi.items():
        if buf and buf[0] == expected_mode:
            if expected_pid is None or (len(buf) > 1 and buf[1] == expected_pid):
                ecus[hdr] = buf[:total_len]

    return ecus


def supported_pids_from_bitmap(base_pid: int, payload: List[int]) -> List[int]:
    """Decode 4-byte OBD-II supported PID bitmap."""
    if len(payload) < 6:
        return []
    bitmap = payload[2:6]
    supported = []
    for byte_idx, b in enumerate(bitmap):
        for bit_idx in range(8):
            if b & (1 << (7 - bit_idx)):
                pid = base_pid + byte_idx * 8 + bit_idx + 1
                supported.append(pid)
    return supported


def decode_dtc(b1: int, b2: int) -> str:
    prefix = ["P", "C", "B", "U"][(b1 >> 6) & 0x03]
    d1 = (b1 >> 4) & 0x03
    d2 = b1 & 0x0F
    d3 = (b2 >> 4) & 0x0F
    d4 = b2 & 0x0F
    return f"{prefix}{d1}{d2:X}{d3:X}{d4:X}"


def parse_dtcs(raw: str, mode_resp: int) -> Dict[str, List[str]]:
    ecus = parse_can_lines(raw, expected_mode=mode_resp)
    result = {}
    for hdr, payload in ecus.items():
        # For Mode 03/07/0A CAN response: [mode_resp, count, dtc1_hi, dtc1_lo, ...]
        if len(payload) < 2:
            result[hdr] = []
            continue
        data = payload[2:]
        codes = []
        for i in range(0, len(data) - 1, 2):
            if data[i] == 0 and data[i + 1] == 0:
                continue
            codes.append(decode_dtc(data[i], data[i + 1]))
        result[hdr] = codes
    return result


def decode_pid(pid: int, data: List[int]) -> Optional[str]:
    """Decode common standard Mode 01 PIDs into human-readable strings."""
    if not data:
        return None
    a = data[0]
    b = data[1] if len(data) > 1 else 0
    c = data[2] if len(data) > 2 else 0
    d = data[3] if len(data) > 3 else 0

    decoders = {
        0x01: lambda: f"MIL={'ON' if (a & 0x80) else 'OFF'}, DTC_count={a & 0x7F}",
        0x03: lambda: f"Fuel sys 1=0x{a:02X}, sys 2=0x{b:02X}",
        0x04: lambda: f"{a * 100 / 255:.1f} %",
        0x05: lambda: f"{a - 40} °C",
        0x06: lambda: f"{(a - 128) * 100 / 128:.1f} %",
        0x07: lambda: f"{(a - 128) * 100 / 128:.1f} %",
        0x08: lambda: f"{(a - 128) * 100 / 128:.1f} %",
        0x09: lambda: f"{(a - 128) * 100 / 128:.1f} %",
        0x0A: lambda: f"{a * 3} kPa",
        0x0B: lambda: f"{a} kPa",
        0x0C: lambda: f"{((a * 256) + b) / 4:.1f} rpm",
        0x0D: lambda: f"{a} km/h",
        0x0E: lambda: f"{a / 2 - 64:.1f} ° before TDC",
        0x0F: lambda: f"{a - 40} °C",
        0x10: lambda: f"{((a * 256) + b) / 100:.2f} g/s",
        0x11: lambda: f"{a * 100 / 255:.1f} %",
        0x12: lambda: f"0x{a:02X}",
        0x13: lambda: f"O2 present mask=0x{a:02X}",
        0x1C: lambda: f"OBD std=0x{a:02X}",
        0x1F: lambda: f"{(a * 256) + b} s",
        0x21: lambda: f"{(a * 256) + b} km",
        0x22: lambda: f"{((a * 256) + b) * 0.079:.1f} kPa",
        0x23: lambda: f"{((a * 256) + b) * 10} kPa",
        0x2C: lambda: f"{a * 100 / 255:.1f} %",
        0x2E: lambda: f"{a * 100 / 255:.1f} %",
        0x2F: lambda: f"{a * 100 / 255:.1f} %",
        0x30: lambda: f"{a} warm-ups",
        0x31: lambda: f"{(a * 256) + b} km",
        0x33: lambda: f"{a} kPa",
        0x42: lambda: f"{((a * 256) + b) / 1000:.3f} V",
        0x43: lambda: f"{((a * 256) + b) * 100 / 255:.1f} %",
        0x44: lambda: f"{((a * 256) + b) / 32768:.4f} lambda",
        0x45: lambda: f"{a * 100 / 255:.1f} %",
        0x46: lambda: f"{a - 40} °C",
        0x47: lambda: f"{a * 100 / 255:.1f} %",
        0x49: lambda: f"{a * 100 / 255:.1f} %",
        0x4A: lambda: f"{a * 100 / 255:.1f} %",
        0x4C: lambda: f"{a * 100 / 255:.1f} %",
        0x4D: lambda: f"{(a * 256) + b} min",
        0x4E: lambda: f"{(a * 256) + b} min",
        0x51: lambda: f"Fuel type=0x{a:02X}",
        0x5A: lambda: f"{a * 100 / 255:.1f} %",
        0x5B: lambda: f"{a * 100 / 255:.1f} %",
        0x5C: lambda: f"{a - 40} °C",
        0x5E: lambda: f"{((a * 256) + b) / 20:.2f} L/h",
    }

    if pid in decoders:
        return decoders[pid]()
    # Wideband O2 sensors (0x24-0x2B, 0x34-0x3B)
    if 0x24 <= pid <= 0x2B and len(data) >= 4:
        lam = ((a * 256) + b) * 2 / 65536
        volt = ((c * 256) + d) * 8 / 65536
        return f"lambda={lam:.4f}, voltage={volt:.3f} V"
    if 0x34 <= pid <= 0x3B and len(data) >= 4:
        lam = ((a * 256) + b) * 2 / 65536
        curr = ((c * 256) + d) / 256 - 128
        return f"lambda={lam:.4f}, current={curr:.2f} mA"
    return None


PID_NAMES = {
    0x01: "Monitor status since DTCs cleared",
    0x03: "Fuel system status",
    0x04: "Calculated engine load",
    0x05: "Engine coolant temperature",
    0x06: "Short term fuel trim - Bank 1",
    0x07: "Long term fuel trim - Bank 1",
    0x08: "Short term fuel trim - Bank 2",
    0x09: "Long term fuel trim - Bank 2",
    0x0A: "Fuel pressure",
    0x0B: "Intake manifold absolute pressure",
    0x0C: "Engine RPM",
    0x0D: "Vehicle speed",
    0x0E: "Timing advance",
    0x0F: "Intake air temperature",
    0x10: "MAF air flow rate",
    0x11: "Throttle position",
    0x12: "Commanded secondary air status",
    0x13: "Oxygen sensors present",
    0x1C: "OBD standards",
    0x1F: "Run time since engine start",
    0x21: "Distance traveled with MIL on",
    0x22: "Fuel rail pressure (relative)",
    0x23: "Fuel rail gauge pressure",
    0x24: "O2 Sensor 1 (WR lambda/voltage)",
    0x25: "O2 Sensor 2 (WR lambda/voltage)",
    0x2C: "Commanded EGR",
    0x2E: "Commanded evaporative purge",
    0x2F: "Fuel tank level input",
    0x30: "Warm-ups since codes cleared",
    0x31: "Distance traveled since codes cleared",
    0x33: "Absolute barometric pressure",
    0x34: "O2 Sensor 1 (WR lambda/current)",
    0x35: "O2 Sensor 2 (WR lambda/current)",
    0x42: "Control module voltage",
    0x43: "Absolute load value",
    0x44: "Commanded air-fuel equiv. ratio",
    0x45: "Relative throttle position",
    0x46: "Ambient air temperature",
    0x47: "Absolute throttle position B",
    0x49: "Accelerator pedal position D",
    0x4A: "Accelerator pedal position E",
    0x4C: "Commanded throttle actuator",
    0x4D: "Time run with MIL on",
    0x4E: "Time since trouble codes cleared",
    0x51: "Fuel type",
    0x5A: "Relative accelerator pedal position",
    0x5B: "Hybrid battery pack remaining life",
    0x5C: "Engine oil temperature",
    0x5E: "Engine fuel rate",
}


def decode_ascii_payload(payload: List[int], skip: int = 3) -> str:
    chars = payload[skip:]
    printable = "".join(chr(b) if 32 <= b <= 126 else "" for b in chars)
    return printable.strip()


def main():
    port = sys.argv[1] if len(sys.argv) > 1 else PORT
    print(f"Connecting to {port} at {BAUD} baud...")
    elm = ELM327(port, BAUD)
    dump = {
        "timestamp": datetime.now().isoformat(),
        "port": port,
        "baud": BAUD,
        "adapter": {},
        "protocol": {},
        "supported_mode01_pids": {},
        "mode01_data": {},
        "mode03_stored_dtcs": {},
        "mode07_pending_dtcs": {},
        "mode0a_permanent_dtcs": {},
        "mode09_vehicle_info": {},
    }

    try:
        info = elm.init()
        dump["adapter"] = {
            "ATZ": info.get("ATZ"),
            "ATI": info.get("ATI"),
            "ATRV": info.get("ATRV"),
        }
        dump["protocol"] = {
            "ATDP": info.get("ATDP"),
            "ATDPN": info.get("ATDPN"),
            "0100_init_raw": info.get("0100_init"),
        }
        print(f"Adapter: {info.get('ATI')}")
        print(f"Voltage: {info.get('ATRV')}")
        print(f"Protocol: {info.get('ATDP')} ({info.get('ATDPN')})")
        print(f"0100 raw: {info.get('0100_init')}")

        # Discover supported Mode 01 PIDs per ECU
        all_supported_pids = set()
        ecu_supported: Dict[str, List[int]] = {}
        for base in [0x00, 0x20, 0x40, 0x60, 0x80, 0xA0, 0xC0]:
            cmd = f"01{base:02X}"
            raw = elm.send(cmd, timeout=3.0)
            ecus = parse_can_lines(raw, expected_mode=0x41, expected_pid=base)
            if not ecus:
                break
            has_next = False
            for hdr, payload in ecus.items():
                pids = supported_pids_from_bitmap(base, payload)
                ecu_supported.setdefault(hdr, []).extend(pids)
                all_supported_pids.update(pids)
                if (base + 0x20) in pids:
                    has_next = True
            if not has_next:
                break

        dump["supported_mode01_pids"] = {
            hdr: [f"{p:02X}" for p in sorted(set(pids))]
            for hdr, pids in ecu_supported.items()
        }
        print(f"\nResponding ECUs (Mode 01): {list(ecu_supported.keys())}")
        print(f"Total unique supported Mode 01 PIDs: {len(all_supported_pids)}")

        # Read every supported Mode 01 PID (skip bitmap PIDs already read)
        bitmap_pids = {0x00, 0x20, 0x40, 0x60, 0x80, 0xA0, 0xC0}
        for pid in sorted(all_supported_pids):
            if pid in bitmap_pids:
                continue
            cmd = f"01{pid:02X}"
            raw = elm.send(cmd, timeout=2.5)
            ecus = parse_can_lines(raw, expected_mode=0x41, expected_pid=pid)
            name = PID_NAMES.get(pid, f"PID 0x{pid:02X}")
            entry = {"name": name, "raw": raw, "ecus": {}}
            for hdr, payload in ecus.items():
                data = payload[2:]
                decoded = decode_pid(pid, data)
                entry["ecus"][hdr] = {
                    "hex": " ".join(f"{b:02X}" for b in data),
                    "decoded": decoded,
                }
                if decoded:
                    print(f"  [{hdr}] 01{pid:02X} {name}: {decoded}")
                else:
                    print(f"  [{hdr}] 01{pid:02X} {name}: {entry['ecus'][hdr]['hex']}")
            dump["mode01_data"][f"{pid:02X}"] = entry

        # Mode 03: Stored DTCs
        print("\nReading DTCs...")
        raw_03 = elm.send("03", timeout=4.0)
        dtcs_03 = parse_dtcs(raw_03, 0x43)
        dump["mode03_stored_dtcs"] = {"raw": raw_03, "decoded": dtcs_03}
        print(f"  Mode 03 (Stored DTCs): {dtcs_03 or raw_03}")

        # Mode 07: Pending DTCs
        raw_07 = elm.send("07", timeout=4.0)
        dtcs_07 = parse_dtcs(raw_07, 0x47)
        dump["mode07_pending_dtcs"] = {"raw": raw_07, "decoded": dtcs_07}
        print(f"  Mode 07 (Pending DTCs): {dtcs_07 or raw_07}")

        # Mode 0A: Permanent DTCs
        raw_0a = elm.send("0A", timeout=4.0)
        dtcs_0a = parse_dtcs(raw_0a, 0x4A)
        dump["mode0a_permanent_dtcs"] = {"raw": raw_0a, "decoded": dtcs_0a}
        print(f"  Mode 0A (Permanent DTCs): {dtcs_0a or raw_0a}")

        # Mode 09: Vehicle Information
        print("\nReading Mode 09 (Vehicle Info)...")
        raw_0900 = elm.send("0900", timeout=4.0)
        ecus_0900 = parse_can_lines(raw_0900, expected_mode=0x49, expected_pid=0x00)
        m09_pids = set()
        for hdr, payload in ecus_0900.items():
            m09_pids.update(supported_pids_from_bitmap(0x00, payload))
        dump["mode09_vehicle_info"]["0900_raw"] = raw_0900
        dump["mode09_vehicle_info"]["supported"] = [f"{p:02X}" for p in sorted(m09_pids)]

        m09_names = {
            0x02: "VIN",
            0x04: "Calibration ID",
            0x06: "Calibration Verification Number (CVN)",
            0x0A: "ECU Name",
        }
        for pid in sorted(m09_pids or {0x02, 0x04, 0x06, 0x0A}):
            if pid in (0x01, 0x03, 0x05, 0x07, 0x09):
                continue
            cmd = f"09{pid:02X}"
            raw = elm.send(cmd, timeout=5.0)
            ecus = parse_can_lines(raw, expected_mode=0x49, expected_pid=pid)
            parsed = {}
            for hdr, payload in ecus.items():
                if pid in (0x02, 0x04, 0x0A):
                    val = decode_ascii_payload(payload, skip=3)
                else:
                    val = " ".join(f"{b:02X}" for b in payload[3:])
                parsed[hdr] = val
            label = m09_names.get(pid, f"09{pid:02X}")
            dump["mode09_vehicle_info"][f"{pid:02X}"] = {
                "name": label,
                "raw": raw,
                "decoded": parsed,
            }
            if parsed:
                print(f"  09{pid:02X} ({label}): {parsed}")

    finally:
        elm.close()

    OUTPUT_FILE.write_text(json.dumps(dump, indent=2, ensure_ascii=False), encoding="utf-8")
    print(f"\nSaved full dump to: {OUTPUT_FILE}")


if __name__ == "__main__":
    main()
