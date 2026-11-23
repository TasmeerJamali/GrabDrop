#!/usr/bin/env python3
"""
GrabDrop with a VPN up, on the Android 16 emulator, against the desktop companion. The VPN is a test
tool (the vpntest module): it routes every app's IPv4 traffic into itself, logs each packet (tag
GrabDropTestVpn) and drops it, so whatever GrabDrop sends into a VPN shows up in that log and never
arrives anywhere.

1. A VPN that lets apps go around it (as many VPN apps do): a grab must still reach the companion,
   over the Wi-Fi, and none of GrabDrop's traffic may enter the VPN (no connection to the companion's
   port, no beacon to port 47361, the all-networks broadcast or the multicast group).
2. A VPN with no way around it (as an always-on VPN that allows no bypass): GrabDrop must send nothing
   into it, so nothing reaches the companion, and the app must keep running.
3. With the VPN gone again, a grab arrives.
Controls, with each VPN up: Android lists the VPN, and a ping from the shell to this computer goes into
it (it is in the VPN's log) and gets no answer.

Prerequisites: the Android 16 emulator as emulator-5554 with GrabDrop installed (shipped or debug
build), `gradlew :vpntest:assembleDebug :cli:installDist`. The test VPN is uninstalled at the end.
Exit code 0 means every check passed.
"""
import os
import pathlib
import re
import shutil
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
os.environ["ANDROID_SERIAL"] = "emulator-5554"
import e2e_emulator as e2e  # noqa: E402

PKG = "app.grabdrop"
VPN_PKG = "app.grabdrop.vpntest"
VPN_APK = e2e.ROOT / "vpntest" / "build" / "outputs" / "apk" / "debug" / "vpntest-debug.apk"
PORT = 48230
COMPUTER = "10.0.2.2"
OUT = pathlib.Path(__file__).resolve().parent / "out-vpn"
adb, check, results = e2e.adb, e2e.check, e2e.results


def note(text):
    print(f"      {text}", flush=True)


def wait_until(condition, timeout, every=0.5):
    end = time.time() + timeout
    while time.time() < end:
        r = condition()
        if r:
            return r
        time.sleep(every)
    return None


def pid():
    return adb("shell", "pidof", PKG, check_rc=False).strip()


def vpn_listed():
    out = adb("shell", "dumpsys", "connectivity", check_rc=False)
    return any("ni{VPN" in l and "CONNECTED" in l for l in out.splitlines() if "NetworkAgentInfo{" in l)


def vpn(mode):
    """'bypass', 'strict' or 'stop'; True once Android lists the VPN (or no longer does, for 'stop')."""
    extra = {"bypass": ["--ez", "bypass", "true"], "strict": ["--ez", "bypass", "false"], "stop": ["--ez", "stop", "true"]}[mode]
    adb("shell", "am", "start", "-n", f"{VPN_PKG}/.MainActivity", *extra, check_rc=False)
    return wait_until(lambda: vpn_listed() == (mode != "stop"), 30)


def vpn_packets():
    """The test VPN's log lines since the last clear: (protocol, destination, port)."""
    out = adb("logcat", "-d", "-s", "GrabDropTestVpn:I", check_rc=False)
    return [(int(m.group(1)), m.group(2), int(m.group(3))) for m in re.finditer(r"packet protocol=(\d+) to=([\d.]+) port=(-?\d+)", out)]


def grabdrop_packets(packets):
    """Packets only GrabDrop sends: a connection to the companion's port, or a beacon."""
    return [p for p in packets if (p[0] == 6 and p[2] == PORT) or (p[0] == 17 and p[2] == 47361) or p[1] in ("239.255.42.99", "255.255.255.255")]


def ping_control(label):
    adb("logcat", "-c", check_rc=False)
    answered = "rc=0" in adb("shell", f"ping -c 1 -W 2 {COMPUTER} >/dev/null 2>&1; echo rc=$?", check_rc=False)
    captured = any(p[0] == 1 and p[1] == COMPUTER for p in vpn_packets())
    check(f"control ({label}): a ping from the shell to this computer goes into the VPN and gets no answer", captured and not answered,
          f"in the VPN's log: {'yes' if captured else 'no'}; answered: {'yes' if answered else 'no'}")


def stage_and_grab(ui, phrase):
    adb("shell", "am", "start", "-a", "android.intent.action.SEND", "-t", "text/plain", "--es", "android.intent.extra.TEXT", f"'{phrase}'",
        "-n", f"{PKG}/.ui.MainActivity")
    staged = ui.wait(30, contains=phrase)
    if staged:
        ui.tap_text("Grab")
    return staged


def arrived(cli, phrase, timeout):
    return cli.wait(lambda e: e.get("event") == "item" and e.get("text") == phrase, timeout)


