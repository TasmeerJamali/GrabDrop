#!/usr/bin/env python3
"""
Real-phone check: GrabDrop on a physical Android phone against this computer's desktop companion,
over your real Wi-Fi. The USB cable is only the remote control (installing, reading the screen,
tapping); every GrabDrop byte goes over Wi-Fi.

What it covers that the emulators cannot:
  1. Discovery across a real router: the computer's beacons must reach the phone, and the phone
     must list the computer on its own. Pairing and every transfer then run over that Wi-Fi.
  2. The phone's own front camera seeing a real hand: the person at the phone grabs and catches
     with their hand when asked (up to 4 minutes for a grab, 2 for a catch). In the debug build,
     every frame's hand reading is logged (numbers only) to tools/out-phone/hands-*.log.
  3. All 84 formats in both directions, saved into the phone's real shared folders.
  4. The shipped arm64 APK from dist/ (the emulators run x86_64 builds): it installs over the
     debug build, keeps the pairing, and grabs by hand.

  python tools/phone_check.py [--serial SERIAL] [--keep-app] [--no-hands | --only-catch]

--no-hands skips the three hand steps (grab and catch on the debug build, the grab on the shipped
build, which grabs by button instead): everything else runs, and the person only taps Install.

Needs USB debugging, the phone unlocked and on the same Wi-Fi as this computer, the debug build
(`gradlew :app:assembleDebug :cli:installDist :core:dumpFixtures`) and dist/. Some phones (Xiaomi
among them) refuse simulated taps even with "USB debugging (Security settings)" on; then the
script asks the person at the phone to tap each button and waits for the screen to change. The
script changes no phone settings. At the end it removes the test files it saved on the phone (only
from GrabDrop folders that did not exist before) and uninstalls GrabDrop unless --keep-app.
"""
import importlib.util
import ipaddress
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

HERE = pathlib.Path(__file__).resolve().parent
_spec = importlib.util.spec_from_file_location("e2e", HERE / "e2e_emulator.py")
e2e = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(e2e)

ROOT = e2e.ROOT
OUT = HERE / "out-phone"
PKG = e2e.PKG
PORT = 48600            # the computer's companion; apart from the emulator tests' ports
PHONE_PORT = 47362
DEBUG_APK = ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-arm64-v8a-debug.apk"
SHIPPED_APK = ROOT / "dist" / "GrabDrop-1.0.0-arm64.apk"
GRAB_WAIT_S = 240
CATCH_TTL_MS = 120_000  # the most a drop may wait to be caught (Protocol.MAX_TTL_MS)
NO_HAND = "Hold your open hand over the screen, then make a fist."
check = e2e.check
adb = e2e.adb
TAPS = False            # whether this phone lets the computer tap; set in main()
ONLY_CATCH = "--only-catch" in sys.argv  # install, find, pair, then only the hand catch (and the audit)
NO_HANDS = "--no-hands" in sys.argv  # everything but the hand steps; the shipped build grabs by button
TOUCHSCREEN = None      # the touchscreen's kernel device, for watching real fingers; set in main()
TOUCH_PROVEN = False    # the watcher saw the person's tap on the install prompt, so its "no touch" counts


def say(text):
    """A line for the person at the phone; the run's monitor relays it."""
    print(f"ACTION  {text}", flush=True)


def note(text):
    print(f"      {text}", flush=True)


def shot(name):
    (OUT / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))


def run(*args, timeout=300):
    r = subprocess.run([e2e.ADB, *args], capture_output=True, timeout=timeout)
    return r.returncode, (r.stdout + r.stderr).decode("utf-8", "replace")


def connected():
    r = subprocess.run([e2e.ADB, "get-state"], capture_output=True, text=True, timeout=30)
    return r.stdout.strip() == "device"


def wait_for_phone(timeout=600):
    """A USB cable bumped mid-gesture drops the connection; wait for it to come back."""
    return wait_until(connected, timeout, "The phone's USB connection dropped: unplug and replug the cable (allow USB debugging if asked).", every=2)


# Every screen reading and adb call first waits out a dropped USB connection, so a bumped cable
# pauses the run instead of failing checks that could not see the screen.
_screen_reading = e2e.Ui.nodes
_raw_adb = e2e.adb


def _nodes_when_connected(self):
    if not connected():
        wait_for_phone()
    return _screen_reading(self)


def _adb_when_connected(*args, **kw):
    for attempt in range(5):
        if not connected():
            wait_for_phone()
        try:
            return _raw_adb(*args, **kw)
        except RuntimeError as e:
            # A loose cable can drop the phone between the check above and the call itself.
            if attempt == 4 or not any(s in str(e) for s in ("not found", "offline", "no devices")):
                raise
            time.sleep(2)


def steadily_connected(seconds=5):
    """True once the phone has stayed connected for [seconds] in a row (a loose cable flaps)."""
    if not connected():
        return False
    deadline = time.time() + seconds
    while time.time() < deadline:
        time.sleep(1)
        if not connected():
            return False
    return True


e2e.Ui.nodes = _nodes_when_connected
e2e.adb = _adb_when_connected
adb = _adb_when_connected


