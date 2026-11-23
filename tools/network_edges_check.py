#!/usr/bin/env python3
"""
Network edge cases on an emulator, against the desktop companion. On an emulator, mobile data reaches
this computer too (a real carrier never reaches a home network), so anything the app sends over mobile
data shows up here.

1. Wi-Fi off, mobile data on: the app says to join the same Wi-Fi or use a hotspot, and nothing goes
   out over mobile data: a grab is not offered until the Wi-Fi is back, and then it arrives without a
   second grab. On the network it says nothing (the control).
2. Wi-Fi and data both off: the same advice, the app keeps running, and a grab made then arrives once
   the network is back (offers keep retrying, the Nov 11 fix).
3. Back on the network: the advice goes away and a fresh grab arrives too. (The companion was added by
   its address, so the app lists it as reachable throughout: it cannot hear beacons from an address it
   was given. A fresh grab is what proves the way back works.)
4. A Wi-Fi without internet while mobile data is the default network, as on a phone joined to a hotspot
   that has no internet: with root, the firewall keeps mobile data from reaching this computer and the
   Wi-Fi from reaching the internet, so Android makes mobile data the default network. A grab must still
   arrive, over the Wi-Fi. Controls: mobile data really is the default network, and this computer
   answers over the Wi-Fi but not over mobile data.

Prerequisites: an emulator running as emulator-5554 (a userdebug image, for root) with the debug build
installed, the companion built (`gradlew :cli:installDist`). Wi-Fi, data, the firewall and adb's root
mode are put back at the end. Exit code 0 = all passed.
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
PORT = 48220
ADVICE = "Join the same Wi-Fi as the other phone"  # the start of the banner's sentence (no Wi-Fi Direct)
# With Wi-Fi Direct (Android 13+) the banner says what the phone-to-phone link needs instead.
ADVICES = (ADVICE, "Turn on Wi-Fi. No network is needed", "No Wi-Fi network: looking for phones nearby directly", "Allow Nearby devices")
OUT = pathlib.Path(__file__).resolve().parent / "out-network-edges"
COMPUTER = "10.0.2.2"  # this computer, as the emulator sees it
# (tool, rule): mobile data (eth0 on this emulator) cannot reach this computer; the Wi-Fi cannot reach the
# internet (Android's check that a network has internet is an HTTP and an HTTPS request).
RULES = [("iptables", f"OUTPUT -o eth0 -d {COMPUTER} -j DROP")] + [
    (tool, f"OUTPUT -o wlan0 -p tcp --dport {port} -j DROP") for tool in ("iptables", "ip6tables") for port in (80, 443)]
adb, check, results = e2e.adb, e2e.check, e2e.results


def wait_advice(ui, timeout):
    """True once the banner shows any of the no-network advice (see ADVICES)."""
    end = time.time() + timeout
    while time.time() < end:
        if any(a in (n.get("text") or "") for a in ADVICES for n in ui.nodes()):
            return True
        time.sleep(1)
    return False


def note(text):
    print(f"      {text}", flush=True)


def pid():
    return adb("shell", "pidof", PKG, check_rc=False).strip()


def svc(what, on):
    adb("shell", "svc", what, "enable" if on else "disable", check_rc=False)


def wait_until(condition, timeout, every=0.5):
    end = time.time() + timeout
    while time.time() < end:
        r = condition()
        if r:
            return r
        time.sleep(every)
    return None


def networks():
    """{kind: validated} for the networks the system has up, and the default network's kind."""
    out = adb("shell", "dumpsys", "connectivity", check_rc=False)
    m = re.search(r"Active default network: (\d+)", out)
    kinds, default = {}, None
    for line in out.splitlines():
        n = re.match(r"\s*NetworkAgentInfo\{network\{(\d+)\}.*?ni\{(\w+)", line)
        if n:
            kinds[n.group(2)] = "IS_VALIDATED" in line
            if m and n.group(1) == m.group(1):
                default = n.group(2)
    return kinds, default


