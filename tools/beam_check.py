"""
Beam check: a photo goes from one phone to another with NO radio at all, through light only.

Both phones have airplane mode on, Wi-Fi, mobile data and Bluetooth off (checked, not assumed), and
the emulator has no NFC. The only path between them is a screen and a camera:

  Phase 1, phone A (GrabDrop_API_36 on port 5560): a real photo and a text file are staged, a closing
  hand grabs them (pictures of a hand played in place of the camera, debug build), and with no network
  the phone says to turn it over the other one; turned face down (the emulator's accelerometer), it
  starts beaming both, no tap. The screen is captured while it beams, grab after grab (adb screencap: exactly the pixels on
  the glass; screenrecord's encoder stalls on a loaded emulator).
  Phase 2, this computer: an independent reader (grabdrop beam-read, the desktop decoder) catches the
  photo from that recording, byte for byte.
  Phase 3, phone B (the same AVD rebooted, the grabs as its FRONT camera, the way phone B lying face up
  sees phone A held face down above it): nothing is tapped. With no network, its front camera watches
  for a beam, notices this one and catches it by itself through Android's camera service; the saved
  file is pulled and compared byte for byte with the original. (Tapping Catch beam, the back camera,
  ran in the earlier run in tools/out-beam-final-before-zero-tap.log.)

  python tools/beam_check.py [--avd GrabDrop_API_36] [--apk path/to/app.apk] [--file PHOTO] [--reuse-grabs]

Beams are private by default (sealed for the phone that answers with its key, by chime). An emulator
hears nothing, so the debug build's hooks stand in for the sound: phone A is told it heard a test key's
nine chimes, and phone B is given that key's secret; the desktop decoder gets it with --key, and a
second desktop read without it must open nothing. The release build has no hooks: it is sent without
privacy from the screen's own offer, after no key is heard.

--reuse-grabs skips phase 1 and reads phone A's screen grabs saved by the last run (for working on phase 3).
--release checks a release build (give its APK with --apk): it has no debug hooks or logs, so one photo is
shared into it as a person would, it is turned over without a hand grab, and what arrived is proven by
the saved file alone; the checks that need the debug log are named as not made.

Never touches emulator-5554 (another session's Neo emulator): this one runs on port 5560 only, and
checks the AVD name behind the serial before every phase.
"""
import hashlib
import struct
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import e2e_emulator as e2e  # noqa: E402

PORT = 5560
SERIAL = f"emulator-{PORT}"
os.environ["ANDROID_SERIAL"] = SERIAL  # every e2e.adb call goes to this emulator only
OUT = e2e.ROOT / "tools" / "out-beam"
e2e.SHOTS = OUT / "screens"
EMULATOR = e2e.SDK / "emulator" / ("emulator.exe" if os.name == "nt" else "emulator")
CLI = e2e.ROOT / "cli" / "build" / "install" / "grabdrop" / "bin" / ("grabdrop.bat" if os.name == "nt" else "grabdrop")
DEFAULT_PHOTO = e2e.ROOT / "app" / "src" / "androidTest" / "assets" / "hands" / "right_hands.jpg"
SHARED_NAME = "beam-test-photo.jpg"
NOTES_NAME = "beam-test-notes.txt"
BIG_NAME = "beam-test-camera.jpg"  # a camera-sized photo, made smaller to beam unless the original is asked for
# The catching phone's one-time key for the private beam, fixed so the test can stand in for its chimes.
TEST_SECRET = bytes(range(1, 33))
TEST_TAG = 5
# A second item, so the beam carries everything staged together: a short text file.
NOTES = ("Grabbed by a hand, poured by light, answered by sound. No Wi-Fi, no Bluetooth, no NFC.\n" * 40).encode("utf-8")
CAPTURE_S = 75
CAPTURE_MAX_S = 240
WANT_FRAMES = 70  # distinct beam frames to capture; the photo needs about 28 with nothing lost
MIN_FRAMES = 40  # on a slow computer, grab on (to CAPTURE_MAX_S) until at least this many

RESULTS = []
RELEASE = "--release" in sys.argv
LOG_SUFFIX = "-release" if RELEASE else ""


class Phase1Skipped(Exception):
    """Phase 1 is skipped with --reuse-grabs."""


PERMISSIONS = ("android.permission.CAMERA", "android.permission.POST_NOTIFICATIONS", "android.permission.NEARBY_WIFI_DEVICES",
               "android.permission.RECORD_AUDIO")


def java_ready():
    """The desktop decoder runs on Java: use JAVA_HOME or java on PATH, else the JDK this project builds with."""
    import shutil
    if os.environ.get("JAVA_HOME") or shutil.which("java"):
        return
    home = Path(os.path.expandvars(r"%USERPROFILE%")) / "Desktop" / "FitBook" / "work" / "android-tools"
    for jdk in sorted(home.glob("jdk-17*"), reverse=True):
        if (jdk / "bin").is_dir():
            os.environ["JAVA_HOME"] = str(jdk)
            return


def check(name, ok, detail=""):
    RESULTS.append((name, bool(ok)))
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f"  ({detail})" if detail not in ("", None) else ""), flush=True)
    return ok


def arg(name, default=None):
    if name in sys.argv:
        i = sys.argv.index(name)
        if i + 1 < len(sys.argv):
            return sys.argv[i + 1]
    return default


def sha(data):
    return hashlib.sha256(data).hexdigest()


def serial_in_use():
    out = subprocess.run([e2e.ADB, "devices"], capture_output=True, text=True).stdout
    return any(line.split("\t")[0] == SERIAL for line in out.splitlines())


def avd_name():
    out = subprocess.run([e2e.ADB, "-s", SERIAL, "emu", "avd", "name"], capture_output=True, text=True, timeout=20).stdout
    return out.splitlines()[0].strip() if out.strip() else ""


