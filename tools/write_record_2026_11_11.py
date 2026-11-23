"""Writes docs/test-runs/2026-11-11.txt (the November 11 build) from its result files; kept to regenerate that record."""
import glob
import pathlib
import re
import sys
import xml.etree.ElementTree as ET

root = pathlib.Path(sys.argv[1])
tools = root / "tools"


def junit(pattern):
    tests = failures = skipped = 0
    files = glob.glob(str(root / pattern))
    if not files:
        raise SystemExit(f"no results for {pattern}")
    for p in files:
        r = ET.parse(p).getroot()
        suites = [r] if r.tag == "testsuite" else list(r.iter("testsuite"))
        for s in suites:
            tests += int(s.get("tests"))
            failures += int(s.get("failures", 0)) + int(s.get("errors", 0))
            skipped += int(s.get("skipped", 0))
    return tests, failures, skipped


def line(label, r, command):
    ran = r[0] - r[2]
    skipped = f", {r[2]} skipped" if r[2] else ""
    return f"{label}: {ran} passed, {r[1]} failed{skipped} ({command})"


def checks(path, require_tally=True):
    keep = []
    for raw in path.read_text("utf-8", "replace").splitlines():
        if raw.strip() and set(raw.strip()) <= set("~^"):
            continue  # a traceback's underline, not a result
        if raw.startswith(("PASS", "FAIL")) or "checks passed" in raw or raw.startswith("      "):
            keep.append(re.sub(r"\s*\(ready=\{[^}]*\}[^)]*\)", "", raw).rstrip())
    if require_tally and not any("checks passed" in k for k in keep):
        raise SystemExit(f"{path.name} has no final tally")
    return keep


def section(title, name):
    path = tools / name
    if not path.is_file():
        raise SystemExit(f"missing {name}")
    return [f"== {title}", *checks(path), ""]


def earlier_phone_run(name, words):
    """An earlier phone run, kept as evidence: its tally and the checks that failed, with what they led to."""
    path = tools / name
    lines = checks(path, require_tally=False)
    tally = next((l for l in lines if "checks passed" in l), "no tally (the run stopped)")
    fails = [l for l in lines if l.startswith("FAIL")]
    return [f"-- {name}: {tally.strip()}", *[f"   {w}" for w in words], *[f"   {f}" for f in fails], ""]


OLD = "the build before the Nov 11 transfer fix (Android 8.0's image was deleted after its run, as agreed)"
# Android 8.0 on the final build (image downloaded again with approval, tested, deleted), when that round finished.
A8_FINAL = (glob.glob(str(tools / "out-v15-androidtest-26" / "*.xml"))
            and all((tools / n).is_file() and "checks passed" in (tools / n).read_text("utf-8", "replace")
                    for n in ("out-v15-e2e-debug-26.log", "out-v15-e2e-release-26.log")))
A8_DEVICE = "tools/out-v15-androidtest-26/*.xml" if A8_FINAL else "tools/out-v11-androidtest-26/*.xml"
A8_DEBUG = "out-v15-e2e-debug-26.log" if A8_FINAL else "out-v12-e2e-debug-26.log"
A8_RELEASE = "out-v15-e2e-release-26.log" if A8_FINAL else "out-v12-e2e-release-26.log"
A8_NOTE = "" if A8_FINAL else f"; {OLD}"
out = [
    "GrabDrop test run, November 11, 2026 (Windows 11; Android 16 / API 36, Android 9 / API 28 and Android 8.0 / API 26",
    "emulators; a Xiaomi 24117RN76G phone on Android 16 / API 36, on a home Wi-Fi network). The final build is the",
    "one in dist/ (SHA256SUMS.txt); every result below is from that build unless it says otherwise.",
    "",
    line("Core logic", junit("tools/out-v14-unit/core/*.xml"), "./gradlew :core:test"),
    line("App logic", junit("tools/out-v14-unit/app/*.xml"), "./gradlew :app:testDebugUnitTest"),
    line("On the phone, Android 16", junit("tools/out-v14-androidtest-36/*.xml"), "./gradlew :app:connectedDebugAndroidTest"),
    line("On the phone, Android 9", junit("tools/out-v14-androidtest-28/*.xml"), "same; the MediaStore tests need Android 10 or newer"),
    line("On the phone, Android 8.0", junit(A8_DEVICE), f"same; the hand model needs Android 9{A8_NOTE}"),
    "",
]
out += section("End to end, Android 16, debug build (python tools/e2e_emulator.py)", "out-v16-e2e-debug-36.log")
out += section("End to end, Android 16, debug build, hand frames taken from the post's video (--hands DIR)", "out-v16-e2e-videohands.log")
out += section("End to end, Android 16, debug build, the device's animations on as on a real phone (--animations)", "out-v16-e2e-debug-36-anim.log")
out += section("End to end, Android 16, the shipped universal APK (python tools/e2e_emulator.py --release)", "out-v16-e2e-release-36.log")
out += section("End to end, Android 16, the shipped universal APK, animations on (--release --animations); the first of two runs on a fresh boot", "out-v16-e2e-release-36-anim-a.log")
second = checks(tools / "out-v16-e2e-release-36-anim-b.log")
failed = checks(tools / "out-v16-e2e-release-36-anim-failed.log", require_tally=False)
out += ["-- The second of those runs: " + next(l for l in second if "checks passed" in l).strip() + " (out-v16-e2e-release-36-anim-b.log)",
        "-- An earlier run of this same configuration, the fifth end-to-end run on one emulator boot in round 16 (debug, video",
        "   hands, debug with animations, shipped, shipped with animations), stopped here (out-v16-e2e-release-36-anim-failed.log):",
        *[f"   {l}" for l in failed[-2:]],
        "   then: RuntimeError: 'Grab' not on screen (the link was on screen; no Grab button in 30 s). Unexplained. The one theory",
        "   that fitted, the hand model grabbing the link from the emulator's built-in camera scene, was refuted: in 12 minutes",
        "   of that scene with a link staged it never saw a hand and nothing was grabbed; for the last 2 the app was confirmed",
        "   asking for a hand with the camera open (tools/out-v16-false-grab-runs.txt; the debug build logs only frames with a",
        "   hand, and tools/out-v16-false-grab.log stayed empty). The test now saves a screenshot and the screen's texts when a",
        "   button it needs is missing.", ""]
