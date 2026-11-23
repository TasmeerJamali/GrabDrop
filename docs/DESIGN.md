# How GrabDrop works

## The pieces

| Module | What it is | Runs on |
|---|---|---|
| `core/` | Everything that is logic: the protocol, TLS and pairing, the transfer engine, gesture recognition, file typing and naming. Pure Kotlin, compiled against the Java 8 API so it runs unchanged on Android 8.0. | Android and desktop |
| `app/` | The Android app: camera and hand tracking, discovery, storage, notifications, the interface. | Android 8.0 (API 26) and newer |
| `cli/` | The desktop companion: receive into a folder, send files or text, pair, probe. It is also how the end-to-end tests drive the phone. | Any computer with Java 17 |

## The gesture

The video GrabDrop takes after (phones standing upright on display stands in a shop) shows a selfie
taken on one phone, an open palm held up to that phone and closed into a fist, the fist carried to a
second phone and opened there, and the photo appearing on the second phone. GrabDrop works the same
way, with the phone standing up or lying flat: what matters is that the palm faces the screen. Doing
that reliably comes down to three stages, each tested separately and together.

**1. Seeing the hand.** The front camera delivers frames to Google MediaPipe's hand landmark model
(the float16 Hand Landmarker, about 20 frames a second, entirely on the phone). Frames are rotated
upright first, so the model always sees the hand the right way up. The model returns 21 points
per hand.