def main():
    if OUT.exists():
        shutil.rmtree(OUT)
    (OUT / "received").mkdir(parents=True)
    e2e.OUT = OUT
    ui = e2e.Ui()
    check("the test VPN installs", "Success" in adb("install", "-r", "-t", str(VPN_APK), check_rc=False, timeout=300))
    adb("shell", "appops", "set", VPN_PKG, "ACTIVATE_VPN", "allow", check_rc=False)  # the consent a person would give
    adb("shell", "am", "force-stop", PKG)
    adb("shell", "pm", "clear", PKG)
    for p in ("CAMERA", "POST_NOTIFICATIONS", "NEARBY_WIFI_DEVICES"):
        adb("shell", "pm", "grant", PKG, f"android.permission.{p}", check_rc=False)
    build = "debug" if "DEBUGGABLE" in adb("shell", "dumpsys", "package", PKG, check_rc=False) else "shipped (release)"
    note(f"emulator Android {adb('shell', 'getprop', 'ro.build.version.release').strip()}; GrabDrop {build} build")
    cli = e2e.Cli(["serve", "--port", str(PORT), "--name", "Desk", "--dir", str(OUT / "received"), "--state", str(OUT / "cli-state"),
                   "--auto-pair", "--auto-claim-ms", "400", "--no-beacons"])
    try:
        cli.wait(lambda e: e.get("event") == "ready", 60)
        adb("shell", "am", "start", "-n", f"{PKG}/.ui.MainActivity")
        check("GrabDrop opens", ui.wait(60, text="Pick something to grab"))
        e2e.add_by_address(ui, PORT)
        ui.wait(30, text="Desk")
        ui.tap_text("Desk")
        ui.tap_text("Pair")
        ui.wait(30, text="They match")
        ui.tap_text("They match")
        check("paired with the companion (no VPN yet)", ui.wait(30, text="Paired"))
        first = pid()

        # ------------------------------------------------------------------ 1. a VPN that lets apps go around it
        check("setup: a VPN that lets apps go around it is up, and Android lists it", vpn("bypass"))
        ping_control("that VPN")
        adb("logcat", "-c", check_rc=False)
        phrase = "Grabbed with a VPN up that lets apps go around it"
        check("an item is staged and grabbed", stage_and_grab(ui, phrase))
        got = arrived(cli, phrase, 30)
        check("the grab reaches the companion, over the Wi-Fi", got)
        time.sleep(6)  # beacons go out every 2 s: any going into the VPN would show by now
        mine = grabdrop_packets(vpn_packets())
        check("none of GrabDrop's traffic entered the VPN (no connection to the companion, no beacon)", not mine,
              f"{len(vpn_packets())} packets from other apps and the system went into it" if not mine else f"{len(mine)} of GrabDrop's: {mine[:4]}")
        check("with the VPN up, the app still counts the Wi-Fi as the local network (no advice)",
              not any(ui.find(contains=a) for a in ("Join the same Wi-Fi as the other phone", "Turn on Wi-Fi. No network is needed",
                                                     "No Wi-Fi network: looking for phones nearby directly", "Allow Nearby devices")))
        ui.wait(30, text="Pick something to grab")

        # ------------------------------------------------------------------ 2. a VPN with no way around it
        vpn("stop")
        check("setup: a VPN with no way around it is up, and Android lists it", vpn("strict"))
        ping_control("that VPN")
        adb("logcat", "-c", check_rc=False)
        before = len(cli.events)
        phrase = "Grabbed with a VPN up that allows no way around it"
        check("an item is staged and grabbed", stage_and_grab(ui, phrase))
        time.sleep(15)
        reached = [e.get("event") for e in list(cli.events)[before:] if e.get("event") in ("offer", "item", "transfer_started")]
        check("nothing reaches the companion through that VPN", not reached, ", ".join(reached) or "nothing arrived")
        mine = grabdrop_packets(vpn_packets())
        check("and GrabDrop sent nothing into the VPN: it does not use a socket it cannot tie to the Wi-Fi", not mine,
              f"{len(vpn_packets())} packets from other apps and the system went into it" if not mine else f"{len(mine)} of GrabDrop's: {mine[:4]}")
        check("the app keeps running", pid() == first, f"pid {first} -> {pid()}")

        # ------------------------------------------------------------------ 3. the VPN gone again
        check("the VPN is taken down, and Android no longer lists it", vpn("stop"))
        time.sleep(3)
        ui.wait(40, text="Pick something to grab")  # the earlier grab runs out after 20 s
        phrase = "Grabbed after the VPN went away"
        check("a fresh item is staged and grabbed", stage_and_grab(ui, phrase))
        check("it reaches the companion", arrived(cli, phrase, 30))
        check("the app ran throughout without restarting", pid() == first, f"pid {first} -> {pid()}")
    finally:
        vpn("stop")
        adb("uninstall", VPN_PKG, check_rc=False)
        note(f"put back: test VPN {'still listed' if vpn_listed() else 'gone'}, "
             f"{'still installed' if VPN_PKG in adb('shell', 'pm', 'list', 'packages', VPN_PKG, check_rc=False) else 'uninstalled'}")
        cli.stop()
    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(main())