def pick_serial():
    if "--serial" in sys.argv:
        return sys.argv[sys.argv.index("--serial") + 1]
    out = subprocess.run([e2e.ADB, "devices"], capture_output=True, text=True).stdout
    phones = [l.split()[0] for l in out.splitlines()[1:] if l.strip().endswith("device") and not l.startswith("emulator-")]
    if len(phones) != 1:
        sys.exit(f"Connect exactly one phone (found {phones or 'none'}), or pass --serial.")
    return phones[0]


def wait_until(condition, timeout, prompt=None, every=1.0):
    """True once [condition] holds within [timeout] seconds; asks the person ([prompt]) if it does not yet."""
    if condition():
        return True
    if prompt:
        say(prompt)
    deadline = time.time() + timeout
    while time.time() < deadline:
        time.sleep(every)
        if condition():
            return True
    return False


def press(ui, label, until, prompt, timeout=180, last=False):
    """Taps [label], or where the phone refuses simulated taps asks the person to ([prompt]). True once [until] holds."""
    if TAPS:
        try:
            ui.tap_text(label, timeout=15, last=last)
        except RuntimeError:
            pass
        return wait_until(until, 30)
    return wait_until(until, timeout, prompt)


def unlocked():
    power = adb("shell", "dumpsys", "power", check_rc=False)
    window = adb("shell", "dumpsys", "window", check_rc=False)
    return "mWakefulness=Awake" in power and "isKeyguardShowing=true" not in window


def can_tap():
    code, out = run("shell", "input", "keyevent", "KEYCODE_WAKEUP", timeout=30)
    return code == 0 and "SecurityException" not in out and "INJECT_EVENTS" not in out


def wifi_address():
    m = re.search(r"inet (\d+\.\d+\.\d+\.\d+)/(\d+)", adb("shell", "ip", "-4", "addr", "show", "wlan0", check_rc=False))
    return (m.group(1), int(m.group(2))) if m else None


def phone_address_now(previous):
    """The phone's Wi-Fi address right now. A phone moves between a router's 2.4 and 5 GHz networks on
    its own and can come back with a new address (the Xiaomi did mid-run), so every send asks again.
    GrabDrop itself follows the move through the phone's beacons; the computer's `send --to` cannot."""
    now = wifi_address()
    ip = now[0] if now else previous
    if ip != previous:
        note(f"(the phone's Wi-Fi address changed from {previous} to {ip}; the computer now sends to the new one)")
    return ip


def computer_address_toward(ip):
    """This computer's own address on the route to [ip]."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect((ip, PHONE_PORT))
        return s.getsockname()[0]
    finally:
        s.close()


def same_subnet(a, b, prefix):
    to_int = lambda ip: int.from_bytes(socket.inet_aton(ip), "big")
    mask = (0xFFFFFFFF << (32 - prefix)) & 0xFFFFFFFF
    return to_int(a) & mask == to_int(b) & mask


def install(apk, label):
    say(f"If the phone asks whether to install GrabDrop ({label}) via USB, tap Install.")
    code, out = run("install", "-r", "-g", str(apk), timeout=300)
    if "INSTALL_FAILED_USER_RESTRICTED" in out:
        say("The phone refused the install: turn on Developer options > Install via USB, then run this again.")
    return "Success" in out, out.strip().splitlines()[-1] if out.strip() else ""


def camera_granted():
    return "android.permission.CAMERA: granted=true" in adb("shell", "dumpsys", "package", PKG, check_rc=False)


def requested_permissions():
    out = adb("shell", "dumpsys", "package", PKG, check_rc=False)
    if "requested permissions:" not in out:
        return []
    section = out.split("requested permissions:", 1)[1].split("install permissions:", 1)[0]
    return sorted(set(re.findall(r"android\.permission\.[A-Z_]+", section)))


def no_bluetooth(label):
    perms = requested_permissions()
    check(f"{label}: GrabDrop asks for no Bluetooth permission (it uses none)", perms and not any("BLUETOOTH" in p for p in perms),
          f"{len(perms)} permissions requested: {', '.join(p.split('.')[-1] for p in perms)}")


def app_uid():
    """GrabDrop's Linux user id. `pm list packages -U` prints it (it matches by substring, so the line is
    matched whole); the package dump is the fallback: it says userId= up to Android 15 and appId= on 16."""
    for line in adb("shell", "pm", "list", "packages", "-U", PKG, check_rc=False).splitlines():
        m = re.fullmatch(rf"package:{re.escape(PKG)} uid:(\d+)(,\d+)*", line.strip())
        if m:
            return m.group(1)
    m = re.search(r"\b(?:appId|userId)=(\d+)", adb("shell", "dumpsys", "package", PKG, check_rc=False))
    return m.group(1) if m else None


def on_local_network(ip):
    a = ipaddress.ip_address(ip)
    return a.is_private or a.is_link_local or a.is_loopback or a.is_multicast


def traffic_by_network(uid):
    """GrabDrop's bytes so far as Android itself counts them, per kind of network: {"Wi-Fi": n, "mobile data": n}.
    Android keeps these per app and network; a forced poll first brings the counts up to the moment."""
    run("shell", "dumpsys", "netstats", "--poll", timeout=60)
    code, out = run("shell", "dumpsys", "netstats", "detail", timeout=120)
    if code != 0 or "UID stats:" not in out:
        return None
    section = out.split("UID stats:", 1)[1].split("UID tag stats:", 1)[0]
    totals, kind = {"Wi-Fi": 0, "mobile data": 0, "other": 0}, None
    for line in section.splitlines():
        # The network's name sits inside the ident and may hold any character, hence the anchor on "] uid=".
        # Newer Android versions write some Wi-Fi idents as type=-1, so the transport decides (0 cellular, 1 Wi-Fi).
        m = re.search(r"ident=\[\{.*\] uid=(-?\d+) set=", line)
        if m:
            # Without a transport (some versions, the Android 16 emulator), the type says it: 0 mobile, 1 Wi-Fi.
            transport = re.search(r"transports=\{(\d+)", line) or re.search(r"\btype=(\d+)", line)
            kind = None if m.group(1) != uid else {"1": "Wi-Fi", "0": "mobile data"}.get(transport and transport.group(1), "other")
            continue
        b = re.search(r"\brb=(\d+) rp=\d+ tb=(\d+)", line)
        if b and kind:
            totals[kind] += int(b.group(1)) + int(b.group(2))
    return totals


def proc_net_address(h):
    """An address as /proc/net/tcp[6] prints it: hex, 32-bit words in the phone's (little-endian) byte order."""
    if len(h) == 8:
        return socket.inet_ntoa(bytes.fromhex(h)[::-1])
    if len(h) == 32:
        raw = b"".join(bytes.fromhex(h[i:i + 8])[::-1] for i in range(0, 32, 8))
        if raw[:10] == bytes(10) and raw[10:12] == b"\xff\xff":
            return socket.inet_ntoa(raw[12:])  # an IPv4 address carried in IPv6
        return socket.inet_ntop(socket.AF_INET6, raw)
    return None