*Android 9 or newer.* MediaPipe's native library calls `aligned_alloc`, which Android's C library
only has from Android 9: on Android 8.0 and 8.1 it cannot even load ("cannot locate symbol
aligned_alloc", found by the Android 8.0 test run). GrabDrop still installs and works there, but
it knows up front that gestures cannot run: it never loads MediaPipe or opens the camera for them,
says "Hand gestures need Android 9 or newer. Use the button.", and the buttons do everything
(`HAND_GESTURES_SUPPORTED`, `GestureSupportTest`, which also fails if a future MediaPipe starts
loading on Android 8).

**2. Open, fist or neither** (`core/.../gesture/PoseClassifier.kt`). For each of the four fingers:
how much the middle and end joints bend, and how far the fingertip reaches from the wrist compared
with the middle joint. A finger is *extended* when it is nearly straight and reaches well past its
middle joint, and *curled* when it bends hard or folds back. **Open palm** means at least three
fingers extended and none curled; **fist** means at least three curled and none extended. The thumb
is ignored, so a thumbs-up still counts as a closed hand. Angles and ratios do not depend on the
hand's size, distance or which side of the phone it comes from, so one set of thresholds works
everywhere. On real photos straight fingers bend at most 7 degrees and reach 1.32 or more, while
curled ones bend 108 degrees or more and reach 0.77 or less; the thresholds sit far from both.

*A decision made from evidence.* MediaPipe offers two sets of points: image points, and an estimated
3D "world" version. The first version of GrabDrop used the 3D points. On the device test photos
that made one hand's open palm read as "not open": the 3D estimate bent its straight index finger by
70 degrees, while the image points put it at 4 to 7. The mirror image of the same photo read fine,
so the fault followed handedness, and every open palm of that hand would have failed. The classifier
now decides from the image points and uses the 3D estimate only as a one-way tie-breaker: it may
confirm that a finger the image left undecided is straight, never overrule a clear reading. Both
the failing photo's real landmarks and that rule are locked in by tests
(`realHandsCapturedOnAPhone`, `theThreeDimensionalEstimateCannotOverruleTheImage`).

**3. The gesture itself** (`core/.../gesture/GestureEngine.kt`). A state machine turns per-frame
readings into exactly two events. **Grab** is an open palm held for 200 ms, then a fist held for
120 ms, within 1.2 s. **Release** is a fist held for 100 ms, then an open palm held for 150 ms.
A three-frame majority vote removes single-frame misreadings, hands too small in the frame (too far
away, adjustable in Settings) are ignored, and events are at least 800 ms apart. If the camera
stalls or the hand briefly leaves view, the gesture still counts only when its two halves fall
within the 1.2 s window.

**The screen stays on while a hand is expected.** The camera only runs while the screen is on, and a
phone's screen timeout can be as short as 15 seconds, so GrabDrop keeps the screen on while
something is held or being offered (about 20 seconds each), while a drop is arriving, and for two
minutes after something is staged. After that the phone's own timeout applies again, so a
forgotten item does not keep the screen and camera going (`ScreenAwake.kt`, `ScreenAwakeTest`; the
end-to-end tests read the window's keep-screen-on flag from Android itself).

**Two phones side by side.** A phone's wide front camera can also see the hand open over the phone
next to it. Opening the hand over a phone that is offered something always means "catch". Over the
phone holding the item it means "put it back", but only after a 0.6 s grace period: if the
neighbour's catch arrives in that time, the catch wins (`GestureRoutingTest`).

**How well it works.** Whole gestures were simulated frame by frame from 500 viewpoints a person's
hand can take in front of a phone, standing or lying flat (palm or back of the hand towards the
lens, tilted up to 60 degrees, from any side, hand sizes from small to large, 10 to 25 cm away,
with sensor noise):

| | Grab fires once | Release fires once | Hand held still fires nothing |
|---|---|---|---|
| With the 3D tie-break | 500 of 500 | 500 of 500 | 2,000 of 2,000 |
| Image points only (if the 3D estimate were useless) | 490 of 500 | 489 of 500 | 2,000 of 2,000 |

The synthetic 3D points are exact, so the first row is a best case; the second row is the floor.
The rare misses are relaxed, slightly curved hands tilted steeply very close to the lens. Nothing
ever fires by accident. On real photos through the real model on the phone, every hand, at every
rotation, mirrored or shrunk to a third of its size, is read correctly (`HandModelTest`).

The whole chain runs in the real app too. In the end-to-end test, pictures of an open hand and then a
fist are played in place of the camera through the live path (the model in live-stream mode, the
classifier, the gesture engine, the app's gesture handling), and the staged item is grabbed and
reaches the other device without a tap; a fist then an open hand catches an 84-file drop the same
way. The same test passes with frames taken from the original video.

The camera itself is in the loop in the live camera check (`tools/live_camera_check.py`): the
emulator's camera shows a photo of an open hand, then a video of the hand opening and closing, and
the release build, which has no test hooks, has to react through CameraX like on a phone. It sees
the open palm and waits, grabs nothing while the hand stays still, grabs once the hand closes
(about 7 s after the item appeared, camera start-up included) and catches a drop when a fist opens
(2 to 4 s after the catch sheet appeared). With the computer's real webcam as the camera, a real
hand that came into view was read as fist and open palm (134 of 137 frames that passed the model's
hand-presence threshold) and its grabs and releases fired by the same rules, while minutes with no
hand in view fired nothing.

What has not been done yet: a physical phone's camera, with its focus, exposure and the motion blur
of a real hand closing quickly.

## Moving the bytes

The protocol is specified in [PROTOCOL.md](PROTOCOL.md). The decisions that matter most:

- **No servers.** Phones talk directly over the local network, so nothing depends on an account or
  an internet connection.
- **Trust is a key, not a name or an address.** Every connection is mutual TLS; a device is the hash
  of its public key, and pairing pins that hash. A device that changes keys is refused and the
  person is warned.
- **Pairing codes cannot be precomputed.** The six digits cover a random nonce from each phone,
  exchanged commit-then-reveal, so someone in the middle gets one chance in a million per attempt.
- **The phone the hand is over wins.** A grab is offered to every nearby paired device at once, so the
  catch is instant wherever the hand opens. Usually one phone catches and gets it at once. When the
  grab reached several and two catch within a quarter of a second (two phones side by side that both
  saw the hand open, or someone else's hand over another phone), the first still wins unless another
  clearly saw it better: the hand larger in its frame, or the hand's shape nearer the grabbing hand's
  (`CatchRanking`). The others are told who got it.
- **A hand's shape, measured honestly.** The print is 12 lengths from MediaPipe's landmarks (the five
  fingers end to end, the four long finger bones, the palm's width and edges) against the palm's
  length, with the camera's perspective undone using the lens's own focal length, as the median over
  the gesture's open-hand frames. Long spans only: a joint is placed within a few millimetres, a tenth
  of a fingertip bone. Measured (`HandPrintTest`): one real hand stays within 0.03 of itself as a
  camera sees it; on synthetic people seen as a phone sees a hand, a gesture is nearer the same hand's
  other gesture than a stranger's in 290 of 300 trials, but the distributions overlap. So it is a
  tie-breaker, never a lock.
- **A hand's look, too.** Besides its shape, each gesture carries how the hand looked just past the
  wrist (a sleeve, a cuff, a watch strap or the bare forearm) against the palm's own colour, per
  colour channel (`HandLook`). The ratio, not the colour: two phones' cameras see a room warmer or
  darker but scale both patches alike. On synthetic frames the same sleeve under another camera's
  light stays within 0.03 while different sleeves are 0.3 to 0.5 and more apart (`HandLookTest`).
  Fingernails, which the request suggested, face away from the camera when the palm faces it, as it
  does to grab and to drop; the sleeve is in view. A look counts for at most three steps, since a
  sleeve can leave one camera's view and not the other's.
- **No network needed (Android 13+).** Two phones with no Wi-Fi in common link up over Wi-Fi Direct:
  each advertises a small service record, the phone with the smaller id opens a group whose name and
  passphrase anyone can work out from its id (the group is only the wire; pairing and TLS decide who
  may send what), the other joins it by that name and passphrase (so no dialog should ask anyone), and the group's interface counts as local at once,
  so beacons, pairing and offers run over it unchanged. Phones on a shared Wi-Fi get 6 seconds to hear
  each other there first and never open a group for each other (`DirectPolicy`, `DirectLink`).
- **A grab follows a phone that blinks off the network.** Phones move between a router's 2.4 and
  5 GHz networks on their own, vanishing for a few seconds and often coming back at a new address
  (the test Xiaomi did it several times in one run). A grab in flight keeps offering itself to a
  device it could not reach, or whose connection broke unanswered, at that device's newest address,
  until someone catches it or it expires; a person's answer ("Not now") is final. The receiving
  phone shows a re-offered grab once, without flicker. Before this, a phone that blinked at the
  moment of the grab never saw it (`NodeTest`, the four tests after `lateJoinersCanBeAddedOnce`).
- **Found even when broadcasts are lost.** Wi-Fi broadcasts are unacknowledged and a dozing phone
  misses many of them, so a device that hears a beacon answers its sender directly. The desktop
  companion only broadcast and never answered; in one of the six real-phone runs the phone never heard it
  (the computer's broadcasts did leave on the right adapter). It now answers each phone it hears,
  and sends to every network's broadcast address, not just 255.255.255.255
  (`tools/cli_pairing_check.py`).
- **The local network only, even with mobile data on.** Android's default network is mobile data
  when the Wi-Fi is off, and usually also when the Wi-Fi has no internet (a hotspot with its own
  data off, an offline router) while mobile data has it. Sockets that simply follow the default
  network then leave over mobile data, or never reach the phone across the room. GrabDrop ties every
  connection, every beacon and every direct answer to the Wi-Fi or Ethernet network that reaches the
  other device. A phone's own hotspot, which no such network owns, is routed there by Android itself;
  an interface counts as one only after 5 seconds unowned, so a Wi-Fi coming up or going away is
  never mistaken for a hotspot. GrabDrop never counts mobile data or a VPN as the local network, even
  with the private 10.x address many carriers hand out, and it says to join the same Wi-Fi when
  there is none. It closes the other direction too: a connection that reached the phone over mobile
  data (where a phone can have a public IPv6 address) or a VPN is closed before the handshake, and a
  socket that cannot be tied to its network is not used at all. Found on November 12 on the emulator, whose mobile data happens to reach the
  computer: the build before sent a grab over mobile data without showing the advice, most likely
  kept beacons going over the mobile interface, and on a Wi-Fi without internet its grab did not
  arrive within its 20 seconds. The first fix still let 2,520 bytes out over mobile data, exactly
  40 beacons' worth, most likely through a subnet broadcast and a Wi-Fi in passing; Android's own
  traffic count caught them, and the final build used none. An
  independent review then found the rest: a VPN let an untied socket through, an empty network list
  fell back to counting every interface, the multicast group was joined wherever the default route
  pointed, and inbound connections were not checked (`tools/network_edges_check.py`;
  `LocalRoutesTest`; `NodeTest`, the three tests after `anOfferFollowsADeviceToItsNewAddress`). With
  a test VPN that captures every app's traffic, a grab still goes over the Wi-Fi when the VPN lets
  apps go around it, and GrabDrop sends nothing into one that allows no way around it
  (`tools/vpn_check.py`); there it cannot work at all, and it does not yet tell the person why.
- **Integrity per item.** Every item carries a SHA-256; a corrupt item is discarded without throwing
  away the rest.
- **Interruptions resume.** If Wi-Fi drops mid-transfer, Retry continues where it stopped (for two
  minutes), skipping what already arrived. Only the device that won the catch can resume.
- **Hostile peers do not break it.** Oversized frames, bad JSON, wrong identities, claims for offers
  that were never made, stalled connections, broken pairing exchanges: each ends that connection
  only, and the node keeps serving others (`NodeAbuseTest`). One address cannot hold more than 8
  connections (half-open ones included), an unanswered pairing request from a stranger never blocks
  the owner's own pairing, and a refused requester has to wait before asking again.

## Every format

A received item's type is decided by its bytes, not its name (`core/.../files/`): 84 real-format
fixtures (photos including HEIC, AVIF and RAW, video, audio, documents, archives, e-books, fonts,
3D models, apps, code, contacts, calendars) are checked byte for byte in both directions.

- **The bytes decide the family, the name decides the subtype.** A JPEG named `.docx` is a photo; a
  ZIP named `.docx` is a Word document; `app.ts` holding TypeScript is code, not an MPEG video.
- **Missing extensions are added**, including the right one for ZIP-based formats (a Word file sent
  as `letter` is saved as `letter.docx`).
- **Names are made safe**: no path tricks, no invisible direction-flipping characters, no names
  Windows or FAT storage would reject, at most 200 bytes, and duplicates become `name (1).ext`.

On the phone, items stream straight into the shared folders (Pictures, Movies, Music or Download,
each in a `GrabDrop` subfolder) as pending MediaStore entries: a half-received file never appears in
the gallery, and a cancelled one disappears. The folder follows the content, so a mislabelled file
cannot land in the wrong place. Text and links stay inside the app, ready to copy or share.

Android 8 and 9 have no pending entries, so there a file is received into `Download/GrabDrop`,
moved into its folder once complete, and announced to the media scanner. That needs both storage
permissions: Android 9 hides the shared folders from an app that holds only the write permission.
The storage dialog grants both together, but adb or device policy can grant one, so with either
missing the same folders are made inside the app's own storage rather than failing every catch.
(The end-to-end test found this: it had granted only the write permission.)

## Privacy

- No accounts, no servers, no analytics.
- Camera frames are analysed on the phone and never stored or sent.
- MediaPipe normally reports usage statistics to Google; GrabDrop ships it with that removed (see
  [third_party/README.md](../third_party/README.md)). The reporting library is absent from the
  build's dependency graph and from the app's code.
- Receiving is limited to paired devices unless the person opens it to everyone nearby for 10 minutes.
