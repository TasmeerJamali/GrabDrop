#!/usr/bin/env python3
"""
What the post's video shows, with documents and every other format: two copies of GrabDrop, each on its
own Android 16 emulator, app to app with no desktop companion in between. A hand closing over one
device grabs; a hand opening over the other catches. No taps: the hands are pictures of a real open
hand and fist played as each device's camera frames (the debug build's stand-in for the camera), through
the path live frames take: the hand model, the pose classifier, the gesture engine, the app.

Each emulator reaches the other through this computer: adb forwards each one's GrabDrop port to
127.0.0.1, which an emulator sees as 10.0.2.2. So each adds the other by address (an emulator's NAT
lets no broadcast through).

Checks: pairing with the same code on both screens; documents (PDF, Word, Excel, PowerPoint) grabbed by
hand on A and caught by hand on B, each byte for byte in B's Download folder; other documents
(OpenDocument, EPUB, RTF) the other way; then all 84 formats from A to B and all 84 from B to A, each
batch grabbed by a hand and caught by a hand, byte for byte, each format in its folder.

Prerequisites: two Android 16 emulators running as emulator-5554 and emulator-5556 (for example two
read-only instances of one image: emulator -avd NAME -read-only -port 5554 / -port 5556), the debug
build (`gradlew :app:assembleDebug :core:dumpFixtures`). Exit code 0 means every check passed.
"""
import json
import pathlib
import re
import shutil
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import e2e_emulator as e2e  # noqa: E402
import two_apps_check as two  # noqa: E402  (its helpers take a serial; nothing in it runs on import)

ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "tools" / "out-two-emulators"
PKG = "app.grabdrop"
A, B = "emulator-5554", "emulator-5556"
PORT = {A: 48300, B: 48310}  # this computer's end of each emulator's adb forward
APP_PORT = 47362
APK = ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-x86_64-debug.apk"
adb, check, note, use, wait_until = two.adb, e2e.check, two.note, two.use, two.wait_until
results = e2e.results


def by_name(manifest, *names):
    return [next(m for m in manifest if m["expectedName"] == n) for n in names]


def device_name(ui):
    return next((n.get("text").split(" · ")[0] for n in ui.nodes() if " · " in n.get("text", "") and "phones" in n.get("text", "")), None)


def grab_by_hand(serial, receiver_ui, staged_text):
    """Waits for [staged_text] on [serial]'s screen, then plays an open hand closing into a fist there.
    True once [receiver_ui] shows the catch sheet: the grab can only have come from the hand."""
    ui = two.DeviceUi(serial)
    if not ui.wait(60, contains=staged_text):
        return False
    time.sleep(2)  # hand tracking starts once something is staged
    use(serial)
    e2e.play_hand([("open", 1000), ("fist", 1000)])
    return bool(receiver_ui.wait(60, text="Catch"))


def catch_by_hand(serial):
    """Plays a fist opening in front of [serial]'s camera, over its catch sheet."""
    use(serial)
    time.sleep(1.5)  # the sheet slides in before its hand watch starts
    e2e.play_hand([("fist", 800), ("open", 1000)])


def documents(sender, receiver, s_ui, r_ui, files, label):
    """[files] grabbed by a hand on [sender] and caught by a hand on [receiver], each byte for byte."""
    who, whom = ("A", "B") if sender == A else ("B", "A")
    check(f"both copies reopened fresh before {who}'s {label}", two.fresh_start((A, two.DeviceUi(A)), (B, two.DeviceUi(B))))
    r_ui.wait(30, text="Paired")
    check(f"{whom}'s GrabDrop folders are emptied first", two.empty_shared_folders(receiver))
    two.stage_files(sender, files)
    offered = grab_by_hand(sender, r_ui, f"{len(files)} items")
    check(f"a hand closing over {who} grabs the {label}, and {whom} is offered them (no tap)", offered)
    catch_by_hand(receiver)
    landed = {}
    for m in files:
        found = wait_until(lambda m=m: two.pulled_matches(receiver, "Download", m["expectedName"], m["sha256"]), 60, every=2)
        landed[m["expectedName"]] = found
    missing = [n for n, p in landed.items() if not p]
    check(f"a hand opening over {whom} catches them: each lands in Download byte for byte", not missing,
          ", ".join(f"{n}" for n, p in landed.items() if p) + (f"; not there: {', '.join(missing)}" if missing else ""))
    r_ui.wait(30, contains="saved in GrabDrop folders")


