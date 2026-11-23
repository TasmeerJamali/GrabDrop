# Third-party code and data in GrabDrop

Everything listed here is redistributed under its own license. The app shows these notices under
**Settings > About > Open-source licenses** (files in `app/src/main/assets/licenses/`).

## MediaPipe tasks-core, modified (shipped in the app)

`maven/app/grabdrop/thirdparty/mediapipe-tasks-core/1.2.0-nostats1/` is Google's
`com.google.mediapipe:tasks-core:1.2.0` (Apache License 2.0) with its usage statistics removed.

**Why.** Stock MediaPipe Tasks builds a usage-statistics logger every time a vision task starts
(`TaskRunner` > `TasksStatsLoggerFactory` > `TasksStatsProtoLogger` > `RemoteLoggingClient` > Google
DataTransport), with no supported switch to turn it off. MediaPipe's own privacy notice says these
metrics go to Google. GrabDrop promises that nothing leaves the phone, so the logger goes.

**What changed.** Exactly three classes were deleted from the official AAR:

- `com/google/mediapipe/tasks/core/logging/TasksStatsLoggerFactory.class`
- `com/google/mediapipe/tasks/core/logging/TasksStatsProtoLogger.class`
- `com/google/mediapipe/tasks/core/logging/RemoteLoggingClient.class`

GrabDrop then provides its own `TasksStatsLoggerFactory` with the same public signature
(`app/src/main/java/com/google/mediapipe/tasks/core/logging/TasksStatsLoggerFactory.java`, marked as
a modification of MediaPipe). It returns MediaPipe's existing `TasksStatsDummyLogger`, so nothing
references DataTransport and those libraries drop out of the build entirely. Every other file,
including the native libraries and MediaPipe's `META-INF/NOTICE`, is copied byte for byte.

**How to rebuild it.** `tools/mediapipe/repack_tasks_core.py` checks the official AAR's hash,
removes the three classes and writes a deterministic AAR and POM (running it twice gives
identical files):

```bash
python tools/mediapipe/repack_tasks_core.py path/to/tasks-core-1.2.0.aar third_party/maven
```

| File | SHA-256 |
|---|---|
| Official `tasks-core-1.2.0.aar` (input, from the public Maven repositories via the Gradle cache) | `73df011ea2caa14b07c22313654e0a6ecd39ec4d110e36c043dd6e5b5178a131` |
| `mediapipe-tasks-core-1.2.0-nostats1.aar` (output) | `52bcfb1756f393d0972b13dbad53d1219eb5f4917cb6a0116f9170c40abd9860` |

**How it was verified.** The release dependency graph contains no DataTransport or Firebase library
(so nothing of it can be in the APK, whatever R8 renames), the debug APK's code and manifest never
mention `datatransport`, and hand tracking still works: the on-device `HandModelTest` runs the real
model through this library.

## Hand landmark model (shipped in the app)

`app/src/main/assets/hand_landmarker.task`, Google MediaPipe Hand Landmarker, float16 version 1,
Apache License 2.0.
Source: `https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task`
SHA-256: `fbc2a30080c3c557093b5ddfc334698132eb341044ccee322ccf8bcf3607cde1`

## Test data (not shipped in the app)

- `app/src/androidTest/assets/hands/*.jpg`: photos of hands (open hands, fist, thumbs up, victory,
  pointing) and one photo without hands, from MediaPipe's public test assets
  (`https://storage.googleapis.com/mediapipe-assets/<name>`), Apache License 2.0. Used only by the
  instrumented tests.
- `core/src/test/resources/landmarks/*_landmarks.pbtxt`: MediaPipe's ground-truth landmarks for
  the same photos, from the same place and license.
- `core/src/test/resources/landmarks/device_captures.json`: landmarks GrabDrop's own instrumented
  test recorded on the emulator from those photos (derived data).

## Other libraries in the app

AndroidX (Compose, CameraX, Lifecycle and the rest), Kotlin and kotlinx.coroutines and JSpecify are
Apache License 2.0. MediaPipe's notice file lists the licenses of everything compiled into
MediaPipe and of its Java dependencies (Protocol Buffers, Guava, Flogger, Dagger, the Checker
Framework, Animal Sniffer, JSR-305, javax.inject and others).

The desktop companion (`cli/`) additionally uses Bouncy Castle (`bcpkix`, MIT-style Bouncy Castle
License) to create its self-signed certificate.