def boot(avd, camera_back, label, camera_front="none"):
    if serial_in_use():
        raise RuntimeError(f"{SERIAL} is already in use (AVD '{avd_name()}'); not touching it")
    OUT.mkdir(parents=True, exist_ok=True)
    log = open(OUT / f"emulator-{label}.log", "wb")
    proc = subprocess.Popen([str(EMULATOR), "-avd", avd, "-port", str(PORT), "-no-window", "-no-snapshot", "-no-boot-anim",
                             "-no-audio", "-gpu", "swiftshader_indirect", "-memory", "1536",
                             "-camera-front", camera_front, "-camera-back", camera_back],
                            stdout=log, stderr=subprocess.STDOUT)
    deadline = time.time() + 420
    while time.time() < deadline:
        if proc.poll() is not None:
            raise RuntimeError(f"the emulator exited with code {proc.returncode} (see {log.name})")
        try:
            if serial_in_use() and e2e.adb("shell", "getprop", "sys.boot_completed", check_rc=False, timeout=10).strip() == "1":
                name = avd_name()
                if name != avd:
                    raise RuntimeError(f"{SERIAL} answers as AVD '{name}', not '{avd}'; stopping")
                time.sleep(8)
                return proc
        except subprocess.TimeoutExpired:
            pass
        time.sleep(3)
    shutdown(proc)
    raise RuntimeError("the emulator did not finish booting in 7 minutes")


def shutdown(proc):
    if proc is None:
        return
    try:
        if avd_name():
            e2e.adb("emu", "kill", check_rc=False, timeout=20)
    except subprocess.TimeoutExpired:
        pass
    try:
        proc.wait(90)
    except subprocess.TimeoutExpired:
        # Stops exactly this emulator process tree, nothing else.
        if os.name == "nt":
            subprocess.run(["taskkill", "/T", "/F", "/PID", str(proc.pid)], capture_output=True)
        else:
            proc.kill()
        proc.wait(30)
    time.sleep(3)


def radios_off(phone):
    """Airplane mode, Wi-Fi, mobile data and Bluetooth off; then proves no network is up and no NFC exists."""
    e2e.adb("shell", "cmd", "connectivity", "airplane-mode", "enable", check_rc=False)
    e2e.adb("shell", "svc", "wifi", "disable", check_rc=False)
    e2e.adb("shell", "svc", "data", "disable", check_rc=False)
    e2e.adb("shell", "cmd", "bluetooth_manager", "disable", check_rc=False)
    time.sleep(6)
    airplane = e2e.adb("shell", "settings", "get", "global", "airplane_mode_on").strip()
    wifi = e2e.adb("shell", "cmd", "wifi", "status", check_rc=False)
    bt = e2e.adb("shell", "settings", "get", "global", "bluetooth_on", check_rc=False).strip()
    conn = e2e.adb("shell", "dumpsys", "connectivity", check_rc=False)
    default = re.search(r"Active default network: *(\S+)", conn)
    connected = re.findall(r"NetworkAgentInfo\{[^}]*?ni\{[^}]*?state: CONNECTED", conn)
    features = e2e.adb("shell", "pm", "list", "features", check_rc=False)
    check(f"{phone}: airplane mode is on", airplane == "1", f"airplane_mode_on={airplane}")
    check(f"{phone}: Wi-Fi is off", "Wifi is disabled" in wifi, wifi.strip().splitlines()[0] if wifi.strip() else "no answer")
    check(f"{phone}: Bluetooth is off", bt in ("0", "null", ""), f"bluetooth_on={bt}")
    check(f"{phone}: no network of any kind is up", (default is None or default.group(1) in ("none", "null")) and not connected,
          f"default network {default.group(1) if default else 'none'}, {len(connected)} connected")
    check(f"{phone}: has no NFC at all", "android.hardware.nfc" not in features)


def stage_both(photo):
    """Stages the photo and the text file together, through the debug build's staging hook."""
    remote = f"/sdcard/Android/data/{e2e.PKG}/files/e2e"
    e2e.adb("shell", "rm", "-rf", remote, check_rc=False)
    e2e.adb("shell", "mkdir", "-p", f"{remote}/beam", check_rc=False)
    e2e.adb("push", str(photo), f"{remote}/beam/{SHARED_NAME}")
    notes = OUT / NOTES_NAME
    notes.write_bytes(NOTES)
    e2e.adb("push", str(notes), f"{remote}/beam/{NOTES_NAME}")
    e2e.adb("shell", "am", "start", "-n", f"{e2e.PKG}/.ui.MainActivity", "-a", "app.grabdrop.debug.STAGE_DIR")


def x25519(k, u):
    """X25519 (RFC 7748), for the test's stand-in key: the same function the app runs."""
    p = 2 ** 255 - 19
    k = bytearray(k)
    k[0] &= 248
    k[31] = (k[31] & 127) | 64
    scalar = int.from_bytes(k, "little")
    u = bytearray(u)
    u[31] &= 127
    x1 = int.from_bytes(u, "little") % p
    x2, z2, x3, z3, swapped = 1, 0, x1, 1, 0
    for t in range(254, -1, -1):
        bit = (scalar >> t) & 1
        if swapped ^ bit:
            x2, x3, z2, z3 = x3, x2, z3, z2
        swapped = bit
        a, b = (x2 + z2) % p, (x2 - z2) % p
        aa, bb = a * a % p, b * b % p
        e = (aa - bb) % p
        c, d = (x3 + z3) % p, (x3 - z3) % p
        da, cb = d * a % p, c * b % p
        x3, z3 = (da + cb) ** 2 % p, x1 * (da - cb) ** 2 % p
        x2, z2 = aa * bb % p, e * (aa + 121665 * e) % p
    if swapped:
        x2, z2 = x3, z3
    return (x2 * pow(z2, p - 2, p) % p).to_bytes(32, "little")


