#!/usr/bin/env python3
"""
Two copies of GrabDrop talking to each other: a real phone and an Android emulator, both running the
app (debug build), over the phone's Wi-Fi. No desktop companion in the middle.

The emulator sits behind its own NAT, so the phone reaches it through this computer: adb forwards the
emulator's GrabDrop port to 127.0.0.1, and tools/two_apps/Relay.java (run by the same Java the firewall
already lets accept connections) listens on this computer's Wi-Fi address. The emulator reaches the
phone directly. Each app adds the other by address (beacons cannot cross the emulator's NAT).

Checks: pairing with the same code on both screens; the person's hand grabbing on the phone and the
emulator catching (hand pictures played as its camera frames); the emulator grabbing and the person's
hand catching on the phone, no finger on the screen either time (read from the touchscreen itself)
and the hand model's own events logged; then all 84 formats each way, byte for byte, in the right
folders. The phone is cleaned up afterwards.

Usage: python tools/two_apps_check.py --phone SERIAL [--emulator SERIAL]   (emulator-5554 unless named)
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

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import e2e_emulator as e2e  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "tools" / "out-two-apps"
PKG = "app.grabdrop"
EMU = sys.argv[sys.argv.index("--emulator") + 1] if "--emulator" in sys.argv else "emulator-5554"
PHONE = sys.argv[sys.argv.index("--phone") + 1] if "--phone" in sys.argv else None
HANDS = "--no-hands" not in sys.argv  # the hand steps need a person at the phone
KEEP_APP = "--keep-app" in sys.argv
REUSE_INSTALL = "--reuse-install" in sys.argv
RELAY_PORT = 48400
FORWARD_PORT = 48300
APP_PORT = 47362
JAVA = str(pathlib.Path(os.environ.get("JAVA_HOME") or pathlib.Path.home() / "Desktop/FitBook/work/android-tools/jdk-17.0.20.1+1") / "bin" / "java.exe")
os.environ.setdefault("JAVA_HOME", str(pathlib.Path(JAVA).parent.parent))
check, results = e2e.check, e2e.results


def say(text):
    print(f"ACTION  {text}", flush=True)


def note(text):
    print(f"      {text}", flush=True)


def adb(serial, *args, timeout=120, check_rc=True, binary=False):
    r = subprocess.run([e2e.ADB, "-s", serial, *args], capture_output=True, timeout=timeout)
    if check_rc and r.returncode != 0:
        raise RuntimeError(f"adb -s {serial} {' '.join(args)}: {(r.stdout + r.stderr).decode('utf-8', 'replace')[-300:]}")
    return r.stdout if binary else (r.stdout + r.stderr).decode("utf-8", "replace")


def use(serial):
    """The shared e2e helpers (hand frames, add by address, pulling files back) act on ANDROID_SERIAL."""
    os.environ["ANDROID_SERIAL"] = serial


class DeviceUi(e2e.Ui):
    """Screen readings and taps on one named device, whatever ANDROID_SERIAL says."""

    def __init__(self, serial):
        self.serial = serial

    def nodes(self):
        for _ in range(6):
            raw = adb(self.serial, "exec-out", "uiautomator", "dump", "/dev/tty", check_rc=False, timeout=60)
            start, end = raw.find("<?xml"), raw.rfind("</hierarchy>")
            if start >= 0 and end > start:
                self.last_error = None
                return list(ET.fromstring(raw[start:end + len("</hierarchy>")]).iter("node"))
            self.last_error = " ".join(raw.split())[:160] or "no output"
            time.sleep(0.7)
        return []

    def tap(self, node):
        x, y = self.center(node)
        adb(self.serial, "shell", "input", "tap", str(x), str(y))
        time.sleep(0.6)


def sha(path):
    return hashlib.sha256(pathlib.Path(path).read_bytes()).hexdigest()


def press_settled(ui, label, done, last=False, tries=3, wait_done=10):
    """Taps [label] once the screen has settled (a sheet sliding in with animations on moves its buttons
    after the first reading), then waits for [done]; taps again if the press did not take. True once done."""
    for _ in range(tries):
        if done():
            return True
        if not ui.wait(15, text=label):
            return bool(done())
        time.sleep(1.5)
        hits = ui.find(text=label)
        if hits:
            ui.tap(hits[-1] if last else hits[0])
        if wait_until(done, wait_done):
            return True
    return bool(done())


def go_home(serial, ui):
    """Back to the home screen, so no older "saved in GrabDrop folders" screen is left underneath to be
    mistaken for the next catch's (it was, once: a catch sheet over the last received screen)."""
    for _ in range(4):
        if ui.find(text="Pick something to grab") or ui.find(contains="items") and ui.find(text="Grab"):
            return True
        adb(serial, "shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(1)
    adb(serial, "shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity")
    return bool(ui.wait(10, text="Pick something to grab"))


def empty_shared_folders(serial):
    """Empties a device's GrabDrop folders, so whatever is checked afterwards arrived in this run."""
    adb(serial, "shell", "content", "delete", "--uri", "content://media/external/file", "--where", "\"relative_path LIKE '%GrabDrop/%'\"", check_rc=False)
    adb(serial, "shell", "rm", "-rf", *[f"/sdcard/{f}/GrabDrop" for f in e2e.SHARED_FOLDERS], check_rc=False)
    left = adb(serial, "shell", "find", *[f"/sdcard/{f}/GrabDrop" for f in e2e.SHARED_FOLDERS], "-type", "f", check_rc=False)
    return not any(l.strip().startswith("/sdcard/") for l in left.splitlines())


def tap_if_there(ui, label, timeout=15, last=False):
    """Taps [label] if it shows up; a person at the phone may already have pressed it (or caught or
    grabbed by hand), which is fine: what matters is checked afterwards, not who pressed."""
    hits = ui.wait(timeout, text=label)
    if hits:
        ui.tap(hits[-1] if last else hits[0])
        return True
    return False


def wait_until(condition, timeout, every=0.5):
    end = time.time() + timeout
    while time.time() < end:
        r = condition()
        if r:
            return r
        time.sleep(every)
    return None


def wifi_ip(serial):
    m = re.search(r"inet (\d+\.\d+\.\d+\.\d+)/", adb(serial, "shell", "ip", "-4", "addr", "show", "wlan0", check_rc=False))
    return m.group(1) if m else None


def computer_ip_toward(ip):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect((ip, APP_PORT))
        return s.getsockname()[0]
    finally:
        s.close()


def touchscreen(serial):
    device = None
    for line in adb(serial, "shell", "getevent", "-lp", check_rc=False).splitlines():
        m = re.match(r"add device \d+: (\S+)", line)
        if m:
            device = m.group(1)
        elif device and "ABS_MT_POSITION_X" in line:
            return device
    return None


class Watch:
    """On the phone, from before a hand step: real fingers on the glass (the touchscreen's kernel device,
    which simulated taps never pass through) and the debug build's per-frame hand readings and events."""

    def __init__(self, name, device):
        self.touch_path, self.hand_path = OUT / f"touches-{name}.log", OUT / f"hands-{name}.log"
        self.since = adb(PHONE, "shell", "date '+%m-%d %H:%M:%S.000'").strip()
        self.tf, self.hf = open(self.touch_path, "wb"), open(self.hand_path, "wb")
        self.touch = subprocess.Popen([e2e.ADB, "-s", PHONE, "shell", f"echo PID=$$; exec getevent -lt {device}"], stdout=self.tf, stderr=subprocess.STDOUT)
        self.hands = subprocess.Popen([e2e.ADB, "-s", PHONE, "logcat", "-v", "time", "-T", "1", "-s", "GrabDropHands:D"], stdout=self.hf, stderr=subprocess.DEVNULL)

    def stop(self):
        time.sleep(0.5)
        pid = re.search(r"PID=(\d+)", self.touch_path.read_text("utf-8", "replace"))
        if pid:
            adb(PHONE, "shell", "kill", pid.group(1), check_rc=False)
        for p in (self.touch, self.hands):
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


def stage_files(serial, files):
    """Stages exactly [files] (fixture records) with the debug build's staging hook."""
    remote = f"/sdcard/Android/data/{PKG}/files/e2e"
    adb(serial, "shell", "rm", "-rf", remote, check_rc=False)
    adb(serial, "shell", "mkdir", "-p", remote, check_rc=False)
    for m in files:
        adb(serial, "push", str(e2e.FIXTURES / m["dir"] / m["file"]), f"{remote}/{m['dir']}/{m['file']}", timeout=60)
    adb(serial, "shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity", "-a", "app.grabdrop.debug.STAGE_DIR")


def pulled_matches(serial, folder, name, digest):
    listing = adb(serial, "shell", "find", f"/sdcard/{folder}/GrabDrop", "-name", name.rsplit(".", 1)[0] + "*", "-type", "f", check_rc=False)
    for i, path in enumerate(l.strip() for l in listing.splitlines() if l.strip().startswith("/sdcard/")):
        local = OUT / f"pulled-{serial[-4:]}-{i}"
        adb(serial, "pull", path, str(local), timeout=60)
        if sha(local) == digest:
            return path
    return None


def main():
    if not PHONE:
        sys.exit("usage: two_apps_check.py --phone SERIAL")
    manifest = json.loads(e2e.FIXTURES.joinpath("manifest.json").read_text("utf-8"))
    photo = next(m for m in manifest if m["expectedName"] == "photo.jpg")
    picture = next(m for m in manifest if m["expectedName"] == "screenshot.png")
    if OUT.exists():
        shutil.rmtree(OUT)
    OUT.mkdir(parents=True)
    phone_ui, emu_ui = DeviceUi(PHONE), DeviceUi(EMU)
    relay = None
    phone_folders_before = {f for f in e2e.SHARED_FOLDERS if adb(PHONE, "shell", "ls", "-d", f"/sdcard/{f}/GrabDrop", check_rc=False).strip().endswith("GrabDrop")}
    try:
        phone_ip = wifi_ip(PHONE)
        pc_ip = computer_ip_toward(phone_ip)
        note(f"phone {adb(PHONE, 'shell', 'getprop', 'ro.product.model').strip()} at {phone_ip}; emulator Android {adb(EMU, 'shell', 'getprop', 'ro.build.version.release').strip()}; "
             f"this computer at {pc_ip}")
        device = touchscreen(PHONE)

        # -------------------------------------------------------------- install both copies
        installed = lambda s: f"package:{PKG}" in adb(s, "shell", "pm", "list", "packages", PKG, check_rc=False).split()
        if REUSE_INSTALL and not HANDS and installed(PHONE) and installed(EMU):
            # --reuse-install: the same debug build is already on both (the phone asks a person to approve
            # every USB install); its data is still cleared below, so pairing starts from scratch.
            check("GrabDrop is already installed on both", True)
        else:
            say("If the phone asks whether to install GrabDrop via USB, tap Install.")
            watch = Watch("install", device)
            ok_phone = "Success" in adb(PHONE, "install", "-r", "-g", str(ROOT / "app/build/outputs/apk/debug/app-arm64-v8a-debug.apk"), timeout=600, check_rc=False)
            proof = watch.stop()[0]
            check("GrabDrop installs on the phone", ok_phone)
            note(f"(touchscreen watcher: saw {proof} touches during the install prompt" + ("; it sees fingers)" if proof else "; it proved nothing, so hand steps lean on the hand log)"))
            ok_emu = "Success" in adb(EMU, "install", "-r", "-g", str(ROOT / "app/build/outputs/apk/debug/app-x86_64-debug.apk"), timeout=600, check_rc=False)
            check("GrabDrop installs on the emulator", ok_emu)
        for serial in (PHONE, EMU):
            adb(serial, "shell", "pm", "clear", PKG, check_rc=False)
            for p in ("CAMERA", "POST_NOTIFICATIONS", "NEARBY_WIFI_DEVICES"):
                adb(serial, "shell", "pm", "grant", PKG, f"android.permission.{p}", check_rc=False)
            adb(serial, "shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity")
        check("both copies open", phone_ui.wait(60, text="Pick something to grab") and emu_ui.wait(60, text="Pick something to grab"))
        # Files from earlier runs would satisfy every "landed byte for byte" check below; nothing may be there.
        check("the emulator's GrabDrop folders start empty", empty_shared_folders(EMU))
        header = lambda ui: next((n.get("text").split(" · ")[0] for n in ui.nodes() if " · " in n.get("text", "") and "phones" in n.get("text", "")), None)
        phone_name, emu_name = header(phone_ui), header(emu_ui)
        note(f"(the phone calls itself {phone_name!r}; the emulator calls itself {emu_name!r})")

        # -------------------------------------------------------------- the network path
        adb(EMU, "forward", f"tcp:{FORWARD_PORT}", f"tcp:{APP_PORT}")
        relay = subprocess.Popen([JAVA, str(ROOT / "tools/two_apps/Relay.java"), pc_ip, str(RELAY_PORT), "127.0.0.1", str(FORWARD_PORT)],
                                 stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        relay_lines = []
        threading.Thread(target=lambda: [relay_lines.append(l.decode("utf-8", "replace").strip()) for l in relay.stdout], daemon=True).start()
        check("the relay to the emulator listens on this computer's Wi-Fi address", wait_until(lambda: any(l.startswith("RELAY") for l in relay_lines), 60),
              next((l for l in relay_lines if l.startswith("RELAY")), ""))

        # -------------------------------------------------------------- each adds the other, then pair
        use(PHONE)
        e2e.add_by_address(phone_ui, RELAY_PORT, host=pc_ip)
        check("the phone finds the emulator at this computer's address", phone_ui.wait(60, text=emu_name))
        use(EMU)
        phone_ip = wifi_ip(PHONE) or phone_ip  # the phone may have moved networks since the start
        e2e.add_by_address(emu_ui, APP_PORT, host=phone_ip)
        check("the emulator finds the phone at the phone's own address", emu_ui.wait(60, text=phone_name))
        use(PHONE)
        phone_ui.tap_text(emu_name)
        # The phone asks "Pair with ...?" first; a person at the phone may answer before the test does, so
        # whichever state the phone is in (asking, showing the code, or waiting for the other side) is fine.
        step = wait_until(lambda: "ask" if phone_ui.find(text="Pair") else
                          "code" if any(re.fullmatch(r"\d{3} \d{3}", n.get("text", "")) for n in phone_ui.nodes()) else None, 30)
        if step == "ask":
            tap_if_there(phone_ui, "Pair")
        codes = {}

        def both_codes():
            for key, ui in (("phone", phone_ui), ("emulator", emu_ui)):
                if key not in codes:
                    c = [n.get("text") for n in ui.nodes() if re.fullmatch(r"\d{3} \d{3}", n.get("text", ""))]
                    if c:
                        codes[key] = c[0]
            return len(codes) == 2

        wait_until(both_codes, 40)
        check("both screens show the same pairing code", codes.get("phone") and codes.get("phone") == codes.get("emulator"), str(codes))
        for serial, ui in ((PHONE, phone_ui), (EMU, emu_ui)):  # only where it still waits for an answer
            use(serial)
            tap_if_there(ui, "They match", timeout=5)
        check("the phone shows the emulator as paired", phone_ui.wait(30, text="Paired"))
        check("the emulator shows the phone as paired", emu_ui.wait(30, text="Paired"))

        if HANDS:
            # -------------------------------------------------------------- the phone grabs by hand, the emulator catches by hand
            use(EMU)
            e2e.push_hands()
            # The watchers start before the photo is staged: a person who knows the drill grabs the moment it
            # shows, before any prompt, and that grab must be on record (and told apart from a tap).
            watch = Watch("phone-grab", device)
            stage_files(PHONE, [photo])
            check("a photo is staged on the phone", phone_ui.wait(30, contains="photo") or emu_ui.find(text="Catch"))
            say("GRAB NOW on the phone: open hand about 20 cm in front of the screen, then a fist.")
            sheet = wait_until(lambda: emu_ui.find(text="Catch"), 240, every=0.3)
            downs, frames, events = watch.stop()
            grabbed = bool(sheet) and downs == 0 and "Grab" in events
            check("the person's hand grabs on the phone (no finger on the screen, the model fired Grab)", grabbed,
                  f"{'offered to the emulator' if sheet else 'nothing offered in 240 s'}; touches {downs}; {frames} frames with a hand; events {events or 'none'}")
            check("the emulator shows the phone's drop", sheet)
            use(EMU)
            time.sleep(1.5)
            e2e.play_hand([("fist", 800), ("open", 1000)])
            landed = wait_until(lambda: pulled_matches(EMU, "Pictures", photo["expectedName"], photo["sha256"]), 60, every=2)
            check("a fist opening on the emulator catches it, and the photo lands there byte for byte", landed, landed or "")
            # The app opens what it caught a moment after the file lands; staging before that would be covered
            # by the received screen (and a grab only works on the home screen), so wait for it first.
            emu_ui.wait(30, contains="saved in GrabDrop folders")

            # -------------------------------------------------------------- the emulator grabs by hand, the phone catches by hand
            stage_files(EMU, [picture])
            check("a picture is staged on the emulator", emu_ui.wait(30, contains="screenshot"))
            time.sleep(2)
            watch = Watch("phone-catch", device)
            use(EMU)
            e2e.play_hand([("open", 1000), ("fist", 1000)])
            sheet = phone_ui.wait(60, text="Catch")
            check("the emulator's hand grab reaches the phone (its catch sheet shows)", sheet)
            say("CATCH NOW on the phone: a fist in front of the screen, then open your hand. Do not touch it.")
            landed = wait_until(lambda: pulled_matches(PHONE, "Pictures", picture["expectedName"], picture["sha256"]), 90, every=2)
            downs, frames, events = watch.stop()
            check("the person's hand catches on the phone (no finger on the screen, the model fired Release), byte for byte",
                  landed and downs == 0 and "Release" in events, f"{landed or 'not on the phone'}; touches {downs}; {frames} frames with a hand; events {events or 'none'}")
            phone_ui.wait(30, contains="saved in GrabDrop folders")

        # -------------------------------------------------------------- every format, both ways, into emptied folders
        bulk_both_ways(manifest, phone_ui, emu_ui)
        note(f"(connections through the relay: {sum(1 for l in relay_lines if l.startswith('CONNECTION'))})")
    finally:
        if relay:
            relay.terminate()
        adb(EMU, "forward", "--remove", f"tcp:{FORWARD_PORT}", check_rc=False)
        created = [f for f in e2e.SHARED_FOLDERS if f not in phone_folders_before]
        for f in created:
            adb(PHONE, "shell", "content", "delete", "--uri", "content://media/external/file", "--where", f"\"relative_path LIKE '{f}/GrabDrop/%'\"", check_rc=False)
            adb(PHONE, "shell", "rm", "-rf", f"/sdcard/{f}/GrabDrop", check_rc=False)
        if not KEEP_APP:
            adb(PHONE, "uninstall", PKG, check_rc=False)
        left = [f for f in created if adb(PHONE, "shell", "ls", "-d", f"/sdcard/{f}/GrabDrop", check_rc=False).strip().endswith("GrabDrop")]
        installed = f"package:{PKG}" in adb(PHONE, "shell", "pm", "list", "packages", PKG, check_rc=False).split()
        note(f"cleanup on the phone: folders left: {', '.join(left) or 'none'}; GrabDrop {'still installed' if installed else 'uninstalled'}")
    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    return 0 if not failed else 1


def fresh_start(*pairs):
    """Force-stops and reopens GrabDrop on each (serial, ui): no sheet, received screen or held item left
    over from an earlier step can be mistaken for this step's (pairing and added addresses are kept)."""
    for serial, _ in pairs:
        adb(serial, "shell", "am", "force-stop", PKG)
    for serial, _ in pairs:
        adb(serial, "shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity")
    return all(ui.wait(60, text="Pick something to grab") for _, ui in pairs)


def bulk_both_ways(manifest, phone_ui, emu_ui):
    """All 84 formats from each copy to the other, each direction from a fresh start into emptied folders."""
    for sender, receiver, s_ui, r_ui, name in ((PHONE, EMU, phone_ui, emu_ui, "on-emulator"), (EMU, PHONE, emu_ui, phone_ui, "on-phone")):
        who, whom = ("phone", "emulator") if sender == PHONE else ("emulator", "phone")
        check(f"both copies reopened fresh before the {who}'s 84", fresh_start((PHONE, phone_ui), (EMU, emu_ui)))
        r_ui.wait(30, text="Paired")
        check(f"the {whom}'s GrabDrop folders are emptied first", empty_shared_folders(receiver))
        stage_files(sender, manifest)
        check(f"84 files staged on the {who}", s_ui.wait(60, contains=f"{len(manifest)} items"))
        offered = press_settled(s_ui, "Grab", lambda: r_ui.find(text="Catch"), wait_done=40)
        check(f"the {who}'s grab offers the 84 to the {whom}", offered)
        if not offered:
            for label, ui in ((who, s_ui), (whom, r_ui)):
                texts = [n.get("text") for n in ui.nodes() if n.get("text")]
                note(f"(the {label}'s screen: {' | '.join(texts)[:400]})")
        # Caught means the receiver's own "saved" screen appears: after the fresh start none is left over.
        check(f"the {whom} catches them", press_settled(r_ui, "Catch", lambda: r_ui.find(contains="saved in GrabDrop folders"), last=True))
        check(f"the {whom} opens all 84", r_ui.wait(120, contains=f"{len(manifest)} items") and r_ui.find(contains="saved in GrabDrop folders"))
        use(receiver)
        # The shared helper's labels say "the phone"; it reads whichever device ANDROID_SERIAL names.
        note(f"(the next checks read the {whom}'s GrabDrop folders)")
        e2e.check_saved_on_phone(manifest, OUT / name)


def bulk_main():
    """--bulk-only: both copies already installed and paired (by an earlier run of this script); the
    transfers again, each into freshly emptied folders: the photo from the phone caught on the emulator by
    hand frames, then all 84 formats each way. No person needed. Cleans the phone up afterwards."""
    manifest = json.loads(e2e.FIXTURES.joinpath("manifest.json").read_text("utf-8"))
    photo = next(m for m in manifest if m["expectedName"] == "photo.jpg")
    if OUT.exists():
        shutil.rmtree(OUT)
    OUT.mkdir(parents=True)
    phone_ui, emu_ui = DeviceUi(PHONE), DeviceUi(EMU)
    relay = None
    try:
        phone_ip = wifi_ip(PHONE)
        pc_ip = computer_ip_toward(phone_ip)
        installed = all(f"package:{PKG}" in adb(s, "shell", "pm", "list", "packages", PKG, check_rc=False).split() for s in (PHONE, EMU))
        check("both copies are still installed", installed)
        for s in (PHONE, EMU):
            adb(s, "shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity")
        adb(EMU, "forward", f"tcp:{FORWARD_PORT}", f"tcp:{APP_PORT}")
        relay = subprocess.Popen([JAVA, str(ROOT / "tools/two_apps/Relay.java"), pc_ip, str(RELAY_PORT), "127.0.0.1", str(FORWARD_PORT)],
                                 stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        relay_lines = []
        threading.Thread(target=lambda: [relay_lines.append(l.decode("utf-8", "replace").strip()) for l in relay.stdout], daemon=True).start()
        wait_until(lambda: any(l.startswith("RELAY") for l in relay_lines), 60)
        check("each still shows the other as paired", phone_ui.wait(30, text="Paired") and emu_ui.wait(30, text="Paired"))

        # -------------------------------------------------------------- a photo, caught on the emulator by hand frames
        check("both copies open fresh", fresh_start((PHONE, phone_ui), (EMU, emu_ui)))
        emu_ui.wait(30, text="Paired")
        check("the emulator's GrabDrop folders are emptied first", empty_shared_folders(EMU))
        use(EMU)
        e2e.push_hands()
        stage_files(PHONE, [photo])
        phone_ui.wait(30, contains="photo")
        check("the phone's grab offers the photo to the emulator", press_settled(phone_ui, "Grab", lambda: emu_ui.find(text="Catch")))
        time.sleep(1.5)
        e2e.play_hand([("fist", 800), ("open", 1000)])
        landed = wait_until(lambda: pulled_matches(EMU, "Pictures", photo["expectedName"], photo["sha256"]), 60, every=2)
        check("a fist opening on the emulator catches it, and it lands in an emptied folder byte for byte", landed, landed or "")
        emu_ui.wait(30, contains="saved in GrabDrop folders")

        # -------------------------------------------------------------- every format, both ways, into emptied folders
        bulk_both_ways(manifest, phone_ui, emu_ui)
        note(f"(connections through the relay: {sum(1 for l in relay_lines if l.startswith('CONNECTION'))})")
    finally:
        if relay:
            relay.terminate()
        adb(EMU, "forward", "--remove", f"tcp:{FORWARD_PORT}", check_rc=False)
        empty_shared_folders(PHONE)
        adb(PHONE, "uninstall", PKG, check_rc=False)
        left = [f for f in e2e.SHARED_FOLDERS if adb(PHONE, "shell", "ls", "-d", f"/sdcard/{f}/GrabDrop", check_rc=False).strip().endswith("GrabDrop")]
        still = f"package:{PKG}" in adb(PHONE, "shell", "pm", "list", "packages", PKG, check_rc=False).split()
        note(f"cleanup on the phone: folders left: {', '.join(left) or 'none'}; GrabDrop {'still installed' if still else 'uninstalled'}")
    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(bulk_main() if "--bulk-only" in sys.argv else main())
