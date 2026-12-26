#!/usr/bin/env python3
"""
Beam check on two physical phones: a photo goes from phone A's screen into phone B's camera, by light,
with no radio at all, and phone B's chime tells phone A it was caught.

The person holds phone B's back camera to phone A's screen when asked. This script changes no phone
setting: the radios are read and reported. For the proof, switch airplane mode on (Wi-Fi and Bluetooth
off) on both phones yourself; --airplane then fails the run unless both really are.

USB is only the remote control (installing, staging the photo, reading logs and screens). Checked:
  1. both phones' radios (airplane mode, Wi-Fi, Bluetooth, NFC), as found;
  2. the photo arrives on phone B, saved in its gallery, byte for byte (SHA-256);
  3. how long it took from phone B's first record, and the speed;
  4. the beam is private by default: phone B chimes its one-time key and phone A hears it and seals
     the beam for it (if phone A hears nothing, it is sent without privacy so the light is still tested);
  5. phone A heard phone B's "caught it" chime on its microphone and said so on screen.
Afterwards GrabDrop is uninstalled from both and the files this run made are removed.

Usage: python tools/beam_phones_check.py [--a SERIAL --b SERIAL] [--file PATH] [--airplane] [--pour]
Without --a and --b it waits for two phones on USB (emulators are left alone) and takes them in serial
order: phone A beams, phone B catches. Needs `gradlew :app:assembleDebug`; both phones unlocked with USB
debugging on.
"""
import hashlib
import pathlib
import re
import subprocess
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import e2e_emulator as e2e  # noqa: E402
import two_apps_check as two  # noqa: E402  (its helpers take a serial; nothing in it runs on import)

ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "tools" / "out-beam-phones"
PKG = "app.grabdrop"
A = sys.argv[sys.argv.index("--a") + 1] if "--a" in sys.argv else None
B = sys.argv[sys.argv.index("--b") + 1] if "--b" in sys.argv else None
PHOTO = pathlib.Path(sys.argv[sys.argv.index("--file") + 1]) if "--file" in sys.argv else ROOT / "app" / "src" / "androidTest" / "assets" / "hands" / "right_hands.jpg"
AIRPLANE = "--airplane" in sys.argv
# With --pour nothing is tapped: phone A is turned face down above phone B, which (with no network)
# notices the beam with its front camera and catches it by itself. Needs both phones offline (--airplane).
POUR = "--pour" in sys.argv
adb, wait_until = two.adb, two.wait_until
RESULTS = []


def phones_on_usb():
    """Physical phones adb sees, ready or waiting for the person to allow USB debugging (never emulators)."""
    out = subprocess.run([e2e.ADB, "devices"], capture_output=True, text=True).stdout
    ready, unauthorized = [], []
    for line in out.splitlines()[1:]:
        parts = line.split("\t")
        if len(parts) != 2 or parts[0].startswith("emulator-"):
            continue
        (ready if parts[1] == "device" else unauthorized if parts[1] == "unauthorized" else []).append(parts[0])
    return sorted(ready), sorted(unauthorized)


def check(name, ok, detail=""):
    RESULTS.append((name, bool(ok)))
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f"  ({detail})" if detail not in ("", None) else ""), flush=True)
    return ok


def say(text):
    print(f"ACTION  {text}", flush=True)


def label(serial):
    return "A" if serial == A else "B"


def radios(serial):
    """Airplane mode, Wi-Fi, Bluetooth and NFC as the phone reports them (read only)."""
    g = lambda key: adb(serial, "shell", "settings", "get", "global", key, check_rc=False).strip()  # noqa: E731
    features = adb(serial, "shell", "pm", "list", "features", check_rc=False)
    nfc = "none"
    if "android.hardware.nfc" in features:
        state = re.search(r"mState=(\w+)", adb(serial, "shell", "dumpsys", "nfc", check_rc=False))
        nfc = state.group(1).lower() if state else "present"
    wifi = adb(serial, "shell", "cmd", "wifi", "status", check_rc=False)
    return {
        "airplane": g("airplane_mode_on") == "1",
        "wifi": not ("Wifi is disabled" in wifi or g("wifi_on") == "0"),
        "bluetooth": g("bluetooth_on") == "1",
        "nfc": nfc,
    }