class ConnectionAudit:
    """Once a second, the remote addresses of GrabDrop's own sockets (TCP, and UDP sockets tied to one
    address), read from the phone's connection tables and matched by GrabDrop's user id."""

    TABLES = ("/proc/net/tcp", "/proc/net/tcp6", "/proc/net/udp", "/proc/net/udp6")

    def __init__(self):
        self.remote, self.samples, self.uid, self.unreadable = set(), 0, None, None
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()

    def _run(self):
        while not self._stop.is_set():
            try:
                if connected():
                    self.uid = self.uid or app_uid()  # an update keeps the user id, so it is looked up once
                    if self.uid:
                        code, out = run("shell", "cat", *self.TABLES, timeout=30)
                        if code == 0 and "rem_address" in out:
                            self.samples += 1
                            for line in out.splitlines():
                                f = line.split()
                                if len(f) > 7 and f[0].rstrip(":").isdigit() and f[7] == self.uid:
                                    ip = proc_net_address(f[2].split(":")[0])
                                    if ip and not ipaddress.ip_address(ip).is_unspecified:
                                        self.remote.add(ip)
                        else:
                            self.unreadable = " ".join(out.split())[:120] or f"exit {code}"
            except Exception:
                pass  # a dropped cable mid-read; the next sample tries again
            self._stop.wait(1)

    def finish(self, computer_ip):
        self._stop.set()
        self._thread.join(15)
        if not self.uid:
            note("(GrabDrop's user id was never found on the phone, so the no-internet check could not run)")
            return
        if not self.samples:
            note(f"(the phone's connection tables could not be read ({self.unreadable}), so the no-internet check could not run)")
            return
        outside = sorted(a for a in self.remote if not on_local_network(a))
        # Seeing the computer is the proof the audit sees GrabDrop's connections at all; "none seen" proves nothing.
        check("GrabDrop's connections went only to devices on the local network, none to the internet",
              computer_ip in self.remote and not outside,
              f"{self.samples} readings, one a second; addresses: {', '.join(sorted(self.remote)) or 'none seen'}"
              + (f"; outside the local network: {', '.join(outside)}" if outside else "")
              + ("" if computer_ip in self.remote else f"; the computer ({computer_ip}) was never seen, so the audit saw nothing"))
        traffic = traffic_by_network(self.uid)
        if traffic is None:
            note("(Android's per-app traffic counts could not be read)")
        else:
            check("GrabDrop used no mobile data (Android's own per-app count)", traffic["mobile data"] == 0 and traffic["Wi-Fi"] > 0,
                  f"Wi-Fi {traffic['Wi-Fi']:,} bytes, mobile data {traffic['mobile data']:,} bytes"
                  + (f", other {traffic['other']:,} bytes" if traffic["other"] else ""))


def answer_permission_prompts(ui):
    """If the phone shows its own permission question for GrabDrop, the person answers it."""
    if ui.find(contains="Allow GrabDrop") or ui.find(contains="allow GrabDrop"):
        wait_until(lambda: not (ui.find(contains="Allow GrabDrop") or ui.find(contains="allow GrabDrop")), 120,
                   "The phone asks whether GrabDrop may use the camera or show notifications: tap 'While using the app' or 'Allow'.")


def share_text(text):
    adb("shell", "am", "start", "-a", "android.intent.action.SEND", "-t", "text/plain", "--es", "android.intent.extra.TEXT", f"'{text}'",
        "-n", f"{PKG}/.ui.MainActivity")


def got_item(cli, text):
    return lambda: any(e.get("event") == "item" and e.get("text") == text for e in list(cli.events))


