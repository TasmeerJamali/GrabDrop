# GrabDrop protocol, version 1

How two GrabDrop devices find each other, prove who they are, pair, and move files. The reference
implementation is `core/src/main/kotlin/app/grabdrop/core/` (pure Kotlin, used unchanged by the
Android app and the desktop companion). Every rule below is covered by `core/src/test/`.

## 1. Identity

Each device has one long-lived EC P-256 key pair and a self-signed certificate. On Android the
private key lives in the Android Keystore and never leaves it.

- **Key hash:** SHA-256 of the certificate's SubjectPublicKeyInfo. This is the device's identity.
- **Device id:** the first 8 bytes of the key hash as 16 lowercase hex characters. Renaming a phone
  does not change it.

## 2. Discovery

Devices advertise themselves two ways; the app merges both, plus addresses typed in by hand.

**UDP beacon** every 2 s to port **47361**: through each Wi-Fi or Ethernet network to
255.255.255.255 and to multicast group 239.255.42.99 (some networks drop one kind or the other), and
on a phone's own hotspot to that subnet's broadcast address instead (no socket can be tied to a
hotspot; see below). The desktop companion sends to every network's broadcast address and to
255.255.255.255. A device that hears a new beacon answers that device directly at its port 47361, so
newcomers appear at once, and so a phone whose Wi-Fi drops broadcasts while it dozes still finds a
device whose own broadcasts it missed. Answers always go to port 47361, never to the port a beacon
came from.

