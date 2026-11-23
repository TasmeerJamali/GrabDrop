#!/usr/bin/env python3
"""
Desktop companion check: `grabdrop serve` asks at the keyboard to confirm a pairing code.
Answering y pairs, answering n refuses, and afterwards Enter catches an offered file. Its beacons
must leave on every network the computer is on, not just the adapter with the best route.
Prerequisite: `gradlew :cli:installDist`. Exit code 0 means every check passed.
"""
import json
import os
import pathlib
import shutil
import socket
import subprocess
import sys
import threading
import time

ROOT = pathlib.Path(__file__).resolve().parent.parent
CLI = str(ROOT / "cli" / "build" / "install" / "grabdrop" / "bin" / ("grabdrop.bat" if os.name == "nt" else "grabdrop"))
WORK = ROOT / "tools" / "out-cli-check"
PORT = "48260"
# The launcher needs Java 17; use the build's JDK unless JAVA_HOME already points somewhere (as the other tools do).
os.environ.setdefault("JAVA_HOME", str(pathlib.Path.home() / "Desktop" / "FitBook" / "work" / "android-tools" / "jdk-17.0.20.1+1"))
if WORK.exists():
    shutil.rmtree(WORK)
WORK.mkdir(parents=True)
results = []


def check(name, ok, detail=""):
    results.append(ok)
    print(("PASS  " if ok else "FAIL  ") + name + (f"  ({detail})" if detail else ""), flush=True)


