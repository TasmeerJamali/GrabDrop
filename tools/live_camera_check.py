#!/usr/bin/env python3
"""
Live camera check: GrabDrop's real camera path, with no test hooks, on an Android emulator whose
front camera shows real photos of a hand.

The emulator renders a still image or a video in place of a camera sensor, so the frames reach the
app the way a phone camera's do: CameraX, the hand model in live-stream mode, the pose classifier,
the gesture engine and the app's gesture handling. Nothing in the app is told it is being tested,
so this runs against a release build.

  Phase 1, a still open hand (-camera-front imagefile:): the app sees the open palm and asks for a
  fist ("Now close your hand."), and with no fist following it never grabs.
  Phase 2, a hand opening and closing (-camera-front videofile:, a video made from the same photos):
  a staged item is grabbed and reaches the computer with no tap, and a drop from the computer is
  caught with no tap.

  Phase 3, only with --webcam: this computer's webcam as the phone's camera, a real lens on a real
  scene: its frames must reach the app and the camera must keep running on them for 3 minutes with
  something staged. The scene is not controlled, so what the camera saw, and any grab a hand in
  view made, are reported rather than judged. Nothing from the webcam is stored.

The script boots the emulator itself for each phase and shuts it down afterwards.

  python tools/live_camera_check.py [--avd GrabDrop_API_36] [--apk path/to/app.apk] [--webcam]

Needs ffmpeg on PATH, `gradlew :cli:installDist :core:dumpFixtures`, and no other emulator running.
"""
import importlib.util
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import time

HERE = pathlib.Path(__file__).resolve().parent
_spec = importlib.util.spec_from_file_location("e2e", HERE / "e2e_emulator.py")
e2e = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(e2e)

OUT = HERE / "out-live"
HANDS = e2e.ROOT / "app" / "src" / "androidTest" / "assets" / "hands"
OPEN_PHOTO = HANDS / "right_hands.jpg"
FIST_PHOTO = HANDS / "fist.jpg"
EMULATOR = e2e.SDK / "emulator" / ("emulator.exe" if os.name == "nt" else "emulator")
SERIAL = "emulator-5554"
CLI_PORT = e2e.CLI_PORT
FORWARD_PORT = e2e.FORWARD_PORT
HOLD_S = 1.6  # each photo's time on camera in the video: well over the 200 ms open and 120 ms fist a grab needs
BOOTED = []  # every emulator this run started; any still running is shut down on exit


def arg(name, default):
    return sys.argv[sys.argv.index(name) + 1] if name in sys.argv else default


