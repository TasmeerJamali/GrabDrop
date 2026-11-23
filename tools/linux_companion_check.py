#!/usr/bin/env python3
"""
The desktop companion on Linux, and a computer on two networks at once, with Docker Desktop.

1. Linux. The shipped companion (dist/grabdrop-cli) runs in a Linux container (eclipse-temurin:17-jre).
   This computer pairs with it and sends all 84 fixtures, which it catches byte for byte; then the Linux
   companion pairs with one on this computer and sends all 84 back.
2. Two networks. While Docker runs, this computer is on its Wi-Fi and on Docker's WSL network at once.
   A listener on the WSL side must hear the companion's beacon (sent to every network's own broadcast
   address), while a beacon sent only to 255.255.255.255, as the companion did before, leaves on one
   network only (the one with the best route, here the Wi-Fi).

Prerequisites: Docker Desktop running, `gradlew :core:dumpFixtures`, dist/ packaged, a JDK 17 (javac).
Exit code 0 means every check passed. Containers are removed afterwards; the image is left to the caller.
"""
import hashlib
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
DOCKER = os.path.expandvars(r"%LOCALAPPDATA%\Programs\DockerDesktop\resources\bin\docker.exe") if os.name == "nt" else "docker"
os.environ.setdefault("JAVA_HOME", str(pathlib.Path.home() / "Desktop" / "FitBook" / "work" / "android-tools" / "jdk-17.0.20.1+1"))
JAVAC = str(pathlib.Path(os.environ["JAVA_HOME"]) / "bin" / ("javac.exe" if os.name == "nt" else "javac"))
CLI_DIR = ROOT / "dist" / "grabdrop-cli"
CLI = str(CLI_DIR / "bin" / ("grabdrop.bat" if os.name == "nt" else "grabdrop"))
FIXTURES = ROOT / "core" / "build" / "fixtures"
WORK = ROOT / "tools" / "out-linux-check"
IMAGE = "eclipse-temurin:17-jre"
results = []


def check(name, ok, detail=""):
    results.append(bool(ok))
    print(("PASS  " if ok else "FAIL  ") + name + (f"  ({detail})" if detail else ""), flush=True)
    return ok


def note(text):
    print(f"      {text}", flush=True)


def docker(*args, timeout=600, check_rc=True):
    r = subprocess.run([DOCKER, *args], capture_output=True, timeout=timeout)
    out = (r.stdout + r.stderr).decode("utf-8", "replace")
    if check_rc and r.returncode != 0:
        raise RuntimeError(f"docker {' '.join(args)} failed: {out[-400:]}")
    return out


def mount(path):
    return str(path).replace("\\", "/")


def sha(path):
    return hashlib.sha256(pathlib.Path(path).read_bytes()).hexdigest()


def wait_for(predicate, timeout):
    end = time.time() + timeout
    while time.time() < end:
        if predicate():
            return True
        time.sleep(0.5)
    return False


def stop(proc):
    if proc.poll() is not None:
        return
    if os.name == "nt":
        subprocess.run(["taskkill", "/T", "/F", "/PID", str(proc.pid)], capture_output=True)
    else:
        proc.terminate()


def beacon(name, port=47362):
    raw = name.encode()
    return b"GDB1" + bytes([0]) + port.to_bytes(2, "big") + bytes.fromhex("fedcba9876543210") + bytes([len(raw)]) + raw


manifest = json.loads((FIXTURES / "manifest.json").read_text("utf-8"))
expected = {m["expectedName"]: m["sha256"] for m in manifest}
if WORK.exists():
    shutil.rmtree(WORK)
WORK.mkdir(parents=True)
shutil.copytree(FIXTURES, WORK / "fixtures")  # as the end-to-end test sends them: every file, folders kept
(WORK / "fixtures" / "manifest.json").unlink()
for name in ("gd-linux", "gd-listen"):
    docker("rm", "-f", name, check_rc=False)

