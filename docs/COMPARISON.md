# GrabDrop next to the video it takes after

The request pointed at a post on X by Rodrigo (@rodrigotuitta), "A China já tá em 2050" ("China is
already in 2050"), posted November 9, 2026: a 24-second video (23.8 s by the post's own data, 720 by
898) filmed at a phone counter in a shop (the display cards read "nova", Huawei's phone line). The
post was opened again on November 11, 2026, and the video was gone through second by second for this
page. Its frames were used only on this computer, for the
hand-frame test in [TESTING.md](TESTING.md); they are not part of the project.

## Step by step

| In the video | In GrabDrop | Tested by |
|---|---|---|
| 0 to 2 s: a selfie is taken on a phone standing on a display stand. | **Camera** takes a photo and stages it. **Photos**, **Files**, **Text** or Share > GrabDrop stage anything else, several items at once. | End to end: a typed text, a photo shared from the gallery, a shared link, 84 files at once |
| 6 to 8 s: an open palm faces that phone, about a hand's length away, fingers up. | The front camera watches while something is staged, held or offered. An open palm (at least three fingers straight, none curled) held for 200 ms arms the grab: the card glows orange and the hint says "Now close your hand." Standing or flat, palm or back of the hand. | Live camera check, phase 1: a still open hand arms the grab and in 15 seconds never grabs. Pose tests on real photos and 500 simulated viewpoints |
| 9 to 11 s: the hand closes into a fist. | A fist held for 120 ms, within 1.2 s of the open palm, is a grab. The item is held for 20 seconds and offered to every paired phone nearby at once. | Live camera check, phase 2: grabbed about 7 s after the item appeared, camera start-up included. End to end with MediaPipe's photos and with this video's frames |
| 12 to 14 s: the fist moves to a second phone. | Every phone it was offered to shows a catch sheet ("... is holding something for you") with a countdown, and starts watching for a hand. | End to end: the catch sheet appears |
| 15 s: the hand opens over the second phone. | A fist held for 100 ms, then an open palm held for 150 ms, catches it. The first phone to catch it wins and the others are told. Opening the hand over the first phone instead puts the item back. | Live camera check, phase 2: caught 1.8 s after the sheet appeared in November 12's run (2.1 to 5.1 s in November 11's; the hand video loops, so it depends on where the loop is). On a real phone (November 11's build): a real hand caught it with no finger on the screen. `GestureRoutingTest`, `NodeTest` (first catch wins) |
| 16 to 19 s: a circular progress ring fills on the second phone. | A ring fills, with the percentage, the speed and the item being received. | End to end, screenshot `09-receiving` |
| 20 to 23 s: the selfie appears full screen on the second phone. | What was caught opens on the second phone and is saved where the rest of the phone finds it (photos in Pictures/GrabDrop, documents in Download/GrabDrop). | End to end: all 84 formats arrive byte for byte and land in the right folders. Two copies of the app: the whole grab-and-drop by hand, app to app, for documents and all 84 formats each way |

## Where GrabDrop differs

- **Any file, not only a photo.** The video moves one photo. GrabDrop moves photos, videos, audio,
  documents, archives, apps, text and links, several at once; 84 formats are checked byte for byte
  in both directions. Between two copies of the app (the final build, on two emulators), a closing
  hand grabbed PDF, Word, Excel and PowerPoint files and an opening hand caught them, and then all
  84 formats went each way the same way, byte for byte (`tools/two_emulators_check.py`, 37 of 37).
- **How the phones connect.** The video does not show it (Huawei's phones are said to use their
  own distributed soft bus). GrabDrop connects app to app, encrypted with TLS: no internet, no
  Bluetooth, no server in between, and never over mobile data, even when Android sends everything
  else that way because the Wi-Fi has no internet (checked on the emulator). Over a Wi-Fi both phones
  are on, or one phone's hotspot; and since November 14's build, with no network at all: phones on
  Android 13 or newer open a Wi-Fi Direct link between themselves (Wi-Fi only has to be switched
  on), set up so that no dialog should need accepting, and everything else runs over it unchanged (PROTOCOL.md, 2a). That
  link is built and its rules are tested on this computer; whether it forms on two real phones is
  the open check in [TESTING.md](TESTING.md#not-covered-yet) until that run is recorded.
- **No radio at all.** Since November 22's build, a staged item can also be beamed: the phone's
  screen shows it as a stream of coloured frames and the other phone's camera reads them (**Beam** and
  **Catch beam**), with Wi-Fi, Bluetooth and NFC all off, in airplane mode. The catching phone answers
  with a short chime the beaming phone hears, so it knows the item arrived and packs its frames tighter
  for a camera held close (PROTOCOL.md, sections 11 to 12a). Shown on emulators and in simulation; two
  real phones are the open check ([TESTING.md](TESTING.md#not-covered-yet)).

## What came before the beam

Searched on November 22, 2026 (web searches of the literature; search snippets and abstracts, not every
full paper):

- **Screen to camera, one way:** COBRA (colour barcode streaming between phones, MobiSys 2012),
  RainBar, HiLight (data hidden in screen content, MobiSys 2015), dynamic QR systems, and the open
  libcimbar (fountain codes and Reed-Solomon over a camera; about 106 KB/s from a computer monitor to a
  phone, by its own measure). GrabDrop's frame format, fountain code and Reed-Solomon records belong to
  this family.
- **Both ways by light:** CamTalk (two phones face to face, front cameras and screens) and SBVLC (a
  duplex barcode channel between phones, for security), about a decade ago.
- **Adapting the rate by feedback:** MAMBA adapts frame rate and length over a two-way link, SoftLight
  adapts over screen-camera links, and a patent describes feedback and rate control modules. Their
  feedback travels by light (front cameras, light sensors).
- **Light and sound together:** AIRCODE (NSDI 2021) sends a video's frames with an inaudible audio side
  channel, both from the screen's device to the camera's. Dolphin (MobiCom 2016) hides data in audio
  between phones, sound only.

What GrabDrop adds: sound in the other direction. The catching phone, whose screen faces away, answers
by chime: that it sees the beam and how large its cells look through the camera, that it cannot read
them, that it has the whole item. The beaming phone resizes its cells mid-stream on those answers (each
frame describes its own grid) and stops when it hears "caught it". These searches found no screen-camera
link acknowledged or steered by sound from the receiver; that is the absence of evidence from a handful
of searches, not proof that none exists.

Sources:
[CamTalk: reliable and bidirectional camera-display communications](https://www.researchgate.net/publication/305908422_Reliable_and_bidirectional_camera-display_communications_with_smartphones) ·
[COBRA](https://dl.acm.org/doi/pdf/10.1145/2307636.2307645) ·
[SBVLC](https://eprints.lancs.ac.uk/id/eprint/79109/1/TMC.pdf) ·
[SoftLight](https://www.researchgate.net/publication/305705797_SoftLight_Adaptive_visible_light_communication_over_screen-camera_links) ·
[RainBar](https://www.researchgate.net/publication/283877651_Rain_Bar_Robust_Application-Driven_Visual_Communication_Using_Color_Barcodes) ·
[HiLight](https://www.cs.dartmouth.edu/~xia/papers/mobisys15-hilight.pdf) ·
[AIRCODE](https://usenix.org/system/files/nsdi21-qian-kun.pdf) ·
[Dolphin](https://cse.buffalo.edu/~lusu/papers/MobiCom2016.pdf) ·
[libcimbar](https://github.com/sz3/libcimbar) ·
[screen-to-camera channel characterization (2025)](https://arxiv.org/pdf/2506.23005)
- **Which phone the hand drops on.** The video's two phones are the only ones there. GrabDrop offers a
  grab to every paired phone nearby in advance, so the drop is instant, and the phone whose camera
  sees the carried fist open is the one that catches. Since November 14's build, when two phones see
  it at once (side by side, or a second person's hand over another phone), the phone that grabbed
  waits a quarter of a second and gives it to the one that clearly saw it better: the hand larger in
  its frame (the phone it is over), or the hand that matches the grabbing hand: its shape (finger and
  palm proportions measured by both cameras) and its look (the sleeve or forearm just past the wrist
  against the palm's own colour, which survives the change of camera). Neither tells every two
  people apart, so they only break such ties and never refuse a catch. Reports on Huawei's feature
  say the transfer can fail when two devices detect the gesture at once; that case is exactly the one
  GrabDrop's catch window settles.
- **Pairing once.** Two phones confirm a six-digit code once, so only phones you trust can offer
  you anything (Settings can open it to everyone nearby for 10 minutes). The video shows no
  pairing; shop demo phones are presumably set up together.
- **Not one brand.** Any Android 8.0 or newer phone (hand gestures need Android 9 or newer; on
  Android 8 the buttons do the same), plus a desktop companion for computers.
- **Buttons too.** Grab, Catch and Put it back are also buttons, for full hands, no camera or poor
  light.
- **Where it was shown.** The right-hand column ran on emulators, with a camera showing photos and
  a video of a hand, and with this computer's real webcam. On a real phone (a Xiaomi on Android 16,
  November 11's build), the phone's own camera saw a real hand grab and catch, over a real Wi-Fi
  router, with no finger on the screen. November 12's build, with its network change, ran on the
  same phone on November 14 (discovery, pairing, all 84 formats both ways, no mobile data: 35 of 35,
  without the hand steps); two physical phones together and a physical Android 8 phone are untried
  ([TESTING.md](TESTING.md#not-covered-yet)).