def radio_text(r):
    return (f"airplane mode {'on' if r['airplane'] else 'off'}, Wi-Fi {'on' if r['wifi'] else 'off'}, "
            f"Bluetooth {'on' if r['bluetooth'] else 'off'}, NFC {r['nfc']}")


def no_radio(r):
    return r["airplane"] and not r["wifi"] and not r["bluetooth"] and r["nfc"] in ("none", "off", "state_off", "1")


def apk_for(serial):
    abi = adb(serial, "shell", "getprop", "ro.product.cpu.abi", check_rc=False).strip()
    name = {"arm64-v8a": "app-arm64-v8a-debug.apk", "armeabi-v7a": "app-armeabi-v7a-debug.apk", "x86_64": "app-x86_64-debug.apk"}.get(abi, "app-universal-debug.apk")
    return ROOT / "app" / "build" / "outputs" / "apk" / "debug" / name


def install(serial):
    say(f"If phone {label(serial)} asks whether to install GrabDrop via USB, tap Install.")
    result = adb(serial, "install", "-r", "-g", str(apk_for(serial)), timeout=600, check_rc=False)
    if "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in result:
        adb(serial, "uninstall", PKG, check_rc=False)
        result = adb(serial, "install", "-r", "-g", str(apk_for(serial)), timeout=600, check_rc=False)
    ok = "Success" in result
    if not ok and "USER_RESTRICTED" in result:
        adb(serial, "push", str(apk_for(serial)), "/sdcard/Download/GrabDrop-test.apk", timeout=600, check_rc=False)
        say(f"Phone {label(serial)} blocks installs over USB. On it, open Files > Downloads, tap GrabDrop-test.apk and install it.")
        ok = bool(wait_until(lambda: f"package:{PKG}" in adb(serial, "shell", "pm", "list", "packages", PKG, check_rc=False).split(), 600, every=3))
        adb(serial, "shell", "rm", "-f", "/sdcard/Download/GrabDrop-test.apk", check_rc=False)
    check(f"phone {label(serial)}: GrabDrop's debug build installs", ok, result.strip().splitlines()[-1][:120] if result.strip() else "")
    adb(serial, "shell", "pm", "clear", PKG, check_rc=False)
    for p in ("CAMERA", "RECORD_AUDIO", "POST_NOTIFICATIONS", "NEARBY_WIFI_DEVICES"):
        adb(serial, "shell", "pm", "grant", PKG, f"android.permission.{p}", check_rc=False)
    return ok


def can_tap(serial):
    out = adb(serial, "shell", "input", "keyevent", "KEYCODE_WAKEUP", check_rc=False, timeout=30)
    return "SecurityException" not in out and "INJECT_EVENTS" not in out


def press(serial, ui, text, done, prompt, timeout=120):
    """Taps [text] where the phone allows it, else asks the person to; True once [done] holds."""
    if can_tap(serial) and two.press_settled(ui, text, done):
        return True
    say(prompt)
    return bool(wait_until(done, timeout))


class Log:
    """A phone's beam and chime log from now on, with the phone's own clock (epoch seconds)."""

    def __init__(self, serial):
        self.path = OUT / f"logcat-{label(serial)}.txt"
        adb(serial, "logcat", "-c", check_rc=False)
        self.f = open(self.path, "wb")
        self.p = subprocess.Popen([e2e.ADB, "-s", serial, "logcat", "-v", "epoch", "-s", "GrabDropBeam:D", "GrabDropChime:D"],
                                  stdout=self.f, stderr=subprocess.DEVNULL)

    def text(self):
        self.f.flush()
        return self.path.read_text("utf-8", "replace")

    def first(self, pattern):
        for line in self.text().splitlines():
            if re.search(pattern, line):
                t = re.match(r"\s*(\d+\.\d+)", line)
                return float(t.group(1)) if t else None
        return None

    def stop(self):
        self.p.terminate()
        try:
            self.p.wait(10)
        except subprocess.TimeoutExpired:
            self.p.kill()
        self.f.close()