def every_format(sender, receiver, s_ui, r_ui, manifest):
    """All 84 formats grabbed by a hand on [sender], caught by a hand on [receiver], checked there."""
    who, whom = ("A", "B") if sender == A else ("B", "A")
    check(f"both copies reopened fresh before {who}'s 84", two.fresh_start((A, two.DeviceUi(A)), (B, two.DeviceUi(B))))
    r_ui.wait(30, text="Paired")
    check(f"{whom}'s GrabDrop folders are emptied first", two.empty_shared_folders(receiver))
    two.stage_files(sender, manifest)
    check(f"a hand closing over {who} grabs all {len(manifest)} files, and {whom} is offered them (no tap)",
          grab_by_hand(sender, r_ui, f"{len(manifest)} items"))
    catch_by_hand(receiver)
    caught = r_ui.wait(180, contains="saved in GrabDrop folders") and r_ui.find(contains=f"{len(manifest)} items")
    check(f"a hand opening over {whom} catches all {len(manifest)} (no tap)", caught)
    use(receiver)
    note(f"(the next checks read {whom}'s GrabDrop folders)")
    e2e.check_saved_on_phone(manifest, OUT / f"on-{whom}")


def main():
    manifest = json.loads(e2e.FIXTURES.joinpath("manifest.json").read_text("utf-8"))
    office = by_name(manifest, "report.pdf", "letter.docx", "budget.xlsx", "pitch.pptx")
    others = by_name(manifest, "essay.odt", "table.ods", "deck.odp", "novel.epub", "formatted.rtf")
    if OUT.exists():
        shutil.rmtree(OUT)
    OUT.mkdir(parents=True)
    two.OUT = OUT  # pulled files land here
    ui_a, ui_b = two.DeviceUi(A), two.DeviceUi(B)
    try:
        for s in (A, B):
            release = adb(s, "shell", "getprop", "ro.build.version.release", check_rc=False).strip()
            note(f"{s}: Android {release}")
        check("both emulators run Android 16", all(adb(s, "shell", "getprop", "ro.build.version.release", check_rc=False).strip() == "16" for s in (A, B)))

        # ------------------------------------------------------------------ install and open both copies
        for s in (A, B):
            ok = "Success" in adb(s, "install", "-r", "-t", "-g", str(APK), timeout=600, check_rc=False)
            check(f"GrabDrop's debug build installs on {s}", ok)
            adb(s, "shell", "pm", "clear", PKG, check_rc=False)
            for p in ("CAMERA", "POST_NOTIFICATIONS", "NEARBY_WIFI_DEVICES"):
                adb(s, "shell", "pm", "grant", PKG, f"android.permission.{p}", check_rc=False)
            adb(s, "shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity")
        check("both copies open", ui_a.wait(60, text="Pick something to grab") and ui_b.wait(60, text="Pick something to grab"))
        name_a, name_b = device_name(ui_a), device_name(ui_b)
        note(f"(A calls itself {name_a!r}; B calls itself {name_b!r})")
        for s in (A, B):
            use(s)
            e2e.push_hands()  # the hand pictures, on both

        # ------------------------------------------------------------------ the network path, then each adds the other
        for s in (A, B):
            adb(s, "forward", f"tcp:{PORT[s]}", f"tcp:{APP_PORT}")
        use(A)
        e2e.add_by_address(ui_a, PORT[B], host="10.0.2.2")
        check("A finds B at this computer's address", ui_a.wait(60, text=name_b))
        use(B)
        e2e.add_by_address(ui_b, PORT[A], host="10.0.2.2")
        check("B finds A at this computer's address", ui_b.wait(60, text=name_a))

        # ------------------------------------------------------------------ pair
        use(A)
        ui_a.tap_text(name_b)
        two.tap_if_there(ui_a, "Pair")
        codes = {}

        def both_codes():
            for key, ui in (("A", ui_a), ("B", ui_b)):
                if key not in codes:
                    c = [n.get("text") for n in ui.nodes() if re.fullmatch(r"\d{3} \d{3}", n.get("text", ""))]
                    if c:
                        codes[key] = c[0]
            return len(codes) == 2

        wait_until(both_codes, 40)
        check("both screens show the same pairing code", codes.get("A") and codes.get("A") == codes.get("B"), str(codes))
        for s, ui in ((A, ui_a), (B, ui_b)):
            use(s)
            two.tap_if_there(ui, "They match", timeout=10)
        check("A shows B as paired", ui_a.wait(30, text="Paired"))
        check("B shows A as paired", ui_b.wait(30, text="Paired"))

        # ------------------------------------------------------------------ documents by hand, each way
        documents(A, B, ui_a, ui_b, office, "PDF, Word, Excel and PowerPoint files")
        documents(B, A, ui_b, ui_a, others, "OpenDocument, EPUB and RTF files")

        # ------------------------------------------------------------------ every format by hand, each way
        every_format(A, B, ui_a, ui_b, manifest)
        every_format(B, A, ui_b, ui_a, manifest)
    finally:
        for s in (A, B):
            adb(s, "forward", "--remove", f"tcp:{PORT[s]}", check_rc=False)
    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(main())
