#!/usr/bin/env python3
"""
What the post's video shows, on two physical phones: two copies of GrabDrop on the same Wi-Fi, app to
app, no computer in the middle. USB is only the remote control (installing, reading the screens,
tapping); every GrabDrop byte goes over the Wi-Fi.

1. Each phone must list the other on its own, from the other's beacons over the Wi-Fi. (Never tried
   before between two copies of the app: an emulator's NAT lets no broadcast through.)
2. Pairing: the same six digits on both screens.
3. With --hands, the video itself, with a real hand and both phones' own front cameras: a photo grabbed
   by a hand closing over phone A and dropped by the hand opening over phone B, then documents (PDF,
   Word, Excel, PowerPoint) from B to A the same way. No finger on either screen (read from each
   phone's touchscreen itself, which simulated taps never reach), and each phone's hand model logs
   its own Grab or Release (debug build).
4. All 84 formats from A to B and from B to A, each into emptied folders, byte for byte, each format in
   its folder.
5. Android's own per-app count on both phones: no mobile data, and bytes over the Wi-Fi.
Both phones are cleaned up afterwards: GrabDrop uninstalled, the folders this run created removed.

With --direct, the same with NO network at all: both phones have Wi-Fi switched on but joined to no
network (no router, no hotspot) and mobile data off. GrabDrop's own Wi-Fi Direct link must form by
itself (one phone opens a group, the other joins, no system dialog), every step above runs over it,
and each phone's kernel counts the bytes on its Wi-Fi Direct interface. --speed MB adds one file of
that many megabytes, timed by the app's own transfer clock. --ready adds Ready mode: GrabDrop closed on
phone B (its home screen showing), a photo grabbed on A must still land on B, caught by hand with
--hands, else by the notification's Catch.

Usage: python tools/two_phones_check.py --a SERIAL --b SERIAL [--hands] [--direct] [--speed MB] [--ready]
Needs both phones on USB with USB debugging, unlocked, on the same Wi-Fi (or, with --direct, on none);
`gradlew :app:assembleDebug :core:dumpFixtures`. Exit code 0 means every check passed.
"""
import json
import pathlib
import re
import shutil
import subprocess
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import e2e_emulator as e2e  # noqa: E402
import two_apps_check as two  # noqa: E402  (its helpers take a serial; nothing in it runs on import)

ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "tools" / "out-two-phones"
PKG = "app.grabdrop"
APP_PORT = 47362
A = sys.argv[sys.argv.index("--a") + 1] if "--a" in sys.argv else None
B = sys.argv[sys.argv.index("--b") + 1] if "--b" in sys.argv else None
HANDS = "--hands" in sys.argv
DIRECT = "--direct" in sys.argv
SPEED_MB = int(sys.argv[sys.argv.index("--speed") + 1]) if "--speed" in sys.argv else 0
READY = "--ready" in sys.argv
adb, check, results, use, wait_until = two.adb, e2e.check, e2e.results, two.use, two.wait_until
TAPS = {}


def say(text):
    print(f"ACTION  {text}", flush=True)


def note(text):
    print(f"      {text}", flush=True)


def label(serial):
    return "A" if serial == A else "B"


def can_tap(serial):
    out = adb(serial, "shell", "input", "keyevent", "KEYCODE_WAKEUP", check_rc=False, timeout=30)
    return "SecurityException" not in out and "INJECT_EVENTS" not in out


def apk_for(serial):
    abi = adb(serial, "shell", "getprop", "ro.product.cpu.abi", check_rc=False).strip()
    name = {"arm64-v8a": "app-arm64-v8a-debug.apk", "armeabi-v7a": "app-armeabi-v7a-debug.apk", "x86_64": "app-x86_64-debug.apk"}.get(abi, "app-universal-debug.apk")
    return ROOT / "app" / "build" / "outputs" / "apk" / "debug" / name


def device_name(ui):
    return next((n.get("text").split(" · ")[0] for n in ui.nodes() if " · " in n.get("text", "") and "phones" in n.get("text", "")), None)