On a phone, local means Wi-Fi, Ethernet or the phone's own hotspot, never mobile data or a VPN (even
with a private address, which many carriers hand out). Beacons, direct answers and every TCP
connection leave through a socket tied to the Wi-Fi or Ethernet network that reaches the other
device (Android's `Network.bindSocket`), from whatever port the system picks. So nothing is sent over
mobile data, and a Wi-Fi without internet keeps working while Android makes mobile data its default
network. A subnet broadcast cannot be tied that way (the kernel picks its interface from its own
table, and where mobile data shares the subnet, as on an emulator, it can pick mobile data), so a
Wi-Fi gets none; a broadcast frame reaches the same listeners either way. A hotspot's interface
belongs to no network an app can tie to: its subnet broadcast goes from the shared socket on port
47361, and connections to its addresses are left to the system, which routes them there. An
interface counts as a hotspot only after 5 seconds with no network owning it, so a Wi-Fi coming up
or going away is never taken for one. A device added by name is looked up on each Wi-Fi in turn,
never through mobile data; a literal address (IPv4, or IPv6 with its interface, as in fe80::1%wlan0)
is parsed by GrabDrop itself and never handed to a resolver. If a socket cannot be tied to its
network (the network just went away, or a VPN lets no app go around it), it is not used at all, and
an offer tries again later.

The other direction is closed the same way: an accepted connection stays only if it reached one of
the phone's own local-network addresses (Wi-Fi, Ethernet, a settled hotspot) or loopback, so nobody
reaches GrabDrop over mobile data (where a phone can have a public IPv6 address) or a VPN; it is
closed before the TLS handshake. A beacon is listed only if its sender is somewhere GrabDrop would
send to. The multicast group is joined on each local interface by name and joined again when a
Wi-Fi comes back (a Wi-Fi going away drops the membership), never on mobile data.

DNS-SD is done by Android's own service, outside GrabDrop's sockets: Android chooses which
interfaces it uses for it.

The beacon itself:

| Bytes | Field |
|---|---|
| 0-3 | Magic `GDB1` |
| 4 | Flags: `0x01` everyone-nearby mode, `0x02` receiving off |
| 5-6 | TCP port, big-endian |
| 7-14 | Device id (8 bytes) |
| 15 | Name length *n* (at most 63) |
| 16.. | Name, UTF-8, cut at a character boundary |

**DNS-SD** service type `_grabdrop._tcp`.

A beacon only says "try this address". Nothing is trusted until the TLS connection below.

### 2a. With no network in common: the direct link (Android 13 and newer)

Two phones that share no Wi-Fi (no router, no hotspot, no internet; Wi-Fi only has to be switched
on) make one themselves over Wi-Fi Direct, and then everything above and below runs over it
unchanged: the same beacons, the same TLS, the same pairing and offers.

- **Finding each other.** Each phone puts up a Wi-Fi Direct service record (DNS-SD over Wi-Fi Direct,
  readable before any connection) of type `_grabdrop._tcp`, named `GrabDrop`, with the TXT entries
  `v=1`, `id=<device id>`, `g=1` while it owns an open group (`g=0` otherwise) and `o=<owner's device
  id>` while it is in a group (its own or one it joined), and runs service discovery every 20 s (every
  60 s once linked; none while a group forms or a transfer runs). A record whose `g` and `o` disagree is
  ignored.
- **Who opens the group.** Only a phone worth linking counts: a paired one that has not been heard over
  a shared Wi-Fi for 30 s (or, while a phone has nothing paired yet, is open to everyone, or was asked
  to look for phones, any GrabDrop phone), and none during a phone's first 6 s, so phones on a shared
  Wi-Fi are heard there first. A phone that hears of a group (from its owner, or from any member's `o`)
  joins the one with the smallest owner id. Otherwise one phone leads, the smallest id among it and the
  phones it wants: the leader opens its group, and every other phone joins the leader's group by its
  name and passphrase without waiting to hear that it is open (a group owner busy on its own channel
  may not answer discovery), trying again with backoff until it is there. A leader that fails to open
  three times, or whose group three joins fail to reach, is passed over for two minutes. A failed
  attempt waits 3 s before the next, doubling up to 20 s.
- **Keeping and closing it.** A group stays while anyone is in it or a transfer runs. Empty, it gives
  way to a smaller id's group heard of, and closes 90 s after it opened or its last member left; it is
  not opened again for 60 s. If wanted phones were around and none joined, that counts as a failed open,
  and its owner tries the other phone's group every other turn (the other may have opened one that
  cannot be heard). A member leaves 30 s after its owner stops being worth linking (both on a shared
  Wi-Fi now, say), but not during a transfer.
- **The group.** Its name and passphrase follow from the owner's device id: `DIRECT-gd-GrabDrop-` and
  the first 8 hex digits, passphrase `grabdrop-` and the whole id. They are public on purpose, like a
  café's Wi-Fi with its password on the wall: the group is only the wire. Who may send to whom is
  decided by pairing, and everything on it is TLS, so a stranger who joins learns what one on a shared
  Wi-Fi would. Because both sides set the name and passphrase themselves (Android's
  `WifiP2pConfig.Builder`), no system dialog should need anyone to accept a connection (Android's documentation does not promise it; the two-phone run in TESTING.md is what shows it).
- **Its addresses.** Android gives every group 192.168.49.0/24, its owner 192.168.49.1. The group's
  interface counts as local the moment it is up (no 5-second wait as for a hotspot), so beacons go to
  its subnet broadcast and connections to its addresses are left to the system, which routes them
  there.
- **Hands off.** A Wi-Fi Direct group another app opened (a printer, a TV) is never touched, and no
  group of GrabDrop's is opened while it is up.

## 3. Connections

TCP to the device's port (the app prefers **47362** and falls back to any free port), then TLS:

- TLS 1.3, or TLS 1.2 when one side's platform lacks 1.3. Nothing older is ever enabled.
- Both sides present their certificate (mutual authentication). The TLS layer accepts any single
  self-signed certificate; identity is checked one level up, as follows.

**Hello.** The connecting side sends `hello`, the other side answers with its own:

```json
{"t":"hello","v":1,"id":"69697acca024d0c0","name":"Pixel 8","app":"1.0.0","purpose":"offer","port":47362}
```

`purpose` is one of `offer`, `claim`, `pair`, `probe`; `port` is the sender's own listening port
so the peer can call back.

The receiver of a hello refuses (`error` with code `identity`, then closes) when:

- the `id` is not the device id of the certificate the peer actually presented, or
- the `id` belongs to a paired device but the certificate's key hash differs from the one stored at
  pairing (the person is also warned: someone may be impersonating that device).

A `v` other than 1 is refused with code `version`.

## 4. Framing

Every message is a frame: `[type: 1 byte][length: 4 bytes, big-endian][payload]`.

| Type | Payload | Limit |
|---|---|---|
| 1 CONTROL | One JSON object, UTF-8, strictly parsed (no duplicate keys, no trailing data, depth limit) | 64 KiB |
| 2 DATA | Raw file bytes | 1 MiB (senders use 256 KiB) |

A frame over its limit, an unknown type, malformed JSON or a field out of range ends the
connection with `error` code `protocol`.

## 5. Pairing (`purpose: "pair"`)

Pairing records the other device's key hash in the trust store after both people confirm the same
six digits. A code computed from the two keys alone would be forgeable: the keys are public, so
someone in the middle could generate keys until two codes collide (about 2,000 tries). The code
therefore covers one fresh 32-byte random nonce per side, exchanged commit-then-reveal:

1. Initiator > responder: `{"t":"pair_commit","c":H("GrabDrop/SAS-commit/v1" || 0x00 || keyI || keyR || nonceI)}`
2. Responder > initiator: `{"t":"pair_nonce","n":nonceR}` (sent before the responder knows nonceI)
3. Initiator > responder: `{"t":"pair_reveal","n":nonceI}`; the responder recomputes the commitment
   and stops with `error` code `identity` if it differs (and warns the person).
4. Both show `code = first 8 bytes of H("GrabDrop/SAS/v1" || 0x00 || keyI || keyR || nonceI || nonceR)`
   as an unsigned integer modulo 1,000,000, zero-padded to six digits.
5. Each side sends `{"t":"pair","accept":true|false}` when its person answers. Both must accept.

`H` is SHA-256, keys are the 32-byte key hashes as seen through TLS, values are lowercase hex in
JSON. Someone in the middle has to fix its own nonces before learning the honest ones, so each
attempt matches with probability one in a million and every failed attempt shows two different
codes.

One pairing runs at a time (`error` code `busy` otherwise), except that a pairing the person starts
on their own device cancels an unanswered request from another one: anyone on the network can send
a request, and it must not lock the owner out. Each step of the exchange must arrive within the
handshake timeout (10 s) and the decision within 90 s. After a request from an address fails or is
refused, that address must wait 15 s before asking again (`busy` until then), so refusing a request
actually stops it.

## 6. Offering and catching (`purpose: "offer"`)

A grab creates one **offer** (up to 2,000 items) that the sender makes to every eligible device in
parallel, one connection each:

```
sender                                    receiver
  hello / hello
  offer {offer, count, bytes, kinds, label, thumb?, ttl, hand?, look?}  >
                                     <    offer_ack {ok, reason?}
        ... connection stays open while the offer lives ...
                                     <    claim {offer, have: [], hand?, reach?, look?}  (the person caught it)
  granted {offer, count, bytes}       >   or  denied {offer, reason, by?}
  file {i, name, mime, size, text}    >
  DATA frames ...                     >
  file_end {i, size, sha256}          >   (or file_abort {i, reason})
                                     <    file_result {i, ok, reason?}
  ... next item ...
  done {offer}                        >
                                     <    done_ack {ok: [indexes received]}
```

- **Eligible:** paired devices, plus unpaired ones only while the sender is in "everyone nearby"
  mode. A receiver refuses offers from unpaired devices unless it is in that mode itself
  (`offer_ack` with `ok: false`, reason `not_paired`), and refuses everything when receiving is off
  (`receiving_off`).
- **Who gets it.** An offer that reached one device goes to its first claim at once. One that reached
  several waits 250 ms after the first claim (the catch window): two phones side by side that both saw
  one hand open catch within about a tenth of a second of each other. The first claim still wins,
  unless another one in the window clearly saw the hand better: its `hand` print nearer the grabbing
  hand's (one step per 0.02 of print distance), its `look` nearer the grabbing hand's (one step per
  0.15, at most three) or its hand larger in its frame (one step per 15% of `reach`), the steps adding
  up to at least one. Each kind of evidence counts only when every claim in
  the window has it. A claim whose connection closed during the window is passed over; if every one
  did, nobody wins and the offer stays up. Every other device receives
  `withdrawn {offer, reason: "claimed", by: "<name>"}`, and a claim that arrives too late gets `denied`
  with the same reason. An offer put back or replaced between its claim and the transfer answers the
  winner `denied` with that reason and sends nothing.
- **Hand print.** `hand` in an offer is the grabbing hand's shape, in a claim the catching hand's: 12
  lengths (the five fingers end to end, the four long finger bones, the palm's width and two edges),
  each as the natural log of its ratio to the palm's length (wrist to the middle knuckle), times 2,000,
  rounded to a signed 16-bit big-endian integer, all 24 bytes in base64 without padding. Measured from
  the camera's landmarks with the perspective undone, as the median over the open-hand frames of the
  gesture. `reach` is the catching hand's size in the frame in thousandths (0 to 1000). `look` is how
  the hand looked just past the wrist (a sleeve, a cuff, a strap, the bare forearm) against its own
  palm: per red, green and blue, the natural log of the ratio of the two patches' median colours,
  times 1,000, signed 16-bit big-endian, 6 bytes in base64 without padding. Against the palm because
  two cameras scale both colours alike (white balance, exposure), so the ratio survives the change of
  phone. All three are optional and advisory: a value of another type, out of range or that does not decode counts as
  missing (so a newer app's evidence never makes an older one refuse the offer or the claim). Hand geometry from one camera does not tell every two people apart, so it only
  breaks a tie, never refuses a catch.
- **Lifetime.** `ttl` is what remains of the grab's lifetime (1 to 120 s, 20 s by default). After it
  ends the offer is `withdrawn` with reason `expired`.
- **Unreachable or dropped.** If a device cannot be reached, or the offer's connection breaks before
  anyone has claimed or declined, the sender offers it again (after 0.5, 1, 2, then every 3 s) at the
  newest address it knows for that device, until the grab is caught, withdrawn or within a second of
  expiring. A phone moving between a router's networks is gone for a few seconds. A device's answer
  (`offer_ack` refused, or `cancel`) is final for that grab.
- **The same offer again.** When an offer arrives with the id of one the receiver still shows from
  the same device, unclaimed, the new connection replaces the old one: the offer stays on screen
  once, under the same local id, and the old connection is closed.
- **Thumbnail.** Optional JPEG, at most 32 KiB, base64 in `thumb`.
- **Sizes.** `bytes` and `size` are -1 when unknown (a live stream); the receiver then trusts
  `file_end`. A receiver refuses an offer that does not fit in its free storage (`storage_full`).
- **Integrity.** The receiver hashes every item while writing it and compares with `file_end`'s
  `sha256` and `size`. A mismatch discards that item (`checksum`, `size_mismatch`); the other items
  still arrive.
- **Cancel.** Either side may send `{"t":"cancel","reason":"user"}` at any time.

## 7. Resuming (`purpose: "claim"`)

If the connection drops during a transfer, the receiver may reconnect within 120 s with
`purpose: "claim"` and `claim {offer, have: [indexes it already has]}`. The sender accepts this
only from the device that won the original claim, and only for an offer that is no longer being
offered (a fresh connection can never be used to snatch a live offer). Items in `have` are skipped.

## 8. Probe (`purpose: "probe"`)

Only the hello exchange: who answers at this address, and are we paired.

## 9. Reason codes

`expired`, `claimed`, `cancelled`, `replaced`, `completed`, `receiving_off`, `not_paired`, `busy`,
`storage_full`, `ignored`, `user`, `checksum`, `size_mismatch`, `source_error`, `write_failed`,
`timeout`, `version`, `identity`, `unknown_offer`, `protocol`, `connection_lost`, `some_failed`.

## 10. Limits and timeouts

| | |
|---|---|
| Items per offer | 2,000 |
| Name / MIME / label / device name | 1,024 / 255 / 256 / 64 characters |
| Offer id | 1 to 64 characters, `[A-Za-z0-9-]` |
| Connect / handshake | 4 s / 10 s |
| No bytes moving during a transfer | 30 s, then the transfer fails and can be resumed |
| Pairing decision | 90 s |
| Simultaneous connections / incoming offers | 32 / 4 |
| Connections from one address | 8, counted from the moment of accepting, so half-open ones count too |
| Free space kept in reserve | 32 MiB |
| Catch window (offers that reached several devices) | 250 ms after the first claim |
| Beamed item | 64 MiB; fountain blocks of up to 16,000 symbols of 205 bytes |
| Beam frames | 20 a second; cells 5 dp (about 0.8 mm) wide, 24 to 255 a side |
| Chime | 0.71 s; 6 bytes of message, 4 of Reed-Solomon parity |

## 11. Beaming: no radio at all

Beaming moves one item from one screen into another device's camera. Nothing in it uses a network,
Bluetooth or NFC, so it works in airplane mode. The data runs one way, by light: the sender keeps
showing new frames and the receiver keeps whatever frames it catches, in any order, starting at any
moment. The receiver's answers come back by sound (section 12); an open beam needs none of them, a
sealed (private) one needs the receiver's key (11f). The reference implementation is
`core/.../beam/` (`Beam.kt`, `Fountain.kt`, `ReedSolomon.kt`, `LightFrame.kt`, `Seal.kt`).

### 11a. The item

`GDB1` (4 bytes), the name's length (u16, big-endian) and the name (UTF-8, at most 255 characters),
the MIME type's length (u16) and the type (ASCII, at most 127 characters), the SHA-256 of the data
(32 bytes), then the data. The receiver keeps the item only if the data matches its SHA-256. An item
is at most 64 MiB.

Everything staged together beams together. Several items go as a bundle: `GDBN` (4 bytes), the count
(u16, 2 to 2,000), then for each item its length (u32) and the item as above, each with its own SHA-256;
the receiver keeps the bundle only if every item checks out. One item goes as itself. A text snippet (a
typed note or a shared link, not a text file) carries the type `text/plain; grabdrop=snippet`, so the
catching side shows it as text and a link as a link it can open. A beam is at most 64 MiB in all.

### 11b. Fountain blocks

The packed item is cut into blocks of up to 16,000 symbols of 205 bytes (3.28 MB). Each block is a
systematic LT fountain code (Luby, 2002): symbols 0 to k-1 are the data itself, and every symbol
from k on is the XOR of a set of data symbols. The set comes from SplitMix64 seeded with
`seed * 0x9E3779B97F4A7C15 + symbolNumber`. Some repair symbols take a dense degree,
min(k, max(16, min(512, k / 8))), and the rest a robust soliton degree (c = 0.1, delta = 0.05); the
neighbours are distinct, chosen by Floyd's sampling. A repair symbol is dense when its number is even,
for a stream of up to 3,000 symbols and for numbers below 1.5 k; beyond that, when its number is a
multiple of 8. The dense symbols spare a receiver that missed a few data symbols the coupon
collector's tail (elimination finishes it from barely more symbols than unknowns); a receiver that
joined after the data symbols went by peels its way through on the soliton symbols, which the later,
sparser repairs favour. Measured on 16,000 symbols: catching from the start with a fifth lost takes
1.06 k symbols, joining after 1.5 k repairs 1.27 k, joining as the repairs begin 1.50 k. Block seed = the stream id
(as an unsigned 32-bit number) XOR (block x 0x9E3779B97F4A7C15). The sender gives the blocks turns in
proportion to their size, so they finish together. The receiver peels (a symbol with one unknown
left solves it), and when peeling stalls with enough equations, solves the rest by Gaussian
elimination over GF(2).

### 11c. Records

A record is one Reed-Solomon codeword of 255 bytes: 223 data bytes, then 32 parity bytes (GF(256),
field polynomial 0x11D, first root alpha^0), which correct any 16 damaged bytes. The data bytes are
the version (`0xB1`, or `0xB2` for a sealed beam, 11f), the stream id (u32), the item's length (u32), the block (u8), the symbol number
(u32), the 205-byte symbol, and a CRC-32 of everything before it. Every record stands alone: any one
of them tells a receiver how large the item is and where the symbol belongs. A receiver keeps up to
three streams apart at once (two senders in view, or a stray record of an earlier beam), and a record
whose length contradicts its own stream is never mixed in. A block's decoder is made when its first
record arrives, and keeps at most twice as many unsolved equations as unknowns (plus 256): past that,
the one with the most unknowns makes room. So a receiver that joins late, or a forged length, cannot
make it hold more than that.

### 11d. Frames

A frame is a grid of C by R square cells (24 to 255 each way), each cell one of four colours, 2 bits:
black, white, magenta, green (values 0 to 3).

- **Corners:** a QR-style finder pattern in each corner (7 by 7 cells: dark ring, light ring, dark 3
  by 3 centre) inside an 8 by 8 zone whose eighth row and column are light.
- **Top band** (rows 0 to 7 between the corner zones): row 3 alternates dark and light, starting dark
  at x = 0 (the timing row); the other rows are reference cells. **Bottom band** (the last 8 rows
  between the corners): reference cells. **Left timing column:** x = 3 between the bands alternates
  dark and light, dark on even rows. A reference cell at (x, y) shows colour (x / 2 + y) mod 4, so
  each colour appears in pairs, near the top and near the bottom.
- **Data:** every other cell. Data cells are read in vertical strips of about 32 cells (the grid's
  width over round(C / 32) strips), row by row within each strip, strip after strip; each cell holds 2
  bits, high bits first. Codewords follow each other; spare room after the last whole codeword is
  filled with byte (i x 167 + 13) mod 256 so a frame is never flat. A codeword so fills a squarish
  patch, and a camera that catches the screen mid-change loses only the patches the change crosses.

A phone draws cells 5 dp wide (about 0.8 mm) with a white margin of two cells, at full brightness,
a new frame every 1/20 s (each held for a whole number of the screen's refreshes: 3 at 60 Hz; frames are
made ahead on a background thread). Twenty was measured, not guessed: in the camera simulator, a
30-frame camera with a rolling shutter (rows read out over 20 or 30 ms, exposed 4 or 12 ms) caught about
a third more new records a second at 20 than at 15, and fewer at 30, where too many rows blend two
frames (`FrameRateStudyTest`). A computer draws whole pixels per cell (`grabdrop beam`).

Photos are made smaller before they are beamed unless the original is asked for: at most 1,920 pixels
on the long side, turned upright from their EXIF orientation, as JPEG at quality 85 (pictures under
700 KB, animated, really see-through or shrinking by less than a quarter are sent as they are). A
4 MB phone photo beams as about 500 KB.

### 11e. Reading a frame

Brightness against a local mean (an integral image over windows a twelfth of the picture's shorter
side); finder patterns found as 1:1:3:1:1 dark and light runs checked across, down and diagonally;
candidate corner sets ranked and tried until one gives a grid: a homography maps the four finder
centres to their cells, the timing row gives the width and the timing column the height (the two do
not depend on each other), at least 85% of their cells matching. Colours are told apart against the
frame's own reference cells, blended between the top band and the bottom band. Any rotation works, and
a mirrored picture too (some front cameras hand those over): a mirrored frame fits as the frame turned on
its diagonal, so when a fitted frame yields no codeword, the corners are tried the other way round.

### 11f. Sealed beams (private)

Light can be filmed and sound recorded, so a beam is sealed for the one phone that answers: a camera
filming the screen and a microphone in the room get nothing they can open. Beams are sealed by default
(**Settings > Private beams**). `core/.../beam/Seal.kt`.

1. **The sender seals.** A fresh 32-byte content key K; the packed item (11a) is encrypted with
   AES-256-GCM under K (12 zero bytes of nonce, safe since K encrypts one thing; associated data `GDS1`
   and the stream id), 16 bytes longer. That ciphertext is what the fountain carries (11b). The sender
   also makes a one-time X25519 key pair (RFC 7748). Its records carry version `0xB2`.
2. **The catcher answers with its key.** Seeing a `0xB2` record, the catching side makes its own
   one-time X25519 key pair and chimes the public key (section 12, KEY): nine chimes, about 8 s, again
   every 10 s while the key has not come back, at most 8 rounds.
3. **The sender wraps K for it.** Shared secret S = X25519(sender's secret, catcher's public key), refused
   if all zeros (a low-order key). Wrap key = HKDF-SHA256 (RFC 5869) of S, salt `GrabDrop sealed beam`,
   info = sender's public key, catcher's public key, stream id; 32 bytes. Wrapped key = AES-256-GCM of
   K under the wrap key (zero nonce, associated data `GDK1` and the stream id), 48 bytes. A **key
   record** is a record of the sealed stream with block 255 (data blocks are numbered far below it)
   whose payload is: format `1`, the sender's public key (32), the first 8 bytes of the SHA-256 of the
   catcher's public key (which phone it is for), the wrapped key (48), zeros. It goes out as the first
   record of every frame for 20 frames (every other frame where a frame holds a single record), then of
   every fourth.
4. **The catcher opens it.** A key record naming its key gives it S, the wrap key and a content key.
   Anyone who heard its public key could make such a record, so it keeps up to 4 untried content keys
   and tries each against the rebuilt ciphertext; one that fails is dropped and never tried again (after
   16, the beam is given up). Until one opens it, it holds the ciphertext whole and says it is waiting. A
   catching phone keeps its key pair for 10 minutes, so a catch screen opened again chimes the same key
   rather than one that would look like a second phone.
5. **One phone only.** A sender that hears two different keys (two phones answering, or one of them an
   impostor) stops instead of choosing, and wraps nothing for the second. A sender that hears no key
   (no microphone, a loud room, an older GrabDrop) offers after 25 s to beam it again without the seal;
   nothing goes out unsealed without that tap.
6. **Face to face, by light.** In a pour (the beaming phone turned face down over the catching one), the
   catching phone's screen lies right under the beaming phone's front camera. While a sealed beam waits
   for its key, a catching phone catching with its front camera shows a **key offer**: a record of the
   sealed version with stream 0 and block 254, whose payload is format `2`, its public key (32), the
   first 4 bytes of the key's SHA-256, zeros. It fills one frame, with cells as large as still carry one
   codeword (a camera a hand's length away is seldom in focus). The beaming phone, poured, reads its front
   camera until it finds one, and for the first 6 s of the beam takes no key heard by sound. A key read by
   light outranks anything heard: keys heard by sound are then ignored, and if a different key heard by
   sound had already been wrapped, the beam stops.

What it protects against: anyone who only watches and listens. They see two public keys, a wrapped
key and ciphertext, and nothing opens without one of the two secrets, which never leave their phones.

What it does not cover, when the key comes by sound: an impostor nearby with a speaker who chimes its
own key before the real phone does, and films the screen. The beaming phone wraps the first key it
hears, so that impostor gets the item; when the real phone's key comes as well, the beam stops and says
two phones answered, which shows something is wrong, too late for that beam. (Waiting a while before
wrapping would not close it: an impostor chiming without pause drowns the real phone's chimes.) A pour
closes it: the key comes by light, from the screen right under the beaming phone's camera, where no
speaker reaches and no other screen fits, and for 6 s nothing heard is taken. A beam started by tapping
(the catching phone's back camera toward the screen, its own screen facing away) still takes its key by
sound, so the gap stays there. A sealed beam does not prove who sent it
either (an open one does not), and "caught it" carries only the stream id, which the frames show, so a
stranger could stop a beam early (an annoyance, nothing leaks). Sealed beams also need the sound to
work both ways, which no emulator can test (see TESTING.md); an open one does not.

## 12. The answer, by sound

The catching device answers with a chime, and the beaming device's microphone hears it: the
beaming phone's screen faces the camera, so light cannot carry the answer back. Nothing is recorded:
each 20 ms of sound goes through the detector and is dropped. `core/.../beam/Chime.kt`.

- **Message:** 6 bytes: what it says, the stream id (u32), and one byte more. Then 4 Reed-Solomon
  parity bytes (the field of section 11c). What it says:
  - `0x5E` SEEN: the first records have arrived. The extra byte is how many camera pixels one cell
    spans, in tenths (12.5 px is 125), measured at the grid's centre along its shorter way.
  - `0x6B` GROW: the frames are in view but cannot be read; cells larger, to the extra byte's
    percent (150). Stream id 0 when nothing of any beam has been read yet: any beam in view.
  - `0xCA` CAUGHT: the item is whole, its SHA-256 checked and saved (sent twice; never before it is
    saved, since the beaming side stops on it). The extra byte is 100. A beaming side that missed it
    beams on, and the catching side may catch the same stream again: a stream it saved whole in the
    last 10 minutes is not saved twice, it sends CAUGHT again instead.
  - `0x93` KEY: a part of the catching side's one-time public key, for a sealed beam (section 11f).
    Here the 4 bytes that carry a stream id in the others carry 4 bytes of the key, and the extra byte is
    (tag << 4) | part: parts 0 to 7 are the key's 32 bytes in order, part 8 the first 4 bytes of its
    SHA-256 (a misheard part fails that check and waits for its repeat), the tag a random 4 bits per key.
- **Sound:** a linear chirp from 1.2 to 5.2 kHz over 80 ms, 12 ms of silence, then 20 tones of 30 ms
  each (3 ms raised-cosine edges), 4 bits each, high half of each byte first. The value v at position
  i is sent as tone (v + 5i) mod 16, at 1,500 + 250 x tone Hz: a value repeated never repeats a tone,
  so a room's echo of one tone does not land on the next. 0.71 s in all; everything is in Hz and
  milliseconds, so either side may sample at 44.1 or 48 kHz.
- **Two bands.** That is the audible band. The same chime can sit above what most adults hear: the
  chirp from 17.0 to 19.8 kHz, the tones at 17,400 + 160 x tone Hz (17.4 to 19.8 kHz, under the 22 kHz a
  44.1 kHz phone can carry, still three analysis bins apart). Most phones' speakers and microphones still
  reach up there, more quietly; not all. A beaming device listens to both bands at once. The catching
  device answers quietly first and audibly only when the light shows it was not heard (12a).
- **Hearing it:** the chirp by a matched filter (FFT correlation, normalised; a match of 0.30 or more
  counts), each tone by Goertzel over the middle of its 30 ms (the first 7 ms, where the tone before
  still rings, and the last 3 ms are skipped), then Reed-Solomon. When the loudest tones do not check
  out, the second loudest are tried on the four least certain tones (Chase decoding). A beaming
  device acts only on its own stream id.

### 12a. The loop

Light one way and sound the other make a closed loop, the way a radio link adapts its rate: the
catching side says how large the cells look, and the beaming side packs its frames tighter or looser.
Each frame describes its own grid (section 11e), so a sender may change its cell size at any frame and
the fountain stream simply runs on; nothing else needs agreeing. `core/.../beam/BeamLoop.kt`.

- **Catching side** (`BeamWatch`): SEEN at the first records; again, at most three times in all and
  3 s apart, while the cells still look 7 camera pixels or larger (a camera held very close) and no
  GROW has been sent. GROW when the beam has been in view without a break for 1.5 s with nothing read
  (3 s if nothing was ever read), at most every 4 s; looking away starts the count again. In view means its
  four corners were found, or its own colours (strong magenta and strong green together) fill at least
  4% of the picture: blur hides the corners long before it hides the colours.
- **Beaming side** (`BeamPacer`): on SEEN with S camera pixels per cell, when S is 7 or more, the cell
  size c becomes max(ceil(0.6 c), round(c x 5 / S)), aiming at 5 camera pixels per cell, never below 60%
  at once. On GROW, ceil(c x percent / 100). Within 3 dp and 9 dp on a phone (5 and 32 pixels on a
  computer), and never larger than the screen can draw with two whole codewords a frame (a small or
  turned screen holds fewer cells). Once it has grown, it never shrinks again: a camera out of focus
  sees large cells it cannot resolve, and trying the same smaller size twice would lose the same seconds
  twice.
- A beaming device acts on answers for its own stream id, and on GROW for stream 0.
- **Quiet first** (`QuietFirst`): the catching side's answers go in the quiet band. A SEEN that should make
  the beaming side pack its cells tighter (7 camera pixels a cell or more), or a GROW, shows in the very
  frames the camera reads: if the cells have not changed (smaller by a tenth, or larger by a twentieth,
  or readable again after a GROW sent with nothing readable) 2.5 s after the quiet chime finished
  playing, it was not heard, and it goes again audibly, as does every answer after it in that beam. A
  key's first round goes quietly and the rest audibly (a second round means the first went unheard).
  "Caught it" goes quietly too; the beaming side stops beaming the moment it hears it, so if the beam's
  colours are still in the catching camera's view 1.8 s after the quiet chime ended, it goes again
  audibly. A beam whose answers all show they were heard stays silent; a phone that cannot hear above
  17 kHz costs a few seconds and gets the audible chimes.

The light checks the sound: which band a phone can hear is learned from what its screen does next,
with nothing sent to ask. In the camera simulator (`BeamLoopTest`, a phone-shaped screen, the answer arriving 0.8 s late as a
chime does): a camera close up gets the same photo in 29 frames instead of 55; one further off is left
as it is (17 frames either way); one close up but out of focus shrinks once, cannot read the smaller
cells, asks to grow and finishes in 69 frames instead of 33, without going round again.
