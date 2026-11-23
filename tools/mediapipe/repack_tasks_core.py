#!/usr/bin/env python3
"""
Builds the telemetry-free MediaPipe tasks-core that GrabDrop ships.

Stock com.google.mediapipe:tasks-core:1.2.0 creates a usage-statistics logger every time a vision
task starts (TaskRunner -> TasksStatsLoggerFactory -> TasksStatsProtoLogger -> RemoteLoggingClient
-> Google DataTransport), with no supported way to turn it off. This script removes exactly those
three classes from the official AAR. GrabDrop then supplies its own TasksStatsLoggerFactory (same
public signature) that returns MediaPipe's existing TasksStatsDummyLogger, so nothing references the
DataTransport libraries and they are dropped from the dependency graph entirely.

Everything else (native libraries, resources, the NOTICE file, every other class) is copied
byte-for-byte. The output is deterministic: running the script twice gives identical files.

Usage: python repack_tasks_core.py <official tasks-core-1.2.0.aar> <maven repo dir>
"""
import hashlib
import io
import pathlib
import sys
import zipfile

EXPECTED_SHA256 = "73df011ea2caa14b07c22313654e0a6ecd39ec4d110e36c043dd6e5b5178a131"
REMOVED = {
    "com/google/mediapipe/tasks/core/logging/TasksStatsLoggerFactory.class",
    "com/google/mediapipe/tasks/core/logging/TasksStatsProtoLogger.class",
    "com/google/mediapipe/tasks/core/logging/RemoteLoggingClient.class",
}
GROUP = "app.grabdrop.thirdparty"
ARTIFACT = "mediapipe-tasks-core"
VERSION = "1.2.0-nostats1"

POM = f"""<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
    xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <groupId>{GROUP}</groupId>
  <artifactId>{ARTIFACT}</artifactId>
  <version>{VERSION}</version>
  <packaging>aar</packaging>
  <description>com.google.mediapipe:tasks-core:1.2.0 with the usage-statistics logger removed. See third_party/README.md.</description>
  <licenses>
    <license>
      <name>The Apache Software License, Version 2.0</name>
      <url>http://www.apache.org/licenses/LICENSE-2.0.txt</url>
    </license>
  </licenses>
  <dependencies>
    <dependency><groupId>com.google.flogger</groupId><artifactId>flogger</artifactId><version>0.6</version><scope>compile</scope></dependency>
    <dependency><groupId>com.google.flogger</groupId><artifactId>flogger-system-backend</artifactId><version>0.6</version><scope>compile</scope></dependency>
    <dependency><groupId>com.google.guava</groupId><artifactId>guava</artifactId><version>27.0.1-android</version><scope>compile</scope></dependency>
    <dependency><groupId>com.google.protobuf</groupId><artifactId>protobuf-javalite</artifactId><version>4.26.1</version><scope>compile</scope></dependency>
  </dependencies>
</project>
"""


def copy_entry(dst: zipfile.ZipFile, info: zipfile.ZipInfo, payload: bytes) -> None:
    entry = zipfile.ZipInfo(info.filename, date_time=info.date_time)
    entry.compress_type = info.compress_type
    entry.external_attr = info.external_attr
    entry.create_system = info.create_system
    dst.writestr(entry, payload)


def rewrite_classes_jar(jar: bytes) -> bytes:
    src = zipfile.ZipFile(io.BytesIO(jar))
    names = set(src.namelist())
    signatures = [n for n in names if n.upper().startswith("META-INF/") and n.upper().endswith((".SF", ".RSA", ".DSA", ".EC"))]
    if signatures:
        sys.exit(f"refusing: classes.jar is signed ({signatures}); removing classes would break the signature")
    missing = REMOVED - names
    if missing:
        sys.exit(f"refusing: expected classes are missing: {sorted(missing)}")
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w") as dst:
        for info in src.infolist():
            if info.filename not in REMOVED:
                copy_entry(dst, info, src.read(info.filename))
    return out.getvalue()


def main() -> None:
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    source = pathlib.Path(sys.argv[1])
    repo = pathlib.Path(sys.argv[2])
    data = source.read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    if digest != EXPECTED_SHA256:
        sys.exit(f"refusing: {source} has SHA-256 {digest}, expected the audited {EXPECTED_SHA256}")

    src = zipfile.ZipFile(io.BytesIO(data))
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w") as dst:
        for info in src.infolist():
            payload = src.read(info.filename)
            if info.filename == "classes.jar":
                payload = rewrite_classes_jar(payload)
            copy_entry(dst, info, payload)

    target = repo / GROUP.replace(".", "/") / ARTIFACT / VERSION
    target.mkdir(parents=True, exist_ok=True)
    aar = target / f"{ARTIFACT}-{VERSION}.aar"
    pom = target / f"{ARTIFACT}-{VERSION}.pom"
    aar.write_bytes(out.getvalue())
    pom.write_text(POM, encoding="utf-8", newline="\n")
    for f in (aar, pom):
        (f.parent / (f.name + ".sha256")).write_text(hashlib.sha256(f.read_bytes()).hexdigest() + "\n", encoding="ascii", newline="\n")
    print(f"source  {source.name}  sha256 {digest}")
    print(f"wrote   {aar}  sha256 {hashlib.sha256(aar.read_bytes()).hexdigest()}")
    print(f"removed {len(REMOVED)} classes: {', '.join(sorted(n.rsplit('/', 1)[1] for n in REMOVED))}")


if __name__ == "__main__":
    main()