serve_win = None
try:
    print(f"      docker: {docker('info', '--format', '{{.ServerVersion}} on {{.OperatingSystem}}').strip()}", flush=True)
    docker("pull", IMAGE, timeout=1200)
    check(f"the Linux image is here ({IMAGE})", IMAGE.split(":")[0] in docker("image", "ls", IMAGE))

    # ------------------------------------------------------------------ 1. the companion on Linux
    docker("run", "-d", "--name", "gd-linux", "-p", "48700:48700",
           "-v", f"{mount(CLI_DIR)}:/opt/grabdrop:ro", "-v", f"{mount(WORK / 'fixtures')}:/opt/fixtures:ro",
           IMAGE, "sh", "/opt/grabdrop/bin/grabdrop", "serve", "--port", "48700", "--name", "LinuxDesk",
           "--auto-pair", "--auto-claim-ms", "400", "--no-beacons", "--dir", "/tmp/in", "--state", "/tmp/state")
    started = wait_for(lambda: '"event":"ready"' in docker("logs", "gd-linux", check_rc=False), 90)
    check("the companion starts on Linux", started, docker("exec", "gd-linux", "sh", "-c", "uname -sr; java -version 2>&1 | head -1", check_rc=False).replace("\n", " ").strip())
    os_line = docker("exec", "gd-linux", "sh", "-c", ". /etc/os-release; echo $PRETTY_NAME", check_rc=False).strip()
    note(f"(container: {os_line})")

    pair = subprocess.run([CLI, "pair", "--to", "127.0.0.1:48700", "--name", "WinDesk", "--yes", "--state", str(WORK / "win-state")],
                          capture_output=True, timeout=120)
    check("this computer pairs with the Linux companion", pair.returncode == 0, f"exit {pair.returncode}")
    send = subprocess.run([CLI, "send", "--to", "127.0.0.1:48700", "--name", "WinDesk", "--state", str(WORK / "win-state"), str(WORK / "fixtures")],
                          capture_output=True, timeout=900)
    check("all 84 are sent to the Linux companion", send.returncode == 0, f"exit {send.returncode}")
    listing = docker("exec", "gd-linux", "sh", "-c", "cd /tmp/in && sha256sum -- *", check_rc=False)
    got = {}
    for line in listing.splitlines():
        if len(line) > 66 and line[64:66] == "  ":
            got[line[66:]] = line[:64]
    bad = [n for n, h in expected.items() if got.get(n) != h]
    check("every format arrives on Linux byte for byte", not bad, f"{len(expected) - len(bad)} of {len(expected)} match" + (f"; not matching: {', '.join(bad[:6])}" if bad else ""))

    serve_win = subprocess.Popen([CLI, "serve", "--port", "48701", "--name", "WinServe", "--auto-pair", "--auto-claim-ms", "400", "--no-beacons",
                                  "--dir", str(WORK / "win-in"), "--state", str(WORK / "win-serve-state")],
                                 stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    events = []
    threading.Thread(target=lambda: [events.append(l) for l in serve_win.stdout], daemon=True).start()
    wait_for(lambda: any(b'"ready"' in e for e in events), 60)
    lpair = subprocess.run([DOCKER, "exec", "gd-linux", "sh", "/opt/grabdrop/bin/grabdrop", "pair", "--to", "host.docker.internal:48701", "--name", "LinuxDesk",
                            "--yes", "--state", "/tmp/s2"], capture_output=True, timeout=120)
    check("the Linux companion pairs with this computer", lpair.returncode == 0 and wait_for(lambda: any(b'"pairing_finished"' in e and b'"success":true' in e for e in events), 10),
          f"exit {lpair.returncode}")
    r = subprocess.run([DOCKER, "exec", "gd-linux", "sh", "/opt/grabdrop/bin/grabdrop", "send", "--to", "host.docker.internal:48701", "--name", "LinuxDesk",
                        "--state", "/tmp/s2", "/opt/fixtures"], capture_output=True, timeout=900)
    check("all 84 are sent from Linux", r.returncode == 0, f"exit {r.returncode}")
    received = {p.name: p for p in (WORK / "win-in").iterdir() if p.is_file()} if (WORK / "win-in").is_dir() else {}
    bad = [n for n, h in expected.items() if n not in received or sha(received[n]) != h]
    check("every format from Linux arrives here byte for byte", not bad, f"{len(expected) - len(bad)} of {len(expected)} match" + (f"; not matching: {', '.join(bad[:6])}" if bad else ""))
    stop(serve_win)

    # ------------------------------------------------------------------ 2. two networks at once
    nets = subprocess.run(["powershell", "-NoProfile", "-Command",
                           "Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' } | "
                           "ForEach-Object { $_.InterfaceAlias + '=' + $_.IPAddress + '/' + $_.PrefixLength }"],
                          capture_output=True, text=True, timeout=60).stdout.split() if os.name == "nt" else []
    note(f"(this computer's networks: {', '.join(nets)})")
    # The listener must sit on the WSL network itself. Containers do not (Docker Desktop gives them its own
    # 192.168.65.x network, even with --network host); Docker's own WSL distribution does, and has BusyBox
    # nc. nc answers only the first sender it hears, so each phase gets a fresh listener.
    addr = subprocess.run(["wsl.exe", "-d", "docker-desktop", "-e", "sh", "-c", "ip -4 addr show eth0"], capture_output=True, timeout=60).stdout.decode("utf-8", "replace")
    wsl_ip = next((w.split("/")[0] for line in addr.splitlines() for w in line.split()[1:2] if line.strip().startswith("inet ")), None)
    note(f"(the listener: Docker's WSL distribution at {wsl_ip})")

    def heard_on_wsl(send, seconds=8):
        p = subprocess.Popen(["wsl.exe", "-d", "docker-desktop", "-e", "sh", "-c", f"timeout {seconds} nc -u -l -p 47361"],
                             stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        time.sleep(2)
        send()
        return p.communicate(timeout=seconds + 30)[0]

    def udp(to, name, times=5):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        for _ in range(times):
            s.sendto(beacon(name), (to, 47361))
            time.sleep(0.8)
        s.close()

    def companion_beacons():
        both = subprocess.Popen([CLI, "serve", "--port", "48702", "--name", "BeaconBoth", "--dir", str(WORK / "both-in"), "--state", str(WORK / "both-state")],
                                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        time.sleep(5)
        stop(both)

    control = heard_on_wsl(lambda: udp(wsl_ip, "Control")) if wsl_ip else b""
    check("control: a packet addressed to the WSL side is heard there (the listener works)", b"Control" in control, f"{len(control)} bytes")
    old = heard_on_wsl(lambda: udp("255.255.255.255", "OldStyle"))
    check("a beacon sent only to 255.255.255.255, as the companion did before, does not reach the WSL network", b"OldStyle" not in old,
          "heard" if b"OldStyle" in old else "not heard: it leaves on the Wi-Fi only")
    new = heard_on_wsl(companion_beacons, seconds=10)
    check("the companion's beacon reaches the WSL network too", b"BeaconBoth" in new, "heard" if b"BeaconBoth" in new else "not heard")
finally:
    if serve_win:
        stop(serve_win)
    for name in ("gd-linux", "gd-listen"):
        docker("rm", "-f", name, check_rc=False)

print(f"\n{sum(results)}/{len(results)} checks passed")
sys.exit(0 if all(results) else 1)