def press(serial, ui, text, done, prompt, last=False, timeout=120):
    """Taps [text] where the phone allows it, else asks the person to; True once [done] holds."""
    if TAPS.get(serial):
        if two.press_settled(ui, text, done, last=last):
            return True
    say(prompt)
    return bool(wait_until(done, timeout))


class Watch:
    """From before a hand step on one phone: real fingers on its glass (the touchscreen's kernel device)
    and the debug build's per-frame hand readings and gesture events."""

    def __init__(self, serial, name):
        self.serial = serial
        self.device = two.touchscreen(serial)
        self.touch_path = OUT / f"touches-{name}-{label(serial)}.log"
        self.hand_path = OUT / f"hands-{name}-{label(serial)}.log"
        self.since = adb(serial, "shell", "date '+%m-%d %H:%M:%S.000'", check_rc=False).strip()
        self.tf, self.hf = open(self.touch_path, "wb"), open(self.hand_path, "wb")
        self.touch = subprocess.Popen([e2e.ADB, "-s", serial, "shell", f"echo PID=$$; exec getevent -lt {self.device}"],
                                      stdout=self.tf, stderr=subprocess.STDOUT) if self.device else None
        self.hands = subprocess.Popen([e2e.ADB, "-s", serial, "logcat", "-v", "time", "-T", "1", "-s", "GrabDropHands:D"],
                                      stdout=self.hf, stderr=subprocess.DEVNULL)

    def stop(self):
        time.sleep(0.5)
        pid = re.search(r"PID=(\d+)", self.touch_path.read_text("utf-8", "replace"))
        if pid:
            adb(self.serial, "shell", "kill", pid.group(1), check_rc=False)
        for p in (self.touch, self.hands):
            if p is None:
                continue
            p.terminate()
            try:
                p.wait(10)
            except subprocess.TimeoutExpired:
                p.kill()
        self.tf.close()
        self.hf.close()
        text = self.touch_path.read_text("utf-8", "replace")
        downs = max(len(re.findall(r"ABS_MT_TRACKING_ID\s+(?!ffffffff)[0-9a-f]{8}", text)), len(re.findall(r"BTN_TOUCH\s+DOWN", text)))
        lines = [l for l in self.hand_path.read_text("utf-8", "replace").splitlines() if l[:18] >= self.since]
        frames = sum(1 for l in lines if re.search(r" (OPEN_PALM|FIST|OTHER) ext=", l))
        events = [m for l in lines for m in re.findall(r"EVENT=(\w+)", l)]
        return downs, frames, events


def app_uid(serial):
    for line in adb(serial, "shell", "pm", "list", "packages", "-U", PKG, check_rc=False).splitlines():
        m = re.fullmatch(rf"package:{re.escape(PKG)} uid:(\d+)(,\d+)*", line.strip())
        if m:
            return m.group(1)
    return None


def traffic(serial, uid):
    """GrabDrop's bytes so far as Android counts them per kind of network (transport, else type)."""
    adb(serial, "shell", "dumpsys", "netstats", "--poll", check_rc=False)
    out = adb(serial, "shell", "dumpsys", "netstats", "detail", check_rc=False, timeout=120)
    if "UID stats:" not in out:
        return None
    totals, kind = {"Wi-Fi": 0, "mobile data": 0, "other": 0}, None
    for line in out.split("UID stats:", 1)[1].split("UID tag stats:", 1)[0].splitlines():
        m = re.search(r"ident=\[\{.*\] uid=(-?\d+) set=", line)
        if m:
            transport = re.search(r"transports=\{(\d+)", line) or re.search(r"\btype=(\d+)", line)
            kind = None if m.group(1) != uid else {"1": "Wi-Fi", "0": "mobile data"}.get(transport and transport.group(1), "other")
            continue
        b = re.search(r"\brb=(\d+) rp=\d+ tb=(\d+)", line)
        if b and kind:
            totals[kind] += int(b.group(1)) + int(b.group(2))
    return totals