def build_video(path):
    """A hand opening and closing: the open-hand photo and the fist photo, HOLD_S each, 20 times over."""
    fit = ("scale=640:480:force_original_aspect_ratio=decrease,pad=640:480:(ow-iw)/2:(oh-ih)/2:color=0xC8C8C8,"
           "setsar=1,fps=30,format=yuv420p")
    frames = round(HOLD_S * 30) * 2
    subprocess.run(["ffmpeg", "-y", "-v", "error",
                    "-loop", "1", "-t", str(HOLD_S), "-i", str(OPEN_PHOTO),
                    "-loop", "1", "-t", str(HOLD_S), "-i", str(FIST_PHOTO),
                    "-filter_complex", f"[0]{fit}[a];[1]{fit}[b];[a][b]concat=n=2:v=1:a=0,loop=loop=19:size={frames}:start=0[v]",
                    "-map", "[v]", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-r", "30", str(path)], check=True)


def boot(avd, camera, label):
    """Boots [avd] with [camera] as its front camera; returns the emulator process once Android is up."""
    log = open(OUT / f"emulator-{label}.log", "wb")
    proc = subprocess.Popen([str(EMULATOR), "-avd", avd, "-no-window", "-no-snapshot", "-no-boot-anim", "-gpu", "swiftshader_indirect",
                             "-camera-front", camera, "-camera-back", "none", "-netfast", "-port", "5554"],
                            stdout=log, stderr=subprocess.STDOUT)
    BOOTED.append(proc)
    deadline = time.time() + 360
    while time.time() < deadline:
        if proc.poll() is not None:
            raise RuntimeError(f"the emulator exited with code {proc.returncode} (see {log.name})")
        try:
            if e2e.adb("shell", "getprop", "sys.boot_completed", check_rc=False, timeout=10).strip() == "1":
                time.sleep(5)  # let the launcher and system services settle
                return proc
        except subprocess.TimeoutExpired:
            pass
        time.sleep(3)
    shutdown(proc)
    raise RuntimeError("the emulator did not finish booting in 6 minutes")


def shutdown(proc):
    try:
        e2e.adb("emu", "kill", check_rc=False, timeout=20)
    except subprocess.TimeoutExpired:
        pass
    try:
        proc.wait(90)
    except subprocess.TimeoutExpired:
        # Stops exactly this emulator and the virtual machine it started, nothing else.
        if os.name == "nt":
            subprocess.run(["taskkill", "/T", "/F", "/PID", str(proc.pid)], capture_output=True)
        else:
            proc.kill()
        proc.wait(30)
    time.sleep(3)


def responsive():
    """True while the emulated phone still answers (a camera fault can freeze the whole emulator)."""
    try:
        return e2e.adb("shell", "echo", "alive", check_rc=False, timeout=10).strip() == "alive"
    except subprocess.TimeoutExpired:
        return False


def install(apk):
    out = e2e.adb("install", "-r", str(apk), check_rc=False, timeout=300)
    if "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in out or "signatures do not match" in out:
        e2e.adb("uninstall", e2e.PKG, check_rc=False)
        out = e2e.adb("install", str(apk), check_rc=False, timeout=300)
    if "Success" not in out:
        raise RuntimeError(f"install failed: {out.strip()}")


def share_text(text):
    e2e.adb("shell", "am", "start", "-a", "android.intent.action.SEND", "-t", "text/plain", "--es", "android.intent.extra.TEXT", f"'{text}'",
            "-n", f"{e2e.PKG}/.ui.MainActivity")


def shot(name):
    (OUT / f"{name}.png").write_bytes(e2e.adb("exec-out", "screencap", "-p", binary=True))


def ensure_paired(ui, first):
    """Adds the computer by its address and pairs (first phase), or confirms the pairing survived a reboot."""
    if not first and ui.wait(20, text="Desk") and ui.wait(5, text="Paired"):
        return True
    e2e.add_by_address(ui, CLI_PORT)
    if not (ui.wait(30, text="Desk") and (ui.find(text="Tap to pair") or ui.find(text="Paired"))):
        return False
    if ui.find(text="Paired"):
        return True
    ui.tap_text("Desk")
    ui.tap_text("Pair")
    if not ui.wait(30, text="They match"):
        return False
    ui.tap_text("They match")
    return bool(ui.wait(30, text="Paired"))


def frames_produced():
    """Frames the camera service has delivered so far, across its open streams (from dumpsys)."""
    counts = re.findall(r"Frames produced: (\d+)", e2e.adb("shell", "dumpsys", "media.camera", check_rc=False))
    return max((int(c) for c in counts), default=0)


def webcam_phase(avd, ui, cli, seconds=180):
    """
    Phase 3, only with --webcam: this computer's own webcam as the phone's camera, a real lens on a
    real scene. Its frames must reach the app through CameraX like a phone camera's, and the camera
    must keep running on them for [seconds] with something staged. The scene is not controlled (a
    person at the computer may move a hand in view and grab the item), so what the camera saw and
    any grab are reported rather than judged. Returns the emulator process. Nothing from the
    webcam is stored.
    """
    check = e2e.check
    emulator = boot(avd, "webcam0", "webcam")
    e2e.adb("shell", "am", "start", "-n", f"{e2e.PKG}/.ui.MainActivity")
    check("app opens with the webcam as its camera", ui.wait(60, text="Pick something to grab"))
    check("still paired", ensure_paired(ui, first=False))
    text = "Nothing in this room should grab this"
    share_text(text)
    check("an item is staged", ui.wait(30, contains=text))
    time.sleep(5)
    first = frames_produced()
    time.sleep(5)
    second = frames_produced()
    check("the webcam's frames reach the app through the camera service", second > first > 0,
          f"{second - first} frames in 5 s" if second > first else f"frames produced {first} then {second}")
    hints = {
        "Hold your open hand over the screen, then make a fist.": "no hand in view",
        "Open your hand flat above the screen.": "a hand in view",
        "Now close your hand.": "an open palm in view",
        "Hand gestures aren't available here. Use the button.": "camera error",
    }
    seen = {}
    deadline = time.time() + seconds
    while time.time() < deadline:
        nodes = ui.nodes()
        for hint, label in hints.items():
            if ui.find(text=hint, nodes=nodes):
                seen[label] = seen.get(label, 0) + 1
        if cli.wait(lambda e: e.get("event") == "item" and e.get("text") == text, 0.2):
            break
        time.sleep(4)
    got = cli.wait(lambda e: e.get("event") == "item" and e.get("text") == text, 1)
    summary = ", ".join(f"{label} {n}x" for label, n in seen.items()) or "grabbed before the first reading"
    # A grab is itself proof that frames ran through the whole path, so it counts as running.
    check("the camera keeps running on real frames, with no error", (seen or got) and "camera error" not in seen and responsive(), summary)
    print(f"      (what the screen said while watching: {summary}; "
          + ("the open-then-closed gesture was seen through the webcam and the computer received the item)" if got
             else f"nothing was grabbed in {seconds} s)"), flush=True)
    shot("5-webcam")
    return emulator


def main():
    avd = arg("--avd", "GrabDrop_API_36")
    apk = arg("--apk", None)
    os.environ["ANDROID_SERIAL"] = SERIAL
    check = e2e.check
    if not e2e.FIXTURES.joinpath("manifest.json").is_file():
        sys.exit("Run gradlew :core:dumpFixtures first")
    manifest = json.loads(e2e.FIXTURES.joinpath("manifest.json").read_text("utf-8"))
    photo = next(m for m in manifest if m["expectedName"] == "photo.jpg")
    if OUT.exists():
        shutil.rmtree(OUT)
    (OUT / "received").mkdir(parents=True)
    video = OUT / "hand-open-close.mp4"
    build_video(video)
    print(f"      camera video: {video.name}, {video.stat().st_size // 1024} KB, open hand and fist {HOLD_S} s each", flush=True)

    ui = e2e.Ui()
    cli = e2e.Cli(["serve", "--port", str(CLI_PORT), "--name", "Desk", "--dir", str(OUT / "received"), "--state", str(OUT / "cli-state"),
                   "--auto-pair", "--auto-claim-ms", "400", "--no-beacons"])
    emulator = None
    try:
        ready = cli.wait(lambda e: e.get("event") == "ready", 60)
        if not ready or ready.get("port") != CLI_PORT:
            raise RuntimeError(f"desktop node did not start: {' | '.join(cli.errors[-3:])}")

        # ------------------------------------------------------------ phase 1: a still open hand
        emulator = boot(avd, f"imagefile:{OPEN_PHOTO.as_posix()}", "still-open-hand")
        api = e2e.adb("shell", "getprop", "ro.build.version.sdk").strip()
        if apk:
            install(apk)
        flavour = "debug" if "DEBUGGABLE" in e2e.adb("shell", "dumpsys", "package", e2e.PKG, check_rc=False) else "release"
        print(f"      device: Android API {api}, {flavour} build of {e2e.PKG}", flush=True)
        for key in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
            e2e.adb("shell", "settings", "put", "global", key, "0")
        e2e.adb("shell", "am", "force-stop", e2e.PKG)
        e2e.adb("shell", "pm", "clear", e2e.PKG)
        for p in ("android.permission.CAMERA", "android.permission.POST_NOTIFICATIONS", "android.permission.NEARBY_WIFI_DEVICES"):
            e2e.adb("shell", "pm", "grant", e2e.PKG, p, check_rc=False)
        e2e.adb("shell", "rm", "-rf", "/sdcard/Pictures/GrabDrop", check_rc=False)
        e2e.adb("shell", "am", "start", "-n", f"{e2e.PKG}/.ui.MainActivity")
        check("app opens", ui.wait(60, text="Pick something to grab"))
        check("pairs with the computer", ensure_paired(ui, first=True))

        still = "A still open hand must not grab this"
        share_text(still)
        check("an item is staged", ui.wait(30, contains=still))
        seen = ui.wait(40, text="Now close your hand.")
        check("through the camera, the app sees the open palm and asks for a fist", seen)
        shot("1-open-palm-seen")
        time.sleep(15)
        got = cli.wait(lambda e: e.get("event") == "item" and e.get("text") == still, 1)
        check("a still open hand never grabs (15 s watched)", not got and ui.find(text="Grab") and responsive(),
              "the computer received it" if got else "")
        shutdown(emulator)
        emulator = None

        # ------------------------------------------------------------ phase 2: a hand opening and closing
        emulator = boot(avd, f"videofile:{video.as_posix()}", "hand-open-close")
        e2e.adb("shell", "am", "start", "-n", f"{e2e.PKG}/.ui.MainActivity")
        check("app opens again after the reboot", ui.wait(60, text="Pick something to grab"))
        check("still paired after the reboot", ensure_paired(ui, first=False))

        grabbed = "Grabbed by a hand seen through the camera"
        before = len(cli.events)
        share_text(grabbed)
        check("an item is staged", ui.wait(30, contains=grabbed))
        t0 = time.time()
        e = cli.wait(lambda e: e.get("event") == "item" and e.get("text") == grabbed, 45)
        check("a hand opening then closing in front of the camera grabs it, and the computer gets it (no tap)", e,
              f"{time.time() - t0:.1f} s after staging" if e else "nothing arrived in 45 s")
        check("the stage empties", ui.wait(20, text="Pick something to grab"))
        shot("2-grabbed")
        time.sleep(3)

        e2e.adb("forward", f"tcp:{FORWARD_PORT}", "tcp:47362")
        src = OUT / "send" / "camera-catch.jpg"
        src.parent.mkdir()
        shutil.copy(e2e.FIXTURES / photo["dir"] / photo["file"], src)
        sender = e2e.Cli(["send", "--to", f"127.0.0.1:{FORWARD_PORT}", "--name", "Desk", "--state", str(OUT / "cli-state"), str(src)])
        check("the phone shows the catch sheet", ui.wait(60, text="Catch"))
        shot("3-catch-sheet")
        t0 = time.time()
        caught = sender.wait(lambda e: e.get("event") == "transfer_started" or (e.get("event") == "outgoing" and e.get("state") in ("CLAIMED", "TRANSFERRING", "COMPLETED")), 45)
        check("a fist opening in front of the camera catches the drop (no tap)", caught,
              f"{time.time() - t0:.1f} s after the sheet appeared" if caught else "not caught in 45 s")
        try:
            sender.proc.wait(120)
        except subprocess.TimeoutExpired:
            sender.stop()
        check("the computer reports the drop delivered", sender.proc.returncode == 0, f"exit {sender.proc.returncode}")
        listing = e2e.adb("shell", "find", "/sdcard/Pictures/GrabDrop", "-type", "f", check_rc=False)
        paths = [l.strip() for l in listing.splitlines() if l.strip().endswith(".jpg")]
        ok = False
        for p in paths:
            local = OUT / "pulled.jpg"
            e2e.adb("pull", p, str(local))
            ok = ok or e2e.sha(local) == photo["sha256"]
        check("the caught photo is in Pictures/GrabDrop byte for byte", ok, ", ".join(paths))
        shot("4-caught")

        if "--webcam" in sys.argv:
            shutdown(emulator)
            emulator = None
            emulator = webcam_phase(avd, ui, cli)
    finally:
        cli.stop()
        for c in e2e.RUNNING:
            c.stop()
        for proc in BOOTED:
            if proc.poll() is None:
                e2e.adb("forward", "--remove", f"tcp:{FORWARD_PORT}", check_rc=False)
                shutdown(proc)

    failed = [r for r in e2e.results if not r[1]]
    print(f"\n{len(e2e.results) - len(failed)}/{len(e2e.results)} checks passed")
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(main())