def key_chimes(secret, tag):
    """The nine KEY chimes a catching phone plays for its public key (BeamKeyChime), as hex: 6 bytes each."""
    public = x25519(secret, bytes([9]) + bytes(31))
    check = hashlib.sha256(public).digest()[:4]
    parts = [public[i * 4:i * 4 + 4] for i in range(8)] + [check]
    return "".join((bytes([0x93]) + part + bytes([(tag << 4) | i])).hex() for i, part in enumerate(parts))


def key_frame_video(target):
    """Phone B's screen as phone A's front camera sees it face to face: its key shown by light (the test key),
    after 12 s of grey (so phone A, still on Home with nothing staged, does not take it for a beam)."""
    png = OUT / "key-frame.png"
    made = subprocess.run([str(CLI), "beam-key-frame", "--key", TEST_SECRET.hex(), "--width", "1080", "--height", "2400", "--out", str(png)],
                          capture_output=True, text=True, timeout=120)
    if made.returncode != 0 or not png.exists():
        raise RuntimeError(f"no key frame: {made.stderr.strip()[:200]}")
    # An overlay switched on at 12 s (concat buffered the looped picture until ffmpeg died on this computer).
    subprocess.run(["ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "color=c=0x585858:s=1280x720:r=30:d=102",
                    "-loop", "1", "-framerate", "30", "-i", str(png), "-filter_complex",
                    "[1:v]scale=295:655:flags=bicubic[k];[0:v][k]overlay=215:32:enable='gte(t,12)':shortest=1,format=yuv420p",
                    "-c:v", "libx264", "-crf", "14", "-preset", "veryfast", "-r", "30", str(target)], check=True)


def hear(chimes_hex):
    """Phone A 'hears' these chimes (debug build): the emulator has no sound between the phones."""
    e2e.adb("shell", "am", "start", "-n", f"{e2e.PKG}/.ui.MainActivity", "-a", "app.grabdrop.debug.HEAR", "--es", "chimes", chimes_hex)


def logged(pattern, timeout, tag="GrabDropBeam"):
    """The first debug log line matching [pattern] within [timeout] seconds."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        found = re.search(pattern, e2e.adb("logcat", "-d", "-s", tag, check_rc=False))
        if found:
            return found
        time.sleep(1)
    return None


def beamed_bytes(timeout, other_than=None):
    """The size of the beam phone A started last (its debug log), waiting up to [timeout] seconds for one
    (and, with [other_than], for one of a different size)."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        log = e2e.adb("logcat", "-d", "-s", "GrabDropBeam", check_rc=False)
        sizes = [int(n) for n in re.findall(r"beaming (\d+) bytes", log)]
        if sizes and (other_than is None or sizes[-1] != other_than):
            return sizes[-1]
        time.sleep(1)
    return None


def original_button(ui):
    """A camera-sized photo beams as a smaller copy and says so; Original then beams the file as it is."""
    big = OUT / BIG_NAME
    # 12 megapixels with detail everywhere, as a phone camera's JPEG has: several MB.
    subprocess.run(["ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc2=s=4000x3000,noise=alls=24:allf=t",
                    "-frames:v", "1", "-q:v", "2", str(big)], check=True)
    size = big.stat().st_size
    remote = f"/sdcard/Android/data/{e2e.PKG}/files/e2e"
    e2e.adb("shell", "rm", "-rf", remote, check_rc=False)
    e2e.adb("shell", "mkdir", "-p", f"{remote}/beam", check_rc=False)
    e2e.adb("push", str(big), f"{remote}/beam/{BIG_NAME}")
    e2e.adb("shell", "am", "start", "-n", f"{e2e.PKG}/.ui.MainActivity", "-a", "app.grabdrop.debug.STAGE_DIR")
    staged = ui.wait(30, text=BIG_NAME)
    e2e.adb("logcat", "-c", check_rc=False)
    ui.tap_text("Beam")
    told = ui.wait(60, contains="Made smaller to beam")
    smaller = beamed_bytes(60)
    e2e.shot("1b-phone-a-beaming-smaller")
    check("phone A: a camera-sized photo beams as a smaller copy, and says so",
          staged and told and smaller and smaller < size * 3 // 4,
          f"{smaller:,} bytes beamed for a {size:,}-byte photo" if smaller else "no beam started")
    ui.tap_text("Original")
    whole = beamed_bytes(90, other_than=smaller)
    gone = whole is not None and not ui.find(text="Original")
    check("phone A: Original then beams the photo as it is", whole and whole >= size and gone,
          f"{whole:,} bytes beamed" if whole else "no new beam started")
    # Two different keys heard: a private beam opens for one phone only, so it stops instead of choosing.
    hear(key_chimes(TEST_SECRET, TEST_TAG) + key_chimes(bytes(range(40, 72)), 11))
    stopped = ui.wait(30, contains="Two phones answered")
    e2e.shot("1c-phone-a-two-answered")
    check("phone A: when two phones answer, the private beam stops rather than pick one", stopped)
    ui.tap_text("Done")
    ui.wait(20, text=BIG_NAME)
    # No key heard at all: after a while the screen offers to beam without privacy, and then does.
    e2e.adb("logcat", "-c", check_rc=False)
    ui.tap_text("Beam")
    offered = ui.wait(60, text="Without privacy")
    open_beam = None
    if offered:
        e2e.shot("1d-phone-a-offers-without-privacy")
        e2e.adb("logcat", "-c", check_rc=False)
        ui.tap_text("Without privacy")
        open_beam = logged(r"beaming (\d+) bytes: ", 60)
    check("phone A: hearing no key, it offers to beam without privacy, and then beams it open", offered and open_beam,
          f"{int(open_beam.group(1)):,} bytes, not sealed" if open_beam else "no offer" if not offered else "no open beam started")
    ui.tap_text("Done")
    ui.wait(20, text=BIG_NAME)