def wifi_state(serial):
    """(Wi-Fi switched on, joined to a network, wlan0's IPv4 address) as the phone itself reports them."""
    status = adb(serial, "shell", "cmd", "wifi", "status", check_rc=False, timeout=30)
    first = status.strip().splitlines()[0] if status.strip() else ""
    on = "enabled" in first.lower()
    joined = bool(re.search(r"is connected to|Wifi is connected", status))
    return on, joined, two.wifi_ip(serial)


def mobile_data_on(serial):
    return adb(serial, "shell", "settings", "get", "global", "mobile_data", check_rc=False).strip() == "1"


def p2p_bytes(serial):
    """Bytes received plus sent on the phone's Wi-Fi Direct interfaces (p2p*), from the kernel's own count."""
    total = 0
    for line in adb(serial, "shell", "cat", "/proc/net/dev", check_rc=False).splitlines():
        name, _, rest = line.partition(":")
        if name.strip().startswith("p2p") and rest:
            f = rest.split()
            total += int(f[0]) + int(f[8])
    return total


def p2p_addresses(serial):
    out = adb(serial, "shell", "ip", "-4", "-o", "addr", "show", check_rc=False)
    return [m.groups() for m in re.finditer(r"^\d+:\s+(p2p[\w-]*)\s+inet (\d+\.\d+\.\d+\.\d+)/", out, re.M)]


class DirectLog:
    """Each phone's direct-link log (debug build, tag GrabDropDirect) and transfer timings (GrabDropTransfer), for the whole run."""

    def __init__(self, serial):
        self.path = OUT / f"direct-{label(serial)}.log"
        self.f = open(self.path, "wb")
        self.p = subprocess.Popen([e2e.ADB, "-s", serial, "logcat", "-v", "time", "-T", "1", "-s", "GrabDropDirect:D", "GrabDropTransfer:I", "GrabDropHands:D"],
                                  stdout=self.f, stderr=subprocess.DEVNULL)

    def text(self):
        self.f.flush()
        return self.path.read_text("utf-8", "replace")

    def stop(self):
        self.p.terminate()
        try:
            self.p.wait(10)
        except subprocess.TimeoutExpired:
            self.p.kill()
        self.f.close()


def stage_one(serial, local):
    """Stages one file from this computer with the debug build's staging hook."""
    remote = f"/sdcard/Android/data/{PKG}/files/e2e"
    adb(serial, "shell", "rm", "-rf", remote, check_rc=False)
    adb(serial, "shell", "mkdir", "-p", f"{remote}/speed", check_rc=False)
    adb(serial, "push", str(local), f"{remote}/speed/{local.name}", timeout=600)
    adb(serial, "shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity", "-a", "app.grabdrop.debug.STAGE_DIR")


def peer_ready(ui):
    """The other phone's chip reads Paired, or Direct when it is reached over GrabDrop's own link."""
    return ui.find(text="Paired") or ui.find(text="Direct")


def folders_present(serial):
    return {f for f in e2e.SHARED_FOLDERS if adb(serial, "shell", "ls", "-d", f"/sdcard/{f}/GrabDrop", check_rc=False).strip().endswith("GrabDrop")}


def every_format(sender, receiver, s_ui, r_ui, manifest):
    """All 84 formats from [sender] to [receiver], from a fresh start into emptied folders, checked there."""
    who, whom = label(sender), label(receiver)
    check(f"both copies reopened fresh before {who}'s 84", two.fresh_start((A, two.DeviceUi(A)), (B, two.DeviceUi(B))))
    # Over the direct link a fresh start opens the group again first.
    wait_until(lambda: peer_ready(r_ui) and peer_ready(s_ui), 120 if DIRECT else 30)
    check(f"{whom}'s GrabDrop folders are emptied first", two.empty_shared_folders(receiver))
    two.stage_files(sender, manifest)
    check(f"84 files staged on {who}", s_ui.wait(60, contains=f"{len(manifest)} items"))
    offered = press(sender, s_ui, "Grab", lambda: r_ui.find(text="Catch"), f"TAP 'Grab' on phone {who}.")
    check(f"{who}'s grab offers the 84 to {whom}", offered)
    caught = press(receiver, r_ui, "Catch", lambda: r_ui.find(contains="saved in GrabDrop folders"), f"TAP 'Catch' on phone {whom}.", last=True)
    check(f"{whom} catches them", caught)
    check(f"{whom} opens all 84", r_ui.wait(180, contains=f"{len(manifest)} items") and r_ui.find(contains="saved in GrabDrop folders"))
    use(receiver)
    note(f"(the next checks read phone {whom}'s GrabDrop folders)")
    e2e.check_saved_on_phone(manifest, OUT / f"on-{whom}")