def ping(interface=None):
    via = f"-I {interface} " if interface else ""
    return "rc=0" in adb("shell", f"ping {via}-c 1 -W 2 {COMPUTER} >/dev/null 2>&1; echo rc=$?", check_rc=False)


def firewall(on):
    for tool, rule in RULES:
        if on:
            adb("shell", f"{tool} -C {rule} 2>/dev/null || {tool} -I {rule}", check_rc=False)
        else:
            adb("shell", f"while {tool} -C {rule} 2>/dev/null; do {tool} -D {rule}; done", check_rc=False)


def firewall_rules_left():
    return [rule for tool, rule in RULES if "rc=0" in adb("shell", f"{tool} -C {rule} 2>/dev/null; echo rc=$?", check_rc=False)]


def root(on):
    adb("root" if on else "unroot", check_rc=False)
    time.sleep(2)
    adb("wait-for-device", check_rc=False)
    wait_until(lambda: adb("shell", "id", check_rc=False).strip(), 30)


def wifi_reconnect():
    """Off and on again, so Android checks the Wi-Fi's internet afresh; returns once Wi-Fi is up."""
    svc("wifi", False)
    wait_until(lambda: "WIFI" not in networks()[0], 30)
    svc("wifi", True)
    return wait_until(lambda: "WIFI" in networks()[0], 60)


def app_uid():
    for line in adb("shell", "pm", "list", "packages", "-U", PKG, check_rc=False).splitlines():
        m = re.fullmatch(rf"package:{re.escape(PKG)} uid:(\d+)(,\d+)*", line.strip())
        if m:
            return m.group(1)
    return None


def traffic(uid):
    """GrabDrop's bytes so far as Android counts them per kind of network (as phone_check.py reads them):
    beacons, answers and connections alike. None if the counts cannot be read."""
    adb("shell", "dumpsys", "netstats", "--poll", check_rc=False)
    out = adb("shell", "dumpsys", "netstats", "detail", check_rc=False, timeout=120)
    if "UID stats:" not in out:
        return None
    totals, kind = {"Wi-Fi": 0, "mobile data": 0, "other": 0}, None
    for line in out.split("UID stats:", 1)[1].split("UID tag stats:", 1)[0].splitlines():
        m = re.search(r"ident=\[\{.*\] uid=(-?\d+) set=", line)
        if m:
            # Some versions name the transport (0 cellular, 1 Wi-Fi; their Wi-Fi may say type=-1), others
            # only the type (0 mobile, 1 Wi-Fi), as this emulator does.
            transport = re.search(r"transports=\{(\d+)", line) or re.search(r"\btype=(\d+)", line)
            kind = None if m.group(1) != uid else {"1": "Wi-Fi", "0": "mobile data"}.get(transport and transport.group(1), "other")
            continue
        b = re.search(r"\brb=(\d+) rp=\d+ tb=(\d+)", line)
        if b and kind:
            totals[kind] += int(b.group(1)) + int(b.group(2))
    return totals


def advice_shown(ui):
    """True or False from a reading of the app's own screen; None when the reading proves nothing."""
    nodes = ui.nodes()
    ui.dismiss_system_dialog(nodes)
    if not nodes or not any(n.get("package") == PKG for n in nodes):
        return None
    return any(a in (n.get("text") or "") for a in ADVICES for n in nodes)


def advice_gone(ui, timeout):
    """e2e.wait_gone matches whole texts; the banner's sentence is longer than ADVICE, so this matches parts."""
    return wait_until(lambda: advice_shown(ui) is False, timeout)


def stage_text(ui, phrase):
    adb("shell", "am", "start", "-a", "android.intent.action.SEND", "-t", "text/plain", "--es", "android.intent.extra.TEXT", f"'{phrase}'",
        "-n", f"{PKG}/.ui.MainActivity")
    return ui.wait(30, contains=phrase)