def stage_photo(photo):
    e2e.adb("shell", "rm", "-f", f"/sdcard/Pictures/{SHARED_NAME}", check_rc=False)
    e2e.adb("push", str(photo), f"/sdcard/Pictures/{SHARED_NAME}")
    media_id = None
    for attempt in range(20):
        out = e2e.adb("shell", "content", "query", "--uri", "content://media/external/images/media", "--projection", "_id",
                      "--where", f"\"_display_name='{SHARED_NAME}'\"", check_rc=False)
        found = re.findall(r"_id=(\d+)", out)
        if found:
            media_id = found[-1]
            break
        if attempt == 2:
            e2e.adb("shell", "am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE", "-d",
                    f"file:///sdcard/Pictures/{SHARED_NAME}", check_rc=False)
        time.sleep(1)
    check("phone A: the photo is in its gallery", media_id, f"id {media_id}")
    uri = f"content://media/external/images/media/{media_id}"
    e2e.adb("shell", "am", "start", "-a", "android.intent.action.SEND", "-t", "image/jpeg", "-d", uri,
            "--eu", "android.intent.extra.STREAM", uri, "--grant-read-uri-permission", "-n", f"{e2e.PKG}/.ui.MainActivity")


def prepare_app(apk):
    e2e.adb("install", "-r", "-g", str(apk), timeout=300)
    for key in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        e2e.adb("shell", "settings", "put", "global", key, "0")
    e2e.adb("shell", "am", "force-stop", e2e.PKG)
    e2e.adb("shell", "pm", "clear", e2e.PKG)
    for p in PERMISSIONS:
        e2e.adb("shell", "pm", "grant", e2e.PKG, p, check_rc=False)