def main():
    if not (A and B):
        sys.exit("usage: two_phones_check.py --a SERIAL --b SERIAL [--hands] [--direct] [--speed MB] [--ready]")
    manifest = json.loads(e2e.FIXTURES.joinpath("manifest.json").read_text("utf-8"))
    photo = next(m for m in manifest if m["expectedName"] == "photo.jpg")
    office = [next(m for m in manifest if m["expectedName"] == n) for n in ("report.pdf", "letter.docx", "budget.xlsx", "pitch.pptx")]
    if OUT.exists():
        shutil.rmtree(OUT)
    OUT.mkdir(parents=True)
    two.OUT = OUT  # pulled files land here
    ui = {A: two.DeviceUi(A), B: two.DeviceUi(B)}
    before = {}
    try:
        ips = {}
        for s in (A, B):
            ips[s] = two.wifi_ip(s)
            TAPS[s] = can_tap(s)
            before[s] = folders_present(s)
            note(f"phone {label(s)}: {adb(s, 'shell', 'getprop', 'ro.product.manufacturer', check_rc=False).strip()} "
                 f"{adb(s, 'shell', 'getprop', 'ro.product.model', check_rc=False).strip()}, Android "
                 f"{adb(s, 'shell', 'getprop', 'ro.build.version.release', check_rc=False).strip()}, Wi-Fi {ips[s]}; "
                 f"{'this computer may tap on it' if TAPS[s] else 'it refuses simulated taps, so the person taps when asked'}")
        if DIRECT:
            # ------------------------------------------------------------------ no network at all
            for s in (A, B):
                on, joined, ip = wifi_state(s)
                if not on or joined or ip or mobile_data_on(s):
                    say(f"On phone {label(s)}: keep Wi-Fi ON but joined to NO network (open the Wi-Fi list, tap your network and "
                        f"Forget it, or turn its Auto-connect off and Disconnect), and turn mobile data OFF.")
                    wait_until(lambda s=s: (lambda st: st[0] and not st[1] and not st[2])(wifi_state(s)) and not mobile_data_on(s), 600, every=3)
            states = {s: wifi_state(s) for s in (A, B)}
            check("neither phone is on any network: Wi-Fi on, joined to none, no Wi-Fi address, mobile data off",
                  all(st[0] and not st[1] and not st[2] for st in states.values()) and not any(mobile_data_on(s) for s in (A, B)),
                  "; ".join(f"{label(s)}: Wi-Fi {'on' if st[0] else 'off'}, {'joined' if st[1] else 'not joined'}, address {st[2] or 'none'}, "
                            f"mobile data {'on' if mobile_data_on(s) else 'off'}" for s, st in states.items()))
        else:
            same_net = ips[A] and ips[B] and ips[A].rsplit(".", 1)[0] == ips[B].rsplit(".", 1)[0]
            check("both phones are on the same Wi-Fi network", same_net, f"{ips[A]} and {ips[B]}")

        # ------------------------------------------------------------------ install and open both
        for s in (A, B):
            say(f"If phone {label(s)} asks whether to install GrabDrop via USB, tap Install.")
            watch = Watch(s, "install") if HANDS else None
            result = adb(s, "install", "-r", "-g", str(apk_for(s)), timeout=600, check_rc=False)
            if "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in result:
                # A copy signed with another key (the shipped build) is in the way: it goes first.
                note(f"(phone {label(s)} has GrabDrop signed with another key; it is uninstalled first)")
                adb(s, "uninstall", PKG, check_rc=False)
                result = adb(s, "install", "-r", "-g", str(apk_for(s)), timeout=600, check_rc=False)
            ok = "Success" in result
            if not ok and "USER_RESTRICTED" in result:
                # Xiaomi's "Install via USB" is off (it needs a Mi account to turn on): the phone installs it itself.
                adb(s, "push", str(apk_for(s)), "/sdcard/Download/GrabDrop-test.apk", timeout=600, check_rc=False)
                say(f"Phone {label(s)} blocks installs over USB. On phone {label(s)}, open Files > Downloads, tap GrabDrop-test.apk and install it.")
                ok = bool(wait_until(lambda s=s: f"package:{PKG}" in adb(s, "shell", "pm", "list", "packages", PKG, check_rc=False).split(), 600, every=3))
                adb(s, "shell", "rm", "-f", "/sdcard/Download/GrabDrop-test.apk", check_rc=False)
            if watch:
                downs = watch.stop()[0]
                note(f"(phone {label(s)}'s touchscreen watcher saw {downs} touches during the install prompt"
                     + ("; it sees fingers)" if downs else "; it proved nothing, so its hand steps lean on the hand log)"))
            check(f"GrabDrop's debug build installs on phone {label(s)}", ok)
            adb(s, "shell", "pm", "clear", PKG, check_rc=False)
            for p in ("CAMERA", "POST_NOTIFICATIONS", "NEARBY_WIFI_DEVICES"):
                adb(s, "shell", "pm", "grant", PKG, f"android.permission.{p}", check_rc=False)
        logs = {s: DirectLog(s) for s in (A, B)} if DIRECT else {}
        opened_at = time.time()
        for s in (A, B):
            adb(s, "shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity")
        check("both copies open", ui[A].wait(60, text="Pick something to grab") and ui[B].wait(60, text="Pick something to grab"))
        if DIRECT:
            # ------------------------------------------------------------------ the direct link forms by itself
            def linked():
                return all("group up" in logs[s].text() for s in (A, B))

            up = wait_until(linked, 180, every=1)
            took = time.time() - opened_at
            roles = {s: ("owner" if "group up: owner" in logs[s].text() else "joined" if "group up: joined" in logs[s].text() else "none") for s in (A, B)}
            addresses = {s: p2p_addresses(s) for s in (A, B)}
            check("the two phones link up directly over Wi-Fi Direct by themselves: one opens a group, the other joins it, no dialog",
                  up and sorted(roles.values()) == ["joined", "owner"] and all(addresses.values()),
                  f"{took:.0f} s from opening the apps; A {roles[A]} {addresses[A]}, B {roles[B]} {addresses[B]}")
            if not up:
                for s in (A, B):
                    note(f"(phone {label(s)}'s direct log: {' | '.join(l.split(': ', 1)[-1] for l in logs[s].text().splitlines()[-12:])})")
            p2p_before = {s: p2p_bytes(s) for s in (A, B)}
        uid = {s: app_uid(s) for s in (A, B)}
        counted = {s: traffic(s, uid[s]) if uid[s] else None for s in (A, B)}
        name = {s: device_name(ui[s]) for s in (A, B)}
        note(f"(phone A calls itself {name[A]!r}; phone B calls itself {name[B]!r})")

        # ------------------------------------------------------------------ each finds the other on its own
        found = {A: ui[A].wait(60, text=name[B]), B: ui[B].wait(60, text=name[A])}
        check("phone A lists phone B on its own, from B's beacons over the Wi-Fi", found[A])
        check("phone B lists phone A on its own, from A's beacons over the Wi-Fi", found[B])
        for s, other in ((A, B), (B, A)):
            if not found[s]:
                note(f"(phone {label(s)} is given phone {label(other)}'s address instead)")
                use(s)
                direct_ip = next((ip for _, ip in p2p_addresses(other)), None) if DIRECT else None
                e2e.add_by_address(ui[s], APP_PORT, host=direct_ip or two.wifi_ip(other))
                ui[s].wait(60, text=name[other])

        # ------------------------------------------------------------------ pair
        press(A, ui[A], name[B], lambda: ui[A].find(text="Pair") or any(re.fullmatch(r"\d{3} \d{3}", n.get("text", "")) for n in ui[A].nodes()),
              f"TAP '{name[B]}' at the top of GrabDrop on phone A.")
        if ui[A].find(text="Pair"):
            press(A, ui[A], "Pair", lambda: not ui[A].find(text="Pair"), "TAP 'Pair' on phone A.")
        codes = {}

        def both_codes():
            for s in (A, B):
                if s not in codes:
                    c = [n.get("text") for n in ui[s].nodes() if re.fullmatch(r"\d{3} \d{3}", n.get("text", ""))]
                    if c:
                        codes[s] = c[0]
            return len(codes) == 2

        wait_until(both_codes, 60)
        check("both phones show the same pairing code", codes.get(A) and codes.get(A) == codes.get(B), f"A {codes.get(A)}, B {codes.get(B)}")
        for s in (A, B):
            press(s, ui[s], "They match", lambda s=s: not ui[s].find(text="They match"), f"Both phones show the same code: TAP 'They match' on phone {label(s)}.")
        check("phone A shows phone B as paired", ui[A].wait(30, text="Paired"))
        check("phone B shows phone A as paired", ui[B].wait(30, text="Paired"))

        if HANDS:
            # -------------------------------------------------------------- the video: grab over A, drop over B
            check("both copies reopened fresh for the hand steps", two.fresh_start((A, ui[A]), (B, ui[B])))
            two.empty_shared_folders(B)
            watches = {s: Watch(s, "photo") for s in (A, B)}
            two.stage_files(A, [photo])
            check("a photo is staged on phone A", ui[A].wait(30, contains="photo") or ui[B].find(text="Catch"))
            say("THE VIDEO, PART 1: hold your OPEN hand over phone A (about a hand's length away, fingers up) until it glows, "
                "CLOSE it into a fist, carry the fist over phone B and OPEN your hand there. Do not touch either screen.")
            offered = wait_until(lambda: ui[B].find(text="Catch"), 240, every=0.3)
            landed = wait_until(lambda: two.pulled_matches(B, "Pictures", photo["expectedName"], photo["sha256"]), 240, every=2)
            seen = {s: w.stop() for s, w in watches.items()}
            check("a hand closing over phone A grabs (no finger on A's screen, A's hand model fired Grab)",
                  offered and seen[A][0] == 0 and "Grab" in seen[A][2], f"touches {seen[A][0]}; {seen[A][1]} frames with a hand; events {seen[A][2] or 'none'}")
            check("the hand opening over phone B catches it (no finger on B's screen, B's hand model fired Release), byte for byte on B",
                  landed and seen[B][0] == 0 and "Release" in seen[B][2], f"{landed or 'not on B'}; touches {seen[B][0]}; {seen[B][1]} frames with a hand; events {seen[B][2] or 'none'}")
            ui[B].wait(30, contains="saved in GrabDrop folders")
            catch_line = next((l for l in reversed(watches[B].hand_path.read_text("utf-8", "replace").splitlines()) if "catch: print distance=" in l), "")
            note(f"(what B measured of the catching hand against the grabbing one: {catch_line.split('catch: ', 1)[-1] or 'no catch line'})")

            # -------------------------------------------------------------- documents the other way, by hand
            check("both copies reopened fresh for the documents", two.fresh_start((A, ui[A]), (B, ui[B])))
            two.empty_shared_folders(A)
            watches = {s: Watch(s, "documents") for s in (A, B)}
            two.stage_files(B, office)
            check("a PDF, a Word, an Excel and a PowerPoint file are staged on phone B", ui[B].wait(30, contains=f"{len(office)} items"))
            say("THE VIDEO, PART 2, with documents: OPEN hand over phone B until it glows, CLOSE it, carry the fist over phone A and OPEN it there.")
            wait_until(lambda: ui[A].find(text="Catch"), 240, every=0.3)
            landed = {m["expectedName"]: wait_until(lambda m=m: two.pulled_matches(A, "Download", m["expectedName"], m["sha256"]), 240, every=2) for m in office}
            seen = {s: w.stop() for s, w in watches.items()}
            missing = [n for n, p in landed.items() if not p]
            check("a hand grabs the documents over phone B and drops them over phone A: each in A's Download byte for byte, no finger on either screen",
                  not missing and seen[B][0] == 0 and seen[A][0] == 0 and "Grab" in seen[B][2] and "Release" in seen[A][2],
                  f"{', '.join(n for n, p in landed.items() if p)}" + (f"; not there: {', '.join(missing)}" if missing else "")
                  + f"; touches B {seen[B][0]}, A {seen[A][0]}; events B {seen[B][2] or 'none'}, A {seen[A][2] or 'none'}")
            ui[A].wait(30, contains="saved in GrabDrop folders")
            catch_line = next((l for l in reversed(watches[A].hand_path.read_text("utf-8", "replace").splitlines()) if "catch: print distance=" in l), "")
            note(f"(what A measured of the catching hand against the grabbing one: {catch_line.split('catch: ', 1)[-1] or 'no catch line'})")

        if READY:
            # -------------------------------------------------------------- Ready mode: GrabDrop closed on B
            check("both copies reopened fresh for Ready mode", two.fresh_start((A, ui[A]), (B, ui[B])))
            wait_until(lambda: peer_ready(ui[A]) and peer_ready(ui[B]), 120 if DIRECT else 30)
            adb(B, "shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity", "-a", "app.grabdrop.READY_ON")
            time.sleep(4)
            adb(B, "shell", "input", "keyevent", "KEYCODE_HOME")
            time.sleep(2)
            services = adb(B, "shell", "dumpsys", "activity", "services", f"{PKG}/.service.ReadyService", check_rc=False)
            resumed = adb(B, "shell", "dumpsys", "activity", "activities", check_rc=False)
            in_front = re.search(r"(mResumedActivity|topResumedActivity|ResumedActivity).*" + re.escape(PKG) + "/", resumed) is not None
            check("Ready mode is on and GrabDrop is not on phone B's screen", "ServiceRecord" in services and not in_front,
                  f"service {'running' if 'ServiceRecord' in services else 'not running'}; GrabDrop {'in front' if in_front else 'not in front'}")
            two.empty_shared_folders(B)
            watches = {B: Watch(B, "ready")} if HANDS else {}
            two.stage_files(A, [photo])
            check("a photo is staged on phone A", ui[A].wait(30, contains="photo"))
            offered = press(A, ui[A], "Grab", lambda: "Catch" in adb(B, "shell", "dumpsys", "notification", "--noredact", check_rc=False), "TAP 'Grab' on phone A.")
            check("phone B, with GrabDrop closed, is told something is waiting (its notification offers Catch)", offered)
            if HANDS:
                say("READY MODE: GrabDrop is closed on phone B. Make a FIST over phone B, then OPEN your hand there. Do not touch phone B.")
            else:
                say("READY MODE: pull down phone B's notifications and tap Catch on GrabDrop's notification.")
            landed = wait_until(lambda: two.pulled_matches(B, "Pictures", photo["expectedName"], photo["sha256"]), 240, every=2)
            seen = watches[B].stop() if HANDS else None
            how = f"by hand: touches {seen[0]}, {seen[1]} frames with a hand, events {seen[2] or 'none'}" if seen else "by the notification"
            check("with GrabDrop closed on phone B, the photo grabbed on A lands on B byte for byte (Ready mode)", bool(landed), how)
            adb(B, "shell", "am", "force-stop", PKG)

        # ------------------------------------------------------------------ every format, each way
        every_format(A, B, ui[A], ui[B], manifest)
        every_format(B, A, ui[B], ui[A], manifest)

        if SPEED_MB:
            # ------------------------------------------------------------------ one large file, timed by the app
            big = OUT / f"speed-{SPEED_MB}MB.bin"
            with open(big, "wb") as f:
                for _ in range(SPEED_MB):
                    f.write(__import__("os").urandom(1 << 20))
            digest = two.sha(big)
            check("both copies reopened fresh for the large file", two.fresh_start((A, ui[A]), (B, ui[B])))
            wait_until(lambda: peer_ready(ui[A]) and peer_ready(ui[B]), 120 if DIRECT else 30)
            two.empty_shared_folders(B)
            stage_one(A, big)
            check(f"a {SPEED_MB} MB file is staged on phone A", ui[A].wait(60, contains=big.name.rsplit(".", 1)[0]) or ui[A].wait(30, contains="MB"))
            offered = press(A, ui[A], "Grab", lambda: ui[B].find(text="Catch"), "TAP 'Grab' on phone A.")
            caught = offered and press(B, ui[B], "Catch", lambda: ui[B].find(contains="saved in GrabDrop folders"), "TAP 'Catch' on phone B.", last=True, timeout=600)
            landed = caught and wait_until(lambda: two.pulled_matches(B, "Download", big.name, digest), 300, every=3)
            timing = next((l for l in reversed(logs[B].text().splitlines()) if "INCOMING COMPLETED" in l and f"{SPEED_MB * 1048576} bytes" in l), "") if DIRECT else ""
            check(f"the {SPEED_MB} MB file arrives on phone B byte for byte", bool(landed), (timing.split(": ", 1)[-1] if timing else "no timing line"))

        if DIRECT:
            for s in (A, B):
                moved = p2p_bytes(s) - p2p_before[s]
                still = wifi_state(s)
                check(f"phone {label(s)}: everything went over the Wi-Fi Direct link (the kernel's count on its p2p interface), still on no network",
                      moved > 2 * sum(m["size"] for m in manifest) and not still[1] and not still[2],
                      f"{moved:,} bytes on Wi-Fi Direct; Wi-Fi {'joined' if still[1] else 'joined to nothing'}, address {still[2] or 'none'}")

        # ------------------------------------------------------------------ Android's own count, both phones
        for s in (A, B):
            after = traffic(s, uid[s]) if counted[s] else None
            if after:
                used, wifi = after["mobile data"] - counted[s]["mobile data"], after["Wi-Fi"] - counted[s]["Wi-Fi"]
                # Over Wi-Fi Direct Android may not count the app's bytes as Wi-Fi at all: the kernel's count above is the proof there.
                check(f"phone {label(s)}: GrabDrop used no mobile data (Android's own count)", used == 0 and (wifi > 0 or DIRECT),
                      f"Wi-Fi {wifi:,} bytes, mobile data {used:,} bytes")
            else:
                note(f"(phone {label(s)}'s per-app counts could not be read)")
    finally:
        for log in (locals().get("logs") or {}).values():
            log.stop()
        for s in (A, B):
            created = [f for f in e2e.SHARED_FOLDERS if f not in before.get(s, set(e2e.SHARED_FOLDERS))]
            for f in created:
                adb(s, "shell", "content", "delete", "--uri", "content://media/external/file", "--where", f"\"relative_path LIKE '{f}/GrabDrop/%'\"", check_rc=False)
                adb(s, "shell", "rm", "-rf", f"/sdcard/{f}/GrabDrop", check_rc=False)
            adb(s, "uninstall", PKG, check_rc=False)
            left = [f for f in created if adb(s, "shell", "ls", "-d", f"/sdcard/{f}/GrabDrop", check_rc=False).strip().endswith("GrabDrop")]
            installed = f"package:{PKG}" in adb(s, "shell", "pm", "list", "packages", PKG, check_rc=False).split()
            note(f"cleanup on phone {label(s)}: folders left {', '.join(left) or 'none'}; GrabDrop {'still installed' if installed else 'uninstalled'}")
    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(main())
