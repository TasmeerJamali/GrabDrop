# Testing GrabDrop

The record is written from the raw logs by `tools/write_record.py`, and `dist/` is assembled by
`tools/package_dist.py`, which also writes its SHA-256 sums.

Layers from pure logic to a real phone on a real Wi-Fi network. Results below are from November
12 and 14, 2026, on Windows 11 with Android 16 (API 36), Android 9 (API 28) and Android 8.0 (API 26)
emulators and a Xiaomi phone on Android 16; every check of the final runs is listed in
[test-runs/2026-11-12.txt](test-runs/2026-11-12.txt). November 12's build changed how GrabDrop uses
the network (see [The local network only](#the-local-network-only-toolsnetwork_edges_checkpy)), so
everything that touches the network ran again with it: on the emulators and the companions on
November 12, and on the real phone, without the hand steps, on November 14. Runs on code that change
does not touch (the camera, the hand model, the screens), including the real phone's hand steps,
are from the build before the change, made November 11, in
[test-runs/2026-11-11.txt](test-runs/2026-11-11.txt), and say so. Beaming, the transfer with no radio
at all, was added on November 22 and has run on Android 16 emulators and in simulation, not yet on
two real phones: see [Beaming](#beaming-no-radio-at-all-toolsbeam_checkpy).

| Layer | Tests | Where it runs | Command |
|---|---|---|---|
| Core logic | 348, all passing on the 1.4.1 build (November 24) | Any JVM, about 10 minutes | `./gradlew :core:test` |
| App logic | 79, all passing on the 1.4.1 build (November 24) | Any JVM | `./gradlew :app:testDebugUnitTest` |
| On the phone | 33: 32 run on Android 16, 22 on Android 9 (the MediaStore tests need Android 10), 11 on Android 8.0 (the hand model needs Android 9); plus `BeamShrinkTest`, 4 of 4 on Android 16 (November 23, run on its own) | Emulator or phone, about 1 minute | `./gradlew :app:connectedDebugAndroidTest` |
| End to end through the interface | 46 checks on Android 16, 9 and 8.0 (40 on the release build); with animations on and with hand frames from the post's video on November 11's build | Emulator plus the desktop companion, 4 to 15 minutes | `python tools/e2e_emulator.py` |
| A VPN | 19 checks, the shipped APK, Android 16, with a test VPN that captures every app's traffic and drops it: one that lets apps go around it (GrabDrop still delivers, over the Wi-Fi, and sends nothing into it) and one that allows no way around it (GrabDrop sends nothing into it) | Emulator plus the desktop companion, about 3 minutes | `python tools/vpn_check.py` |
| The local network only | 28 checks, the shipped APK, Android 16: Wi-Fi off with mobile data on, no network at all, a Wi-Fi without internet with mobile data the default network, and Android's own count of mobile data (none) | Emulator (a userdebug image, for root) plus the desktop companion, about 6 minutes | `python tools/network_edges_check.py` |
| Live camera | 14 checks without the webcam, the final shipped APK, Android 16; 19 with the webcam phase on November 11's build | Emulator whose camera shows photos, a video and (with `--webcam`) this computer's webcam, about 12 minutes | `python tools/live_camera_check.py` |
| A real phone | 35 checks with the final build, without the hand steps (November 14): discovery and pairing over a real router, every format both ways, the shipped build, no Bluetooth, local network only, no mobile data. 46 with the hand steps on November 11's build: a real hand grabbing and catching on the phone's own camera, no finger on the screen, proven | A phone on USB and on the same Wi-Fi as this computer, about 10 minutes (12 with the hands) | `python tools/phone_check.py [--no-hands]` |
| Two copies of the app, by hand | 37 checks, the final debug build on two Android 16 emulators: pairing, documents (PDF, Word, Excel, PowerPoint, OpenDocument, EPUB, RTF) and then all 84 formats each way, every batch grabbed by a closing hand and caught by an opening hand, no taps, byte for byte | Two emulators (read-only instances of one image), about 15 minutes | `python tools/two_emulators_check.py` |
| Two copies of the app, a real phone | 33 checks, a real phone and the Android 16 emulator, every format each way (the build before the network change, made November 11; see below) | Both on USB, the phone on this computer's Wi-Fi, about 12 minutes | `python tools/two_apps_check.py --phone SERIAL` |
| Desktop companion | 11 checks | Any computer with Java 17 | `python tools/cli_pairing_check.py` |
| The companion on Linux and on two networks | 11 checks | Docker Desktop | `python tools/linux_companion_check.py` |
| Beaming, no radio at all | 41 checks, the final build (1.2.0), one run (November 23): a photo and a text file grabbed by a closing hand on one phone and caught by another phone's camera, both in airplane mode with every radio off, byte for byte, with no taps (the sender turned face down, the receiver catching by itself) and the catching phone's chimed answers; the beam private, sealed for the catching phone's key and opened by it and by no bystander; two phones answering stop it; with no key heard it goes without privacy only when tapped; a 12-megapixel photo beamed as a smaller copy, and whole after **Original** | One Android 16 emulator booted twice (once as each phone), about 20 minutes | `python tools/beam_check.py` |
| Beaming on two real phones | Written, not run yet: the photo, the speed, and phone A hearing phone B's chime; with `--pour`, no taps (phone A turned face down above phone B, which catches by itself) | Two phones on USB, a person holding one over the other | `python tools/beam_phones_check.py --airplane [--pour]` (it finds the two phones itself) |
| Beaming from and to a computer | 7 tests: several files in one beam; frames as pictures and as raw webcam frames, read back byte for byte; a private beam's frames open with the key they were sealed for and save nothing without it; a beam that never completes saves nothing; a hostile name stays in its folder; the beam window's drawing reads back | Any JVM | `./gradlew :cli:test` |

`connectedDebugAndroidTest` uninstalls the app when it finishes, so install it again before the
end-to-end test. With a phone and an emulator both connected it runs on both unless
`ANDROID_SERIAL` names one; the final runs used `adb shell am instrument` on each emulator instead.

## Core logic (`core/src/test`)

| Area | Tests | What they prove |
|---|---|---|
| Transfers (`NodeTest`) | 47 | Real nodes over TLS on loopback: pairing, offers to several devices, first catch wins, expiry, 96 MiB items, unknown sizes, empty items, 400 files with the same name, retry after a dropped connection, cancel from either side, full storage, corrupt items, speed reporting; and a grab reaching a device that was off the network when it started, following a device to a new address, re-offered over a new connection when the old one breaks without either side hearing (shown once, no flicker), never re-offered after a person said no, and no more tries once it expires; and the hooks the Android app keeps to the local network with: a connection uses the very socket and address the route prepared, an offer the route refuses is made once it allows it, and an inbound filter sees both addresses and its refusal closes the connection before the handshake |
| Hostile peers (`NodeAbuseTest`) | 23 | Wrong identities, unknown versions, oversized and malformed frames, claims for offers never made, stalled and half-open connections, one address trying to take every connection, a pairing peer that breaks its commitment or skips the exchange, a stranger's unanswered pairing request (it must not block the owner's own pairing) and a refused requester asking again. The node refuses each and keeps serving everyone else |
| Pairing codes (`SasTest`) | 8 | Same code on both phones, even spread of digits, every input changes the code, and the precomputed-key attack: colliding keys found by birthday search match under a keys-only code but not with the nonces |
| Gesture recognition (`PoseClassifierTest`, `GestureEngineTest`) | 35 | Real MediaPipe landmarks from photos and from the phone, synthetic hands from every plausible viewpoint over a phone, and whole gestures frame by frame from 500 viewpoints (see [DESIGN.md](DESIGN.md#the-gesture)) |
| File types and names | 34 | 84 real-format fixtures identified from their bytes, misleading extensions, missing extensions, ZIP-based formats, hostile file names |
| Protocol, JSON, frames, beacons, TLS, trust, offer bookkeeping, saving to a folder | 73 | Every message round-trips; malformed input is rejected at every level |
| Beaming (`FountainTest`, `ReedSolomonTest`, `LightFrameTest`, `BeamTest`, `ChimeTest`, `BeamLoopTest`, `FrameRateStudyTest`, `SealTest`) | 63 | Private beams: X25519 and HKDF give the RFC 7748 and RFC 5869 test values and agree with BouncyCastle on random inputs; a key record opens only for the phone it was made for (a bystander's key, a forged fingerprint, another stream, a damaged wrapped key or ciphertext are refused); a bystander with every record, the key record too, opens nothing, nor does a build without sealed beams; five forged key records arriving first do not keep the real key out; a key goes by nine chimes, comes whole through simulated rooms (6 of 6), survives a misheard part, and two phones answering are both heard even with the same tag. A rolling-shutter camera model picks the frame rate (20 a second carries a third more than 15, and 30 less, in bright and dim light, at 20 and 30 ms readouts); The fountain code rebuilds from any k + a few symbols in any order (a quarter lost: under 1.25 times k; a receiver that joined after the data symbols of a 16,000-symbol block went by: 1.27 k to 1.50 k, its stored equations never past twice the unknowns); Reed-Solomon corrects exactly up to 16 bytes and refuses more; frames read through a simulated camera at angles, tilted, blurred, in uneven light, half drawn, any way round; a photo beamed through that camera arrives byte for byte; the chime is heard at either sample rate, across rates, in hiss and echoing rooms (20 of 20 at a hand's length, 28 of 30 across rooms up to a tiled one with hiss as loud as the chime) and never heard in a minute of whistles and sweeps; the closed loop packs frames tighter for a close camera (29 frames instead of 55), leaves a far one alone, and recovers from an out-of-focus one without going round again |

## App logic (`app/src/test`)

What each gesture means in each situation (catching always beats putting back, and putting back
waits out the grace period that lets a neighbouring phone's catch win); initials for device avatars,
including names that start with an emoji; file badge labels; the parser that turns the 3 MB of
bundled license notices into a scrollable list; which shared folder each kind of file goes to; that
Android 8 and 9 use the shared folders only with both storage permissions; and when the screen is
kept on (while something is held or offered, while a drop arrives, and for two minutes after
something is staged, never once a grab is over).

## On the phone (`app/src/androidTest`)

| Test | Tests | What it proves |
|---|---|---|
| `HandModelTest` | 9 | The real hand model, with the app's own settings, on real photos: open hands (left and right), fist, thumbs-up, victory, pointing, and a photo without hands. The same decisions at 0, 90, 180 and 270 degrees, for mirrored photos, and for a hand shrunk to a third of its size (which then counts as too far away). Real model output drives a full grab and release |
| `MediaStoreSinkTest` | 11 | Saving as the app does when catching: photos into Pictures, video into Movies, audio into Music, the rest into Download, exact bytes back; duplicate names; a cancelled file leaves nothing behind; empty and tiny files; a Word file sent without an extension; misleading extensions; emoji and hostile names; text snippets kept in the app; text over 1 MiB saved as a file |
| `DeviceNodeTest` | 4 | Two nodes on the phone, each with its own key in the Android Keystore: the key cannot be exported, pairing with matching codes, a rejected code pairs nobody, and a 6 MB file plus text arrive byte for byte over TLS |
| `LegacyStorageTest` | 4 | The Android 8 and 9 way of saving (plain folders plus the media scanner), on any Android: photos sorted into Pictures, documents and misleading names kept in Download, duplicate names, and nothing left behind after a cancel |
| `LegacySharedFoldersTest` | 1 | Android 8 and 9 only: the same code saving into the real shared Pictures and Download folders, with the two storage permissions the storage dialog grants |
| `GestureSupportTest` | 2 | The hand-tracking library loads exactly where GrabDrop offers gestures (Android 9 and newer); on Android 8 it must fail for the known reason (`aligned_alloc`), and the tracker must say gestures need Android 9 and never start. If a future MediaPipe loads on Android 8, this fails and the limit can be lifted |

| `HandConditionsTest` | 2 | The real hand model on worse pictures than a good camera gives: the fist and open-hand photos darkened, grainy with sensor noise, and smeared sideways as by a fast hand, 40 conditions in all. A worse picture may lose the hand, which is safe (nothing happens); it must never read a fist as an open hand or the reverse, which would fire a gesture nobody made. The second test holds the measured envelope |

`HandModelTest` and `HandConditionsTest` run on Android 9 and newer and are skipped, with that
reason, on Android 8.

Measured on the Android 16 emulator (November 12, the table in `tools/out-v17-hand-conditions.log`):

| Worse picture | The fist is still read down to | The open hands down to |
|---|---|---|
| Darker, nothing brightened back | 30% of the light | 20% of the light |
| Sensor noise, brightness kept (standard deviation, of 255 levels) | 12 levels | 16 levels |
| Smeared sideways (share of the picture's width) | 12%, the most tried | 4% |

In all 40 conditions no fist read as an open hand and no open hand as a fist: past these limits the
model sees no hand. The envelope test checks one step inside each limit, so another processor's
rounding cannot flip a case at the edge. The noise here is independent on every pixel, harsher than
a phone's frames, which its image processor has already smoothed; a real dim room on a real phone
is still untried.

## End to end (`tools/e2e_emulator.py`)

Drives the installed app through its real interface (the accessibility tree and simulated taps)
against the desktop companion, which plays the second device:

1. Fresh install. The computer's beacon is forwarded into the emulator, which sits behind its own
   virtual router, so it arrives exactly as another device's beacon arrives over Wi-Fi: the phone
   must list the computer on its own and answer with its own beacon. Then pairing: both sides must
   show the same six digits.
2. A second computer, added by its address, must appear too.
3. Phone to computer: a typed text; a photo shared from the gallery the way another app shares
   it; a share without read access (must be refused with a message, Android 10 and newer); a
   shared link. Each must arrive exactly, and the phone's stage must empty once delivered. While
   the text waits to be grabbed, GrabDrop's window must carry Android's keep-screen-on flag, and
   once it is delivered the flag must be gone (read from Android's own window list).
4. A hand on camera (debug builds): pictures of an open hand and then a fist are played in place of
   the camera, about 20 frames a second, through exactly the path live frames take (the model in
   live-stream mode, the pose classifier, the gesture engine, the app's gesture handling). A staged
   item must be grabbed and reach the computer without any tap.
5. Phone to computer: all 84 formats at once (debug builds only, through a debug-only hook that
   stages a folder; the release build has no such hook).
6. Computer to phone: all 84 formats, caught by a fist opening over the phone (debug builds; the
   release run taps Catch), then pulled back off the phone and compared byte for byte, name by name,
   including which shared folder each landed in. The screen must be kept on while the catch is
   offered.
7. Sharing from another app while GrabDrop shows something else (what it just caught) must land on
   the home screen with the item staged, the only screen where a grab works.
8. Settings > Open-source licenses: the 3 MB of bundled notices open, scroll, and back navigation
   returns through Settings to the home screen.

The hand pictures are MediaPipe's test photos by default. `--hands DIR` plays other pictures: the
run was repeated with an open-palm frame (8.5 s) and a fist frame (10.5 s) taken from the video
GrabDrop takes after, and those gestures grabbed and caught exactly the same way (46 of 46 checks,
on November 11's build).
Those frames were used locally only and are not part of the project.

Screenshots of each step are saved in `docs/screenshots/`.

```bash
./gradlew :app:installDebug :cli:installDist :core:dumpFixtures
```

```bash
python tools/e2e_emulator.py
```

On a device without a camera the hand steps turn into the no-camera checks: the app must say that
gestures are not available and to use the buttons, the catch sheet must say "Tap Catch to take
it.", and the Grab and Catch buttons must still do the job.

**Animations on.** The test switches the device's animations off so screens settle quickly. People
keep them on, and then the countdowns redraw every frame, so `--animations` keeps them on: on
Android 16 November 11's debug build passes 46 of 46 and its shipped APK 40 of 40 that way too, the catch
sheet read, the screen held on and the hand catch included. (A real phone's catch sheet had gone
unread twice; this rules out the animations. The person had caught the photo before the test
looked, see the real phone below.)

**Android 9.** The same test passes there, 46 of 46, without a camera (the emulator's camera
crashes or freezes with that image, see below). That image puts the phone's Wi-Fi behind a
virtual router of its own, which forwarded beacons stop at, so the test adds the port forward a
home router would need (one NAT rule inside the emulator, which needs adb root) and the beacon
reaches the app over its Wi-Fi interface: the phone lists the computer on its own and answers with
its own beacon, as on Android 16. All 84 formats go both ways and land in the right shared
folders. Getting there found two problems, both fixed:

- **Half-granted storage.** The first Android 9 run caught nothing: the test had granted only the
  write permission, and Android 9 hides the shared folders from an app without the read permission
  too. The storage dialog grants both, so people were not affected, but the app now checks for both
  and otherwise saves into its own folders, and asks for both explicitly.
- **Countdowns that never rest.** On Android 9 every repaint reaches accessibility services as a
  "window content changed" event, and the catch sheet's countdown repainted ten times a second, so
  Android's UI Automator never saw the screen settle and could not read it. With animations removed
  (Settings > Accessibility, or developer options, which the test uses) countdowns now step every
  two seconds, and without gestures the catch sheet's demonstration hand stays still.

**Android 8.0.** (The emulator image is downloaded for these runs and deleted afterwards; it was
fetched a third time on November 12 for the network change, and that build passed the same 46 of
46, 40 of 40 with the shipped APK, and 11 on-device tests, the 22 that need Android 9 or 10
skipping themselves.) The oldest Android GrabDrop installs on passes 46 of 46,
with a camera attached:
discovery through the same kind of virtual router as Android 9, pairing, every format both ways
through Android 8's storage path, the photo previews Android 8 decodes without `ImageDecoder`, and
the screen-on flag (Android 8 reports window flags in hex, so that reading is tested too). The
first Android 8.0 run found the biggest problem of the day: the hand-tracking library (MediaPipe
1.2.0) cannot load on Android 8.0 or 8.1 at all ("cannot locate symbol aligned_alloc"; Android's C
library gained it in Android 9), on emulators and real phones alike. GrabDrop now knows that up
front: on Android 8 it never loads MediaPipe or asks for the camera for gestures, says "Hand
gestures need Android 9 or newer. Use the button.", and the end-to-end test checks exactly that,
then grabs and catches with the buttons. Android 8 also opens the keyboard together with a dialog,
which moves the dialog's buttons once the keyboard hides; the test therefore reads a button's
position again after hiding the keyboard (and retries a tap that missed), and submits the
add-by-address dialog with the keyboard's Done key there, because the keyboard keeps coming back
over that dialog (Android 9 and newer tap its Add button).

## Live camera (`tools/live_camera_check.py`)

The end-to-end test's hand pictures enter after the camera. This check includes the camera: the
emulator's front camera shows real photos of a hand, so frames arrive through CameraX the way a
phone camera delivers them (format, rotation, frame rate, dropped frames under load), then go
through the hand model in live-stream mode, the classifier, the gesture engine and the app. Nothing
in the app is told it is being tested, so it runs against the release build. The script boots the
emulator itself, once per camera:

1. **A still open hand** (the emulator's `imagefile` camera): with something staged, the app must
   see the open palm and ask for a fist ("Now close your hand."), then watch it for 15 seconds
   without ever grabbing.
2. **A hand opening and closing** (`videofile` camera, a video the script makes from the same two
   photos, 1.6 seconds each): a staged item must be grabbed and reach the computer with no tap, and
   a photo dropped from the computer must be caught with no tap and land in Pictures/GrabDrop byte
   for byte.

3. **A real lens** (only with `--webcam`; the emulator's camera is this computer's own webcam): the
   webcam's frames must reach the app through Android's camera service, and the camera must keep
   running on them for 3 minutes with something staged. A real room is not controlled, so what the
   camera saw, and any grab a hand in view made, are reported rather than judged. Nothing from the
   webcam is stored.

```bash
python tools/live_camera_check.py --apk app/build/outputs/apk/release/app-universal-release.apk --webcam
```

It needs ffmpeg on the PATH and no other emulator running. The final shipped APK (November 12)
passed the 14 checks without the webcam: the still hand seen and nothing grabbed in 15 seconds, the
moving hand grabbing the staged item 6.9 seconds after it was staged, and a fist opening catching
the dropped photo 1.8 seconds after the catch sheet appeared, byte for byte. With the webcam phase,
November 11's build passed 19 of 19. The still hand was seen ("Now
close your hand.") and in 15 seconds nothing was grabbed; the moving hand grabbed the staged item
7.2 seconds after it appeared on screen (camera start-up included) and caught the dropped photo 5.1
seconds after the catch sheet appeared. The video loops open and closed, so both times depend on
where in the loop the camera starts: over November 11's runs the grab took 6.9 to 11.8 seconds and
the catch 2.1 to 5.1 (1.8 in November 12's run). The webcam delivered 152 frames in 5 seconds through the camera service, and in 3
minutes the screen read no hand 14 times, an open palm twice and a hand once: a person at the
computer opened and closed a hand in front of the webcam, and the computer received the item. (An
earlier run, with nobody in front of the webcam, read no hand for 3 minutes and grabbed nothing.)

The webcam phase first ran as a strict "nothing may be grabbed" check, and it failed: the staged
item was grabbed. A debug build then logged every frame's hand reading while the webcam watched
(numbers only, kept in `tools/out-v7-webcam-hands.log`): a real hand came into view repeatedly, 137
frames passed the model's hand-presence threshold (0.5), 134 of them read as fist or open palm, the
hand moved across the frame and grew from 0.14 to 0.81 of it, and grab and release fired exactly by
the rules (5 events), while the long stretches with no hand in view produced no reading at all. A person at the computer had made the gesture, so
the check now reports what the camera saw instead of judging an uncontrolled room. Android showed
"System UI isn't responding" after some boots of the freshly started emulator; the scripts print
the dialog's title and choose Wait.

## A real phone (`tools/phone_check.py`)

The phone is on USB only as the remote control (installing, reading the screen, tapping); every
GrabDrop byte goes over the Wi-Fi it shares with this computer, whose desktop companion plays the
other device. In order: the phone must list the computer on its own, from beacons across the
router; pairing over Wi-Fi with matching codes; a text grabbed with the button, with the screen-on
flag set while it waits and cleared after; a grab by the person's real hand in front of the phone's
own front camera; a photo from the computer caught by the hand opening; all 84 formats both ways,
checked on the phone and on the computer byte for byte; the shipped arm64 APK installed over the
debug build, keeping the pairing, and grabbing by hand; no Bluetooth permission in either build;
and no internet: once a second the phone's own connection tables (TCP and UDP) are read for
GrabDrop's user id, and every address it ever talked to must be on the local network, the computer
included (seeing the computer proves the audit sees GrabDrop at all), and Android's own per-app
traffic count must show no mobile data. It changes no phone settings and cleans up after itself.

A person at the phone can act before the test does (following the phone's own hint, or tapping out
of habit), so nothing is judged from screen readings alone:

- **No finger, proven.** The phone's touchscreen is read directly from its kernel device
  (`getevent`), where taps this computer simulates never appear. Its own check is the person's tap
  on the install prompt: if it sees that tap, a hand step with no touch was not a tap.
- **The gesture, logged.** The debug build logs every frame's hand reading (numbers only), and the
  hand model's own "Grab" or "Release" event must be there.
- **Offers timed.** The screen-on flag is read five times a second, so an offer caught before any
  screen reading still shows that the phone held its screen on for it, and the computer notes when
  each offer reached the phone.

**With the final build** (November 14, `--no-hands`, the shipped APK `dist/GrabDrop-1.0.0-arm64.apk`
of November 12): **35 of 35** (`tools/out-phone-run7-nohands.log`). The computer appeared on the
phone on its own over the home router (the computer heard the phone's beacon 8 seconds after it
started); the codes matched (549 364); a text went over Wi-Fi; all 84 formats arrived on the phone,
each in its folder, and all 84 went back to the computer, byte for byte; the shipped build kept the
pairing and sent by button; GrabDrop talked only to the computer (117 readings, one a second) and
Android counted 180,854 bytes over the Wi-Fi and none over mobile data. Two tries before it did not
count: one where the phone's install prompt timed out
(`tools/out-phone-run7-nohands-install-cancelled.log`), and one where another app was installed and
brought to the front of the phone by a different session during the discovery step, so the screen
could not show GrabDrop's list (`tools/out-phone-run7-nohands-other-app-took-the-screen.log`; the
phone's own activity log showed the other app taking the screen 8 seconds into the wait).

**With the hand steps, on November 11's build** (before the network change): **46 of 46.** The computer appeared on the phone on its own (the computer heard the
phone's beacon 8 seconds after it started and answered it directly); the codes matched (320 018);
a real hand grabbed with no finger on the screen and the model firing "Grab" (30 frames with a
hand); the photo reached the phone 0.7 seconds after it was sent and a fist opening caught it, no
finger on the screen, the model firing "Release", the photo found in Pictures/GrabDrop byte for
byte; all 84 formats arrived on the phone, each in its folder, and all 84 went back to the
computer, byte for byte; the shipped build kept the pairing and grabbed from a real hand 5 seconds
after the prompt, no finger on the screen; GrabDrop talked only to the computer (178 readings) and
used 217,551 bytes of Wi-Fi and none of mobile data; afterwards GrabDrop and its folders were gone.

Getting there took six runs, kept in `tools/out-phone-run1.log` to `out-phone-run6.log`. They found
two real bugs, both fixed and covered by tests now, besides problems in the test itself:

- **A grab skipped a phone that blinked off the network.** This phone moves between the router's
  2.4 and 5 GHz networks on its own and comes back at another address (it went from .20 to .21 and
  back several times in one run). GrabDrop's sender tried each device once; an offer made in the
  seconds a phone was away never reached it, and the computer waited two minutes for nothing. Offers
  now retry at the device's newest address and the receiver shows a repeated offer once
  (`NodeTest`, five new tests); in the final run offers reached the phone in 0.7 and 0.9 seconds.
- **The desktop companion never answered a phone.** Phones answer each other's beacons directly
  because a dozing phone misses many broadcasts; the companion only broadcast, and in one run the
  phone never found it. It now answers each phone it hears (`cli_pairing_check.py`).
- **The test's own mistakes:** Android 16 names an app's user id `appId=` (the first no-internet
  audit never sampled), the phone's address changing under the test's fixed one, the person
  catching or confirming before the test could read the screen, and in two runs the photo caught
  with a finger tap, which the touch watcher refused to count as a hand catch. The first suspect
  for the missed discovery, beacons leaving on the wrong network adapter, was cleared: Windows'
  route lookup showed them leaving on the Wi-Fi.

For the final runs the phone was pinned to the 5 GHz network this computer is on (its owner turned
off auto-connect for the 2.4 GHz one): while it kept hopping between the two every few seconds,
neither side could reach the other directly for seconds at a time, whatever the app does.

```bash
python tools/phone_check.py
```

## Desktop companion (`tools/cli_pairing_check.py`)

`grabdrop serve` shows a pairing request's code and waits for the person at the keyboard: answering
`y` pairs, answering `n` refuses, and afterwards pressing Enter catches a file the paired device
offers, byte for byte. It also checks that a second `serve` refuses a port that is already taken
instead of quietly moving to another one, that its beacons are heard on this computer's network
address, and that a phone announcing itself gets a direct answer (at most every 3 seconds, which
keeps the computer on a phone's list even if the phone misses every broadcast: phones drop a device
9 seconds after last hearing it), the way phones answer each other: a fake phone on 127.0.0.2, where no broadcast reaches, must receive
exactly one reply to two announcements a second apart, and the companion must report that phone,
once. The old companion failed that check (0 replies), so a phone that missed its broadcasts had no
other way to find it. The first check cannot prove
which adapter a broadcast left on (Windows hands local listeners a copy either way); Windows' own
route lookup does (`Find-NetRoute -RemoteIPAddress 255.255.255.255`).

## The local network only (`tools/network_edges_check.py`)

On the Android 16 emulator, against the desktop companion. An emulator's mobile data reaches this
computer (a real carrier never reaches a home network), so anything GrabDrop sends over mobile data
shows up at the companion, and in Android's own per-app traffic count:

1. **Wi-Fi off, mobile data on.** The app must say to join the same Wi-Fi or use a hotspot, and a
   grab must be held, not offered (the companion sees nothing), until the Wi-Fi is back; then it
   must arrive without a second grab.
2. **No network at all.** The same advice; the app keeps running; a grab made then arrives once the
   network is back (offers keep retrying).
3. **Back to normal.** The advice goes away and a fresh grab arrives.
4. **A Wi-Fi without internet while mobile data is the default network**, as on a phone joined to
   a hotspot whose own data is off. With root, the emulator's firewall keeps mobile data from
   reaching this computer and the Wi-Fi from reaching the internet, so Android makes mobile data
   the default network. Both are checked first, the second by ping: this computer answers over the
   Wi-Fi and not by the default network. A grab must still arrive.
5. **Android's own count** over the whole run, with mobile data kept up behind the Wi-Fi throughout
   (Android's default): not one byte over mobile data, and bytes over the Wi-Fi (the control).

Everything is put back afterwards: firewall rules removed, Wi-Fi and data on, adb out of root.

| Build | Result |
|---|---|
| The previous shipped APK (November 11) | 21 of 28. No advice on mobile data alone; the grab went out over mobile data at once (the companion got the offer, the transfer and the item); on a Wi-Fi without internet the grab did not arrive within its 20 seconds. Android counted 27,682 bytes over mobile data in the run, 14,489 of them in the mobile-data-only case and the rest with the Wi-Fi up: most likely its beacons to the mobile interface's broadcast address, which the old interface scan counted as local (after an earlier run, Android's buckets showed 4,914 bytes over mobile data while the Wi-Fi was the default network, sent and received alike, as a broadcast heard by its own sender is: `tools/out-v18-netstats-after-previous-dist-run1.txt`, uid 10242) |
| The first fix (November 12, not shipped) | 26 of 28: advice, holding and arrival all right, but Android counted 2,520 bytes over mobile data in the run, exactly 40 times the size of a beacon from this emulator (63 bytes), so most likely 40 beacons. It still sent subnet broadcasts from the shared socket, and here the Wi-Fi shares 10.0.2.x with mobile data, so the kernel could send them out of the mobile interface. And for a moment as the Wi-Fi went away or came back, its interface, up with no network listed, passed for a hotspot (`tools/out-v18-network-edges-first-fix-relayed.txt`: that run's own log was deleted by mistake before the next run, so only the lines its monitor relayed, the two failures and the tally, are kept) |
| The second fix (November 12, not shipped) | 28 of 28, 0 bytes over mobile data (`tools/out-v18-network-edges-second-fix.log`); then an independent review found what the test could not: see DESIGN.md |
| The shipped APK (November 12) | **28 of 28**: the advice on mobile data alone, nothing offered over mobile data, the held grab arriving 7.8 s after the Wi-Fi came back, the grab on a Wi-Fi without internet arriving over the Wi-Fi, and Android's own count: 0 bytes over mobile data in the whole run, 25,710 over the Wi-Fi |

The first run on the fixed build stopped before pairing, for a lost keystroke, not the app: the
freshly booted emulator showed "System UI isn't responding" while the test typed 10.0.2.2, which
became 0.0.2.2. The add-by-address helper now reads both fields back and types them again if they
are wrong (`tools/out-v18-network-edges-keystroke-lost.log`).

Getting the count right took a fix in the tests: they read Android's per-app count by the
network's transport, which this emulator does not write; it writes only the type (0 mobile, 1
Wi-Fi). Every byte had landed in "other", and the control caught it (0 bytes over the Wi-Fi
although the companion had the item). Both `network_edges_check.py` and `phone_check.py` now read
either.

## A VPN (`tools/vpn_check.py`)

On the Android 16 emulator, with the shipped APK, against the desktop companion. The VPN is a test
tool in this project (the `vpntest` module, never packaged into `dist/`): it routes every app's IPv4
traffic into itself, logs each packet and drops it, so anything GrabDrop sent into a VPN would show
in its log and arrive nowhere. Android's consent to start a VPN is given the way a person would, by
the test (`appops ... ACTIVATE_VPN allow`). With each VPN up, two controls: Android lists the VPN,
and a ping from the shell to this computer goes into it and gets no answer.

1. **A VPN that lets apps go around it**, as many VPN apps do: a grab must still reach the companion,
   over the Wi-Fi, none of GrabDrop's traffic may enter the VPN (no connection to the companion's
   port, no beacon), and the app must still count the Wi-Fi as the local network.
2. **A VPN that allows no way around it**, as an always-on VPN can: GrabDrop must send nothing into
   it, so nothing reaches the companion, and the app must keep running.
3. **The VPN gone again:** a fresh grab arrives.

Result with November 12's shipped APK: **19 of 19** (`tools/out-v18-vpn.log`). Under the second VPN
34 packets from other apps and the system went into it and none from GrabDrop. That VPN keeps
GrabDrop from working at all (it cannot reach the Wi-Fi), and the app does not yet say why: a grab
simply reaches no one. Turning the VPN off, or allowing local network access in its settings, fixes
it.

## Two copies of the app (`tools/two_apps_check.py`)

The real phone and the Android 16 emulator, each running GrabDrop: the phone on the home Wi-Fi, the
emulator behind its own NAT, which this computer bridges for the phone's connections
(`tools/two_apps/Relay.java`). Broadcasts cannot cross that NAT, so each copy adds the other by
address. Pairing must show the same six digits on both screens; then every format each way, each
direction from a fresh start into emptied folders, checked byte for byte and folder by folder on
the receiver. With `--no-hands` nobody needs to be at the phone apart from approving the install.

- **November 12's build, two emulators** (`tools/two_emulators_check.py`): what the post's video
  does, with documents and every other format. Two copies of the final debug build, each on its own
  Android 16 emulator (two read-only instances of one image), reach each other through this
  computer's adb forwards and add each other by address. Hands are pictures of a real open hand and
  fist played as each device's camera frames. Result: **37 of 37.** The codes matched (253 851); a
  hand closing over A grabbed a PDF, a Word, an Excel and a PowerPoint file and a hand opening over B
  caught them, each in B's Download folder byte for byte; the same the other way with OpenDocument
  text, spreadsheet and presentation files, an EPUB and an RTF file; then all 84 formats from A to B
  and all 84 back, each batch grabbed by a hand and caught by a hand, byte for byte, each format in
  its folder (`tools/out-v18-two-emulators.log`).
- **November 12's build, the real phone with an emulator:** not run. The final build ran on the
  real phone against the desktop companion instead (35 of 35, above), and app to app on two
  emulators (37 of 37); the phone and an emulator together ran the build before the change.
- **The previous build**, the same run: 33 of 33. And with hands, before its 84-file stage was
  rebuilt: the person's hand grabbed a photo on the phone (no finger on the screen, the model fired
  Grab) and the emulator caught it with hand frames, byte for byte; the emulator grabbed a picture
  and the person's hand caught it on the phone (no touch, the model fired Release), byte for byte.
- Before the phone was pinned to one network, the emulator's 84 never showed on the phone (21 of
  30). Likely cause, not shown by those logs: the phone kept hopping between the router's two
  networks, changing address each time, and the emulator, behind its NAT, hears no beacons, so it
  knew only the address it was given. Two phones on the same Wi-Fi hear each other's beacons.

## The companion on Linux and on two networks (`tools/linux_companion_check.py`)

With Docker Desktop: the shipped companion (`dist/grabdrop-cli`) runs in a Linux container
(eclipse-temurin:17-jre), pairs with a companion on this computer, catches all 84 formats byte for
byte, then pairs the other way and sends all 84 back. While Docker runs, this computer is on two
networks at once (its Wi-Fi and Docker's WSL network): a listener on the WSL side must hear the
companion's beacon, sent to every network's own broadcast address, while a beacon sent only to
255.255.255.255, as the companion did before, reaches the Wi-Fi only. The control: a packet
addressed to the WSL side is heard there. Result with the final companion: 11 of 11 (84 of 84 byte
for byte each way; container Ubuntu 26.04.1 LTS, OpenJDK 17.0.21). Docker's image was removed and
Docker stopped afterwards (`tools/out-v18-docker-cleanup.txt`).

## The 84 formats

| Kind | Fixtures |
|---|---|
| Images (14) | JPEG, PNG (two), GIF, BMP, WebP, HEIC, AVIF, TIFF, PSD, ICO, SVG, JPEG XL, and a JPEG misnamed `.docx` |
| Audio (11) | MP3 (with and without tags), M4A, AAC, WAV, Ogg, Opus, FLAC, MIDI, AIFF, AMR |
| Text (10) | Plain, UTF-16, JSON, HTML, XML, Markdown, YAML, empty, and two with tricky names |
| Video (9) | MP4, MOV, 3GP, MKV, WebM, AVI, MPEG-TS, MPEG, FLV |
| Archives (9) | ZIP, RAR, 7z, gzip, tar, bzip2, xz, Zstandard, JAR |
| Documents (5), spreadsheets (4), presentations (3), PDF (3) | DOCX, ODT, DOC, RTF; XLSX, ODS, XLS, CSV; PPTX, ODP, PPT; PDFs including a Unicode and emoji name |
| Other (16) | TTF, OTF, WOFF, WOFF2, Kotlin and TypeScript code, APK, EXE, EPUB, vCard, iCalendar, glTF binary, SQLite, PostScript, torrent, unknown binary |

## Beaming, no radio at all (`tools/beam_check.py`)

**1.4.1, November 24, 2026 (the build in `dist/`):** the debug build ran the whole check **45 of 45**
(`tools/out-beam-1.4.1-debug.log`): poured, phone A read phone B's key by light and sealed the beam for
it; phone B showed its key on its screen (read back from a screenshot), answered above hearing first
and audibly once a key round had to go again, and caught both items byte for byte; the desktop decoder
opened them with the key and a bystander's read opened nothing. The release build ran **30 of 30**
(`tools/out-beam-1.4.1-release.log`). Core logic 348 and app logic 79 tests pass, the desktop companion's
7 too, all run after the last change. These runs were started by Gemini, which made the 1.4.1 fixes
(listed in the README), and were read and checked here; the changes themselves were reviewed line by
line, all but the network code (`Discovery.kt`, `NodeController.kt`), whose earlier version was not kept
to compare with. This check, being radio-free, does not exercise that code; the network end-to-end check
(`tools/e2e_emulator.py`) does, and on 1.4.1 it passed **46 of 46** on the debug build and **40 of 40** on
the release build (`tools/out-e2e-1.4.1-debug.log`, `out-e2e-1.4.1-release.log`): discovery, pairing with
matching codes, text, photos, links, a hand grab and a hand catch, all 84 formats both ways byte for byte.
Phone B took about 80 s to catch here (40 s on an idle computer): the computer was busy.

Added after 1.4.1 (`BeamLoopTest.aFixedFocusFrontCameraAHandsLengthAwayStillGetsTheBeam`, run on its own,
November 24): the pour puts phone B's front camera about 15 cm from phone A's screen, and most front
cameras are fixed-focus, sharp from about half a metre. Worked out for a 3 mm f/2.2 lens, the blur there
is about 4 camera pixels against starting cells of about 5. In the camera simulator the beam reads at
that blur as fast as with a sharp camera (17 frames), and with half as much blur again still reads (29
frames) without needing larger cells: the pour's distance is inside the beam's range. A worked estimate
and a simulation, not a measurement: the two-phone run will say.

Photos are made smaller on the phone before they are beamed (`BeamShrinkTest`, run on the Android 16
emulator, 4 of 4, November 23): a 4,000 by 3,000 camera photo of several MB beams as a 1,920 by 1,440
JPEG under a third of its size; a photo taken sideways (EXIF orientation 90) arrives upright; an opaque
PNG screenshot becomes a JPEG; small files, PDFs, GIFs, unreadable files and pictures with see-through
pixels are left as they are. The first run found that an opaque PNG was refused as "transparent"
(Android keeps an alpha channel on PNGs whose every pixel is solid, so most screenshots would never have
shrunk): pictures are now judged by their pixels.

A photo (`right_hands.jpg`, 54,887 bytes) goes from one phone's screen into another phone's camera.
Both phones have airplane mode on and Wi-Fi, mobile data and Bluetooth off, and that is checked, not
assumed: `airplane_mode_on` is 1, `cmd wifi status` says Wi-Fi is disabled, `bluetooth_on` is 0, no
network of any kind is up in `dumpsys connectivity`, and the emulator has no NFC at all.

1. **Phone A** (GrabDrop_API_36 on port 5560) has the photo and a text file staged together. A closing
   hand grabs them (pictures of an open hand and a fist played in place of its camera, the debug build's
   stand-in used by the hand tests), and with no network Home says to turn it over the other phone.
   Turned face down (the emulator's accelerometer), it starts beaming both by itself. The screen is
   grabbed while it beams (`adb exec-out screencap`: exactly the pixels on the glass). The beam is
   private (sealed, PROTOCOL.md 11f). An emulator hears nothing, so the debug build is told it heard
   the nine chimes of a test key, as phone B would chime its own, and must seal the beam for that key.
   Then a 12-megapixel photo is staged and beamed with the Beam button: it must beam as a smaller copy
   and say so; after **Original**, whole (phone A's debug log gives the size of each beam it starts);
   with two different keys heard, it must stop; and with none heard, it must offer to go without
   privacy and, tapped, beam it open.
2. **This computer** catches the items from those grabs with the desktop decoder (`grabdrop
   beam-read`), given the test key's secret (`--key`), byte for byte: an independent reader of the
   app's frames. Then again without the key, as a bystander who filmed the screen: it must rebuild the
   ciphertext and open nothing.
3. **Phone B** (the same AVD rebooted, the grabs as its front camera's video, as a phone lying face up
   sees one held face down above it) is not touched, except that it is opened with the test key's
   secret (the one-time key it would have chimed). With no network its front camera watches for a
   beam; it notices this one and catches it by itself through Android's camera service (CameraX,
   1280x720 frames), chimes its key, opens the sealed beam, saves the items, and plays its "caught it"
   chime; the saved files are pulled and compared.

What the emulator cannot show is the sound between two phones: the key chimes and the answers are
covered by the sound simulation (`ChimeTest`) and by `beam_phones_check.py` on two real phones.

Result, November 23, 2026, the final build (1.2.0) in one run: **41 of 41**, a hand grab and no taps
(`tools/out-beam-final.log`, kept as `out-beam-final-private.log`). Phone A was grabbed by the closing
hand, said to hold it face down a hand's length above the other phone, and beamed both items sealed when
turned face down (a grid of 79 by 150 cells, 10 codewords a frame, 20 frames a second, 286 symbols),
sealed for the key it was told it heard. The 12-megapixel photo (7.5 MB) beamed as a 410 KB copy, whole
after Original, stopped when two keys were heard, and with none heard was offered and then beamed
without privacy. The decoder given the key caught both items from 30 of 30 frames; without it, it
rebuilt the whole ciphertext and opened nothing (locked, no file saved). Phone B, whose front camera only
watched for a beam (a colour look every 150 ms, no hand model, to spare the battery), noticed it 6 s
after the app opened, took the camera over from the hand camera with no refusal, chimed its key (9
chimes) and had both items 92 s later; it chimed "seen" (6.3 camera pixels a cell) and, once both were
saved, "caught it". The photo landed in Pictures/GrabDrop and the text file in Download/GrabDrop, byte
for byte. (The emulator reads a few camera frames a second, its video held each grab 1.2 s, and the key
records come in every fourth frame, so phone B's 92 s says little about a phone's speed; see the
estimate in the README.) The computer was loaded: 40 grabs took 81 s.
The release build (1.2.0, minified, no debug hooks) ran with a photo shared from the gallery instead of
a hand grab. It cannot be told it heard a key, so after its own offer it was sent without privacy:
**30 of 30** (`tools/out-beam-final-release.log`, its x86_64 split; the arm64 file in `dist/` is the
same build for phones). Phone B noticed the beam 4 s after opening and had the photo 38 s later, byte
for byte; the decoder read it from 28 of 28 frames.
The build before the private beam (1.1.0) ran the same flow open, 36 of 36: decoder 31 of 31 frames,
phone B noticed the beam 6 s after opening and had both items 40 s later. That run's log was
overwritten by the next run; these numbers were read from it at the time. The shipped 1.1.0 release
build (minified, no debug hooks) ran it with a photo shared from the gallery instead of a hand grab:
**29 of 29** (`out-beam-final-release-1.1.0.log`, its x86_64 split; the arm64 file in `dist/` is the
same build for phones).
Earlier runs on the way: the first private run, 30 of 40, on a computer so loaded that 17 grabs took
79 s and held too few records to rebuild the photo (`out-beam-final-sealed-slow-host.log`; the capture
now goes on until it has 40 frames); a four-line header, 36 of 36 but 9 codewords a frame
(`out-beam-final-four-line-header.log`); the camera fix before the Original check, 34 of 34
(`out-beam-final-camera-fix.log`); the first run at 20 frames a second, 26 of 31, the catching camera
refused (`out-beam-final-20fps-camera-race.log`); at 15 frames a second, 33 of 33
(`out-beam-final-15fps.log`); before the battery change, 33 of 33
(`out-beam-final-hands-before-battery.log`); one photo with no taps, 32 of 32
(`out-beam-final-zero-tap-single.log`, whose phase 3 title still says "back camera", a stale line since
fixed); with taps and phone B's back camera, 31 of 31 (`out-beam-final-before-zero-tap.log`).

Found by this test and fixed:
- Reading a camera frame took 0.5 to 1 s on the emulator (three buffer reads a pixel); reading whole
  rows brought it to 25 to 30 ms, about 25 times faster.
- Android's question for the microphone covered the middle of the beam as it opened; the screen now
  asks first, with a line saying why, and starts beaming once answered either way.
- `pm clear` takes back the permissions, so a dialog covered the screen: the test grants them again.
- The beam view painted white past its own edges (inside Compose a canvas can reach beyond the view),
  wiping out the header above it: what is beaming, the estimate and the Done button. The tests passed,
  because they read the screen's accessibility tree; a look at the screenshot showed it. The view now
  paints only its own rectangle and is clipped to its bounds, and the test counts dark text pixels in
  the header band of the screenshot (the old screenshot fails that count, the fixed one passes).
- `adb screenrecord`'s encoder stalls on a loaded emulator (one recording held 4 frames in 1 s), so
  the test grabs exact frames instead.
- The emulator's video camera draws the video like a picture in a virtual room, turned a quarter turn
  and only partly in view, so corners went missing. Measured with a marked test pattern
  (`tools/out-beam/calibration/`), the camera video now places phone A's screen where that camera
  sees it whole.
- The catching phone's camera could refuse to start (November 23, `out-beam-final-20fps-camera-race.log`,
  26 of 31): the hand camera that noticed the beam still held the camera when the catch screen asked
  for it, and Android gives one camera to one set of uses at a time ("no supported surface
  combination"). Which side went first was a race that every earlier run had won. The catch screen now
  has the hand camera let go first and asks again for up to 2 s if the camera is still busy; a hand
  camera start overtaken by a stop no longer takes the camera late; and the test looks for a camera
  error on the catch screen.
- **Original** (beam the full photo instead of the smaller copy) changed the header but kept beaming
  the smaller copy: the beam view is made once, so a new beam on the same screen reused it. Each beam
  now gets a screen of its own, and the test stages a 12-megapixel photo, checks that it beams as a
  smaller copy, taps Original and checks that the full file is what is beamed.
- The beaming screen redrew itself on every frame (a frame counter in the header) and its header
  changed height when that text wrapped, which resized the beam under it and started its frames over
  in a new grid (79 by 153 cells, then 79 by 150, in one run). The header is now three lines high
  whatever it says, most important words first, and the counter is gone. (Four lines were tried first:
  the beam lost 7 rows and carried 9 codewords a frame instead of 10, about a tenth slower.)
- With no network, Home's hint now says how far to hold the phone (face down, a hand's length above the
  other one), since a front camera cannot read a screen pressed against it. A hint that long would not
  fit the two lines left between the Beam and Grab buttons (worked out from the layout, not seen on
  screen), so it has a line of its own under them (`tools/out-beam/screens/0-phone-a-staged.png`).

An independent review of the private beam (November 23, a separate reader) found no fault in the
cryptography (X25519, HKDF, AES-GCM and their tests) and eight problems around it:
- an impostor nearby who chimes its own key before the real phone does, while filming the screen, gets
  the item (the first key heard is wrapped; the second only stops the beam). A limit of answering by
  sound, not fixed: PROTOCOL.md 11f now says so plainly, and README says what private beams do not
  cover; the earlier text claiming the impostor would also have to silence the real phone was wrong;
- turning the phone forgot which key had answered (the screen's state was rebuilt): it now lives with
  the beam in the view model;
- a catch screen opened again made a new key, which the beaming phone took for a second phone: a
  catching phone now keeps its key for 10 minutes;
- anyone who heard a phone's public key could forge key records for it and so block or kill its sealed
  beam: the receiver now keeps up to 4 untried keys and tries each against the rebuilt ciphertext
  (`forgedKeyRecordsDoNotKeepTheRealKeyOut`);
- two phones that drew the same 4-bit tag jammed each other's key chimes: the listener keeps two
  values a part and tries the combinations (`twoPhonesWithTheSameTagAreBothHeard`), which also mends a
  misheard part;
- the desktop companion's size check ignored the 16 bytes sealing adds; two frame producers could
  overlap for a moment when the screen was rebuilt (the sender is now synchronized); and the protocol
  text said key records went in every frame where a frame holding one record carries one every other
  frame. Left as it is: frames made ahead and thrown away on a resize still count against the first 20
  key-record frames (a few at most; the key then comes every fourth frame anyway).

An independent review of the beam code (November 22, a separate reader with no part in writing it)
found ten defects, all fixed and covered:
- the catching phone chimed "caught it" before the item was checked and saved, so a failed save left
  the beaming phone believing it was delivered: the chime now waits for the save;
- the receiver's memory had no bound (each stored equation kept its unknowns in a set of boxed numbers,
  and nothing capped how many it kept): now compact arrays, at most twice as many as the unknowns, and
  blocks allocated as their records arrive. The test for it then showed that a receiver joining after
  the data symbols of a large block went by needed about 2.2 k symbols, half of them dense ones it could
  not use; dense repairs now thin out after the first 1.5 k (measured before choosing, on four policies);
- closing the catch screen before the camera was ready left the camera open: no longer;
- "grow" could reach cells so large that a small or turned screen held no whole codeword: cells now
  stay within what the screen can carry;
- a large file was read whole before any size check, on the way to a crash: the size is checked first
  and the reading and packing happen off the main thread;
- turning either phone lost the beam (a new stream on the sender, an empty catcher on the receiver):
  both now live in the view model;
- the microphone could not start again after a read error; the in-view clock never reset, so a
  colourful scene seen earlier could set off a "grow" the moment the beam appeared; a refused camera
  left a black screen (it now explains and offers the settings); and the computer's beam window
  accepted cell sizes that broke its own loop.

`python tools/beam_check.py --reuse-grabs` reruns the decoder's and phone B's side on the last grabs.
On two real phones: `python tools/beam_phones_check.py --a SERIAL --b SERIAL [--airplane]`. It changes
no phone setting (switch airplane mode on yourself for the proof; `--airplane` then requires it), asks
the person to hold phone B to phone A's screen, and checks the photo, the speed, and that phone A heard
phone B's chime.

## Not covered yet

- **One unexplained stop.** In the last round, one end-to-end run (the shipped APK with animations
  on, the fifth run in a row on one emulator boot) stopped at the shared-link step: the link was on
  screen, but the test never found the Grab button in 30 seconds. Two reruns on a fresh boot passed
  40 of 40. The one theory that fitted, the hand model grabbing the link from the emulator's built-in
  camera scene, was refuted: in 12 minutes of that scene with a link staged, the model never saw a
  hand and nothing was grabbed (for the last 2 minutes the app was also confirmed asking for a hand
  with the camera open: `tools/out-v16-false-grab-runs.txt`). The test now saves a screenshot and
  the screen's texts whenever a button it needs is missing, so a repeat will explain itself.
- **More phone models, and a real dim room.** One phone model (the Xiaomi above) has run the
  real-phone checks. `HandConditionsTest` measures the hand model on darkened, grainy and smeared
  pictures, but a real phone's camera in a dim room or with fast motion is untried; a debug build
  logs every frame's hand reading, numbers only, for tuning: `adb logcat -s GrabDropHands`.
- **Two physical phones.** A real phone and an emulator running GrabDrop work together (above), but
  two physical phones have not been tried, nor discovery between two copies of the app: beacons and
  DNS-SD cannot cross the emulator's NAT, so the two copies were added by address. A real hotspot
  with no internet needs a second phone as well; the emulator's Wi-Fi without internet stands in.
- **Mobile data on a real phone with its Wi-Fi off.** Keeping off mobile data with the Wi-Fi off,
  and on a Wi-Fi without internet, was checked on the emulator. The real phone ran the final build
  with its Wi-Fi on (0 bytes of mobile data); switching a phone's Wi-Fi off is its owner's call,
  and the tests change no phone settings. The real phone's hand steps ran on November 11's build
  only (the camera and hand code did not change since).
- **A VPN, beyond the emulator test above.** Untested: a VPN on a real phone; a phone hosting the
  hotspot with a VPN up (traffic to its hotspot clients is left to the system, since no app can tie a
  socket to a hotspot, and a VPN that captures local traffic may take it into its tunnel); and
  DNS-SD, which is Android's own service and picks its interfaces itself. Under a VPN that allows no
  way around it GrabDrop sends nothing, but does not yet tell the person why.
- **An IPv6-only Wi-Fi.** GrabDrop's beacons and addresses are IPv4, so on a Wi-Fi with no IPv4 it
  says to join a Wi-Fi.
- **A phone that never stops hopping between networks.** GrabDrop rides through a phone leaving the
  network for a few seconds (offers retry at its newest address; the core tests cover it), but the
  final phone runs used a phone pinned to one network: while it hopped every few seconds, nothing
  could reach it directly for seconds at a time.
- **The camera on Android 9.** With the Android 9 image, the emulator dies or freezes the moment any
  app opens the camera, whatever feeds it: the emulated scene, an image file, the computer's real
  webcam, with software or GPU graphics. Its own log named the cause at the time (that log was not
  kept): "convert_to_i420: Could not convert from BGR4 to I420", then "FATAL | Unknown format:
  0x18" (emulator 37.2.12 cannot produce the frame format that image's camera driver asks for). So on Android 9 the end-to-end test ran
  with no camera at all. The hand model itself does run there (`HandModelTest`).
- **A physical phone on Android 8 or 9.** Both ran on emulators only. Hand gestures need Android 9
  or newer (see Android 8.0 above).
- **No shared network at all, on real phones.** Since November 14's build, phones on Android 13 or
  newer link up over Wi-Fi Direct when they share no network. Its rules run on this computer
  (`DirectPlanTest`, including two simulated phones that always end in one group whoever starts
  first), but Wi-Fi Direct needs two radios: the emulators here cannot form a group, and this
  computer had too little free memory for two of them in any case. `python tools/two_phones_check.py
  --a A --b B --direct --speed 200` is the run that proves it; until its log is recorded the link is
  built, not shown. Phones on Android 8 to 12 still need a shared Wi-Fi or a hotspot.
- **Beaming on real phones.** The beam has run between two emulators and through a simulated camera,
  not yet between two physical phones: a real lens, hand shake, a screen's flicker, real light. Nor has
  the chime crossed a real room from one phone's speaker to another's microphone (the emulators run
  with no audio device, so they never open this computer's microphone), so the closed loop, which
  rides on the chime, is shown only in simulation. A computer's screen beaming to a phone (`grabdrop
  beam`) and a phone beaming to a computer's webcam (`grabdrop beam-read --raw`) are untried too.
  Catching by itself uses the front camera, and many front cameras are focused for a face at arm's
  length, not a screen a hand's length away: whether the beam reads that close, or needs the loop's
  "grow", is for the phones to say.
- **The desktop companion on macOS.** It is plain Java with the standard launch scripts; it has run
  on Windows and, in a container, on Linux.
