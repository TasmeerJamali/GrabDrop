"""Writes docs/test-runs/2026-11-12.txt from the actual result files of the final runs (the November 12 build).

The November 11 record is written by write_record_2026_11_11.py. Runs that were not repeated on the
November 12 build are listed at the end under the previous build, with why that still holds.
"""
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


def instrument(name):
    """(tests, failed, skipped) from `am instrument -r` output: one status code 1 per test started, then
    0 passed, -1 error, -2 failure, -3 ignored, -4 assumption not met (skipped)."""
    text = (tools / name).read_text("utf-8", "replace")
    codes = [int(c) for c in re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)", text, re.M)]
    if not re.search(r"^(OK \(\d+ tests?\)|FAILURES!!!)", text, re.M):
        raise SystemExit(f"{name} has no final result")
    return codes.count(1), codes.count(-1) + codes.count(-2), codes.count(-3) + codes.count(-4)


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


def section(title, name, *notes):
    path = tools / name
    if not path.is_file():
        raise SystemExit(f"missing {name}")
    return [f"== {title}", *[f"   {n}" for n in notes], *checks(path), ""]


def tally(name):
    return next(l for l in checks(tools / name) if "checks passed" in l).strip()


hand_table = [l.split("): ", 1)[1] for l in (tools / "out-v17-hand-conditions.log").read_text("utf-8", "replace").splitlines()
              if l.startswith("I/HandConditions(")]
hand_result = re.search(r"^(OK \(\d+ tests?\)|FAILURES!!!.*)$", (tools / "out-v17-hand-conditions.log").read_text("utf-8", "replace"), re.M).group(1)

out = [
    "GrabDrop test run, November 12 and 14, 2026 (Windows 11; Android 16 / API 36, Android 9 / API 28 and Android 8.0 /",
    "API 26 emulators; a Xiaomi 24117RN76G phone on Android 16 / API 36, on a home Wi-Fi network). The final build is the",
    "one in dist/ (SHA256SUMS.txt, November 12); every result below is from that build unless it says otherwise. The",
    "emulator runs are from November 12; the real phone ran this build on November 14, without the hand steps (its hand",
    "steps are from the previous build, at the end).",
    "",
    "What changed since November 11: GrabDrop keeps to the local network even with mobile data on (app: NetworkMonitor,",
    "LocalRoutes, Discovery; core: OutgoingRoute, InboundFilter). Found on the emulator, whose mobile data reaches this",
    "computer: with the Wi-Fi off the previous build sent a grab over mobile data and showed no advice, most likely sent",
    "beacons over the mobile interface even behind the Wi-Fi, and on a Wi-Fi without internet (mobile data the default",
    "network) its grab did not arrive within its 20 seconds. Also new: the hand model on worse pictures",
    "(HandConditionsTest), the companion on Linux and on two networks, and two copies of the app working together: on two",
    "emulators with the final build (documents and all 84 formats each way, grabbed and caught by hand), and with the real",
    "phone on the previous build.",
    "",
    line("Core logic", junit("tools/out-v18-unit/core/*.xml"), "./gradlew :core:test"),
    line("App logic", junit("tools/out-v18-unit/app/*.xml"), "./gradlew :app:testDebugUnitTest"),
    line("On the phone, Android 16", instrument("out-v18-androidtest-36.log"), "am instrument, every class; the Android 8-9 storage test skips itself"),
    line("On the phone, Android 9", instrument("out-v18-androidtest-28.log"), "same; the MediaStore tests need Android 10 or newer"),
    line("On the phone, Android 8.0", instrument("out-v18-androidtest-26.log"), "same; the hand model needs Android 9, the MediaStore tests Android 10"),
    "",
]
out += section("The local network only: the PREVIOUS shipped APK (November 11, universal), for comparison (python tools/network_edges_check.py)",
               "out-v18-network-edges-previous-dist.log",
               "Expected to fail where the fix applies; the same script as the run below.")
out += ["== The local network only: the first fix (not shipped), from the lines its monitor relayed (out-v18-network-edges-first-fix-relayed.txt)",
        *[f"   {l}" for l in (tools / "out-v18-network-edges-first-fix-relayed.txt").read_text("utf-8").splitlines() if l.strip()], ""]
out += [f"== The local network only: the second fix (not shipped; an independent review then found more): {tally('out-v18-network-edges-second-fix.log')}",
        "   (out-v18-network-edges-second-fix.log)", ""]
out += section("The local network only: the shipped universal APK (python tools/network_edges_check.py)", "out-v18-network-edges.log")
out += section("A VPN: the shipped universal APK with a test VPN that captures every app's traffic and drops it (python tools/vpn_check.py)",
               "out-v18-vpn.log")