class HandLog:
    """Records the debug build's per-frame hand readings (numbers only) while a gesture is awaited."""

    def __init__(self, name):
        self.path = OUT / f"hands-{name}.log"
        self.file = open(self.path, "wb")
        # The phone's clock, as logcat prints it ("MM-DD hh:mm:ss.mmm"): earlier lines are not this step's.
        self.since = adb("shell", "date '+%m-%d %H:%M:%S.000'").strip()
        # -T 1 starts at the newest line, so the phone's log is only read, never cleared.
        self.proc = subprocess.Popen([e2e.ADB, "logcat", "-v", "time", "-T", "1", "-s", "GrabDropHands:D"], stdout=self.file, stderr=subprocess.DEVNULL)

    def stop(self):
        """A one-line summary; the gesture events the hand model fired land in [events]."""
        self.proc.terminate()
        try:
            self.proc.wait(10)
        except subprocess.TimeoutExpired:
            self.proc.kill()
        self.file.close()
        lines = [l for l in self.path.read_text("utf-8", "replace").splitlines() if l[:18] >= self.since]
        rows = []
        for line in lines:
            m = re.search(r" (OPEN_PALM|FIST|OTHER) ext=\d curl=\d open=[\d.]+ size=([\d.]+) .* (Left|Right) ([\d.]+)", line)
            if m:
                rows.append((m.group(1), float(m.group(2)), float(m.group(4))))
        self.events = [m for l in lines for m in re.findall(r"EVENT=(\w+)", l)]
        if not rows:
            return "no hand readings logged"
        poses = {p: sum(1 for r in rows if r[0] == p) for p in ("OPEN_PALM", "FIST", "OTHER")}
        sizes = [r[1] for r in rows]
        conf = [r[2] for r in rows]
        return (f"{len(rows)} frames with a hand: open palm {poses['OPEN_PALM']}, fist {poses['FIST']}, other {poses['OTHER']}; "
                f"hand size {min(sizes):.2f}-{max(sizes):.2f} of the frame; left-or-right certainty {min(conf):.2f}-{max(conf):.2f}; "
                f"events {', '.join(self.events) or 'none'}")


def touchscreen_device():
    """The touchscreen as the phone's kernel lists it (the input device that reports multi-touch positions), or None."""
    code, out = run("shell", "getevent", "-lp", timeout=30)
    device = None
    for line in out.splitlines():
        m = re.match(r"add device \d+: (\S+)", line)
        if m:
            device = m.group(1)
        elif device and "ABS_MT_POSITION_X" in line:
            return device
    return None


class TouchLog:
    """Real fingers on the glass, read from the touchscreen's own kernel device. Taps this computer
    simulates are injected above the kernel and never pass through it, so every touch seen here was a
    person's. On the phone it runs only `getevent`, a reader, stopped afterwards by its own process id."""

    def __init__(self, name):
        self.path = OUT / f"touches-{name}.log"
        self.proc = None
        if TOUCHSCREEN:
            self.file = open(self.path, "wb")
            self.proc = subprocess.Popen([e2e.ADB, "shell", f"echo PID=$$; exec getevent -lt {TOUCHSCREEN}"],
                                         stdout=self.file, stderr=subprocess.STDOUT)

    def stop(self):
        """How many times a finger went down on the screen, or None when the touchscreen could not be watched."""
        if not self.proc:
            return None
        time.sleep(0.5)  # the last events reach the file
        pid = re.search(r"PID=(\d+)", self.path.read_text("utf-8", "replace"))
        if pid:
            run("shell", "kill", pid.group(1), timeout=30)
        self.proc.terminate()
        try:
            self.proc.wait(10)
        except subprocess.TimeoutExpired:
            self.proc.kill()
        self.file.close()
        text = self.path.read_text("utf-8", "replace")
        if not pid or "could not open" in text or "Permission denied" in text:
            return None
        return touch_downs(text)


def touch_downs(getevent_text):
    """Fingers that went down, in `getevent -lt` output: each new contact gets a tracking id (ffffffff
    lifts it); screens that report no tracking ids still report BTN_TOUCH DOWN."""
    downs = len(re.findall(r"ABS_MT_TRACKING_ID\s+(?!ffffffff)[0-9a-f]{8}", getevent_text))
    return max(downs, len(re.findall(r"BTN_TOUCH\s+DOWN", getevent_text)))


class FlagWatch:
    """Reads, about five times a second, whether GrabDrop asks Android to keep the screen on, noting when
    each reading that said yes came back. A quick read of the window list, unlike a screen reading."""

    def __init__(self):
        self.on_at = []
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()

    def _run(self):
        while not self._stop.is_set():
            try:
                if e2e.screen_kept_on():
                    self.on_at.append(time.time())
            except Exception:
                pass  # a dropped cable mid-read; the next reading tries again
            self._stop.wait(0.2)

    def stop(self):
        self._stop.set()
        self._thread.join(15)

    def on_between(self, start, end):
        return any(start <= t <= end for t in self.on_at)


def hand_verdict(happened, fingers, gesture):
    """(a hand did it, the evidence in words). It did if it happened and no finger touched the screen
    meanwhile, and, where the debug build logs hand readings, the hand model fired the gesture itself.
    Where the touchscreen cannot be watched, only the debug build's gesture log can prove it."""
    if fingers is None:
        words = ["the touchscreen could not be watched"]
    elif fingers:
        words = [f"a finger touched the screen {fingers} time{'' if fingers == 1 else 's'} meanwhile, so it was not provably the hand"]
    else:
        words = ["no finger touched the screen"]
    if gesture is False:
        words.append("the hand log shows no such gesture")
    elif gesture is True:
        words.append("the hand model fired the gesture")
    ok = bool(happened) and gesture is not False and (fingers == 0 or (fingers is None and gesture is True))
    return ok, "; ".join(words)