out += section("End to end, Android 9, debug build, no camera", "out-v16-e2e-debug-28.log")
out += section(f"End to end, Android 8.0, debug build, with a camera (hand gestures need Android 9){A8_NOTE}", A8_DEBUG)
out += section(f"End to end, Android 8.0, the shipped universal APK{A8_NOTE}", A8_RELEASE)
out += section("Live camera, Android 16, the shipped universal APK, with the webcam phase (python tools/live_camera_check.py --webcam)", "out-v16-live-camera.log")
phone = tools / "out-phone-run6.log"
out += ["== A real phone over a real Wi-Fi router, the final build (python tools/phone_check.py); the phone pinned to the",
        "   router's 5 GHz network, which this computer is on", *checks(phone), ""]
out += ["== Earlier real-phone runs, before the fixes they led to (kept as evidence; logs in tools/)", ""]
out += earlier_phone_run("out-phone-run1.log", [
    "The first run, on the build before the evening's fixes. The phone's USB cable came loose right after the hand grab:",
    "the two FAIL lines are the run no longer able to read the phone's screen, and it ended without a tally. The photo",
    "being dropped was later found on the phone byte for byte (checked by hand once the phone was back, not logged);",
    "how it was caught was not recorded."])
out += earlier_phone_run("out-phone-run2.log", [
    "The no-internet audit never sampled: Android 16's package dump says appId=, not userId= (test fixed).",
    "The pairing dialog and the catch were done by the person before the test could read them (test now reads the",
    "code from the first screen reading that shows the dialog, and logs hands and touches from before each step)."])
out += earlier_phone_run("out-phone-run3.log", [
    "The photo was caught by a finger tap on Catch (the phone's input log: 81 ms between touch and release); the new",
    "hand check refused to call it a hand catch. The phone then moved between the router's two Wi-Fi networks and",
    "came back at a new address, and the test kept offering the 84 files to the old one (test now asks again)."])
out += earlier_phone_run("out-phone-run4.log", [
    "The phone's address changed right before the photo was offered: GrabDrop's sender tried once and never again, so",
    "the phone never saw the offer (fixed in the core: offers retry at the device's newest address; NodeTest +5).",
    "The phone never heard the computer's beacons; the desktop companion only broadcast and never answered a phone",
    "(fixed: it answers each phone it hears, as phones do). The shipped build's hand grab did not arrive in 240 s."])
out += earlier_phone_run("out-phone-run5.log", [
    "The fixed build. Everything passed but two: the photo was caught with a finger tap (the touch watcher saw the",
    "finger; the camera saw no hand), and the 84-file sheet check still trusted screen readings alone and missed a",
    "quick catch (it now also reads the screen-on flag). The final run above repeats it with the catch done by hand."])
out += section("Desktop companion (python tools/cli_pairing_check.py)", "out-v14-cli-check.log")
target = root / "docs" / "test-runs" / "2026-11-11.txt"
target.write_bytes(("\n".join(out) + "\n").encode("utf-8"))
print("\n".join(out[:10]))
print("record lines:", len(out))