out += section("End to end, Android 16, debug build (python tools/e2e_emulator.py)", "out-v18-e2e-debug-36.log")
out += section("End to end, Android 16, the shipped universal APK (python tools/e2e_emulator.py --release)", "out-v18-e2e-release-36.log")
out += section("End to end, Android 9, debug build, no camera", "out-v18-e2e-debug-28.log")
out += section("End to end, Android 8.0, debug build, with a camera (hand gestures need Android 9)", "out-v18-e2e-debug-26.log")
out += section("End to end, Android 8.0, the shipped universal APK", "out-v18-e2e-release-26.log")
def phone_section(title, name, *notes, why_not=None):
    """A run that needs the person at the phone: its checks, or a plain note that it has not run on this build."""
    if (tools / name).is_file() and "checks passed" in (tools / name).read_text("utf-8", "replace"):
        return section(title, name, *notes)
    return [f"== {title}", f"   NOT RUN on this build: {why_not or 'the phone was not at hand this round (the run was approved).'}",
            "   The same checks on the previous build are listed below.", ""]


out += phone_section("A real phone over a real Wi-Fi router, without the hand steps (python tools/phone_check.py --no-hands); the phone pinned to the",
                     "out-phone-run7-nohands.log",
                     "router's 5 GHz network, which this computer is on. The hand steps ran on the previous build (below).")
out += phone_section("Two copies of the app: the real phone and the Android 16 emulator, every format each way (python tools/two_apps_check.py --no-hands)",
                     "out-v18-two-apps-files.log",
                     why_not="on November 14 the only emulator up belonged to another session and the computer had too little free memory for a"
                             " second one; the final build ran app to app on two emulators instead (below), and on this phone against the companion (above).")
out += section("Two copies of the app, by hand: the final debug build on two Android 16 emulators (read-only instances of one image), app to app,"
               " documents and all 84 formats each way, every batch grabbed by a hand and caught by a hand (python tools/two_emulators_check.py)",
               "out-v18-two-emulators.log",
               "The hands are pictures of a real open hand and fist played as each device's camera frames; nothing was tapped.")
out += section("Live camera, Android 16, the shipped universal APK, without the webcam phase (python tools/live_camera_check.py --apk dist/GrabDrop-1.0.0-universal.apk)",
               "out-v18-live-camera.log")
out += section("Desktop companion (python tools/cli_pairing_check.py)", "out-v18-cli-check.log")
out += section("Desktop companion on Linux, and a computer on two networks at once (python tools/linux_companion_check.py)", "out-v18-linux-companion.log")
out += ["== The hand model on worse pictures (HandConditionsTest, Android 16 emulator; table from its log, tag HandConditions)",
        "   This table is from the test's own run on the debug build before the network change (which does not touch the hand",
        "   model); both of its tests passed again in the final build's on-device runs on Android 16 and 9 above. The first six",
        "   lines are the envelope test's checks, the rest the table test's conditions.",
        *[f"      {l}" for l in hand_table], f"   {hand_result}", ""]
out += ["== The previous build (November 11), on code the November 12 change does not touch (camera, hand model, gestures,",
        "   screens, storage); the full record is docs/test-runs/2026-11-11.txt",
        f"-- A real phone with a real hand: grab and catch on the phone's own camera, no finger on the screen (out-phone-run6.log): {tally('out-phone-run6.log')}",
        f"-- End to end with hand frames from the post's video (out-v16-e2e-videohands.log): {tally('out-v16-e2e-videohands.log')}",
        f"-- End to end with the device's animations on: debug {tally('out-v16-e2e-debug-36-anim.log')}; shipped {tally('out-v16-e2e-release-36-anim-a.log')}",
        f"-- Live camera, the shipped APK, with the webcam phase (out-v16-live-camera.log): {tally('out-v16-live-camera.log')}; the",
        "   final build's run without the webcam is listed above",
        "-- Two copies of the app with real hands (out-v17-two-apps-attempt4.log). Its hand checks, all passed:",
        *[f"   {l}" for l in checks(tools / "out-v17-two-apps-attempt4.log", require_tally=False) if l.startswith("PASS") and "hand" in l],
        "   The run was then stopped in its 84-file stage after a check there failed ('the emulator opens what it caught'); that stage was",
        "   rebuilt (each direction from a fresh start into emptied folders) and passed in the run below.",
        f"-- Two copies of the app, every format each way, the phone pinned to one network (out-v17-two-apps-files.log): {tally('out-v17-two-apps-files.log')}",
        "-- Before the phone was pinned to one network, the emulator's 84 never showed on the phone (out-v17-two-apps-bulk-attempt2.log,",
        "   21/30; the other early runs were stopped while the script itself was being fixed). Likely cause, not shown by those logs: the",
        "   phone kept hopping between the router's two networks, changing address, and the emulator, behind its NAT, hears no beacons, so",
        "   it knew only the address it was given.",
        ""]
target = root / "docs" / "test-runs" / "2026-11-12.txt"
target.write_bytes(("\n".join(out) + "\n").encode("utf-8"))
print("\n".join(out[:18]))
print("record lines:", len(out))