def arrived(cli, phrase, timeout):
    return cli.wait(lambda e: e.get("event") == "item" and e.get("text") == phrase, timeout)


def main():
    if OUT.exists():
        shutil.rmtree(OUT)
    (OUT / "received").mkdir(parents=True)
    e2e.OUT = OUT
    ui = e2e.Ui()
    root(False)
    svc("wifi", True)
    svc("data", True)
    adb("shell", "am", "force-stop", PKG)
    adb("shell", "pm", "clear", PKG)
    for p in ("CAMERA", "POST_NOTIFICATIONS", "NEARBY_WIFI_DEVICES"):
        adb("shell", "pm", "grant", PKG, f"android.permission.{p}", check_rc=False)
    kinds, default = networks()
    note(f"emulator Android {adb('shell', 'getprop', 'ro.build.version.release').strip()}; networks {kinds}, default {default}")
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
        check("paired with the companion", ui.wait(30, text="Paired"))
        first = pid()
        uid = app_uid()
        run_start = traffic(uid) if uid else None
        time.sleep(3)
        check("on the network, no advice is shown (the control)", advice_shown(ui) is False)

        # -------------------------------------------------------------- 1. Wi-Fi off, mobile data on
        svc("wifi", False)
        gone = wait_until(lambda: "WIFI" not in networks()[0], 30)
        kinds, default = networks()
        check("setup: the Wi-Fi is off and mobile data is the default network", gone and default == "MOBILE", f"networks {kinds}, default {default}")
        counted_before = traffic(uid) if uid else None
        check("on mobile data only, the app says to join the same Wi-Fi or use a hotspot", wait_advice(ui, 30))
        phrase = "Grabbed on mobile data only"
        check("an item is staged", stage_text(ui, phrase))
        before = len(cli.events)
        ui.tap_text("Grab")
        grabbed_at = time.time()
        check("it is held", ui.wait(15, contains="Holding"))
        time.sleep(3)  # the build before the fix had sent it over mobile data within a second
        leaked = [e.get("event") for e in list(cli.events)[before:] if e.get("event") in ("offer", "item", "transfer_started")]
        check("nothing goes out over mobile data: the companion is not offered it", not leaked, ", ".join(leaked) or "nothing arrived")
        svc("wifi", True)
        back_at = time.time()
        got = arrived(cli, phrase, 30)
        check("the held item arrives once the Wi-Fi is back, with no second grab", got,
              f"{time.time() - back_at:.1f} s after the Wi-Fi was switched on, {time.time() - grabbed_at:.1f} s after the grab" if got else "not within 30 s")
        # Read after the item arrived, so the readings cost the grab none of its 20 seconds: mobile data stays
        # up behind the Wi-Fi, and GrabDrop must not touch it then either.
        counted_after = traffic(uid) if counted_before else None
        if counted_after:
            used = counted_after["mobile data"] - counted_before["mobile data"]
            grew = counted_after["Wi-Fi"] - counted_before["Wi-Fi"]
            other = counted_after["other"] - counted_before["other"]
            check("Android's own count: GrabDrop sent and received nothing over mobile data, beacons included, from the Wi-Fi going off until the item arrived",
                  used == 0, f"{used} bytes over mobile data" + (f", {other} on networks of no known kind" if other else ""))
            check("control: the same count saw GrabDrop's traffic over the Wi-Fi", grew > 0, f"{grew:,} bytes over the Wi-Fi")
        else:
            note(f"(Android's per-app traffic counts could not be read: uid {uid})")
        check("back on the Wi-Fi, the advice goes away", advice_gone(ui, 45))
        ui.wait(30, text="Pick something to grab")

        # -------------------------------------------------------------- 2. no network at all
        svc("wifi", False)
        svc("data", False)
        off_at = time.time()
        check("with Wi-Fi and data off, the app says to join the same Wi-Fi or use a hotspot", wait_advice(ui, 45),
              f"shown {time.time() - off_at:.1f} s after both went off")
        check("and keeps running", pid() == first, f"pid {first} -> {pid()}")
        phrase = "Grabbed while off the network"
        check("an item is staged offline", stage_text(ui, phrase))
        before = len(cli.events)
        ui.tap_text("Grab")
        grabbed_at = time.time()
        check("it is held although no other device can be reached", ui.wait(15, contains="Holding"))
        time.sleep(4)
        events = [e.get("event") for e in list(cli.events)[before:]]
        check("while the phone is off the network, nothing is offered and nothing arrives", not any(e in ("offer", "item") for e in events), ", ".join(events) or "nothing")
        svc("wifi", True)
        svc("data", True)
        back_at = time.time()
        got = arrived(cli, phrase, 30)
        check("the held item reaches the companion once the network is back, with no second grab", got,
              f"{time.time() - back_at:.1f} s after both were switched on, {time.time() - grabbed_at:.1f} s after the grab" if got else "not within 30 s")

        # -------------------------------------------------------------- 3. back to normal
        check("back on the network, the advice goes away", advice_gone(ui, 45))
        ui.wait(30, text="Pick something to grab")
        phrase = "Grabbed after the Wi-Fi came back"
        check("a fresh item is staged", stage_text(ui, phrase))
        ui.tap_text("Grab")
        check("a fresh grab reaches the companion too", arrived(cli, phrase, 30))
        ui.wait(30, text="Pick something to grab")

        # -------------------------------------------------------------- 4. a Wi-Fi without internet, mobile data the default
        root(True)
        firewall(True)
        wifi_reconnect()
        wait_until(lambda: networks()[1] == "MOBILE" and networks()[0].get("WIFI") is False, 90, every=2)
        kinds, default = networks()
        check("setup: the Wi-Fi is up without internet and mobile data is the default network",
              default == "MOBILE" and kinds.get("WIFI") is False, f"networks {kinds} (True = has internet), default {default}")
        reach_wifi, reach_default = ping("wlan0"), ping()
        check("control: this computer answers over the Wi-Fi but not over mobile data (what the default network uses)",
              reach_wifi and not reach_default, f"over the Wi-Fi: {'answers' if reach_wifi else 'silent'}; by the default network: {'answers' if reach_default else 'silent'}")
        check("the app still lists the Wi-Fi as a local network (no advice)", advice_gone(ui, 30))
        phrase = "Grabbed on a Wi-Fi without internet"
        check("an item is staged", stage_text(ui, phrase))
        ui.tap_text("Grab")
        got = arrived(cli, phrase, 20)
        check("the grab reaches the companion over the Wi-Fi although mobile data is the default network", got, "" if got else "not within 20 s")
        check("the app ran throughout without restarting", pid() == first, f"pid {first} -> {pid()}")
        run_end = traffic(uid) if run_start else None
        if run_end:
            used, grew = run_end["mobile data"] - run_start["mobile data"], run_end["Wi-Fi"] - run_start["Wi-Fi"]
            check("Android's own count over the whole run, mobile data kept up behind the Wi-Fi throughout: GrabDrop never used mobile data",
                  used == 0 and grew > 0, f"{used} bytes over mobile data, {grew:,} over the Wi-Fi (the control: more than 0)")
    finally:
        firewall(False)
        left = firewall_rules_left()
        svc("wifi", True)
        svc("data", True)
        wifi_reconnect()
        wait_until(lambda: networks()[1] == "WIFI" and networks()[0].get("WIFI"), 90, every=2)
        root(False)
        kinds, default = networks()
        note(f"put back: firewall rules left {left or 'none'}; networks {kinds}, default {default}; adb {'root' if 'uid=0' in adb('shell', 'id', check_rc=False) else 'not root'}")
        cli.stop()
    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(main())
