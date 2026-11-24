# GrabDrop

Close your hand over one phone to grab a photo, a video, a document or any other file. Open your
hand over another phone to drop it there.

GrabDrop is an Android app that moves anything between phones with a hand gesture, app to app over
your local network: no internet, no Bluetooth, no cables, no accounts, no cloud. Buttons do the same
thing when your hands are full.

| Home | Holding a grab | Catching on the other phone | What arrived |
|---|---|---|---|
| ![Home](docs/screenshots/01-home.png) | ![Holding](docs/screenshots/07-holding.png) | ![Catch](docs/screenshots/08-catch-sheet.png) | ![Received](docs/screenshots/10-received.png) |

## Install

You need two Android phones (Android 8.0 or newer) on the same Wi-Fi network, or one phone's
hotspot. The network does not need internet, because the two apps only ever talk to each other,
and mobile data can stay on: GrabDrop sends nothing over it, and keeps to the Wi-Fi even when
Android routes everything else over mobile data because the Wi-Fi has no internet. (Checked on the
emulator; a real phone's hotspot is untried, see [docs/TESTING.md](docs/TESTING.md).) Hand gestures
need Android 9 or newer; on Android 8.0
and 8.1 the Grab, Catch and Put it back buttons do the same (the hand-tracking library cannot run
there).

1. Copy `dist/GrabDrop-1.4.1-arm64.apk` to each phone and open it. Android asks you to allow
   installing apps from that source once. That file suits almost every phone made since 2017; if a
   phone says the app is not compatible, use `dist/GrabDrop-1.4.1-universal.apk` instead. It installs
   over any earlier GrabDrop and keeps its pairings (same signing key). The earlier builds stay in `dist/`.
   From a computer with USB debugging on: `adb install -r dist/GrabDrop-1.4.1-arm64.apk`
2. Open GrabDrop and allow the camera. The camera only watches for your hand, and nothing it sees
   leaves the phone.

Check the download against `dist/SHA256SUMS.txt` if it came from somewhere you do not control.

## Use it

1. **Pair once.** Open GrabDrop on both phones; each lists the other at the top. Tap the other
   phone, then **Pair**. Both screens show the same six digits; tap **They match** on both.
2. **Pick something.** Photos, Files, Camera or Text, or use **Share > GrabDrop** from any app.
   Several files at once work too.
3. **Grab.** Hold your open hand about a hand's length above the screen, palm down, then close it
   into a fist. The item is now held (orange ring) for 20 seconds.
4. **Drop.** Over the other phone, make a fist and open your hand. That phone catches it and the
   transfer starts. Opening your hand over the first phone instead puts the item back.

| Gesture | Over the phone holding something | Over a phone being offered something |
|---|---|---|
| Open palm, then fist | Grab | |
| Fist, then open palm | Put it back | Catch |

The **Grab**, **Catch** and **Put it back** buttons always work as well.

Files land where the rest of the phone can find them: photos in `Pictures/GrabDrop`, videos in
`Movies/GrabDrop`, audio in `Music/GrabDrop` and everything else in `Download/GrabDrop`. What a file
really contains decides its folder, not its name. Text and links stay in the app, ready to copy.

## New in 1.4.1 (November 24, 2026)

Edge-case hardening across beaming, chimes, hand tracking, background services and local-network discovery:

- The beam paces frames by wall-clock time instead of fixed vsync counts, keeping 20 frames a second
  when a phone's screen switches between 60, 90 and 120 Hz, and retries front-camera binding cleanly on
  handoff.
- The chime listener band-filters out speech and room hum before decoding (14.5 kHz high-pass for quiet
  chimes, 850 Hz–7.5 kHz bandpass for audible chimes); "caught it" preempts queued key chimes on both
  Android and desktop; the catching phone warns softly when media volume is muted or routed to
  headphones/Bluetooth.
- Turning a phone face down beams only when offline on Home with no active or claimed transfer (on Wi-Fi,
  a phone laid face down on a desk does not start a beam), and a poured beam no longer stalls behind a
  hidden microphone prompt or offers **Without privacy** prematurely while reading the catching phone's
  key by light.
- A beam held over a phone is noticed under Night Light and on dim screens; with two hands in view, the
  gesture stays locked onto the active hand; photos saved mirrored (all 8 EXIF orientations) arrive the
  right way round; a large file slices zero-copy while beaming (saving up to 64 MB of heap); Ready mode
  handles Android 15/16's 6-hour foreground service timeout and uses the camera only when unlocked; NSD
  discovery drops non-local addresses; and AP-isolated Wi-Fi falls back to asking for **Nearby devices**.
- Verified end to end on JVM + Android 16 emulator (434/434 unit tests, 11/11 desktop companion, 45/45
  debug and 30/30 release beam checks, 46/46 debug and 40/40 release UI checks; see
  [docs/TESTING.md](docs/TESTING.md)). Two-physical-phone verification remains pending hardware.

## New in 1.4.0 (November 24, 2026)

- **Keys by light, face to face.** When you turn a phone face down over the other one, the other phone
  now shows its one-time key on its own screen, right under the first phone's front camera, which reads
  it. No speaker reaches into that path, so the gap described under 1.2.0 (someone chiming their own key
  first) is closed for this gesture: for its first 6 seconds a poured beam takes no key it hears. When
  the catching phone points its back camera at the beam instead, the key still goes by sound. Shown on
  emulators (the beaming phone's camera read the key from the other phone's screen) and in simulation
  (read through an out-of-focus, tilted camera, 8 of 8); not yet on two real phones.

## New in 1.3.0 (November 24, 2026)

- **Chimes above hearing.** The catching phone answers between 17 and 20 kHz, above what most adults
  hear, and repeats a chime audibly only when the beam shows the other phone missed the quiet one (its
  cells did not change as asked, the key had to go a second time, or it went on beaming after "caught
  it"). A phone that cannot reach that high gets the audible chimes a few seconds later. Shown in
  simulation (at a hand's length through a phone speaker that loses volume above 16 kHz, 20 of 20) and
  on emulators (the app answered quietly first); whether a given phone's speaker and microphone reach
  17 to 20 kHz is only known on that phone.

## New in 1.2.0 (November 23, 2026)

- **Private beams.** What a phone beams is sealed for the phone that catches it. The catching phone
  chimes a one-time key (nine short chimes, about 8 seconds, while the beam runs), and only it can open
  what arrives, even if someone films the screen and records the room. On by default (**Settings >
  Private beams**); it needs the microphone on the beaming phone. If the other phone is not heard, the
  beaming screen offers **Without privacy** after 25 seconds; nothing goes out unsealed without that tap.
  If two phones answer, the beam stops. Not covered when the key goes by sound: someone nearby who
  chimes their own key before the catching phone does while filming the screen
  ([docs/PROTOCOL.md](docs/PROTOCOL.md), section 11f); since 1.4.0 a pour sends the key by light instead. Tested on emulators and in simulation; the chimes have not yet gone between two real phones.
- The beaming screen keeps a steady height (the beam no longer restarts in a new grid mid-way), and
  with no network Home says to hold the phone a hand's length above the other one.

## New in 1.1.0 (November 23, 2026)

Built and tested on this computer (emulators and simulation, see
[docs/TESTING.md](docs/TESTING.md)); none of this has been tried between two real phones yet, so treat
it as a preview.

- **No radio at all, still with your hands.** Grab as always: close your hand over the phone. With no
  Wi-Fi, Bluetooth or mobile data an open hand reaches no other phone, so GrabDrop says to hold this one
  face down a hand's length above the other phone: its screen then beams everything you grabbed, by
  light, into the other phone's camera. The other phone (GrabDrop open, no network) notices the beam with its front camera and
  catches it by itself, then answers with a short chime, so the first phone knows it arrived and how
  large its cells look, and packs its frames tighter for a camera held close. No taps on either phone;
  **Beam** and **Catch beam** do the same by hand. Several items go together in one beam; a shared link
  arrives as a link. Watching for a beam is a switch in **Settings > No network at all** (on by default;
  it uses the front camera only while GrabDrop is open with no network, and nothing is recorded).
  Photos are made smaller first, the way messaging apps send them (at most 1,920 pixels, JPEG; tap
  **Original** on the beam screen for the full file): a 4 MB phone photo beams as about 500 KB. About
  40 KB a second at the start on a 6.5-inch phone (10 blocks of 205 bytes a frame, 20 frames a second),
  so a photo in about 12 seconds; a camera held close packs the frames tighter (half the frames in
  simulation). Estimates until two real phones measure it. A computer can beam too (`grabdrop beam FILE...`) and catch from a webcam
  (`grabdrop beam-read`). Shown on emulators and in simulation (see
  [docs/TESTING.md](docs/TESTING.md#beaming-no-radio-at-all-toolsbeam_checkpy)), not yet between two
  real phones.
- **No network at all.** Phones on Android 13 or newer link up by themselves over Wi-Fi Direct when
  they share no Wi-Fi: no router, no hotspot, no internet, no Bluetooth. Wi-Fi only has to be
  switched on. Allow **Nearby devices** when GrabDrop asks (it is declared as never used for
  location).
- **The phone the hand is over gets it.** When two phones see the hand open at once, the grabbing
  phone gives the item to the one that saw it best: the hand larger in its frame, or the hand that
  matches the grabbing hand by its shape and by how it looked just past the wrist.
- **Ready mode.** **Settings > Ready mode** (or the "GrabDrop ready" Quick Settings tile) lets paired
  phones drop on this one while GrabDrop is closed: when one grabs, a notification says so and the
  camera watches for your hand opening over this phone, only until it is caught.

## Privacy and security

- Files go directly from phone to phone, encrypted with TLS. There are no GrabDrop servers,
  accounts or analytics.
- Each phone's key stays in its Android Keystore. Pairing pins that key, and the six digits are
  built so nobody in the middle can fake them.
- By default only paired phones can offer you anything. **Settings > Who can drop things here**
  can open it to everyone nearby for 10 minutes, or turn receiving off.
- Hand tracking runs on the phone with Google MediaPipe, shipped with its usage reporting removed.

## When something does not work

- **The phones do not see each other.** Make sure both are on the same network. Guest and office
  Wi-Fi often block devices from talking to each other: use one phone's hotspot instead. You can
  also add a phone by its address with **Add** (Settings shows each phone's address and port).
- **The gesture is not recognised.** Keep your palm facing the screen, about a hand's length
  above it, in reasonable light. **Settings > Hand gestures** sets how far away your hand can be
  (Close, Normal or Far), and "Show what the camera sees" shows what the app detects.
- **"That couldn't be opened"** after sharing: the other app did not give GrabDrop access to the
  file. Pick it from GrabDrop's Files button instead.
- **The transfer was interrupted.** Tap **Retry** within two minutes; what already arrived is not
  sent again.
- **Caught files are not in Pictures or Download (Android 8 and 9).** Those versions need the
  storage permission for the shared folders; without it GrabDrop keeps what it catches in its own
  folder, `Android/data/app.grabdrop/files`. Allow storage in Settings > Apps > GrabDrop >
  Permissions.

## Computers (optional)

`dist/grabdrop-cli/` is a small command-line companion for Windows, macOS and Linux (needs Java 17
or newer). It lets a computer receive into a folder, send files or text to a phone, and pair. The
program is `bin/grabdrop` (`bin\grabdrop.bat` on Windows):

```bash
dist/grabdrop-cli/bin/grabdrop serve --dir ~/GrabDrop
```

```bash
dist/grabdrop-cli/bin/grabdrop send --to 192.168.1.20:47362 photo.jpg notes.pdf
```

A computer only accepts drops from phones it has paired with. Pair from the phone while `serve` is
running (the computer shows the code and asks you to confirm it), or from the computer with
`grabdrop pair --to 192.168.1.20:47362`. `--everyone` accepts any phone. Run `grabdrop --help` for
everything else.

## Build it yourself

Requirements: JDK 17, the Android SDK (platform 37), and Python 3 for the tools.

```bash
./gradlew :app:assembleRelease
```

The APKs (one per processor type, plus a universal one) land in `app/build/outputs/apk/release/`.
See [docs/RELEASING.md](docs/RELEASING.md) for signing and publishing.

## How it is tested

Every format, every gesture rule and every protocol step has a test. Full details in
[docs/TESTING.md](docs/TESTING.md); in short:

- **Core logic:** 220 tests: protocol, pairing (including the attack the pairing design stops), the
  transfer engine against hostile peers and against phones that drop off the network mid-grab, 84
  real file formats, and gesture recognition with real MediaPipe output plus 500 simulated
  viewpoints.
- **On a phone (emulators, Android 16, 9 and 8.0):** the real hand model on real photos of hands,
  and on 40 worse versions of them (darker, grainy, smeared) where it may lose the hand but never
  mistakes a fist for an open hand; saving into the phone's folders on both storage systems; two
  nodes with keys in the Android Keystore, which cannot be exported, pairing and transferring over
  TLS; and that hand gestures are
  offered exactly where the hand-tracking library can run (Android 9 and newer).
- **The local network only:** with the Wi-Fi off and mobile data on, the app says to join a Wi-Fi
  and sends nothing; a grab made then arrives once the Wi-Fi is back; on a Wi-Fi without internet,
  while Android routes everything else over mobile data, a grab still arrives over the Wi-Fi; and
  Android's own count shows not one byte of mobile data in the whole run. The build before failed
  this (it sent a grab over mobile data); see [docs/DESIGN.md](docs/DESIGN.md). With a test VPN that
  captures every app's traffic, a grab still went over the Wi-Fi when the VPN let apps go around it,
  and GrabDrop sent nothing into a VPN that allowed no way around it (where it cannot work, and does
  not yet say why).
- **End to end through the real interface, on Android 16, 9 and 8.0:** finding the other device
  automatically, pairing, sharing from other apps, the screen staying on while a hand is expected,
  a hand grabbing and catching with no tap (pictures of a hand played as camera frames, including
  frames from the video this app takes after; on Android 9, which ran without a camera, and on
  Android 8, which cannot run gestures, the buttons instead), and all 84 formats byte for byte:
  both directions with the debug build (its test hook stages all 84 at once), into the phone with
  the shipped build. On Android 16 also with the phone's animations on, as people have them, for
  both the debug and the shipped build (the animations and video-frame runs on November 11's
  build).
- **Through the camera:** with the emulator's camera showing photos of a hand, the shipped build
  sees an open palm and waits, never grabs while the hand stays still, grabs when the hand closes,
  and catches when a fist opens. No taps and no test hooks. With this computer's real webcam as
  the camera (November 11's build), its frames ran through the same path: a person's hand opening
  and closing in front of it grabbed, and with nobody in view nothing fired in three minutes (an
  earlier run).
- **On a real phone over a real router** (a Xiaomi on Android 16). The final build, 35 of 35
  (November 14): the phone found the computer on its own across the home Wi-Fi and paired, all 84
  formats went both ways byte for byte, the shipped APK installed and kept the pairing, and
  Android's own count showed 0 bytes of mobile data. The build before the network change, with the
  hand steps, 46 of 46: the phone found the
  computer on its own across the home Wi-Fi and paired; a real hand grabbed and caught in front of
  the phone's own camera, with no finger on the screen (read from the touchscreen itself) and the
  hand model's own gesture events logged; all 84 formats went both ways byte for byte; the shipped
  arm64 APK installed over the test build, kept the pairing and grabbed by hand; and GrabDrop asked
  for no Bluetooth permission, talked to nothing but the computer and used no mobile data. Getting
  there found two real bugs, now fixed: a grab skipped a phone that blinked off the network as it
  moved between the router's 2.4 and 5 GHz networks, and the desktop companion never answered a
  phone that missed its broadcasts.
- **Two copies of the app, by hand:** the final build on two emulators, app to app, doing what the
  video does with documents and every other format: a hand closing over one grabbed PDF, Word,
  Excel and PowerPoint files and a hand opening over the other caught them, OpenDocument, EPUB and
  RTF files went the other way, and then all 84 formats each way, every batch grabbed and caught by
  hand with no taps, byte for byte. With the build before the November 12 network change, the real
  phone and an emulator also paired and swapped all 84 formats each way, and a person's hand on the
  phone grabbed and caught photos with the emulator. **The companion on Linux:**
  paired and swapped all 84 formats from a container, and its beacon reached both networks of a
  computer on two at once.

Not yet done: the real phone's hand steps and the phone-plus-emulator run on the final build (both
ran on the build before; the camera code did not change), mobile data with the Wi-Fi off on a real
phone, a real phone's hotspot, two physical phones together, other phone models and a real dim
room, a physical phone on Android 8 or 9, a VPN on a real phone, and the companion on macOS
(details in [docs/TESTING.md](docs/TESTING.md)).

## More

- [Next to the video](docs/COMPARISON.md): the video GrabDrop takes after, second by second, and
  where GrabDrop differs
- [How it works](docs/DESIGN.md): the gesture pipeline, transfers, file typing, privacy
- [Protocol](docs/PROTOCOL.md): the wire format, for anyone building a compatible device
- [Third-party code](third_party/README.md): MediaPipe, the hand model, and what was changed
