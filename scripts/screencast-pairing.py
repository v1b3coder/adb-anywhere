#!/usr/bin/env python3
"""screencast-pairing.py - record the first-run pairing flow and render the tutorial video.

record   reset a booted emulator to a fresh install, drive the pairing flow with adb,
         capture the screen and write build/screencast/{raw.webm,events.json}
render   turn that recording into docs/tutorial/pairing.mp4: caption band, tap
         ripples, swipe trails. --width, --bitrate, --codec and --cut-from produce
         the smaller cuts: the README GIF frames and the in-app asset
all      record, then render

The recording uses the emulator console (emu screenrecord), not `adb shell
screenrecord`: the console recorder keeps the clock at a fixed frame rate and keeps
recording while adbd restarts or the host adb link drops, which the pairing flow can
trigger. Touches are drawn in post from the event log, because Android only paints
`show_touches` for real fingers, not for injected events.

A phone needs `ro.adb.secure=1` for the app to ask for pairing at all, so the take
belongs on a google_apis_playstore image (a user build). That image keeps Android's
plain 5555 listener open, which the app flags in its security card; on a phone the
port is closed unless someone ran `adb tcpip`.

The take also needs a VPN: the app binds its developer listener to the VPN address
and shows "not available yet" without one. `scripts/screencast-vpn` builds a stub
VpnService that owns a CGNAT address for the recording; it carries no traffic.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PKG = "cz.slush.adbanywhere"
APK = ROOT / "app/build/outputs/apk/x86/debug/app-x86-debug.apk"
BUILD = ROOT / "build/screencast"
VIDEO = ROOT / "docs/tutorial/pairing.mp4"
VPN_SRC = ROOT / "scripts/screencast-vpn"
VPN_APK = BUILD / "demo-vpn.apk"
VPN_PKG = "cz.slush.screencast.vpn"
VPN_ADDRESS = "100.88.42.7"

# The video canvas: the phone screen plus a caption band under it.
PHONE_W, PHONE_H = 1080, 2400
BAND_H = 200
CANVAS_H = PHONE_H + BAND_H

# Measured on the emulator: a tap reaches the display this long after the host
# timestamp of the adb call that issued it.
INPUT_LEAD = 0.03

ACCENT_RGB = (255, 159, 28)   # tap ripples, step numbers, progress line
BAND_RGB = (17, 22, 28)       # caption band background
TEXT_RGB = (255, 255, 255)
SUB_RGB = (184, 196, 206)


def ass_colour(rgb: tuple[int, int, int]) -> str:
    """ASS wants BBGGRR."""
    return f"{rgb[2]:02X}{rgb[1]:02X}{rgb[0]:02X}"


CAPTIONS = {
    1: ("Allow notifications",
        "the pairing reply arrives as a notification"),
    2: ("Set up",
        "Android must authorize the app's key once"),
    3: ("Pair your phone",
        "Android shows the code, this app does the rest"),
    4: ("Wireless debugging",
        "the app turns it off again when setup ends"),
    5: ("Pair device with pairing code",
        "keep this dialog open"),
    6: ("Reply with code:port",
        "both numbers are in Android's pairing dialog"),
    7: ("Paired",
        "then run adb connect <vpn-ip>:5556 on your computer"),
}


# --------------------------------------------------------------------------- adb


class Device:
    def __init__(self, serial: str):
        self.serial = serial
        self.events: list[dict] = []

    def adb(self, *args: str, timeout: float = 120) -> str:
        out = subprocess.run(
            ["adb", "-s", self.serial, *args],
            capture_output=True, text=True, timeout=timeout,
        )
        if out.returncode != 0:
            raise RuntimeError(f"adb {' '.join(args)}: {out.stderr.strip() or out.stdout.strip()}")
        return out.stdout

    def shell(self, cmd: str, timeout: float = 120) -> str:
        return self.adb("shell", cmd, timeout=timeout)

    # -- ui queries

    def nodes(self) -> list[tuple[str, tuple[int, int, int, int]]]:
        """Every node with text or a content description, with its bounds."""
        found: list[tuple[str, tuple[int, int, int, int]]] = []
        for _ in range(4):
            self.shell("uiautomator dump /sdcard/screencast-ui.xml >/dev/null 2>&1")
            xml = self.shell("cat /sdcard/screencast-ui.xml")
            if "<hierarchy" not in xml:
                time.sleep(0.4)
                continue
            root = ET.fromstring(xml)
            for node in root.iter("node"):
                label = node.get("text") or node.get("content-desc") or ""
                if not label.strip():
                    continue
                bounds = [int(v) for v in re.findall(r"\d+", node.get("bounds", ""))]
                if len(bounds) == 4:
                    found.append((label, tuple(bounds)))
            return found
        raise RuntimeError("uiautomator dump failed")

    def find(self, label: str, *, prefix: bool = False) -> tuple[int, int] | None:
        for text, (x1, y1, x2, y2) in self.nodes():
            if (text.startswith(label) if prefix else text == label):
                return (x1 + x2) // 2, (y1 + y2) // 2
        return None

    def wait(self, label: str, timeout: float = 30, *, prefix: bool = False) -> tuple[int, int]:
        deadline = time.time() + timeout
        while time.time() < deadline:
            spot = self.find(label, prefix=prefix)
            if spot:
                return spot
            time.sleep(0.4)
        raise RuntimeError(f"timed out waiting for {label!r}")

    # -- input, logged for the overlay

    def tap(self, x: int, y: int, *, label: str = "") -> None:
        self.events.append({"kind": "tap", "t": time.time(), "x": x, "y": y, "label": label})
        self.shell(f"input tap {x} {y}")
        time.sleep(0.35)

    def tap_text(self, label: str, *, prefix: bool = False) -> bool:
        spot = self.find(label, prefix=prefix)
        if not spot:
            return False
        self.tap(*spot, label=label)
        return True

    def swipe(self, x1: int, y1: int, x2: int, y2: int, duration_ms: int) -> None:
        self.events.append({
            "kind": "swipe", "t": time.time(),
            "x1": x1, "y1": y1, "x2": x2, "y2": y2, "duration": duration_ms / 1000,
        })
        self.shell(f"input swipe {x1} {y1} {x2} {y2} {duration_ms}")
        time.sleep(0.35)

    def caption(self, step: int) -> None:
        title, sub = CAPTIONS[step]
        self.events.append({"kind": "caption", "t": time.time(), "step": step,
                            "title": title, "sub": sub})

    def highlight(self, x1: int, y1: int, x2: int, y2: int, seconds: float = 3.0) -> None:
        self.events.append({"kind": "highlight", "t": time.time(),
                            "x1": x1, "y1": y1, "x2": x2, "y2": y2, "duration": seconds})


# ------------------------------------------------------------------------ record


def reboot(dev: Device) -> None:
    """A fresh boot clears Android's pairing service, any half-open dialog and the
    Settings task, which an interrupted take leaves behind."""
    print("rebooting the emulator", flush=True)
    dev.adb("reboot")
    time.sleep(8)
    dev.adb("wait-for-device", timeout=240)
    for _ in range(90):
        if dev.shell("getprop sys.boot_completed").strip() == "1":
            break
        time.sleep(2)
    dev.shell("input keyevent KEYCODE_WAKEUP")
    dev.shell("wm dismiss-keyguard")
    time.sleep(4)


def ensure_vpn(dev: Device, serial: str) -> None:
    """Put a VPN on the phone before the take.

    The app binds its developer listener to the VPN address and shows "not
    available yet" without one, so the recording needs a VPN up. A stub
    VpnService owns a carrier-grade NAT address for that; it carries no traffic,
    which is all the app asks of it (docs/tutorial/README.md).
    """
    newest = max(path.stat().st_mtime for path in VPN_SRC.rglob("*"))
    if not VPN_APK.exists() or VPN_APK.stat().st_mtime < newest:
        subprocess.run([str(VPN_SRC / "build.sh")], check=True, capture_output=True)
    if VPN_PKG not in dev.shell(f"pm list packages {VPN_PKG}"):
        subprocess.run(
            ["adb", "-s", serial, "install", "-r", str(VPN_APK)],
            check=True, capture_output=True,
        )
    dev.shell(f"am start -n {VPN_PKG}/.Consent")
    time.sleep(1.5)
    if dev.find("Connection request", prefix=True):
        # first install on this device: Android asks once
        dev.tap_text("OK")
    for _ in range(20):
        if VPN_ADDRESS in dev.shell("ip -4 addr show tun0"):
            return
        time.sleep(0.5)
    raise RuntimeError(f"the demo VPN did not get {VPN_ADDRESS}")


def record(serial: str, keep_app: bool, restart: bool) -> None:
    dev = Device(serial)
    BUILD.mkdir(parents=True, exist_ok=True)
    raw = BUILD / "raw.webm"

    # On a userdebug image adbd skips key authorization, so the app never has to
    # pair and the take would record a different flow than a phone runs.
    if dev.shell("getprop ro.adb.secure").strip() != "1":
        sys.exit(
            "this device does not require adb authorization (ro.adb.secure != 1); "
            "boot a google_apis_playstore AVD and pass E2E_SERIAL=<that serial>"
        )

    if restart:
        reboot(dev)

    dev.shell("svc power stayon true")
    dev.shell("input keyevent KEYCODE_WAKEUP")
    dev.shell("wm dismiss-keyguard")
    dev.shell("settings put system show_touches 0")
    dev.shell("settings put system pointer_location 0")
    dev.shell("settings put global adb_wifi_enabled 0")
    # A Settings task left open by an earlier run would restore its scroll
    # position (and its pairing dialog) into this take.
    dev.shell("am force-stop com.android.settings")
    dev.shell("settings put global development_settings_enabled 1")
    # Leftovers in the shade (the emulator's virtual SD card) would sit next to
    # the pairing reply, so sweep them away before the take.
    dev.shell("cmd statusbar expand-notifications")
    time.sleep(0.8)
    for _ in range(6):
        dev.shell("input swipe 540 700 540 120 120")
        time.sleep(0.15)
    dev.shell("cmd statusbar collapse")
    time.sleep(0.6)
    dev.shell("settings put global adb_allowed_connection_time 0")

    ensure_vpn(dev, serial)

    if not keep_app:
        # uninstall fails on a device where the app was never installed
        subprocess.run(["adb", "-s", serial, "uninstall", PKG],
                       capture_output=True)
        dev.adb("install", "-r", str(APK))
    dev.shell(f"pm revoke {PKG} android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true")
    dev.shell(f"pm clear {PKG}")
    dev.shell(f"am start -n {PKG}/.MainActivity")
    dev.wait("Allow ADB Anywhere to send you notifications?", 20, prefix=True)

    print("recording", flush=True)
    dev.events.clear()
    raw.unlink(missing_ok=True)
    subprocess.run(["adb", "-s", serial, "emu", "screenrecord", "stop"],
                   capture_output=True)
    subprocess.run([
        "adb", "-s", serial, "emu", "screenrecord", "start",
        "--size", f"{PHONE_W}x{PHONE_H}", "--bit-rate", "12000000", "--fps", "60",
        "--time-limit", "240", str(raw),
    ], check=True, capture_output=True)
    t0 = time.time()

    try:
        # 1. the notification permission belongs to the pairing: the reply is a notification
        dev.caption(1)
        spot = dev.wait("Allow", 10)
        dev.tap(*spot, label="Allow")
        time.sleep(0.9)

        # 2. set up: the app has no key yet, so it lands on the pairing steps
        dev.caption(2)
        spot = dev.wait("Set up", 10)
        dev.tap(*spot, label="Set up")
        dev.wait("Pair your phone", 40)
        dev.caption(3)
        time.sleep(2.0)

        # 3. the reply notification is what the shade shows; post it explicitly so the
        #    flow matches the instructions in the card
        spot = dev.wait("Show pairing notification", 10)
        dev.tap(*spot, label="Show pairing notification")
        time.sleep(1.0)

        # 4. developer options -> wireless debugging. The page keeps its scroll
        #    position between visits, so scroll until the row is on screen.
        spot = dev.wait("Open developer settings", 10)
        dev.caption(4)
        dev.tap(*spot, label="Open developer settings")
        dev.wait("Use developer options", 15)
        row = None
        for _ in range(6):
            row = dev.find("Wireless debugging")
            if row and 400 < row[1] < 2000:
                break
            # Scroll, and keep the row away from the gesture bar at the bottom:
            # a tap there is a system gesture, not a list item.
            if row and row[1] >= 2000:
                dev.swipe(540, 1500, 540, 900, 350)
            elif row:
                dev.swipe(540, 900, 540, 1500, 350)
            else:
                dev.swipe(540, 1700, 540, 700, 400)
            time.sleep(0.5)
        if not row or not (400 < row[1] < 2000):
            raise RuntimeError(f"Wireless debugging is not in the list ({row})")

        # 5. turn it on, and confirm the network so the dialog stops asking
        for attempt in range(3):
            dev.tap(*row, label="Wireless debugging")
            try:
                dev.wait("Use wireless debugging", 8)
                break
            except RuntimeError:
                if attempt == 2:
                    raise
                spot = dev.find("Wireless debugging")
                if spot:
                    row = spot
        switch = next(
            (b for t, b in dev.nodes() if t == "Use wireless debugging"),
            None,
        )
        if not switch:
            raise RuntimeError("no wireless debugging switch")
        toggle = (960, (switch[1] + switch[3]) // 2)
        dev.tap(*toggle, label="Use wireless debugging")
        # The network confirmation appears the first time wireless debugging is used
        # on this Wi-Fi; later takes go straight to the page.
        if dev.find("Allow wireless debugging on this network?", prefix=True):
            if dev.tap_text("Always allow on this network"):
                time.sleep(0.5)
            spot = dev.wait("Allow", 10)
            dev.tap(*spot, label="Allow")
        dev.wait("Pair device with pairing code", 25)

        # 6. the pairing dialog owns the only valid code and port
        code = port_text = None
        code_bounds = port_bounds = None
        for attempt in range(3):
            spot = dev.wait("Pair device with pairing code", 10)
            dev.tap(*spot, label="Pair device with pairing code")
            if attempt == 0:
                dev.caption(5)
            for _ in range(12):
                nodes = dev.nodes()
                if any("Pairing unsuccessful" in t for t, _ in nodes):
                    # a session left over from an interrupted attempt
                    dev.tap_text("OK")
                    time.sleep(1.0)
                    break
                code = next(((t, b) for t, b in nodes if re.fullmatch(r"\d{6}", t)), None)
                port = next(((t, b) for t, b in nodes if re.search(r":\d{4,5}$", t)), None)
                if code and port:
                    code_bounds, port_bounds = code[1], port[1]
                    port_text = re.search(r":(\d{4,5})$", port[0]).group(1)
                    break
                time.sleep(0.5)
            if code and port:
                break
        if not port_text:
            raise RuntimeError("pairing dialog did not show a code and port")
        # one mark around both numbers: they are what the reply needs
        dev.highlight(min(code_bounds[0], port_bounds[0]) - 22,
                      code_bounds[1] - 14,
                      max(code_bounds[2], port_bounds[2]) + 22,
                      port_bounds[3] + 14, 2.6)
        dev.caption(6)
        # Hold the dialog: these two numbers are what the viewer has to read.
        time.sleep(2.3)

        # 7. reply from the shade, which keeps Android's dialog open
        dev.swipe(540, 20, 540, 1800, 350)
        # The reply action only exists on the expanded notification, and Android
        # may stack its own notices (a notification cooldown warning) above it.
        spot = None
        for _ in range(4):
            spot = dev.find("Enter code:port")
            if spot:
                break
            row = dev.find("Pair ADB Anywhere", prefix=True)
            if not row:
                time.sleep(0.8)
                continue
            dev.tap(950, row[1], label="Pair ADB Anywhere")
            time.sleep(1.0)
        if not spot:
            raise RuntimeError("the pairing notification did not expand")
        dev.tap(*spot, label="Enter code:port")
        time.sleep(1.3)
        # The field's placeholder is gone once text is in it, so measure it first.
        field = next(
            (b for t, b in dev.nodes() if t.startswith("Pairing code:port")),
            None,
        )
        if not field:
            raise RuntimeError("no reply field")
        reply = f"{code[0]}:{port_text}"
        dev.events.append({"kind": "type", "t": time.time(), "text": reply})
        for chunk in (reply[:4], reply[4:8], reply[8:]):
            dev.shell(f'input text "{chunk}"')
            time.sleep(0.25)
        time.sleep(0.6)
        # The send arrow sits at the right end of the reply field; the field's
        # bounds give its vertical centre.
        dev.tap(966, (field[1] + field[3]) // 2, label="Send")
        dev.wait("Paired", 15, prefix=True)

        # 8. the deploy runs while the shade reports it; then the app shows the result
        dev.caption(7)
        time.sleep(1.3)
        dev.swipe(540, 1800, 540, 20, 300)
        time.sleep(0.4)
        dev.shell(f"am start -n {PKG}/.MainActivity")
        time.sleep(3.2)
        dev.events.append({"kind": "end", "t": time.time()})
        time.sleep(4.0)
    finally:
        subprocess.run(["adb", "-s", serial, "emu", "screenrecord", "stop"],
                       capture_output=True)
        time.sleep(1.5)

    log = dev.shell("logcat -d -s AdbAnywhere:* | tail -200")
    if "[pair] paired" not in log or "[setup] running" not in log:
        raise RuntimeError("the take did not reach a paired, running state:\n" + log[-2000:])

    events = {"t0": t0, "raw": str(raw.relative_to(ROOT)), "events": dev.events}
    (BUILD / "events.json").write_text(json.dumps(events, indent=1))
    print(f"raw: {raw}  ({raw.stat().st_size / 1e6:.1f} MB)")


# ------------------------------------------------------------------------ render


def circle(radius: float) -> str:
    k = 0.5522847498 * radius
    r = radius
    return (
        f"m {r:.2f} 0 "
        f"b {r:.2f} {k:.2f} {k:.2f} {r:.2f} 0 {r:.2f} "
        f"b {-k:.2f} {r:.2f} {-r:.2f} {k:.2f} {-r:.2f} 0 "
        f"b {-r:.2f} {-k:.2f} {-k:.2f} {-r:.2f} 0 {-r:.2f} "
        f"b {k:.2f} {-r:.2f} {r:.2f} {-k:.2f} {r:.2f} 0"
    )


def ass_time(seconds: float) -> str:
    seconds = max(0.0, seconds)
    hours, rest = divmod(seconds, 3600)
    minutes, secs = divmod(rest, 60)
    return f"{int(hours)}:{int(minutes):02d}:{secs:05.2f}"


def ass_text(text: str) -> str:
    return text.replace("{", "(").replace("}", ")").replace("\n", "\\N")



def plan_keeps(events: list[dict], t0: float, duration: float) -> list[tuple[float, float]]:
    """Where the take is worth watching.

    The flow pauses while uiautomator dumps the tree (two to three seconds on the
    emulator) and while Android closes and opens activities. Those frozen spans
    carry no information, so the renderer cuts them and keeps a window around
    every action.
    """
    keeps: list[tuple[float, float]] = [(0.0, 1.6), (max(0.0, duration - 3.6), duration)]
    for event in events:
        start = event["t"] - t0 + INPUT_LEAD
        kind = event["kind"]
        if kind == "tap":
            span = (start - 0.45, start + 1.25)
        elif kind == "swipe":
            span = (start - 0.35, start + event["duration"] + 1.05)
        elif kind == "type":
            span = (start - 0.25, start + 1.9)
        elif kind == "highlight":
            span = (start - 0.2, start + event["duration"] + 0.4)
        elif kind == "caption":
            span = (start - 0.2, start + 1.1)
        else:
            continue
        keeps.append((max(0.0, span[0]), min(duration, span[1])))

    # Snap to the raw frame grid and merge what is closer than a blink.
    snapped = [(round(a * 60) / 60, round(b * 60) / 60) for a, b in sorted(keeps)]
    merged: list[tuple[float, float]] = []
    for a, b in snapped:
        if merged and a <= merged[-1][1] + 0.6:
            merged[-1] = (merged[-1][0], max(merged[-1][1], b))
        else:
            merged.append((a, b))
    return merged


def cut_filter(keeps: list[tuple[float, float]]) -> str:
    parts = []
    for index, (a, b) in enumerate(keeps):
        parts.append(
            f"[0:v]trim=start={a:.4f}:end={b:.4f},setpts=PTS-STARTPTS[c{index}]"
        )
    labels = "".join(f"[c{i}]" for i in range(len(keeps)))
    parts.append(f"{labels}concat=n={len(keeps)}:v=1:a=0[cut]")
    return ";".join(parts)


def mark_map(keeps: list[tuple[float, float]]):
    """original time -> rendered time, and the rendered length."""
    offsets = []
    total = 0.0
    for a, b in keeps:
        offsets.append((a, b, total))
        total += b - a

    def at(time_: float) -> float:
        for a, b, offset in offsets:
            if time_ < a:
                return offset
            if time_ <= b:
                return offset + (time_ - a)
        return total

    return at, total


def encoder(codec: str, bitrate: int) -> list[str]:
    """H.264 where the build has it; Fedora's ffmpeg-free ships openh264, not x264.

    VP9 buys about a third of the size at the same quality and every Android 12
    device decodes it; it is what a bundled asset wants. H.264 stays the default
    because it plays everywhere without questions.
    """
    out = subprocess.run(["ffmpeg", "-hide_banner", "-encoders"],
                         capture_output=True, text=True).stdout
    if codec == "vp9":
        if " libvpx-vp9 " not in out:
            sys.exit("this ffmpeg build has no libvpx-vp9")
        return ["-c:v", "libvpx-vp9", "-crf", "38", "-b:v", "0", "-row-mt", "1"]
    if bitrate:
        return ["-c:v", "libopenh264", "-b:v", f"{bitrate}k", "-profile:v", "high"]
    if " libx264 " in out:
        return ["-c:v", "libx264", "-preset", "slow", "-crf", "25"]
    if " libopenh264 " in out:
        return ["-c:v", "libopenh264", "-b:v", "3M", "-profile:v", "high"]
    sys.exit("no H.264 encoder in this ffmpeg build (need libx264 or libopenh264)")


def render(raw: Path, events_path: Path, out: Path, fps: int,
           width: int = 0, bitrate: int = 0, codec: str = "h264",
           cut_from: float = 0.0, seconds: float = 0.0, gif: bool = False) -> None:
    accent = ass_colour(ACCENT_RGB)
    band_hex = "".join(f"{c:02X}" for c in BAND_RGB)
    data = json.loads(events_path.read_text())
    t0 = data["t0"]
    events = data["events"]
    raw_duration = (events[-1]["t"] - t0) + 0.8
    keeps = plan_keeps(events, t0, raw_duration)
    to_render, duration = mark_map(keeps)

    def at(event: dict) -> float:
        return to_render(event["t"] - t0 + INPUT_LEAD)

    lines: list[str] = []
    captions = [e for e in events if e["kind"] == "caption"]
    for index, caption in enumerate(captions):
        start = at(caption) - 0.25
        end = at(captions[index + 1]) - 0.1 if index + 1 < len(captions) else duration
        if end <= start:
            continue
        number, title = caption["step"], caption["title"]
        sub = caption["sub"]
        lines.append(
            f"Dialogue: 0,{ass_time(start)},{ass_time(end)},Step,,0,0,0,,"
            f"{{\\an7\\pos(64,{PHONE_H + 52})\\fad(140,140)\\fs58\\c&H{accent}&\\b1}}"
            f"{number}"
        )
        lines.append(
            f"Dialogue: 0,{ass_time(start)},{ass_time(end)},Step,,0,0,0,,"
            f"{{\\an7\\pos(128,{PHONE_H + 36})\\fad(140,140)\\b1}}{ass_text(title)}"
        )
        lines.append(
            f"Dialogue: 0,{ass_time(start)},{ass_time(end)},Sub,,0,0,0,,"
            f"{{\\an7\\pos(130,{PHONE_H + 118})\\fad(140,140)}}{ass_text(sub)}"
        )

    for event in events:
        if event["kind"] != "tap":
            continue
        start = at(event)
        x, y = event["x"], event["y"]
        # A contact dot plus two rings on staggered fades: a wave that reads as
        # "touch here" without scaling a drawing, which libass fills in solid.
        lines.append(
            f"Dialogue: 3,{ass_time(start)},{ass_time(start + 0.45)},Dot,,0,0,0,,"
            f"{{\\an5\\pos({x},{y})\\bord0\\1c&H{accent}&\\1a&H18&"
            f"\\shad0\\fad(50,240)\\p1}}{circle(26)}"
        )
        for index, (radius, border, delay, hold) in enumerate(
            ((34, 11, 0.00, 0.30), (58, 9, 0.12, 0.34))
        ):
            lines.append(
                f"Dialogue: 2,{ass_time(start + delay)},{ass_time(start + delay + hold)},"
                f"Ring,,0,0,0,,"
                f"{{\\an5\\pos({x},{y})\\bord{border}\\1a&HFF&\\3c&H{accent}&"
                f"\\3a&H10&\\shad0\\fad(60,{int(hold * 1000 * 0.7)})"
                f"\\p1}}{circle(radius)}"
            )

    for event in events:
        if event["kind"] != "swipe":
            continue
        start = at(event)
        x1, y1, x2, y2 = event["x1"], event["y1"], event["x2"], event["y2"]
        span = event["duration"]
        # The finger travels as a dot; a translucent trail runs a beat behind it.
        # A soft, slightly larger ghost a blink behind the dot: the smear of a
        # finger in motion, not a second finger.
        lag = 0.045
        lines.append(
            f"Dialogue: 2,{ass_time(start + lag)},{ass_time(start + span + 0.25)},"
            f"Trail,,0,0,0,,"
            f"{{\\an5\\bord0\\1c&H{accent}&\\1a&H82&\\shad0\\fad(60,180)"
            f"\\p1\\move({x1},{y1},{x2},{y2},0,{int(span * 1000)})}}{circle(38)}"
        )
        lines.append(
            f"Dialogue: 3,{ass_time(start)},{ass_time(start + span + 0.35)},Dot,,0,0,0,,"
            f"{{\\an5\\bord0\\1c&H{accent}&\\1a&H10&\\shad0\\fad(40,220)\\p1"
            f"\\move({x1},{y1},{x2},{y2},0,{int(span * 1000)})}}{circle(30)}"
        )

    for event in events:
        if event["kind"] != "highlight":
            continue
        start = at(event)
        x1, y1, x2, y2 = event["x1"], event["y1"], event["x2"], event["y2"]
        lines.append(
            f"Dialogue: 1,{ass_time(start + 0.2)},{ass_time(start + event['duration'])},"
            f"Mark,,0,0,0,,"
            f"{{\\an7\\pos({x1},{y1})\\bord6\\1a&HFF&\\3c&H{accent}&\\3a&H20&"
            f"\\fad(200,300)\\p1}}m 0 0 l {x2 - x1} 0 {x2 - x1} {y2 - y1} 0 {y2 - y1}"
        )

    # Progress line across the top of the band.
    lines.append(
        f"Dialogue: 4,0:00:00.00,{ass_time(duration)},Bar,,0,0,0,,"
        f"{{\\an7\\pos(0,{PHONE_H})\\bord0\\1c&H{accent}&\\p1\\fscx0.01"
        f"\\t(0,{int(duration * 1000)},\\fscx1)}}m 0 0 l {PHONE_W} 0 {PHONE_W} 5 0 5"
    )

    band = ass_colour(BAND_RGB)
    style = "Noto Sans,{size},&H00{p},&H000000FF,&H00" + band + ",&H00000000,0,0,0,0,100,100,0,0,1,0,0,{align},0,0,0,1"
    styles = "\n".join([
        "Style: Step," + style.format(size=58, p=ass_colour(TEXT_RGB), align=7),
        "Style: Sub," + style.format(size=34, p=ass_colour(SUB_RGB), align=7),
        "Style: Bar," + style.format(size=10, p=ass_colour(ACCENT_RGB), align=7),
        "Style: Dot," + style.format(size=20, p=ass_colour(ACCENT_RGB), align=5),
        "Style: Ring," + style.format(size=20, p=ass_colour(ACCENT_RGB), align=5),
        "Style: Trail," + style.format(size=20, p=ass_colour(ACCENT_RGB), align=5),
        "Style: Mark," + style.format(size=20, p=ass_colour(ACCENT_RGB), align=7),
    ])
    ass = f"""[Script Info]
