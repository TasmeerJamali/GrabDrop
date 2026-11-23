#!/usr/bin/env python3
"""
End-to-end test: GrabDrop on an Android emulator against the desktop node (cli), through the real UI.

  1. Fresh install state; the phone finds the desktop node from its beacon (or, where the emulator's
     network blocks forwarded UDP, through "Add a phone by address").
  2. Pair for real: both sides show the 6-digit code and confirm.
  3. Phone -> computer: text, a shared photo, a shared link, a hand grab with no tap, then every
     fixture format (84 files), checked byte for byte.
  4. Computer -> phone: every fixture again, caught on the phone (a hand catch with no tap), pulled
     back out of Pictures/Movies/Music/Download/GrabDrop and checked byte for byte, name by name.

Screenshots of each step land in tools/out-e2e-screenshots, or with --screenshots in
docs/screenshots (the ones the README shows). Exit code 0 means every check passed.
Prerequisites: an emulator running, `gradlew :app:installDebug :cli:installDist :core:dumpFixtures`.
With --release, run against an installed release build (skips the debug-only steps: hand frames
and bulk staging). The run switches the device's animations off unless given --animations, which
keeps them on as on a real phone (countdowns then redraw every frame). Without hand gestures (no camera, or Android 8, where MediaPipe cannot load)
the hand steps become the no-gesture checks: the app must say to use the buttons, and the
buttons must still grab and catch.
"""
import hashlib
import json
import os
import pathlib
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent.parent
SDK = pathlib.Path(os.environ.get("ANDROID_HOME") or os.path.expandvars(r"%LOCALAPPDATA%\Android\Sdk"))
ADB = str(SDK / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb"))
CLI = str(ROOT / "cli" / "build" / "install" / "grabdrop" / "bin" / ("grabdrop.bat" if os.name == "nt" else "grabdrop"))
OUT = ROOT / "tools" / "out-e2e"
# The README shows docs/screenshots, so only a run given --screenshots writes there.
SHOTS = ROOT / "docs" / "screenshots" if "--screenshots" in sys.argv else ROOT / "tools" / "out-e2e-screenshots"
FIXTURES = ROOT / "core" / "build" / "fixtures"
PKG = "app.grabdrop"
CLI_PORT = 48200
CLI2_PORT = 48201
FORWARD_PORT = 48300
BEACON_PORT = 47361
BEACON_FORWARD_PORT = 47371
VARIANT = "release" if "--release" in sys.argv else "debug"
ANIMATIONS = "--animations" in sys.argv
HAS_CAMERA = True  # set from the device in main()
HAND_GESTURES = True  # a camera, on Android 9 or newer (MediaPipe cannot load on Android 8); set in main()


def hand_sources():
    """Pictures of an open hand and a fist; --hands DIR uses DIR's open* and fist* files instead."""
    if "--hands" in sys.argv:
        d = pathlib.Path(sys.argv[sys.argv.index("--hands") + 1])
        pick = lambda prefix: next(p for p in sorted(d.iterdir()) if p.name.lower().startswith(prefix))
        return {"open": pick("open"), "fist": pick("fist")}
    assets = ROOT / "app" / "src" / "androidTest" / "assets" / "hands"
    return {"open": assets / "right_hands.jpg", "fist": assets / "fist.jpg"}


HAND_SOURCES = hand_sources()
HAND_FILES = {}

results = []
RUNNING = []  # every desktop node this run started; all are stopped on exit


def encode_beacon(device_id, name, port, everyone=False, receiving_off=False):
    """GrabDrop's UDP beacon (docs/PROTOCOL.md section 2)."""
    raw = name.encode("utf-8")[:63]
    flags = (1 if everyone else 0) | (2 if receiving_off else 0)
    return b"GDB1" + bytes([flags]) + port.to_bytes(2, "big") + bytes.fromhex(device_id) + bytes([len(raw)]) + raw


def decode_beacon(data):
    if len(data) < 16 or data[:4] != b"GDB1" or len(data) != 16 + data[15]:
        return None
    return {"flags": data[4], "port": int.from_bytes(data[5:7], "big"), "id": data[7:15].hex(), "name": data[16:].decode("utf-8", "replace")}


class BeaconSender:
    """Announces a desktop node to the emulator every 1.5 s, through the UDP forward into it."""

    def __init__(self, device_id, name, port):
        self.payload = encode_beacon(device_id, name, port)
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        threading.Thread(target=self._run, daemon=True).start()

    def _run(self):
        while True:
            try:
                self.sock.sendto(self.payload, ("127.0.0.1", BEACON_FORWARD_PORT))
            except OSError:
                pass
            time.sleep(1.5)


class BeaconListener:
    """Collects beacons the phone sends straight back to this computer."""

    def __init__(self):
        self.seen = []
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.bind(("127.0.0.1", BEACON_PORT))
        self.sock.settimeout(1.0)
        threading.Thread(target=self._run, daemon=True).start()

    def _run(self):
        while True:
            try:
                data, _ = self.sock.recvfrom(2048)
            except socket.timeout:
                continue
            except OSError:
                return
            b = decode_beacon(data)
            if b:
                self.seen.append(b)

    def wait(self, predicate, timeout):
        deadline = time.time() + timeout
        while time.time() < deadline:
            for b in list(self.seen):
                if predicate(b):
                    return b
            time.sleep(0.3)
        return None


def route_beacons_to_phone():
    """
    Some system images (Android 9's) put the phone's Wi-Fi behind a virtual router of their own,
    inside the emulator, so a beacon forwarded into the emulator stops at that router. This adds
    the port forward a home router would need, sending the beacon port on to the phone's Wi-Fi
    address, so the beacon reaches the app over its Wi-Fi interface. Needs a debuggable image
    (adb root). Returns "direct" when the phone is on the emulator's own network (beacons reach it
    as they are), "forwarded" once the forward is in place, or None when beacons cannot reach it.
    """
    wlan0 = adb("shell", "ip", "-4", "addr", "show", "wlan0", check_rc=False)
    if "inet 10.0.2." in wlan0:
        return "direct"
    phone = re.search(r"inet (\d+\.\d+\.\d+\.\d+)", wlan0)
    if not phone:
        # No Wi-Fi interface at all (older system images): the phone is on the emulator's network itself.
        return "direct" if "inet 10.0.2." in adb("shell", "ip", "-4", "addr", check_rc=False) else None
    if adb("shell", "whoami", check_rc=False).strip() != "root":
        adb("root", check_rc=False)
        time.sleep(3)
        adb("wait-for-device", check_rc=False, timeout=60)
        if adb("shell", "whoami", check_rc=False).strip() != "root":
            return None
    iptables = ["shell", "/vendor/bin/execns", "router", "/system/bin/iptables", "-t", "nat"]
    rule = ["PREROUTING", "-i", "eth0", "-p", "udp", "--dport", str(BEACON_PORT), "-j", "DNAT", "--to-destination", f"{phone.group(1)}:{BEACON_PORT}"]
    if subprocess.run([ADB, *iptables, "-C", *rule], capture_output=True).returncode != 0:
        adb(*iptables, "-A", *rule, check_rc=False)
    return "forwarded" if subprocess.run([ADB, *iptables, "-C", *rule], capture_output=True).returncode == 0 else None


def screen_kept_on():
    """True if a GrabDrop window asks Android to keep the screen on (FLAG_KEEP_SCREEN_ON, 0x80)."""
    out = adb("shell", "dumpsys", "window", "windows", check_rc=False)
    for block in re.split(r"\n\s*Window #\d+ ", out):
        if f"{PKG}/" not in block.split("\n", 1)[0]:
            continue
        if "KEEP_SCREEN_ON" in block:  # Android 10 and newer print the flags by name
            return True
        flags = re.search(r"\bfl=#([0-9a-fA-F]+)", block)  # older versions print them in hex
        if flags and int(flags.group(1), 16) & 0x80:
            return True
    return False


def wait_screen_kept_on(expected, timeout=8):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if screen_kept_on() == expected:
            return True
        time.sleep(0.5)
    return False


def tap_dialog_button(ui, label, done, remembered=None, attempts=4):
    """
    Taps a dialog's [label] button where it is now, with the keyboard down (or where it was read
    before any field had focus, if the screen cannot be read now), until [done] reports the effect.
    A tap that lands where the button was before the keyboard moved it just misses and is retried.
    """
    for _ in range(attempts):
        hide_keyboard()
        nodes = ui.nodes()
        fresh = ui.find(text=label, nodes=nodes) if nodes and not keyboard_shown() else []
        button = fresh[-1] if fresh else remembered
        if button is None:
            time.sleep(1)
            continue
        ui.tap(button)
        if done():
            return True
    return bool(done())


def api_level():
    try:
        return int(adb("shell", "getprop", "ro.build.version.sdk", check_rc=False).strip() or "0")
    except ValueError:
        return 0


def keyboard_shown():
    return "mInputShown=true" in adb("shell", "dumpsys", "input_method", check_rc=False)


def dialog_add_button(ui):
    """The dialog's Add button where it is now, read with the keyboard down; None if the screen cannot be read."""
    nodes = ui.nodes()
    if not any(n.get("text") == "Add a phone by address" for n in nodes) or keyboard_shown():
        return None
    buttons = ui.find(text="Add", nodes=nodes)
    return buttons[-1] if buttons else None


def add_by_address(ui, port, screenshot=None, host="10.0.2.2"):
    """Adds a computer by hand: the Add button, its address (as the emulator sees this computer by default), the port."""
    ui.tap_text("Add")
    ui.wait(15, text="Add a phone by address")
    # Android 9 cannot read the screen while a text field has focus (the blinking cursor never lets
    # it settle), so both fields and the dialog's Add button are located first. Android 8 opens the
    # keyboard with the dialog, and a position read then moves once the keyboard hides, so only a
    # position read with the keyboard down is kept.
    fields, add_button = [], None
    for _ in range(10):
        nodes = ui.nodes()
        fields = ui.find(cls="android.widget.EditText", nodes=nodes)
        buttons = ui.find(text="Add", nodes=nodes)
        if len(fields) >= 2 and buttons:
            add_button = None if keyboard_shown() else buttons[-1]
            break
        time.sleep(0.5)
    ui.tap(fields[0])
    ui.type_text(host)
    adb("shell", "input", "keyevent", "KEYCODE_ENTER")  # the keyboard's Next: on to the port field
    time.sleep(0.6)
    adb("shell", "input", "keyevent", "KEYCODE_MOVE_END")
    for _ in range(6):
        adb("shell", "input", "keyevent", "KEYCODE_DEL")
    ui.type_text(str(port))
    if screenshot:
        shot(screenshot)
    if api_level() < 28:
        # Android 8 keeps bringing the keyboard back over this dialog (the port field keeps focus), so
        # the Add button never stays put. There the dialog is submitted the way a person typing would:
        # the keyboard's Done key on the port field. Android 9 and newer tap the Add button below.
        adb("shell", "input", "keyevent", "KEYCODE_ENTER")
        if wait_gone(ui, "Add a phone by address", 45):
            return
        print("      (the keyboard's Done key did not submit; trying the Add button)", flush=True)
    for attempt in range(3):
        # With the keyboard down, Add is where a fresh reading puts it, or where it was read before
        # any field had focus (Android 9, which cannot read the screen now).
        hide_keyboard()
        retype_if_wrong(ui, host, port)
        add_button = dialog_add_button(ui) or add_button
        if add_button is None:
            print(f"      (cannot see the dialog's Add button with the keyboard down: keyboard shown {keyboard_shown()})", flush=True)
            time.sleep(1)
            continue
        ui.tap(add_button)
        # The dialog shows "Checking" while it reaches the address and closes once the device is added.
        if wait_gone(ui, "Add a phone by address", 45 if attempt == 2 else 15):
            return
        # The tap did not take (a system dialog or the keyboard can swallow it). While the address is
        # being checked the button reads "Checking", so finding "Add" again means it is safe to retry.
        print("      (the dialog's Add did not take; tapping it again)", flush=True)


def retype_if_wrong(ui, host, port):
    """Reads the add-by-address fields back and retypes any that does not say what was typed. A keystroke
    can be lost while a system dialog takes focus (a freshly booted emulator's "System UI isn't
    responding" once turned 10.0.2.2 into 0.0.2.2). A reading that cannot see the fields changes nothing."""
    for want, index in ((host, 0), (str(port), 1)):
        fields = ui.find(cls="android.widget.EditText")
        if len(fields) < 2 or fields[index].get("text") == want:
            continue
        print(f"      (the {'address' if index == 0 else 'port'} field says {fields[index].get('text')!r}, not {want!r}: typing it again)", flush=True)
        ui.tap(fields[index])
        adb("shell", "input", "keyevent", "KEYCODE_MOVE_END")
        for _ in range(len(fields[index].get("text") or "") + 2):
            adb("shell", "input", "keyevent", "KEYCODE_DEL")
        ui.type_text(want)
        hide_keyboard()


def hide_keyboard():
    """Hides the on-screen keyboard if it is showing (Back would otherwise close the screen itself)."""
    if "mInputShown=true" in adb("shell", "dumpsys", "input_method", check_rc=False):
        adb("shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(0.8)


def wait_gone(ui, text, timeout):
    """
    True once a reading of the app's own screen no longer shows [text] as visible text (labels
    only for accessibility do not count: the home screen's Add button is labelled "Add a phone by
    address", the dialog's title). A failed reading proves nothing, and neither does a system
    dialog covering the app (it is dismissed).
    """
    deadline = time.time() + timeout
    while time.time() < deadline:
        nodes = ui.nodes()
        ui.dismiss_system_dialog(nodes)
        if nodes and any(n.get("package") == PKG for n in nodes) and not any(n.get("text") == text for n in nodes):
            return True
        time.sleep(0.5)
    return False


def push_hands():
    """Copies the hand pictures where the debug build's camera stand-in reads them."""
    remote = f"/sdcard/Android/data/{PKG}/files/e2e-hands"
    for name, src in HAND_SOURCES.items():
        HAND_FILES[name] = f"{name}{src.suffix.lower()}"
        adb("push", str(src), f"{remote}/{HAND_FILES[name]}")


def play_hand(sequence):
    """Plays hand pictures in place of the camera (debug builds), e.g. [("open", 1000), ("fist", 1000)]."""
    spec = ",".join(f"{HAND_FILES[name]}:{ms}" for name, ms in sequence)
    adb("shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity", "-a", "app.grabdrop.debug.HAND_FRAMES", "--es", "frames", spec)


def check(name, ok, detail=""):
    results.append((name, bool(ok), detail))
    print(("PASS  " if ok else "FAIL  ") + name + (f"  ({detail})" if detail else ""), flush=True)
    return ok


def adb(*args, check_rc=True, binary=False, timeout=120):
    r = subprocess.run([ADB, *args], capture_output=True, timeout=timeout)
    if check_rc and r.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {r.stderr.decode('utf-8', 'replace')}")
    return r.stdout if binary else r.stdout.decode("utf-8", "replace")


def shot(name):
    SHOTS.mkdir(parents=True, exist_ok=True)
    (SHOTS / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))


class Ui:
    """Finds on-screen elements through the accessibility tree (works with Compose)."""

    last_error = None  # why the latest screen reading failed, or None when it worked

    def nodes(self):
        for _ in range(6):
            raw = adb("exec-out", "uiautomator", "dump", "/dev/tty", check_rc=False)
            start, end = raw.find("<?xml"), raw.rfind("</hierarchy>")
            if start >= 0 and end > start:
                root = ET.fromstring(raw[start:end + len("</hierarchy>")])
                self.last_error = None
                return list(root.iter("node"))
            self.last_error = " ".join(raw.split())[:160] or "no output"
            time.sleep(0.7)
        return []

    @staticmethod
    def center(node):
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
        return (x1 + x2) // 2, (y1 + y2) // 2

    def find(self, text=None, contains=None, desc=None, cls=None, nodes=None):
        found = []
        for n in nodes if nodes is not None else self.nodes():
            t, d = n.get("text", ""), n.get("content-desc", "")
            if text is not None and text not in (t, d):
                continue
            if contains is not None and contains not in t and contains not in d:
                continue
            if desc is not None and d != desc:
                continue
            if cls is not None and n.get("class") != cls:
                continue
            found.append(n)
        return found

    def wait(self, timeout=30, **kw):
        deadline = time.time() + timeout
        while time.time() < deadline:
            nodes = self.nodes()
            hits = self.find(nodes=nodes, **kw)
            if hits:
                return hits
            self.dismiss_system_dialog(nodes)
            time.sleep(0.6)
        if self.last_error:
            # A wait that never read the screen says so, instead of looking like a missing element.
            print(f"      (the screen could not be read: {self.last_error})", flush=True)
        return []

    def dismiss_system_dialog(self, nodes):
        """A loaded emulator sometimes shows Android's own "X isn't responding" dialog over the app; choose Wait."""
        titles = [n.get("text", "") for n in nodes if "isn't responding" in n.get("text", "")]
        if titles:
            wait_buttons = self.find(text="Wait", nodes=nodes)
            if wait_buttons:
                print(f"      (dismissed Android's dialog: \"{titles[0]}\")", flush=True)
                self.tap(wait_buttons[0])

    def tap(self, node):
        x, y = self.center(node)
        adb("shell", "input", "tap", str(x), str(y))
        time.sleep(0.6)

    def tap_text(self, text, timeout=30, last=False):
        hits = self.wait(timeout, text=text)
        if not hits:
            # Leave evidence of what the screen showed instead: a screenshot and every text on it.
            try:
                shot("failed-tap-" + re.sub(r"[^A-Za-z0-9]+", "-", text))
                seen = [n.get("text") or n.get("content-desc") for n in self.nodes() if n.get("text") or n.get("content-desc")]
                print(f"      (instead of '{text}' the screen showed: {' | '.join(seen)[:700]})", flush=True)
            except Exception as e:
                print(f"      (the screen could not be captured: {e})", flush=True)
            raise RuntimeError(f"'{text}' not on screen")
        self.tap(hits[-1] if last else hits[0])

    @staticmethod
    def type_text(s):
        adb("shell", "input", "text", s.replace(" ", "%s"))
        time.sleep(0.4)


class Cli:
    """Runs the desktop node and collects its JSON-line events."""

    def __init__(self, args):
        env = dict(os.environ)
        env.setdefault("JAVA_HOME", str(pathlib.Path.home() / "Desktop" / "FitBook" / "work" / "android-tools" / "jdk-17.0.20.1+1"))
        self.events = []
        self.errors = []
        self.proc = subprocess.Popen([CLI, *args], stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env)
        RUNNING.append(self)
        threading.Thread(target=self._read, daemon=True).start()
        threading.Thread(target=self._drain_stderr, daemon=True).start()

    def _read(self):
        for line in self.proc.stdout:
            try:
                event = json.loads(line.decode("utf-8", "replace"))
            except ValueError:
                continue
            if isinstance(event, dict):
                event["_at"] = time.time()  # when this computer heard it, for checks that time a step
            self.events.append(event)

    def _drain_stderr(self):
        # A full stderr pipe would block the node, so keep reading it.
        for line in self.proc.stderr:
            self.errors.append(line.decode("utf-8", "replace").rstrip())

    def wait(self, predicate, timeout=60):
        deadline = time.time() + timeout
        while time.time() < deadline:
            for e in list(self.events):
                if predicate(e):
                    return e
            if self.proc.poll() is not None and not any(predicate(e) for e in self.events):
                return None
            time.sleep(0.3)
        return None

    def stop(self):
        if self.proc.poll() is not None:
            return
        if os.name == "nt":
            # grabdrop.bat starts java as a child; terminating the .bat alone leaves java holding the port.
            subprocess.run(["taskkill", "/T", "/F", "/PID", str(self.proc.pid)], capture_output=True)
        else:
            self.proc.terminate()
        try:
            self.proc.wait(10)
        except subprocess.TimeoutExpired:
            self.proc.kill()


def sha(path):
    return hashlib.sha256(pathlib.Path(path).read_bytes()).hexdigest()


def strip_dup(name):
    """'photo (2).jpg' -> 'photo.jpg' (MediaStore numbers duplicates)."""
    return re.sub(r" \(\d+\)(?=\.[^.]+$|$)", "", name)


def main():
    if not FIXTURES.joinpath("manifest.json").is_file():
        sys.exit("Run gradlew :core:dumpFixtures first")
    manifest = json.loads(FIXTURES.joinpath("manifest.json").read_text("utf-8"))
    if OUT.exists():
        shutil.rmtree(OUT)
    (OUT / "received").mkdir(parents=True)
    ui = Ui()

    # ---------------------------------------------------------------- fresh state
    beacon_route = route_beacons_to_phone()  # first: it may restart adb as root
    if f"package:{PKG}" not in adb("shell", "pm", "list", "packages", PKG).split():
        sys.exit(f"{PKG} is not installed. Install it first (connectedAndroidTest uninstalls it when it finishes).")
    for key in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        adb("shell", "settings", "put", "global", key, "1" if ANIMATIONS else "0")
    adb("shell", "am", "force-stop", PKG)
    adb("shell", "pm", "clear", PKG)
    global HAS_CAMERA, HAND_GESTURES
    api = int((adb("shell", "getprop", "ro.build.version.sdk").strip() or "0"))
    cameras = re.search(r"Number of camera devices: (\d+)", adb("shell", "dumpsys", "media.camera", check_rc=False))
    HAS_CAMERA = cameras is None or int(cameras.group(1)) > 0
    HAND_GESTURES = HAS_CAMERA and api >= 28
    print(f"      device: Android API {api}, {VARIANT} build, {'with a camera' if HAS_CAMERA else 'no camera'}" + ('' if HAND_GESTURES or not HAS_CAMERA else ', hand gestures need Android 9')
          + (", animations on" if ANIMATIONS else ", animations off"))
    permissions = ["android.permission.CAMERA", "android.permission.POST_NOTIFICATIONS", "android.permission.NEARBY_WIFI_DEVICES"]
    if api <= 28:
        # Android 8/9 save into the shared folders only with both, which is what the storage dialog grants.
        permissions += ["android.permission.READ_EXTERNAL_STORAGE", "android.permission.WRITE_EXTERNAL_STORAGE"]
    for p in permissions:
        adb("shell", "pm", "grant", PKG, p, check_rc=False)
    adb("shell", "content", "delete", "--uri", "content://media/external/file", "--where", "relative_path LIKE '%GrabDrop/%'", check_rc=False)
    adb("shell", "rm", "-rf", "/sdcard/Pictures/GrabDrop", "/sdcard/Movies/GrabDrop", "/sdcard/Music/GrabDrop", "/sdcard/Download/GrabDrop", check_rc=False)

    cli = Cli(["serve", "--port", str(CLI_PORT), "--name", "Desk", "--dir", str(OUT / "received"), "--state", str(OUT / "cli-state"),
               "--auto-pair", "--auto-claim-ms", "400", "--no-beacons"])
    try:
        ready = cli.wait(lambda e: e.get("event") == "ready", 60)
        if not check("desktop node starts on the requested port", ready and ready.get("port") == CLI_PORT,
                     f"ready={ready} stderr={' | '.join(cli.errors[-3:])}"):
            raise RuntimeError(f"desktop node did not start on port {CLI_PORT}")
        adb("shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity")
        check("app opens on the home screen", ui.wait(60, text="Pick something to grab"))
        shot("01-home")

        # ------------------------------------------------------------ automatic discovery, then pairing
        # The emulator sits behind its own virtual router, so beacons on this computer's network never
        # reach it. Forwarding UDP into the emulator delivers this script's beacons to the app exactly
        # as another device's beacon arrives over Wi-Fi; the app's direct answer comes back out to
        # 10.0.2.2, which is this computer.
        adb("emu", "redir", "add", f"udp:{BEACON_FORWARD_PORT}:{BEACON_PORT}", check_rc=False)
        replies = BeaconListener()
        BeaconSender(ready["deviceId"], "Desk", CLI_PORT)
        discovered = ui.wait(30, text="Desk") and ui.wait(5, text="Tap to pair")
        # Some system images put the phone's Wi-Fi behind a virtual router of their own (addresses
        # outside 10.0.2.x); route_beacons_to_phone() forwards the beacon port through it where the
        # image allows root. Only where it cannot is the desktop added by its address instead.
        if beacon_route == "forwarded":
            print("      (this emulator's Wi-Fi sits behind its own virtual router: the beacon port is forwarded")
            print("       through it to the phone's Wi-Fi address, as a home router's port forward would)")
        if discovered or beacon_route:
            check("the desktop appears in nearby devices on its own, from its beacon", discovered)
            shot("03-nearby")
            reply = replies.wait(lambda b: b["port"] == 47362, 20)
            check("the phone answers a new device with its own beacon", reply, reply and f"{reply['name']} on port {reply['port']}")
        else:
            print("      (this emulator's virtual Wi-Fi router does not pass forwarded UDP to the phone, so beacon")
            print("       discovery cannot be tested here; the desktop is added by its address instead)")
            add_by_address(ui, CLI_PORT)
            check("the desktop appears in nearby devices once added by its address", ui.wait(30, text="Desk") and ui.wait(5, text="Tap to pair"))
            shot("03-nearby")
        ui.tap_text("Desk")
        ui.tap_text("Pair")
        check("pairing code dialog", ui.wait(30, text="They match"))
        shot("04-pairing-code")
        pairing = cli.wait(lambda e: e.get("event") == "pairing", 10)
        code_on_phone = [n.get("text") for n in ui.find(contains=" ") if re.fullmatch(r"\d{3} \d{3}", n.get("text", ""))]
        check("both sides show the same code", pairing and code_on_phone and pairing["code"] == code_on_phone[0],
              f"phone {code_on_phone[:1]} desktop {pairing and pairing['code']}")
        ui.tap_text("They match")
        check("pairing completes on the desktop", cli.wait(lambda e: e.get("event") == "pairing_finished" and e.get("success"), 30))
        check("phone shows the desktop as paired", ui.wait(30, text="Paired"))

        # ------------------------------------------------------------ add by address (a second computer)
        cli2 = Cli(["serve", "--port", str(CLI2_PORT), "--name", "Desk 2", "--dir", str(OUT / "received2"), "--state", str(OUT / "cli2-state"),
                    "--auto-pair", "--no-beacons"])
        cli2.wait(lambda e: e.get("event") == "ready", 60)
        add_by_address(ui, CLI2_PORT, screenshot="02-add-by-address")
        check("a computer added by its address appears as well", ui.wait(30, text="Desk 2"))
        cli2.stop()

        # ------------------------------------------------------------ phone -> computer: text
        message = "Hello from the emulator https://example.com/grab"
        ui.tap_text("Text")
        ui.wait(10, text="Text or link")
        # Android 9 cannot read the screen while the field has focus, so the button is located first,
        # but only kept if the keyboard was down (Android 8 opens it with the composer, and the button
        # moves once it hides).
        field = ui.wait(10, cls="android.widget.EditText")[0]
        remembered = None if keyboard_shown() else (ui.find(text="Ready to grab") or [None])[-1]
        ui.tap(field)
        ui.type_text(message)
        check("text is staged", tap_dialog_button(ui, "Ready to grab", lambda: ui.wait(8, text="Grab"), remembered))
        check("while something waits to be grabbed, the screen is kept on", wait_screen_kept_on(True))
        shot("05-staged-text")
        ui.tap_text("Grab")
        e = cli.wait(lambda e: e.get("event") == "item" and e.get("text") == message, 60)
        check("desktop receives the text exactly", e, e and e.get("name"))
        check("text transfer completes", cli.wait(lambda e: e.get("event") == "transfer_finished" and e.get("state") == "COMPLETED", 30))
        check("the phone's stage empties once the text is delivered", ui.wait(20, text="Pick something to grab"))
        check("once nothing is waiting, the phone's own screen timeout applies again", wait_screen_kept_on(False))
        time.sleep(2)

        # ------------------------------------------------------------ share sheet: another app's file
        photo = next(m for m in manifest if m["expectedName"] == "photo.jpg")
        shared_name = "gd-share-test.jpg"
        adb("shell", "rm", "-f", f"/sdcard/Pictures/{shared_name}", check_rc=False)
        adb("push", str(FIXTURES / photo["dir"] / photo["file"]), f"/sdcard/Pictures/{shared_name}")
        media_id = None
        for attempt in range(20):
            out = adb("shell", "content", "query", "--uri", "content://media/external/images/media", "--projection", "_id",
                      "--where", f"\"_display_name='{shared_name}'\"", check_rc=False)
            found = re.findall(r"_id=(\d+)", out)
            if found:
                media_id = found[-1]
                break
            if attempt == 3:
                adb("shell", "am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE", "-d", f"file:///sdcard/Pictures/{shared_name}", check_rc=False)
            time.sleep(1)
        check("shared photo is in the phone's gallery", media_id, f"id {media_id}")
        shared_uri = f"content://media/external/images/media/{media_id}"

        # Without a read grant the app must say so instead of staging something it cannot send. (On
        # Android 8/9 the storage permission makes every photo readable, so there is nothing to refuse.)
        if api >= 29:
            adb("shell", "am", "start", "-a", "android.intent.action.SEND", "-t", "image/jpeg", "--eu", "android.intent.extra.STREAM", shared_uri,
                "-n", f"{PKG}/.ui.MainActivity")
            check("an unreadable share is refused with a message", ui.wait(20, text="That couldn't be opened"))
            shot("05b-unreadable-share")
            time.sleep(4)

        # A sending app's startActivity copies EXTRA_STREAM into the intent's clip data so the read grant
        # covers it; `am start` skips that step, so the URI also goes in as the data the grant applies to.
        adb("shell", "am", "start", "-a", "android.intent.action.SEND", "-t", "image/jpeg", "-d", shared_uri,
            "--eu", "android.intent.extra.STREAM", shared_uri, "--grant-read-uri-permission", "-n", f"{PKG}/.ui.MainActivity")
        check("a shared photo is staged under its own name", ui.wait(30, text=shared_name))
        shot("05c-shared-photo")
        done_before = len([x for x in cli.events if x.get("event") == "transfer_finished"])
        ui.tap_text("Grab")
        e = cli.wait(lambda e: e.get("event") == "item" and e.get("name") == shared_name, 60)
        check("desktop receives the shared photo byte for byte", e and sha(e["path"]) == photo["sha256"], e and e.get("path"))
        check("shared photo transfer completes", cli.wait(lambda e: e.get("event") == "transfer_finished" and e.get("state") == "COMPLETED"
                                                          and [x for x in cli.events if x.get("event") == "transfer_finished"].index(e) >= done_before, 30))
        check("the stage empties once the photo is delivered", ui.wait(20, text="Pick something to grab"))
        time.sleep(2)

        # ------------------------------------------------------------ share sheet: a link from a browser
        link = "https://example.com/shared?from=browser&x=1"
        adb("shell", "am", "start", "-a", "android.intent.action.SEND", "-t", "text/plain", "--es", "android.intent.extra.TEXT", f"'{link}'",
            "-n", f"{PKG}/.ui.MainActivity")
        check("a shared link is staged", ui.wait(30, contains="example.com/shared"))
        ui.tap_text("Grab")
        e = cli.wait(lambda e: e.get("event") == "item" and e.get("text") == link, 60)
        check("desktop receives the shared link exactly", e, e and e.get("name"))
        time.sleep(3)

        if VARIANT == "release":
            print("      (release build: the debug-only steps, a hand on camera and bulk staging, are skipped)")
        elif not HAND_GESTURES:
            reason = "this device has no camera" if not HAS_CAMERA else "hand gestures need Android 9"
            print(f"      ({reason}: the hand steps become the no-gesture checks)")
            phrase = "Grabbed with the button on a phone without hand gestures"
            adb("shell", "am", "start", "-a", "android.intent.action.SEND", "-t", "text/plain", "--es", "android.intent.extra.TEXT", f"'{phrase}'",
                "-n", f"{PKG}/.ui.MainActivity")
            ui.wait(30, contains=phrase)
            check("without hand gestures the app says to use the button", ui.wait(20, contains="Use the button"))
            ui.tap_text("Grab")
            e = cli.wait(lambda e: e.get("event") == "item" and e.get("text") == phrase, 30)
            check("without hand gestures the Grab button still sends it", e, e and e.get("name"))
            check("the stage empties after the button grab", ui.wait(20, text="Pick something to grab"))
            time.sleep(2)
            phone_to_desktop_bulk(ui, cli, manifest)
        else:
            # ------------------------------------------------------------ a real hand grabs
            push_hands()
            phrase = "Grabbed with a closed hand"
            adb("shell", "am", "start", "-a", "android.intent.action.SEND", "-t", "text/plain", "--es", "android.intent.extra.TEXT", f"'{phrase}'",
                "-n", f"{PKG}/.ui.MainActivity")
            ui.wait(30, contains=phrase)
            time.sleep(2)  # hand tracking starts once something is staged
            play_hand([("open", 1000), ("fist", 1000)])
            e = cli.wait(lambda e: e.get("event") == "item" and e.get("text") == phrase, 30)
            check("an open hand closing over the phone grabs, and the computer gets it (no tap)", e, e and e.get("name"))
            check("the stage empties after the hand-grabbed drop", ui.wait(20, text="Pick something to grab"))
            time.sleep(2)
            phone_to_desktop_bulk(ui, cli, manifest)

        # ------------------------------------------------------------ computer -> phone
        computer_to_phone(ui, manifest)
        share_lands_on_home(ui)
        licenses_screen(ui)
    finally:
        for c in RUNNING:
            c.stop()
        adb("forward", "--remove", f"tcp:{FORWARD_PORT}", check_rc=False)
        adb("emu", "redir", "del", f"udp:{BEACON_FORWARD_PORT}", check_rc=False)

    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    return 0 if not failed else 1


def phone_to_desktop_bulk(ui, cli, manifest):
    """Every fixture format from the phone to the desktop (uses the debug build's staging hook)."""
    remote = f"/sdcard/Android/data/{PKG}/files/e2e"
    adb("shell", "mkdir", "-p", remote, check_rc=False)
    for m in manifest:
        adb("push", str(FIXTURES / m["dir"] / m["file"]), f"{remote}/{m['dir']}/{m['file']}", timeout=60)
    adb("shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity", "-a", "app.grabdrop.debug.STAGE_DIR")
    if not check(f"{len(manifest)} files staged", ui.wait(60, contains=f"{len(manifest)} items")):
        log = adb("logcat", "-d", "-s", "GrabDrop:I", check_rc=False)
        print("      app log: " + " | ".join(l.strip() for l in log.splitlines()[-3:]))
        return
    shot("06-staged-files")
    before = len([e for e in cli.events if e.get("event") == "transfer_finished"])
    ui.tap_text("Grab")
    shot("07-holding")
    done = cli.wait(lambda e: e.get("event") == "transfer_finished" and [x for x in cli.events if x.get("event") == "transfer_finished"].index(e) >= before, 240)
    check("bulk transfer to the desktop completes", done and done.get("state") == "COMPLETED", done and f"{done.get('done')} done, {done.get('failed')} failed")
    received = {p.name: p for p in (OUT / "received").iterdir() if p.is_file()}
    bad = [m["expectedName"] for m in manifest if m["expectedName"] not in received or sha(received[m["expectedName"]]) != m["sha256"]]
    check("every format arrives on the desktop byte for byte", not bad, ", ".join(bad[:8]))
    time.sleep(3)


def computer_to_phone(ui, manifest):
    """Every fixture format from the desktop to the phone, caught in the app and pulled back out."""
    adb("forward", f"tcp:{FORWARD_PORT}", "tcp:47362")
    src = OUT / "send-src"
    shutil.copytree(FIXTURES, src)
    (src / "manifest.json").unlink()
    sender = Cli(["send", "--to", f"127.0.0.1:{FORWARD_PORT}", "--name", "Desk", "--state", str(OUT / "cli-state"), str(src)])
    check("phone shows the catch sheet", ui.wait(60, text="Catch"))
    check("while a catch is offered, the screen is kept on", wait_screen_kept_on(True, timeout=4))
    shot("08-catch-sheet")
    if not HAND_GESTURES:
        check("without hand gestures the catch sheet says to tap Catch", ui.wait(15, contains="Tap Catch to take it"))
        ui.tap_text("Catch", last=True)
    elif VARIANT == "debug":
        # A fist, then an open hand, played as camera frames over the catch sheet.
        time.sleep(1.5)
        play_hand([("fist", 800), ("open", 1000)])
        caught = sender.wait(lambda e: e.get("event") == "transfer_started" or (e.get("event") == "outgoing" and e.get("state") in ("CLAIMED", "TRANSFERRING")), 15)
        if not check("a fist opening over the phone catches the drop (no tap)", caught):
            ui.tap_text("Catch", last=True)
    else:
        ui.tap_text("Catch", last=True)
    time.sleep(1.5)
    shot("09-receiving")
    sender.proc.wait(300)
    if not check("desktop reports the drop delivered", sender.proc.returncode == 0, f"exit {sender.proc.returncode}"):
        finished = [e for e in sender.events if e.get("event") == "transfer_finished"]
        print("      sender: " + " | ".join(sender.errors[-3:]) + (f" | {finished[-1]}" if finished else ""), flush=True)
    check("phone opens what it caught", ui.wait(60, contains="saved in GrabDrop folders"))
    shot("10-received")
    check_saved_on_phone(manifest, OUT / "phone")


SHARED_FOLDERS = ("Pictures", "Movies", "Music", "Download")


def check_saved_on_phone(manifest, pulled):
    """Pulls every file in the phone's GrabDrop folders back and checks each format arrived byte for byte, in its folder."""
    listing = adb("shell", "find", *[f"/sdcard/{f}/GrabDrop" for f in SHARED_FOLDERS], "-type", "f", check_rc=False)
    phone_files = [l.strip() for l in listing.splitlines() if l.strip().startswith("/sdcard/")]
    pulled.mkdir(parents=True, exist_ok=True)
    by_name = {}
    for i, path in enumerate(phone_files):
        local = pulled / f"{i:03d}"
        adb("pull", path, str(local), timeout=60)
        by_name.setdefault(strip_dup(path.rsplit("/", 1)[1]), []).append((path, sha(local)))
    missing, placed = [], {}
    for m in manifest:
        hits = [p for p, h in by_name.get(m["expectedName"], []) if h == m["sha256"]]
        if not hits:
            missing.append(m["expectedName"])
        else:
            placed[m["expectedName"]] = hits[0].split("/")[2]
    check(f"all {len(manifest)} formats saved on the phone byte for byte", not missing, ", ".join(missing[:10]))
    folders = {}
    for name, folder in placed.items():
        folders.setdefault(folder, []).append(name)
    for folder, names in sorted(folders.items()):
        print(f"      {folder:9s} {len(names):3d}  e.g. {', '.join(sorted(names)[:6])}")
    check("photos land in Pictures", placed.get("photo.jpg") == "Pictures" and placed.get("iphone.heic") == "Pictures")
    check("videos land in Movies", placed.get("clip.mp4") == "Movies")
    check("audio lands in Music", placed.get("song.mp3") == "Music")
    check("documents land in Download", placed.get("report.pdf") == "Download" and placed.get("letter.docx") == "Download")
    check("content decides the folder, not a misleading extension", placed.get("app.ts") == "Download" and placed.get("mislabelled.docx") == "Download",
          f"app.ts in {placed.get('app.ts')}, mislabelled.docx in {placed.get('mislabelled.docx')}")


def share_lands_on_home(ui):
    """
    Something shared to GrabDrop from another app while GrabDrop shows another screen (here, what
    it just caught) must land on the home screen, staged: a grab only works there.
    """
    text = "Shared while GrabDrop showed what it caught"
    adb("shell", "am", "start", "-a", "android.intent.action.SEND", "-t", "text/plain", "--es", "android.intent.extra.TEXT", f"'{text}'",
        "-n", f"{PKG}/.ui.MainActivity")
    check("sharing to GrabDrop from another of its screens lands on the home screen, ready to grab", ui.wait(20, contains=text) and ui.wait(5, text="Grab"))
    remove = ui.wait(10, desc="Remove")
    if remove:
        ui.tap(remove[0])
    check("removing the staged item empties the stage", ui.wait(15, text="Pick something to grab"))


def licenses_screen(ui):
    """Settings > Open-source licenses renders the bundled notices (over 3 MB of text) and scrolls."""
    if not ui.wait(3, text="Pick something to grab"):
        adb("shell", "input", "keyevent", "KEYCODE_BACK")  # from another screen back to the home screen
        time.sleep(1)
    settings = ui.wait(20, desc="Settings")
    if not check("settings opens from the home screen", settings):
        return
    ui.tap(settings[0])
    for _ in range(6):
        if ui.find(text="Open-source licenses"):
            break
        adb("shell", "input", "swipe", "540", "1900", "540", "700", "300")
        time.sleep(0.8)
    ui.tap_text("Open-source licenses")
    check("the open-source licenses open", ui.wait(30, contains="GOOGLE MEDIAPIPE"))
    shot("11-licenses")
    for _ in range(8):
        adb("shell", "input", "swipe", "540", "1900", "540", "300", "120")
    time.sleep(1)
    check("the long notice list scrolls without trouble", ui.wait(10, text="Open-source licenses") and not ui.find(contains="isn't responding"))
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    check("back returns to Settings", ui.wait(10, text="Settings"))
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    check("and then to the home screen", ui.wait(10, text="Pick something to grab"))


if __name__ == "__main__":
    sys.exit(main())