def expect_hand_prompt(ui):
    """The hint row asks for a hand only when the camera and the hand model are running."""
    return ui.wait(30, text=NO_HAND) or ui.wait(2, text="Open your hand flat above the screen.") or ui.wait(2, text="Now close your hand.")


def hand_grab(ui, cli, phrase, label, log_name=None):
    # Both logs start before the item is staged: a person following the phone's own hint may grab it
    # before this computer's prompt, and that grab must still be on record (and told apart from a tap).
    touches = TouchLog(f"grab-{log_name or 'shipped'}")
    log = HandLog(log_name) if log_name else None
    arrived = lambda: next((e for e in list(cli.events) if e.get("event") == "item" and e.get("text") == phrase), None)
    hint_check = f"{label}: the phone's camera and hand model are running (the app asks for a hand)"
    share_text(phrase)
    if not check(f"{label}: an item is staged", ui.wait(30, contains=phrase) or arrived()):
        touches.stop()
        if log:
            log.stop()
        return
    hinted = False if arrived() else expect_hand_prompt(ui)
    early = arrived() is not None
    if not early:
        check(hint_check, hinted)
        say("GRAB NOW: hold your open hand about 20 cm in front of the phone's screen, palm facing it, then close it into a fist.")
    t0 = time.time()
    got = cli.wait(lambda e: e.get("event") == "item" and e.get("text") == phrase, GRAB_WAIT_S)
    waited = time.time() - t0
    fingers = touches.stop() if TOUCH_PROVEN else None
    readings = log.stop() if log else None
    ok, words = hand_verdict(got, fingers, ("Grab" in log.events) if log else None)
    if early:
        # A grab by hand needs the camera and the hand model, so it answers the hint check too.
        check(hint_check, ok, "the hand grabbed it before the hint could be read" if ok else "grabbed before the hint could be read, and not provably by hand")
    detail = f"{'before the prompt' if early else f'{waited:.0f} s after the prompt'}; {words}" if got else f"no grab in {GRAB_WAIT_S} s"
    if got and log is None:
        detail += "; the shipped build logs no hand readings"
    check(f"{label}: your hand grabbed it in front of the phone's own camera, and the computer got it over Wi-Fi (no tap)", ok, detail)
    if log:
        note(f"(hand readings: {readings})")
    if not got:
        press(ui, "Grab", got_item(cli, phrase), "The hand was not seen: TAP 'Grab' so the run can go on.")
    ui.wait(20, text="Pick something to grab")
    time.sleep(2)


def note_reach(sender, offered_at):
    """When the computer's offer reached the phone, and which earlier attempts failed (the companion
    keeps offering while the phone is off the network for a moment)."""
    reached = next((e for e in list(sender.events) if e.get("event") == "outgoing" and e.get("reached")), None)
    if reached:
        failed = reached.get("declined") or []
        note(f"(the offer reached the phone {reached['_at'] - offered_at:.1f} s after it was sent"
             + (f"; attempts that failed first: {', '.join(failed)}" if failed else "") + ")")


def watch_offer(ui, sender, offered_at, flag):
    """Waits (up to 60 s) until the phone shows the computer's offer or someone catches it. Returns what
    came first ("sheet", "claimed" or None), whether GrabDrop held the screen on for the offer before it
    was caught (FlagWatch), and the claim event if there was one. A person following the sheet's own
    hint can catch within a second, before any screen reading; the screen-on flag still shows the offer."""
    first = {}

    def sheet_or_claimed():
        if any(claimed(e) for e in list(sender.events)):
            first.setdefault("seen", "claimed")
        elif ui.find(text="Catch"):
            first.setdefault("seen", "sheet")
        return "seen" in first

    wait_until(sheet_or_claimed, 60, every=0.2)
    claim = next((e for e in list(sender.events) if claimed(e)), None)
    held = flag.on_between(offered_at, claim["_at"] if claim else time.time())
    return first.get("seen"), held, claim


def claimed(e):
    """The computer's offer was caught: the phone claimed it, or the transfer began."""
    return e.get("event") == "transfer_started" or (e.get("event") == "outgoing" and e.get("state") in ("CLAIMED", "TRANSFERRING", "COMPLETED"))


