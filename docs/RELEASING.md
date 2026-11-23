# Releasing GrabDrop

## Version

`versionCode` and `versionName` live in `app/build.gradle.kts`. Raise `versionCode` for every build
that leaves your machine, or phones refuse to install it over the previous one.

## Build

Requirements: JDK 17 and the Android SDK (platform 37). Point Gradle at the JDK with `JAVA_HOME`.

```bash
./gradlew :app:assembleRelease :cli:distZip
```

- `app/build/outputs/apk/release/app-<abi>-release.apk`: the app, shrunk and optimised by R8, once
  per processor type (`arm64-v8a` for nearly every phone since 2017, `armeabi-v7a` for older 32-bit
  phones, `x86_64` for emulators and Chromebooks), plus `app-universal-release.apk` with all three.
- `cli/build/distributions/grabdrop.zip`: the desktop companion (unzip, then run `bin/grabdrop`).

## Signing

Release builds are signed with the standard Android debug key. That is what makes a plain
"download and install" APK possible without creating or storing any secret, and Android installs
it like any other app. Two consequences:

- Every build from the same machine can update the previous one. A build from a different machine
  (a different debug key) cannot; uninstall first.
- **Google Play needs a real key.** Create an upload key once and keep it out of the repository:

  ```bash
  keytool -genkeypair -v -keystore upload.jks -alias upload -keyalg RSA -keysize 4096 -validity 9125
  ```

  Then add a `release` signing config to `app/build.gradle.kts` that reads the keystore path and
  passwords from environment variables or `~/.gradle/gradle.properties` (never from a committed
  file), build an app bundle with `./gradlew :app:bundleRelease`, and enrol in Play App Signing.

## Check before publishing

1. All tests pass (see [TESTING.md](TESTING.md)), including the end-to-end run against the release
   build (`python tools/e2e_emulator.py --release` with the release APK installed) and the live
   camera check, which installs the APK it is given:
   `python tools/live_camera_check.py --apk app/build/outputs/apk/release/app-universal-release.apk`.
2. The usage-statistics library is not in the build at all. Check the dependency graph, which R8's
   renaming cannot hide (a library missing here cannot be in the APK):

   ```bash
   ./gradlew -q :app:dependencies --configuration releaseRuntimeClasspath | grep -c datatransport
   ```

   prints `0`. In the debug APK, which is not renamed, no `.dex` file mentions `datatransport` either.
3. The signatures verify: `apksigner verify --print-certs <apk>` (from the SDK's `build-tools`).
4. Copy the arm64 and universal APKs to `dist/GrabDrop-<version>-arm64.apk` and
   `dist/GrabDrop-<version>-universal.apk`, unpack the CLI zip to `dist/grabdrop-cli/`, and
   regenerate `dist/SHA256SUMS.txt`.