def header_drawn(png):
    """Whether the band just below the status bar holds dark (text) pixels in a screenshot."""
    import zlib
    d = png.read_bytes()
    pos, idat, w, h, ct = 8, b"", 0, 0, 0
    while pos < len(d):
        ln = struct.unpack(">I", d[pos:pos + 4])[0]
        typ, body = d[pos + 4:pos + 8], d[pos + 8:pos + 8 + ln]
        if typ == b"IHDR":
            w, h, _, ct = struct.unpack(">IIBB", body[:10])
        elif typ == b"IDAT":
            idat += body
        pos += 12 + ln
    raw, bpp = zlib.decompress(idat), (4 if ct == 6 else 3)
    stride, prev, i, dark = w * bpp, bytearray(w * bpp), 0, 0
    for y in range(min(h, 360)):
        f, line = raw[i], bytearray(raw[i + 1:i + 1 + stride])
        i += 1 + stride
        for x in range(stride):
            a = line[x - bpp] if x >= bpp else 0
            b = prev[x]
            c = prev[x - bpp] if x >= bpp else 0
            if f == 1:
                line[x] = (line[x] + a) & 255
            elif f == 2:
                line[x] = (line[x] + b) & 255
            elif f == 3:
                line[x] = (line[x] + (a + b) // 2) & 255
            elif f == 4:
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                line[x] = (line[x] + (a if pa <= pb and pa <= pc else b if pb <= pc else c)) & 255
        prev = line
        if 140 <= y < 340:
            dark += sum(1 for x in range(0, stride, bpp) if line[x] + line[x + 1] + line[x + 2] < 300)
    return dark > 400


def two_wait(condition, timeout, every=1.0):
    """True once [condition] holds, polling every [every] seconds for up to [timeout]."""
    end = time.time() + timeout
    while time.time() < end:
        if condition():
            return True
        time.sleep(every)
    return False


def grab_raw():
    """One exact screen grab: (width, height, RGB bytes)."""
    raw = e2e.adb("exec-out", "screencap", binary=True, timeout=30)
    w, h, fmt = struct.unpack_from("<III", raw, 0)
    pixels = len(raw) - w * h * 4
    if fmt != 1 or pixels not in (12, 16):
        raise RuntimeError(f"unexpected screencap format {fmt} ({len(raw)} bytes for {w}x{h})")
    rgba = memoryview(raw)[pixels:]
    rgb = bytearray(w * h * 3)
    rgb[0::3] = rgba[0::4]
    rgb[1::3] = rgba[1::4]
    rgb[2::3] = rgba[2::4]
    return w, h, bytes(rgb)


def capture_beam(target):
    """Grabs the beaming screen until WANT_FRAMES different pictures or CAPTURE_S seconds; writes them as raw RGB.
    On a loaded computer a grab can take seconds: it goes on past CAPTURE_S (up to CAPTURE_MAX_S) until it
    has MIN_FRAMES, enough for the photo with room to spare."""
    seen = set()
    size = None
    grabs = 0
    t0 = time.time()
    with open(target, "wb") as out:
        while len(seen) < WANT_FRAMES and (time.time() - t0 < CAPTURE_S or (len(seen) < MIN_FRAMES and time.time() - t0 < CAPTURE_MAX_S)):
            w, h, rgb = grab_raw()
            grabs += 1
            size = size or (w, h)
            if (w, h) != size:
                continue
            digest = hashlib.sha256(rgb).digest()
            if digest in seen:
                continue
            seen.add(digest)
            out.write(rgb)
    return size, len(seen), grabs, time.time() - t0


def desktop_read_raw(raw_file, size, out_dir, key=None, log="desktop-read.jsonl"):
    """The desktop decoder catches the beam from the grabs: raw RGB frames into grabdrop beam-read (with
    [key], the catching phone's secret, for a private beam)."""
    w, h = size
    with open(raw_file, "rb") as src:
        reader = subprocess.run([str(CLI), "beam-read", "--quiet", "--raw", f"{w}x{h}", "--out", str(out_dir)] + (["--key", key.hex()] if key else []),
                                stdin=src, capture_output=True, timeout=900)
    events = [json.loads(line) for line in reader.stdout.decode("utf-8", "replace").splitlines() if line.startswith("{")]
    (OUT / log).write_text("\n".join(json.dumps(e) for e in events), encoding="utf-8")
    return next((e for e in events if e.get("event") in ("received", "incomplete", "damaged")),
                {"event": "none", "stderr": reader.stderr.decode("utf-8", "replace")[:300]})


def camera_video_raw(raw_file, size, target, hold_s=1.2):
    """Phone A's screen grabs as the video phone B's back camera plays: each grab held [hold_s], 30 fps,
    played twice.

    The emulator draws a camera video like a picture on a wall in a virtual room, so it does not map
    straight onto the camera's frames. Measured with a marked test pattern (tools/out-beam/calibration):
    a 1280x720 video lands turned a quarter turn, its full height across the camera frame's width (1.78
    camera pixels per video pixel), and of its width only a window from about x = 160 to 565 is in view.
    So the screen goes upright inside that window, with room to spare, on grey. Held long because a
    loaded emulator reads a few frames a second (a phone reads 10 to 30)."""
    w, h = size
    vf = ("scale=295:655:flags=bicubic,pad=1280:720:215:32:color=0x585858,"
          "fps=30,format=yuv420p")
    subprocess.run(["ffmpeg", "-y", "-v", "error", "-stream_loop", "1", "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", f"{w}x{h}",
                    "-framerate", str(1 / hold_s), "-i", str(raw_file), "-vf", vf, "-c:v", "libx264", "-crf", "14",
                    "-preset", "veryfast", "-r", "30", str(target)], check=True)


def desktop_read(video, out_dir):
    """The desktop decoder catches the beam from the recording: ffmpeg's frames piped into grabdrop beam-read."""
    probe = subprocess.run(["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", "stream=width,height,nb_frames,duration",
                            "-of", "json", str(video)], capture_output=True, text=True)
    info = json.loads(probe.stdout or "{}").get("streams", [{}])[0]
    w, h = info.get("width"), info.get("height")
    check("the recording is a video of the beaming screen", w and h, f"{w}x{h}, {info.get('nb_frames')} frames, {info.get('duration')} s")
    if not (w and h):
        return None
    ff = subprocess.Popen(["ffmpeg", "-v", "error", "-i", str(video), "-f", "rawvideo", "-pix_fmt", "rgb24", "-"],
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    reader = subprocess.Popen([str(CLI), "beam-read", "--quiet", "--raw", f"{w}x{h}", "--out", str(out_dir)], stdin=ff.stdout,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    ff.stdout.close()
    out, err = reader.communicate(timeout=900)
    ff.kill()
    events = [json.loads(line) for line in out.decode("utf-8", "replace").splitlines() if line.startswith("{")]
    (OUT / "desktop-read.jsonl").write_text("\n".join(json.dumps(e) for e in events), encoding="utf-8")
    return next((e for e in events if e.get("event") in ("received", "incomplete", "damaged")), {"event": "none", "stderr": err.decode()[:300]})


def camera_video(recording, target):
    """Phone A's screen as phone B's back camera sees it held up sideways: turned, inside a grey room, 30 fps, looped."""
    vf = ("transpose=1,scale=1800:-2:flags=bicubic,pad=1920:1080:(ow-iw)/2:(oh-ih)/2:color=0x585858,"
          "fps=30,format=yuv420p")
    subprocess.run(["ffmpeg", "-y", "-v", "error", "-stream_loop", "3", "-i", str(recording), "-vf", vf,
                    "-c:v", "libx264", "-crf", "14", "-preset", "veryfast", "-r", "30", str(target)], check=True)


def main():
    avd = arg("--avd", "GrabDrop_API_36")
    apk = Path(arg("--apk", str(e2e.ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-x86_64-debug.apk")))
    photo = Path(arg("--file", str(DEFAULT_PHOTO)))
    original = photo.read_bytes()
    expected = {SHARED_NAME: original} if RELEASE else {SHARED_NAME: original, NOTES_NAME: NOTES}
    java_ready()
    print(f"Beam check: {photo.name} ({len(original):,} bytes, sha256 {sha(original)[:16]}...) by light only", flush=True)
    OUT.mkdir(parents=True, exist_ok=True)
    reuse = "--reuse-grabs" in sys.argv and (OUT / "phone-a-screen.rgb").exists() and (OUT / "phone-a-screen.json").exists()
    for old in list(OUT.glob("*.mp4")) + ([] if reuse else list(OUT.glob("*.rgb"))):
        old.unlink()
    ui = e2e.Ui()
    proc = None
    try:
      try:
        # ------------------------------------------------------------ phase 1: phone A beams
        grabs_file = OUT / "phone-a-screen.rgb"
        if reuse:
            size = tuple(json.loads((OUT / "phone-a-screen.json").read_text("utf-8"))["size"])
            print(f"Phase 1: skipped, reusing phone A's saved grabs ({grabs_file.stat().st_size // (size[0] * size[1] * 3)} frames)", flush=True)
            raise Phase1Skipped()
        print("Phase 1: phone A, grabbed by a hand, beams a photo and a text file from its screen", flush=True)
        # A front camera, so the hand camera starts (the debug build then plays the hand pictures in its place).
        if RELEASE:
            proc = boot(avd, "none", "phone-a", camera_front="emulated")
        else:
            key_video = OUT / "phone-a-camera-key.mp4"
            key_frame_video(key_video)
            proc = boot(avd, "none", "phone-a", camera_front=f"videofile:{key_video.as_posix()}")
        check("phone A: the emulator behind the serial is ours", avd_name() == avd, f"{SERIAL} = {avd_name()}")
        prepare_app(apk)
        if not RELEASE:
            # Its camera shows phone B's key frame (face to face); idle on Home with nothing staged, phone A
            # would take that for a beam held over it, so its "catch beams by themselves" is off (phone B's stays on).
            prefs = OUT / "phone-a-prefs.xml"
            prefs.write_text("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n    <boolean name=\"beam_watch\" value=\"false\" />\n</map>\n", encoding="utf-8")
            e2e.adb("push", str(prefs), "/data/local/tmp/grabdrop-prefs.xml")
            e2e.adb("shell", "run-as", e2e.PKG, "sh", "-c", "'mkdir -p shared_prefs && cp /data/local/tmp/grabdrop-prefs.xml shared_prefs/grabdrop.settings.xml'", check_rc=False)
            check("phone A: catching beams by itself is off for this run (its camera shows phone B's key)",
                  "beam_watch" in e2e.adb("shell", "run-as", e2e.PKG, "cat", "shared_prefs/grabdrop.settings.xml", check_rc=False))
        radios_off("phone A")
        e2e.adb("shell", "am", "start", "-n", f"{e2e.PKG}/.ui.MainActivity")
        check("phone A: app opens", ui.wait(60, text="Pick something to grab"))
        if RELEASE:
            # A release build has no staging hook and no hand stand-in: a photo shared into it, as from the gallery.
            stage_photo(photo)
            check("phone A: the shared photo is staged", ui.wait(30, text=SHARED_NAME))
            e2e.adb("emu", "sensor", "set", "acceleration", "0:0:-9.81", check_rc=False)
            beaming = ui.wait(30, contains="Beaming")
            check("phone A: turned face down, it starts beaming by itself, no tap (no network used)", beaming)
            # A release build cannot be told it heard a key: it offers to go without privacy, and does.
            offered = ui.wait(60, text="Without privacy")
            check("phone A: hearing no key (an emulator has no sound), it offers to beam without privacy", offered)
            if offered:
                ui.tap_text("Without privacy")
                ui.wait(30, contains="Beaming")
        else:
            stage_both(photo)
            check("phone A: the photo and the text file are staged together", ui.wait(30, text="2 items"))
            time.sleep(1.5)
            e2e.shot("0-phone-a-staged")
            e2e.adb("logcat", "-c", check_rc=False)
            # The grab: an open hand, then a fist, over the screen. The hand model starts with the camera,
            # which here only starts once something is staged: pictures played before it is up are not
            # taken (the app logs played=false), so they are played again.
            e2e.push_hands()
            told = None
            for attempt in range(6):
                e2e.adb("logcat", "-c", check_rc=False)
                e2e.play_hand([("open", 1500), ("fist", 1500)])
                played = logged(r"debug hand frames: .* played=(true|false)", 20, tag="GrabDrop")
                if played and played.group(1) == "true":
                    told = ui.wait(30, contains="hold this phone face down a hand's length above the other one to drop it")
                    if told:
                        break
                time.sleep(2)
            e2e.shot("0-phone-a-told")
            check("phone A: grabbed by a closing hand, no tap; with no network it says to turn it over the other phone", told)
            # The pour: turned face down (screen to the floor), it beams by itself.
            e2e.adb("emu", "sensor", "set", "acceleration", "0:0:-9.81", check_rc=False)
            beaming = ui.wait(30, contains="Beaming 2 items")
            check("phone A: turned face down, it starts beaming both items by itself, no tap (no network used)", beaming)
            started = logged(r"beaming \d+ bytes sealed:", 30)
            by_light = logged(r"key read by light", 60)
            check("phone A: poured, it beams privately and reads phone B's key by light with its own front camera (face to face, no sound)",
                  started and by_light, "sealed for the key on phone B's screen" if by_light else "beam not sealed" if not started else "no key read by light in 60 s")
            if not by_light:
                # So the rest still tests a sealed transfer: the key as phone B would chime it.
                hear(key_chimes(TEST_SECRET, TEST_TAG))
                logged(r"sealed for the key heard", 30)
        time.sleep(3)
        e2e.shot("1-phone-a-beaming")
        # The header (what is beaming, the estimate, Done) must really be drawn, not only be in the
        # accessibility tree: count dark text pixels between the status bar and the beam.
        check("phone A: shows what it beams, the estimate and Done above the beam (drawn, not only listed)",
              header_drawn(e2e.SHOTS / "1-phone-a-beaming.png"))
        size, distinct, grabs, took = capture_beam(grabs_file)
        (OUT / "phone-a-screen.json").write_text(json.dumps({"size": list(size), "frames": distinct}), encoding="utf-8")
        check("phone A: its beaming screen was captured, frame after frame", distinct >= 30,
              f"{distinct} different frames in {grabs} grabs over {took:.0f} s, {size[0]}x{size[1]}")
        if RELEASE:
            print("      (release build: no debug log, so its grid and its listening for the chime are not checked here)", flush=True)
        else:
            log_a = e2e.adb("logcat", "-d", "-s", "GrabDropBeam", "GrabDropChime", check_rc=False)
            # The emulator runs with -no-audio, so it never opens this computer's real microphone: the app
            # finds no microphone there and beams on without the answer (ChimeTest covers the hearing itself).
            tried = next((l.split(": ", 1)[-1] for l in log_a.splitlines() if "listening at" in l or "no microphone" in l), None)
            check("phone A: listens for the other phone's chime while it beams (no audio device on this emulator)", tried, tried or "no log line")
            (OUT / f"phone-a-logcat{LOG_SUFFIX}.txt").write_text(log_a, encoding="utf-8")
            grid = re.search(r"grid (\d+)x(\d+), (\d+) codewords a frame, (\d+) symbols", log_a)
            check("phone A: frames were made for its screen", grid, grid.group(0) if grid else "no log line")
        # Upright again before Done, or Home would see it face down with the photo staged and pour again.
        e2e.adb("emu", "sensor", "set", "acceleration", "0:9.81:0", check_rc=False)
        time.sleep(1.5)
        ui.tap_text("Done")
        check("phone A: Done returns home with what it beamed still staged", ui.wait(20, text=SHARED_NAME if RELEASE else "2 items"))
        if not RELEASE:
            original_button(ui)
        shutdown(proc)
        proc = None
      except Phase1Skipped:
        pass
      if True:
        # ------------------------------------------------------------ phase 2: an independent reader
        print("Phase 2: the desktop decoder reads phone A's recorded screen", flush=True)
        desk_dir = OUT / "desktop-caught"
        if desk_dir.exists():
            for f in desk_dir.iterdir():
                if f.is_file():
                    f.unlink()
        r = desktop_read_raw(grabs_file, size, desk_dir, key=None if RELEASE else TEST_SECRET)
        got = {f.name: f for f in desk_dir.iterdir() if f.is_file()} if desk_dir.exists() else {}
        same = set(got) == set(expected) and all(got[n].read_bytes() == b for n, b in expected.items())
        check("this computer catches everything phone A beamed from its screen, byte for byte" + ("" if RELEASE else ", opened with the catching phone's key"),
              r and r.get("event") == "received" and same,
              f"{r.get('event')}: {r.get('records')} records from {r.get('framesRead')} of {r.get('frames')} frames"
              + (f", {', '.join(sorted(got))}" if got else "") + (f"; {r['stderr'].strip()}" if r.get("stderr") else ""))
        if not RELEASE:
            # Someone who filmed the same screen, with every record, the key records too, but not the key.
            spy_dir = OUT / "desktop-bystander"
            if spy_dir.exists():
                for f in spy_dir.iterdir():
                    if f.is_file():
                        f.unlink()
            spy = desktop_read_raw(grabs_file, size, spy_dir, log="desktop-bystander.jsonl")
            spied = [f for f in spy_dir.iterdir() if f.is_file()] if spy_dir.exists() else []
            check("a bystander's computer reading the same frames without that key opens nothing", spy.get("event") == "incomplete" and spy.get("locked") and not spied,
                  f"{spy.get('event')}, sealed {spy.get('sealed')}, locked {spy.get('locked')}, {len(spied)} files saved")

        # ------------------------------------------------------------ phase 3: phone B catches it with its camera
        print("Phase 3: phone B, nothing tapped, catches the beam through its front camera by itself", flush=True)
        cam = OUT / "phone-b-camera.mp4"
        camera_video_raw(grabs_file, size, cam)
        proc = boot(avd, "none", "phone-b", camera_front=f"videofile:{cam.as_posix()}")
        check("phone B: the emulator behind the serial is ours", avd_name() == avd, f"{SERIAL} = {avd_name()}")
        radios_off("phone B")
        # Phone B starts with nothing of the photo: the copy phone A shared from is removed.
        e2e.adb("shell", "rm", "-f", f"/sdcard/Pictures/{SHARED_NAME}", check_rc=False)
        e2e.adb("shell", "rm", "-rf", "/sdcard/Pictures/GrabDrop", "/sdcard/Download/GrabDrop", check_rc=False)
        e2e.adb("shell", "rm", "-rf", f"/sdcard/Android/data/{e2e.PKG}/files/e2e", check_rc=False)
        e2e.adb("shell", "content", "delete", "--uri", "content://media/external/file", "--where",
                "\"_display_name LIKE 'beam-test-%'\"", check_rc=False)
        left = e2e.adb("shell", "content", "query", "--uri", "content://media/external/file", "--projection", "_display_name",
                       "--where", "\"_display_name LIKE 'beam-test-%'\"", check_rc=False)
        check("phone B: holds no copy of either item before the beam", "_display_name=" not in left)
        e2e.adb("shell", "am", "force-stop", e2e.PKG)
        e2e.adb("shell", "pm", "clear", e2e.PKG)
        for p in PERMISSIONS:  # pm clear also takes back the permissions
            e2e.adb("shell", "pm", "grant", e2e.PKG, p, check_rc=False)
        e2e.adb("logcat", "-c", check_rc=False)
        if RELEASE:
            e2e.adb("shell", "am", "start", "-n", f"{e2e.PKG}/.ui.MainActivity")
        else:
            # Opened with the stand-in key: the one phone A sealed the beam for (as if phone B's own chimes had been heard).
            e2e.adb("shell", "am", "start", "-n", f"{e2e.PKG}/.ui.MainActivity", "-a", "app.grabdrop.debug.BEAM_KEY", "--es", "secret", TEST_SECRET.hex())
        check("phone B: app opens", ui.wait(60, text="Pick something to grab"))
        check("phone B: says it has no network and will catch a beam held over it by itself",
              ui.wait(30, contains="catches it by itself"))
        t0 = time.time()
        check("phone B: nothing tapped, its front camera notices the beam and starts catching by itself",
              ui.wait(90, text="Catch a beam"), f"{time.time() - t0:.0f} s after opening")
        time.sleep(5)
        e2e.shot("2-phone-b-catching")
        if not RELEASE:
            want = x25519(TEST_SECRET, bytes([9]) + bytes(31)).hex()
            shown = None
            for attempt in range(12):
                e2e.shot("2b-phone-b-key-by-light")
                shot_png = e2e.SHOTS / "2b-phone-b-key-by-light.png"
                read = subprocess.run([str(CLI), "beam-read", "--quiet", "--offers", "--out", str(OUT / "key-shot"), str(shot_png)],
                                      capture_output=True, text=True, timeout=120)
                shown = next((json.loads(l).get("public") for l in read.stdout.splitlines() if '"key_offer"' in l), None)
                if shown:
                    break
                time.sleep(5)
            check("phone B: face up, it shows its key by light on its screen for phone A's camera", shown == want,
                  "the key read back from its screen" if shown == want else (f"another key: {shown[:16]}..." if shown else "no key on its screen"))
        # The hand camera that noticed the beam must let go of the camera before the catching screen takes it.
        refused = ui.find(contains="camera could not start")
        check("phone B: the catching screen has the camera (the hand camera let go of it first)", not refused,
              (refused[0].get("text") or "")[:160] if refused else "no camera error on screen")
        done = None
        while time.time() - t0 < 240:
            if RELEASE:
                # No debug log: the photo itself, saved where caught files go, is the proof.
                q0 = e2e.adb("shell", "content", "query", "--uri", "content://media/external/file", "--projection", "_display_name",
                             "--where", "\"_display_name LIKE 'beam-test-%'\"", check_rc=False)
                arrived = "_display_name=" in q0
            else:
                arrived = "COMPLETE" in e2e.adb("logcat", "-d", "-s", "GrabDropBeam", check_rc=False)
            if arrived:
                done = time.time() - t0
                break
            time.sleep(2)
        (OUT / f"phone-b-logcat{LOG_SUFFIX}.txt").write_text(e2e.adb("logcat", "-d", "-s", "GrabDropBeam", "GrabDropChime", check_rc=False), encoding="utf-8")
        frames_dir = OUT / "phone-b-unread-frames"
        frames_dir.mkdir(exist_ok=True)
        names = e2e.adb("shell", "run-as", e2e.PKG, "ls", "cache/beam-frames", check_rc=False).split()
        for n in names:
            if n.endswith(".png"):
                (frames_dir / n).write_bytes(e2e.adb("exec-out", "run-as", e2e.PKG, "cat", f"cache/beam-frames/{n}", binary=True))
        check("phone B: the whole beam arrives through the front camera", done, f"{done:.0f} s after it started catching" if done else "not within 240 s")
        if not RELEASE:
            key_sent = re.search(r"answer KEY in (\d+) chimes", (OUT / f"phone-b-logcat{LOG_SUFFIX}.txt").read_text(encoding="utf-8"))
            check("phone B: seeing a private beam, chimes its one-time key for phone A", key_sent,
                  f"{key_sent.group(1)} chimes" if key_sent else "no KEY answer logged")
            seen = re.search(r"answer SEEN (\d+) \(cells ([\d.]+) camera px\)", (OUT / f"phone-b-logcat{LOG_SUFFIX}.txt").read_text(encoding="utf-8"))
            check("phone B: told phone A by chime that it sees the beam, with how large its cells look", seen,
                  f"{seen.group(2)} camera pixels a cell" if seen else "no SEEN answer logged")
            quiet = re.findall(r"answer (SEEN|GROW|KEY)[^\n]*?, (quiet|audible)", (OUT / f"phone-b-logcat{LOG_SUFFIX}.txt").read_text(encoding="utf-8"))
            check("phone B: answers above hearing first (17 to 20 kHz)", quiet and quiet[0][1] == "quiet",
                  ", ".join(f"{k} {b}" for k, b in quiet[:4]) or "no answer logged")
        received = ui.wait(30, contains=SHARED_NAME.rsplit(".", 1)[0] if RELEASE else "2 items")
        e2e.shot("3-phone-b-received")
        check("phone B: shows what it caught", received)
        if RELEASE:
            print("      (release build: its chimes are not logged, so they are not checked here)", flush=True)
        else:
            # "Caught it" plays only once the photo is checked and saved, so the log is read again for it.
            played = two_wait(lambda: "played CAUGHT" in e2e.adb("logcat", "-d", "-s", "GrabDropChime", check_rc=False), 15)
            check("phone B: answers with the 'caught it' chime, after saving, for phone A's microphone", played)
            # The emulator's camera video never stops, so the beam stays in view after a quiet "caught it":
            # as when phone A did not hear it, it must go again audibly.
            two_wait(lambda: re.search(r"played CAUGHT[^\n]*audible", e2e.adb("logcat", "-d", "-s", "GrabDropChime", check_rc=False)), 15)
            bands = re.findall(r"played CAUGHT[^\n]*?(quiet|audible)", e2e.adb("logcat", "-d", "-s", "GrabDropChime", check_rc=False))
            # Audible from the start is right too once the beam's answers went audible: a quiet answer seen
            # unheeded ("again, audibly"), or a second round of the key (the first, quiet, went unheard).
            log_b = (OUT / f"phone-b-logcat{LOG_SUFFIX}.txt").read_text(encoding="utf-8")
            went_audible = "again, audibly" in log_b or re.search(r"answer KEY[^\n]*audible", log_b) is not None
            check("phone B: 'caught it' goes quietly first, and again audibly while the beam stays in its camera's view", bands[:2] == ["quiet", "audible"] or (went_audible and bands[:1] == ["audible"]),
                  ", ".join(bands) or "none logged")
        q = e2e.adb("shell", "content", "query", "--uri", "content://media/external/file",
                    "--projection", "_display_name:relative_path:_size", "--where", "\"_display_name LIKE 'beam-test-%'\"", check_rc=False)
        rows = {m.group(1): m.group(2) for m in re.finditer(r"_display_name=([^,]+), relative_path=([^,]+), _size=(\d+)", q)}
        check("phone B: everything it caught is saved where caught files go", set(rows) == set(expected),
              "; ".join(f"{n} in {rows[n]}" for n in sorted(rows)) or q.strip()[:200])
        for name, want in expected.items():
            if name in rows:
                data = e2e.adb("exec-out", "cat", f"/sdcard/{rows[name]}{name}", binary=True)
                check(f"phone B: {name} is byte for byte the original", data == want,
                      f"{len(data):,} bytes, sha256 {sha(data)[:16]}... vs {sha(want)[:16]}...")
        e2e.adb("shell", "input", "keyevent", "KEYCODE_BACK", check_rc=False)
    except Exception as e:  # noqa: BLE001 - every failure is reported as a failed check
        check(f"the run finished ({type(e).__name__}: {e})", False)
    finally:
        shutdown(proc)
    passed = sum(1 for _, ok in RESULTS if ok)
    print(f"\nBeam check: {passed}/{len(RESULTS)} passed", flush=True)
    return 0 if passed == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