def hand_catch(ui, phone_ip, src):
    """Offers [src] from the computer and checks that the phone shows it, keeps its screen on for it, and
    is caught by a hand opening in front of it with no finger on the screen. Returns (sender, phone_ip)."""
    say("HANDS AWAY from the phone now, and do not touch it: the photo is about to be offered. Wait for CATCH NOW.")
    # Nothing may hold the screen on before the offer, so the flag turning on afterwards is the offer's doing.
    check("before the offer, GrabDrop leaves the screen to the phone's own timeout", e2e.wait_screen_kept_on(False, timeout=150))
    time.sleep(3)
    # Every log starts before the offer: a person following the catch sheet's own hint may catch the
    # photo within a second, before any screen reading, and that catch must still be on record.
    touches = TouchLog("catch")
    log = HandLog("catch")
    flag = FlagWatch()
    phone_ip = phone_address_now(phone_ip)
    offered_at = time.time()
    sender = e2e.Cli(["send", "--to", f"{phone_ip}:{PHONE_PORT}", "--name", "Desk", "--ttl-ms", str(CATCH_TTL_MS),
                      "--state", str(OUT / "cli-state"), str(src)])
    seen, held, claim = watch_offer(ui, sender, offered_at, flag)
    check("the phone shows the catch sheet (the drop reached it over Wi-Fi)", seen == "sheet" or held,
          "on screen" if seen == "sheet" else
          "caught before a screen reading could show it, while GrabDrop held the screen on for the offer" if held else "")
    check("while a catch is offered, the phone keeps its screen on", held)
    note_reach(sender, offered_at)
    if seen == "sheet":
        shot("03-catch-sheet")
    early = claim is not None
    if not early:
        say("CATCH NOW: make a fist in front of the phone's screen, then open your hand.")
    t0 = time.time()
    caught = sender.wait(claimed, CATCH_TTL_MS / 1000 - 10)
    waited = time.time() - t0
    flag.stop()
    fingers = touches.stop() if TOUCH_PROVEN else None
    readings = log.stop()
    ok, words = hand_verdict(caught, fingers, "Release" in log.events)
    detail = f"{'before the prompt' if early else f'{waited:.0f} s after the prompt'}; {words}" if caught else "not caught in time"
    check("your hand opening in front of the phone caught it (no tap)", ok, detail)
    note(f"(hand readings: {readings})")
    if not caught and ui.find(text="Catch"):
        press(ui, "Catch", lambda: any(claimed(e) for e in list(sender.events)), "The hand was not seen: TAP 'Catch' so the run can go on.", last=True)
    return sender, phone_ip