def main():
    global A, B
    if not (A and B):
        ready, unauthorized = phones_on_usb()
        if len(ready) < 2:
            say("Plug in both phones by USB, unlocked, with USB debugging on (waiting up to 10 minutes).")
        deadline = time.time() + 600
        told = set()
        while len(ready) < 2 and time.time() < deadline:
            for u in unauthorized:
                if u not in told:
                    told.add(u)
                    say(f"A phone ({u[:4]}...) is waiting for you: on it, allow USB debugging for this computer.")
            time.sleep(2)
            ready, unauthorized = phones_on_usb()
        if len(ready) < 2:
            sys.exit("two phones did not appear on USB; plug them in and run again")
        A, B = ready[0], ready[1]
    OUT.mkdir(parents=True, exist_ok=True)
    original = PHOTO.read_bytes()
    name = "beam-phones-" + PHOTO.name
    note_name = "beam-phones-note.txt"
    note = ("Grabbed by a hand, poured by light, answered by sound. No Wi-Fi, no Bluetooth, no NFC.\n" * 40).encode("utf-8")
    expected = {name: original, note_name: note}
    print(f"Beam check on two phones: {PHOTO.name} ({len(original):,} bytes) from A ({A}) to B ({B}) by light only", flush=True)
    ui = {A: two.DeviceUi(A), B: two.DeviceUi(B)}
    logs = {}
    try:
        for s in (A, B):
            print(f"      phone {label(s)}: {adb(s, 'shell', 'getprop', 'ro.product.manufacturer', check_rc=False).strip()} "
                  f"{adb(s, 'shell', 'getprop', 'ro.product.model', check_rc=False).strip()}, Android "
                  f"{adb(s, 'shell', 'getprop', 'ro.build.version.release', check_rc=False).strip()}", flush=True)
        if AIRPLANE:
            for s in (A, B):
                if not no_radio(radios(s)):
                    say(f"On phone {label(s)}: switch airplane mode ON, and check Wi-Fi, Bluetooth and NFC are off.")
                    wait_until(lambda s=s: no_radio(radios(s)), 600, every=3)
        found = {s: radios(s) for s in (A, B)}
        for s in (A, B):
            ok = no_radio(found[s]) if AIRPLANE else True
            check(f"phone {label(s)}: radios as found: {radio_text(found[s])}", ok,
                  "every radio off" if no_radio(found[s]) else ("required by --airplane" if AIRPLANE else "reported only"))

        for s in (A, B):
            install(s)

        # Phone B opens its camera to catch (with --pour it is left alone to notice the beam itself).
        logs = {s: Log(s) for s in (A, B)}
        adb(B, "shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity")
        check("phone B: GrabDrop opens", ui[B].wait(60, text="Pick something to grab"))
        if POUR:
            check("phone B: says it has no network and will catch a beam held over it by itself", ui[B].wait(30, contains="catches it by itself"))
        else:
            press(B, ui[B], "Catch beam", lambda: ui[B].find(text="Catch a beam"), "On phone B, tap Catch beam (bottom row).")
            check("phone B: its camera is ready to catch", ui[B].wait(30, text="Catch a beam"))

        # Phone A stages a photo and a note together, and beams both.
        remote = f"/sdcard/Android/data/{PKG}/files/e2e"
        adb(A, "shell", "rm", "-rf", remote, check_rc=False)
        adb(A, "shell", "mkdir", "-p", f"{remote}/beam", check_rc=False)
        adb(A, "push", str(PHOTO), f"{remote}/beam/{name}", timeout=300)
        (OUT / note_name).write_bytes(note)
        adb(A, "push", str(OUT / note_name), f"{remote}/beam/{note_name}", timeout=60)
        adb(A, "shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity", "-a", "app.grabdrop.debug.STAGE_DIR")
        check("phone A: the photo and the note are staged together", ui[A].wait(60, text="2 items"))
        if POUR:
            say("On phone A: hold your open hand flat over the screen, then close it into a fist (the grab).")
            grabbed = ui[A].wait(120, contains="hold this phone face down a hand's length above the other one to drop it")
            check("phone A: grabbed by your hand, no tap; with no network it says to turn it over the other phone", grabbed)
            say("Lay phone B face up. Turn phone A face down and hold it a hand's length (15 cm) above phone B, "
                "its screen over phone B's front camera, and keep it still until phone B shows what it caught.")
            beaming = ui[A].wait(120, contains="Beaming")
            check("phone A: turned face down, it starts beaming by itself, no tap", beaming)
            caught = ui[B].wait(120, text="Catch a beam")
            check("phone B: nothing tapped, its front camera notices the beam and starts catching by itself", caught)
        else:
            press(A, ui[A], "Beam", lambda: ui[A].find(contains="Beaming"), "On phone A, tap Beam (next to Grab).")
            beaming = ui[A].wait(30, contains="Beaming")
            check("phone A: its screen beams the photo", beaming)
            say("Hold phone B's back camera to phone A's screen, about a hand's length (15 cm) away, the whole pattern "
                "in view, and keep both still until phone B shows the photo.")
        t0 = time.time()
        # A private beam (the default) opens only once phone A has phone B's key: read by light from phone B's
        # screen when poured face to face (1.4 on), else heard by sound (nine chimes, quiet band first).
        sealed = wait_until(lambda: re.search(r"bytes sealed:", logs[A].text()), 30, every=1)
        check("phone A: the beam is private (sealed for whichever phone answers)", sealed,
              "sealed" if sealed else "an open beam (Private beams is off in Settings)")
        if sealed:
            # Phone A logs "sealed for the key heard" whichever way the key came; "key read by light" when by light.
            keyed = wait_until(lambda: "sealed for the key heard" in logs[A].text(), 60, every=1)
            by_light = "key read by light" in logs[A].text()
            sent, got = logs[B].first(r"answer KEY in"), logs[A].first(r"sealed for the key heard")
            if POUR:
                check("phone B: face up, it shows its key on its screen for phone A's camera",
                      "showing its key by light" in logs[B].text())
            check("phone B: chimed its one-time key (nine chimes)", sent is not None,
                  ", ".join(re.findall(r"answer KEY in \d+ chimes[^\n]*?, (quiet|audible)", logs[B].text())) or "")
            check("phone A: has phone B's key and sealed the beam for it", keyed,
                  ("read by light with its front camera" if by_light else
                   f"heard on its microphone, {got - sent:.1f} s after phone B began chiming it (the two phones' clocks)" if sent and got else
                   "heard on its microphone") if keyed else
                  "not heard; listening: " + ("yes" if "listening at" in logs[A].text() else "no microphone"))
            if not keyed:
                # The sound failed: the light path is still tested, sent without privacy from phone A's own offer.
                press(A, ui[A], "Without privacy", lambda: not ui[A].find(text="Without privacy") and ui[A].find(contains="Beaming"),
                      "Phone A did not hear phone B's key. On phone A, tap Without privacy (it shows 25 s after the beam starts).", timeout=90)
        done = wait_until(lambda: "COMPLETE" in logs[B].text(), 240, every=1)
        check("phone B: everything arrives through its camera", done, f"{time.time() - t0:.0f} s after asking" if done else "not within 240 s")
        first = logs[B].first(r"frame .*: [1-9]\d*/")
        complete = logs[B].first(r"COMPLETE")
        if first and complete:
            took = max(0.1, complete - first)
            total = sum(len(v) for v in expected.values())
            check("phone B: time from its first read frame to everything", True, f"{took:.1f} s, {total / took / 1000:.1f} KB/s")
        frames = re.findall(r"frame (\d+)x(\d+): (\d+)/(\d+) records .* in (\d+) ms", logs[B].text())
        if frames:
            read = sum(1 for f in frames if int(f[2]) > 0)
            ms = sorted(int(f[4]) for f in frames)
            print(f"      phone B: camera {frames[0][0]}x{frames[0][1]}; of {len(frames)} logged frames {read} read; "
                  f"decode {ms[len(ms) // 2]} ms median", flush=True)

        received = ui[B].wait(60, contains="2 items")
        check("phone B: shows both caught items", received)
        q = adb(B, "shell", "content", "query", "--uri", "content://media/external/file",
                "--projection", "_display_name:relative_path:_size", "--where", "\"_display_name LIKE 'beam-phones-%'\"", check_rc=False)
        rows = {m.group(1): m.group(2) for m in re.finditer(r"_display_name=([^,]+), relative_path=([^,]+), _size=(\d+)", q)}
        check("phone B: both items are saved where caught files go", set(rows) >= set(expected),
              "; ".join(f"{n} in {rows[n]}" for n in sorted(rows)) or q.strip()[:200])
        for item_name, want in expected.items():
            if item_name in rows:
                data = adb(B, "exec-out", "cat", f"/sdcard/{rows[item_name]}{item_name}", binary=True)
                check(f"phone B: {item_name} is byte for byte the original", data == want,
                      f"sha256 {hashlib.sha256(data).hexdigest()[:16]}... vs {hashlib.sha256(want).hexdigest()[:16]}...")
                adb(B, "shell", "rm", "-f", f"/sdcard/{rows[item_name]}{item_name}", check_rc=False)

        heard = wait_until(lambda: re.search(r"heard CAUGHT", logs[A].text()), 20, every=1)
        played = wait_until(lambda: "played CAUGHT" in logs[B].text(), 15, every=1)
        check("phone B: played its 'caught it' chime", played,
              ", ".join(re.findall(r"played CAUGHT[^\n]*?(quiet|audible)", logs[B].text())))
        check("phone A: heard the chime on its microphone", heard,
              "it did" if heard else ("listening: " + ("yes" if "listening at" in logs[A].text() else "no microphone")))
        # Whether these two phones carry the band above hearing (17 to 20 kHz): what phone A heard, by band.
        bands = re.findall(r"heard (SEEN|GROW|KEY|CAUGHT) [^\n]*\((quiet|audible)\)", logs[A].text())
        quiet_heard = sorted({k for k, b in bands if b == "quiet"})
        print(f"      chimes above hearing (17 to 20 kHz) heard by phone A: {', '.join(quiet_heard) if quiet_heard else 'none'}"
              f"; audible ones: {', '.join(sorted({k for k, b in bands if b == 'audible'})) or 'none'}", flush=True)
        check("phone A: says it was caught", ui[A].wait(10, contains="Caught") or ui[A].find(text="Pick something to grab"))
        for s in (A, B):
            found_after = radios(s)
            if AIRPLANE:
                check(f"phone {label(s)}: still no radio on at the end", no_radio(found_after), radio_text(found_after))
    except Exception as e:  # noqa: BLE001 - every failure is reported as a failed check
        check(f"the run finished ({type(e).__name__}: {e})", False)
    finally:
        for log in logs.values():
            log.stop()
        for s in (A, B):
            adb(s, "shell", "rm", "-rf", f"/sdcard/Android/data/{PKG}/files/e2e", check_rc=False)
            adb(s, "uninstall", PKG, check_rc=False)
    passed = sum(1 for _, ok in RESULTS if ok)
    print(f"\nBeam check on two phones: {passed}/{len(RESULTS)} passed (logs in {OUT})", flush=True)
    return 0 if passed == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