ScriptType: v4.00+
PlayResX: {PHONE_W}
PlayResY: {CANVAS_H}
WrapStyle: 2
ScaledBorderAndShadow: yes

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
{styles}

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
""" + "\n".join(lines) + "\n"

    BUILD.mkdir(parents=True, exist_ok=True)
    sub_file = BUILD / "overlay.ass"
    sub_file.write_text(ass)

    out.parent.mkdir(parents=True, exist_ok=True)
    source = cut_filter(keeps)
    filters = (
        source + ";"
        # the emulator paints its own pointer dot at 540,63 into the capture
        f"[cut]split=2[base][patch];"
        f"[patch]crop=100:120:400:0[stamp];"
        f"[base][stamp]overlay=500:0,"
        f"pad={PHONE_W}:{CANVAS_H}:0:0:color=0x{band_hex},"
        f"fps={fps},"
        f"ass={sub_file}"
        + (f",scale={width}:-2:flags=lanczos" if width else "")
        + (f",trim=start={cut_from:.2f},setpts=PTS-STARTPTS" if cut_from else "")
        + (f",trim=duration={seconds:.2f},setpts=PTS-STARTPTS" if seconds else "")
        + "[v]"
    )
    if gif:
        filters += (
            ";[v]split[frames][palette];"
            "[palette]palettegen=stats_mode=diff[colors];"
            "[frames][colors]paletteuse=dither=bayer:bayer_scale=3[out]"
        )
        target = "[out]"
    else:
        target = "[v]"
    subprocess.run([
        "ffmpeg", "-y", "-v", "error", "-i", str(raw), "-an",
        "-filter_complex", filters,
        "-map", target,
        *(["-c:v", "gif", "-loop", "0"] if gif else
          [*encoder(codec, bitrate), "-pix_fmt", "yuv420p"]),
        *( ["-movflags", "+faststart"] if out.suffix == ".mp4" else [] ),
        str(out),
    ], check=True)
    length = duration - cut_from
    if seconds:
        length = min(length, seconds)
    print(f"video: {out}  ({out.stat().st_size / 1e6:.1f} MB, {length:.1f} s)")


# -------------------------------------------------------------------------- main


def default_serial() -> str:
    out = subprocess.run(["adb", "devices"], capture_output=True, text=True).stdout
    for line in out.splitlines()[1:]:
        name, _, state = line.partition("\t")
        if state.strip() == "device" and name.startswith("emulator-"):
            return name
    sys.exit("no booted emulator (adb devices)")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("mode", choices=["record", "render", "all"])
    parser.add_argument("--serial", default=os.environ.get("E2E_SERIAL") or default_serial())
    parser.add_argument("--raw", type=Path, default=BUILD / "raw.webm")
    parser.add_argument("--events", type=Path, default=BUILD / "events.json")
    parser.add_argument("--out", type=Path, default=VIDEO)
    parser.add_argument("--fps", type=int, default=30)
    parser.add_argument("--width", type=int, default=0,
                        help="scale the render down to this width (0 keeps 1080)")
    parser.add_argument("--bitrate", type=int, default=0,
                        help="H.264 bitrate in kbit/s (0 keeps 3M)")
    parser.add_argument("--codec", choices=["h264", "vp9"], default="h264")
    parser.add_argument("--cut-from", type=float, default=0.0,
                        help="drop the first seconds, for a shorter cut")
    parser.add_argument("--seconds", type=float, default=0.0,
                        help="stop after this many seconds of the cut")
    parser.add_argument("--gif", action="store_true",
                        help="write an animated GIF instead of a video")
    parser.add_argument("--keep-app", action="store_true",
                        help="skip the reinstall; the take starts from pm clear only")
    parser.add_argument("--reboot", action="store_true",
                        help="reboot the emulator first; the cleanest starting state")
    args = parser.parse_args()

    if args.mode in ("record", "all"):
        record(args.serial, args.keep_app, args.reboot)
    if args.mode in ("render", "all"):
        render(args.raw, args.events, args.out, args.fps,
               args.width, args.bitrate, args.codec, args.cut_from,
               args.seconds, args.gif)


if __name__ == "__main__":
    main()