def main():
    global TAPS, TOUCHSCREEN, TOUCH_PROVEN
    serial = pick_serial()
    os.environ["ANDROID_SERIAL"] = serial
    e2e.OUT = OUT    # the shared helpers read and write under this run's folder
    e2e.shot = shot  # and keep their screenshots out of docs/screenshots
    if not e2e.FIXTURES.joinpath("manifest.json").is_file():
        sys.exit("Run gradlew :core:dumpFixtures first")
    for apk in (DEBUG_APK, SHIPPED_APK):
        if not apk.is_file():
            sys.exit(f"Missing {apk}")
    manifest = json.loads(e2e.FIXTURES.joinpath("manifest.json").read_text("utf-8"))
    if OUT.exists():
        shutil.rmtree(OUT)
    (OUT / "received").mkdir(parents=True)
    ui = e2e.Ui()

    # ---------------------------------------------------------------- the phone, as found
    if not wait_until(steadily_connected, 900, "Connect the phone by USB, firmly (it keeps dropping), and allow USB debugging if asked.", every=1):
        sys.exit("The phone did not stay connected.")
    prop = lambda name: adb("shell", "getprop", name).strip()
    note(f"phone: {prop('ro.product.manufacturer')} {prop('ro.product.model')}, Android {prop('ro.build.version.release')} "
         f"(API {prop('ro.build.version.sdk')}), {prop('ro.product.cpu.abi')}")
    if not wait_until(unlocked, 900, "Unlock the phone and keep its screen on.", every=2):
        sys.exit("The phone stayed locked.")
    TAPS = can_tap()
    TOUCHSCREEN = touchscreen_device()
    note("this computer may tap on the phone" if TAPS else "the phone refuses simulated taps, so the person at the phone taps when asked")
    if not wait_until(lambda: wifi_address() is not None, 900, "Turn on the phone's Wi-Fi and join the same network as this computer.", every=2):
        sys.exit("The phone has no Wi-Fi address.")
    phone_ip, prefix = wifi_address()
    computer_ip = computer_address_toward(phone_ip)
    note(f"phone on Wi-Fi at {phone_ip}/{prefix}; this computer at {computer_ip}")
    if not check("the phone and this computer are on the same network", same_subnet(phone_ip, computer_ip, prefix), f"{phone_ip} and {computer_ip}"):
        sys.exit("Put the phone on the same Wi-Fi as this computer.")
    existed = {f for f in e2e.SHARED_FOLDERS if run("shell", "ls", "-d", f"/sdcard/{f}/GrabDrop")[0] == 0}
    note(f"GrabDrop folders already on the phone: {', '.join(sorted(existed)) or 'none'} (only folders this run creates are removed afterwards)")
    if f"package:{PKG}" in adb("shell", "pm", "list", "packages", PKG).split():
        run("uninstall", PKG)  # start from a clean install

    cli = e2e.Cli(["serve", "--port", str(PORT), "--name", "Desk", "--dir", str(OUT / "received"), "--state", str(OUT / "cli-state"),
                   "--auto-pair", "--auto-claim-ms", "400"])
    try:
        ready = cli.wait(lambda e: e.get("event") == "ready", 60)
        if not check("this computer's companion starts and announces itself on the Wi-Fi", ready and ready.get("port") == PORT,
                     f"stderr={' | '.join(cli.errors[-3:])}"):
            raise RuntimeError("companion did not start")

        # ------------------------------------------------------------ debug build
        # The install prompt is the touch watcher's own check: the person taps Install with a real finger.
        watch = TouchLog("install")
        ok, last = install(DEBUG_APK, "debug build")
        proof = watch.stop()
        TOUCH_PROVEN = bool(proof)
        note(f"(touchscreen watcher on {TOUCHSCREEN}: it saw {proof} touches during the install prompt"
             + ("; it sees fingers, so a hand step with no touch was not a tap)" if TOUCH_PROVEN else
                "; with no tap seen it proves nothing, so the hand steps rely on the debug build's hand log alone)")
             if TOUCHSCREEN else "(this phone does not let adb watch its touchscreen; the hand steps rely on the debug build's hand log alone)")
        if not check("the debug build installs on the phone", ok, last):
            raise RuntimeError("install failed")
        no_bluetooth("debug build")
        audit = ConnectionAudit()
        adb("shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity")
        answer_permission_prompts(ui)
        check("GrabDrop opens on the phone", ui.wait(60, text="Pick something to grab"))
        shot("01-home")

        found = ui.wait(45, text="Desk") and ui.wait(5, text="Tap to pair")
        check("the computer appears on the phone on its own, from its beacons over your Wi-Fi", found)
        heard = next((e for e in list(cli.events) if e.get("event") == "phone_heard"), None)
        note(f"(the computer heard the phone's own beacon from {heard['address']} {heard['_at'] - ready['_at']:.0f} s after it started, "
             "and answers it directly every few seconds)" if heard else "(the computer never heard the phone's beacon)")
        if not found:
            note("(beacons did not get through; the computer is added by its address instead)")
            if TAPS:
                e2e.add_by_address(ui, PORT, host=computer_ip)
            else:
                say(f"Tap Add (+) at the top of GrabDrop, enter {computer_ip} and port {PORT}, then tap Add.")
            check("the computer appears once added by its address", ui.wait(180, text="Desk"))
        shot("02-nearby")
        press(ui, "Desk", lambda: ui.find(text="Pair"), "TAP 'Desk' at the top of GrabDrop.")
        # The code is read from the very screen reading that first shows the dialog: a quick "They match"
        # tap by the person at the phone must not leave the comparison with nothing to compare.
        dialog = {}

        def code_dialog_up():
            nodes = ui.nodes()
            if not ui.find(text="They match", nodes=nodes):
                return False
            dialog["code"] = [n.get("text") for n in nodes if re.fullmatch(r"\d{3} \d{3}", n.get("text", ""))]
            return True

        press(ui, "Pair", code_dialog_up, "TAP 'Pair'.")
        check("pairing code dialog", dialog or wait_until(code_dialog_up, 30))
        pairing = cli.wait(lambda e: e.get("event") == "pairing", 15)
        code_on_phone = dialog.get("code", [])
        check("the phone and the computer show the same code", pairing and code_on_phone and pairing["code"] == code_on_phone[0],
              f"phone {code_on_phone[:1]} computer {pairing and pairing['code']}")
        paired = lambda: any(e.get("event") == "pairing_finished" and e.get("success") for e in list(cli.events))
        press(ui, "They match", paired, "The computer shows the same six digits: TAP 'They match' on the phone.")
        check("pairing completes over Wi-Fi", paired())
        check("the phone shows the computer as paired", ui.wait(30, text="Paired"))

        if not ONLY_CATCH:  # --only-catch: just the hand catch after pairing
            message = "Hello from a real phone over Wi-Fi"
            share_text(message)
            check("text is staged", ui.wait(30, contains=message))
            check("while it waits to be grabbed, the phone keeps its screen on", e2e.wait_screen_kept_on(True))
            delivered = press(ui, "Grab", got_item(cli, message), "TAP 'Grab' (this one by button; the hand comes next).")
            check("the computer receives the text exactly, over Wi-Fi", delivered)
            check("the phone's stage empties once delivered", ui.wait(20, text="Pick something to grab"))
            check("then the phone's own screen timeout applies again", e2e.wait_screen_kept_on(False))
            time.sleep(2)

            if not NO_HANDS:
                hand_grab(ui, cli, "Grab me with your hand", "debug build", log_name="grab")

        if not NO_HANDS:
            # A photo from the computer, caught by a hand opening in front of the phone.
            photo = next(m for m in manifest if m["expectedName"] == "photo.jpg")
            src = OUT / "send" / "hand-catch.jpg"
            src.parent.mkdir()
            shutil.copy(e2e.FIXTURES / photo["dir"] / photo["file"], src)
            sender, phone_ip = hand_catch(ui, phone_ip, src)
            try:
                sender.proc.wait(180)
            except subprocess.TimeoutExpired:
                sender.stop()
            check("the computer reports the photo delivered", sender.proc.returncode == 0, f"exit {sender.proc.returncode}")
            listing = adb("shell", "find", "/sdcard/Pictures/GrabDrop", "-name", "hand-catch*", check_rc=False)
            caught_paths = [l.strip() for l in listing.splitlines() if l.strip().startswith("/sdcard/")]
            ok = False
            for p in caught_paths:
                adb("pull", p, str(OUT / "hand-catch-pulled.jpg"))
                ok = ok or e2e.sha(OUT / "hand-catch-pulled.jpg") == photo["sha256"]
            check("the caught photo is in Pictures/GrabDrop byte for byte", ok, ", ".join(caught_paths))

        if not ONLY_CATCH:
            # Every format from the computer, over Wi-Fi. (The catch sheet shows over whatever screen is open.)
            all_src = OUT / "send-all"
            shutil.copytree(e2e.FIXTURES, all_src)
            (all_src / "manifest.json").unlink()
            phone_ip = phone_address_now(phone_ip)
            flag = FlagWatch()
            offered_at = time.time()
            sender = e2e.Cli(["send", "--to", f"{phone_ip}:{PHONE_PORT}", "--name", "Desk", "--ttl-ms", str(CATCH_TTL_MS),
                              "--state", str(OUT / "cli-state"), str(all_src)])
            seen, held, _ = watch_offer(ui, sender, offered_at, flag)
            flag.stop()
            check("the phone shows the catch sheet for 84 files", seen == "sheet" or held,
                  "on screen" if seen == "sheet" else "caught before a screen reading could show it, while GrabDrop held the screen on for it" if held else "")
            note_reach(sender, offered_at)
            press(ui, "Catch", lambda: any(claimed(e) for e in list(sender.events)),
                  "84 files are on offer: TAP 'Catch' (or catch them with your hand: a fist, then open it).", timeout=CATCH_TTL_MS / 1000 - 10, last=True)
            try:
                sender.proc.wait(600)
            except subprocess.TimeoutExpired:
                sender.stop()
            check("the computer reports all 84 delivered over Wi-Fi", sender.proc.returncode == 0, f"exit {sender.proc.returncode}")
            check("the phone opens what it caught", ui.wait(60, contains="saved in GrabDrop folders"))
            shot("04-received")
            e2e.check_saved_on_phone(manifest, OUT / "phone")

            # Every format from the phone, over Wi-Fi (the debug build's staging hook stages them all;
            # staging returns GrabDrop to its home screen from what was just caught).
            remote = f"/sdcard/Android/data/{PKG}/files/e2e"
            for m in manifest:
                adb("push", str(e2e.FIXTURES / m["dir"] / m["file"]), f"{remote}/{m['dir']}/{m['file']}", timeout=60)
            adb("shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity", "-a", "app.grabdrop.debug.STAGE_DIR")
            if check(f"{len(manifest)} files staged on the phone's home screen", ui.wait(60, contains=f"{len(manifest)} items")):
                before = len([e for e in list(cli.events) if e.get("event") == "transfer_finished"])
                finished = lambda: len([e for e in list(cli.events) if e.get("event") == "transfer_finished"]) > before
                press(ui, "Grab", finished, "84 files are staged: TAP 'Grab' (or grab them with your hand: open, then a fist).", timeout=GRAB_WAIT_S + 120)
                done = next((e for e in reversed(list(cli.events)) if e.get("event") == "transfer_finished"), None)
                check("all 84 reach the computer over Wi-Fi", done and done.get("state") == "COMPLETED", done and f"{done.get('done')} done, {done.get('failed')} failed")
                received = {p.name: p for p in (OUT / "received").iterdir() if p.is_file()}
                bad = [m["expectedName"] for m in manifest if m["expectedName"] not in received or e2e.sha(received[m["expectedName"]]) != m["sha256"]]
                check("every format arrives on the computer byte for byte", not bad, ", ".join(bad[:8]))
            ui.wait(30, text="Pick something to grab")

            # ------------------------------------------------------------ the shipped arm64 APK
            ok, last = install(SHIPPED_APK, "shipped build")
            check("the shipped arm64 APK from dist/ installs over the debug build", ok, last)
            check("it is the release build", "DEBUGGABLE" not in adb("shell", "dumpsys", "package", PKG, check_rc=False))
            no_bluetooth("shipped build")
            adb("shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity")
            answer_permission_prompts(ui)
            check("the shipped build opens with the camera allowed", ui.wait(60, text="Pick something to grab") and camera_granted())
            check("the pairing survives the update", ui.wait(30, text="Desk") and ui.wait(10, text="Paired"))
            if NO_HANDS:
                message = "Grabbed by button with the shipped build"
                share_text(message)
                ui.wait(30, contains=message)
                check("the shipped build sends by button over Wi-Fi", press(ui, "Grab", got_item(cli, message), "TAP 'Grab'."))
            else:
                hand_grab(ui, cli, "Grabbed by your hand with the shipped build", "shipped build")
            shot("05-shipped")
        audit.finish(computer_ip)
    finally:
        cli.stop()
        for c in e2e.RUNNING:
            c.stop()
        if not (connected() or wait_for_phone(300)):
            note("cleanup NOT done: the phone is not connected, so GrabDrop and this run's test files are still on it")
        else:
            created = [f for f in e2e.SHARED_FOLDERS if f not in existed]
            for f in created:
                run("shell", "content", "delete", "--uri", "content://media/external/file", "--where", f"\"relative_path LIKE '{f}/GrabDrop/%'\"")
                run("shell", "rm", "-rf", f"/sdcard/{f}/GrabDrop")
            if "--keep-app" not in sys.argv:
                run("uninstall", PKG)
            left = [f for f in created if run("shell", "ls", "-d", f"/sdcard/{f}/GrabDrop")[0] == 0]
            installed = f"package:{PKG}" in run("shell", "pm", "list", "packages", PKG)[1].split()
            note(f"cleanup: GrabDrop folders this run created: {', '.join(created) or 'none'}; still there afterwards: {', '.join(left) or 'none'}; "
                 + ("GrabDrop is still installed" if installed else "GrabDrop is uninstalled"))

    failed = [r for r in e2e.results if not r[1]]
    print(f"\n{len(e2e.results) - len(failed)}/{len(e2e.results)} checks passed")
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(main())