serve = subprocess.Popen([CLI, "serve", "--port", PORT, "--no-beacons", "--name", "Desk", "--state", str(WORK / "desk"), "--dir", str(WORK / "inbox")],
                         stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
events, prompts = [], []
threading.Thread(target=lambda: [events.append(json.loads(l)) for l in serve.stdout if l.strip().startswith(b"{")], daemon=True).start()
threading.Thread(target=lambda: [prompts.append(l.decode("utf-8", "replace").strip()) for l in serve.stderr], daemon=True).start()


def wait(pred, timeout=30):
    end = time.time() + timeout
    while time.time() < end:
        if pred():
            return True
        time.sleep(0.2)
    return False


def answer(text):
    serve.stdin.write((text + os.linesep).encode())
    serve.stdin.flush()


try:
    check("serve starts", wait(lambda: any(e.get("event") == "ready" for e in events)))
    # A second serve on the same, explicitly chosen port must refuse rather than quietly move.
    twin = subprocess.run([CLI, "serve", "--port", PORT, "--no-beacons", "--state", str(WORK / "twin"), "--dir", str(WORK / "twin-inbox")],
                          capture_output=True, timeout=60)
    check("a second serve refuses a port that is taken", twin.returncode == 1 and b"already in use" in twin.stderr, f"exit {twin.returncode}")
    # Someone pairs; the person at the keyboard says yes.
    phone = subprocess.Popen([CLI, "pair", "--to", f"127.0.0.1:{PORT}", "--name", "Phone", "--yes", "--state", str(WORK / "phone")], stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    check("the keyboard is asked to compare codes", wait(lambda: any("wants to pair" in p for p in prompts)), next((p for p in prompts if "wants to pair" in p), ""))
    answer("y")
    phone.wait(60)
    check("answering y pairs", phone.returncode == 0 and wait(lambda: any(e.get("event") == "pairing_finished" and e.get("success") for e in events)), f"exit {phone.returncode}")

    # A second device; this time the answer is no.
    prompts.clear()
    stranger = subprocess.Popen([CLI, "pair", "--to", f"127.0.0.1:{PORT}", "--name", "Stranger", "--yes", "--state", str(WORK / "stranger")], stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    check("asked again for the second device", wait(lambda: any("wants to pair" in p for p in prompts)))
    answer("n")
    stranger.wait(60)
    check("answering n refuses", stranger.returncode != 0 and wait(lambda: any(e.get("event") == "pairing_finished" and not e.get("success") for e in events)), f"exit {stranger.returncode}")

    # The paired phone sends a file; Enter catches it.
    src = WORK / "hello.txt"
    src.write_text("caught with Enter", encoding="utf-8")
    sender = subprocess.Popen([CLI, "send", "--to", f"127.0.0.1:{PORT}", "--name", "Phone", "--state", str(WORK / "phone"), str(src)], stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    check("the offer arrives", wait(lambda: any(e.get("event") == "offer" for e in events)))
    answer("")
    sender.wait(60)
    got = WORK / "inbox" / "hello.txt"
    check("Enter catches it and the bytes match", sender.returncode == 0 and got.is_file() and got.read_text(encoding="utf-8") == "caught with Enter", f"exit {sender.returncode}")

    # Beacons must leave on every network this computer is on. A broadcast to 255.255.255.255 leaves
    # on one adapter only, the one with the best route metric, which on a computer with Ethernet or a
    # virtual adapter is often not the Wi-Fi the phones are on (found with a real phone, Nov 11). A
    # socket bound to an adapter's own address hears a beacon only if it went out on that adapter.
    addresses = sorted({a[4][0] for a in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET)} - {"127.0.0.1"})
    heard = {a: 0 for a in addresses}
    listeners = []
    for a in addresses:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            s.bind((a, 47361))
        except OSError:
            continue
        s.settimeout(0.5)
        listeners.append((a, s))

    def listen(a, s, until):
        while time.time() < until:
            try:
                data, _ = s.recvfrom(2048)
            except OSError:
                continue
            if data[:4] == b"GDB1" and b"BeaconCheck" in data:
                heard[a] += 1

    beaconing = subprocess.Popen([CLI, "serve", "--port", "48261", "--name", "BeaconCheck", "--state", str(WORK / "beacons"), "--dir", str(WORK / "beacons-inbox")],
                                 stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    replies = []
    try:
        until = time.time() + 9
        threads = [threading.Thread(target=listen, args=(a, s, until), daemon=True) for a, s in listeners]
        for t in threads:
            t.start()
        for t in threads:
            t.join()

        # A phone announcing itself is answered directly, as the app does: a phone that misses the
        # computer's broadcasts still finds it. The fake phone sits on 127.0.0.2, which no broadcast
        # reaches, so whatever arrives there was addressed to it.
        phone = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        phone.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        phone.bind(("127.0.0.2", 47361))
        phone.settimeout(0.3)
        name = b"FakePhone"
        announce = b"GDB1" + bytes([0]) + (47362).to_bytes(2, "big") + bytes.fromhex("0123456789abcdef") + bytes([len(name)]) + name
        for _ in range(2):  # the second, a second later, falls inside the reply cooldown
            phone.sendto(announce, ("127.0.0.1", 47361))
            end = time.time() + 1.0
            while time.time() < end:
                try:
                    data, src = phone.recvfrom(2048)
                except OSError:
                    continue
                if data[:4] == b"GDB1" and b"BeaconCheck" in data:
                    replies.append(src)
        phone.close()
    finally:
        if os.name == "nt":
            subprocess.run(["taskkill", "/T", "/F", "/PID", str(beaconing.pid)], capture_output=True)
        else:
            beaconing.terminate()
        for _, s in listeners:
            s.close()
    try:
        said = beaconing.communicate(timeout=15)[0].decode("utf-8", "replace").splitlines()
    except subprocess.TimeoutExpired:
        said = []
    noted = [json.loads(l) for l in said if l.startswith("{") and '"phone_heard"' in l]
    silent = [a for a, _ in listeners if heard[a] == 0]
    check("beacons leave on every network this computer is on", listeners and not silent,
          ", ".join(f"{a}: {heard[a]}" for a, _ in listeners) + (f"; never heard on {', '.join(silent)}" if silent else ""))
    check("a phone announcing itself is answered directly, once within the cooldown", len(replies) == 1,
          f"{len(replies)} direct replies to two announcements a second apart")
    check("the computer reports each phone it hears, once", [(n.get("name"), n.get("address")) for n in noted] == [("FakePhone", "127.0.0.2")],
          ", ".join(f"{n.get('name')} at {n.get('address')}" for n in noted) or "nothing reported")
finally:
    if os.name == "nt":
        subprocess.run(["taskkill", "/T", "/F", "/PID", str(serve.pid)], capture_output=True)
    else:
        serve.terminate()

print(f"{sum(results)}/{len(results)} checks passed")
sys.exit(0 if all(results) else 1)
