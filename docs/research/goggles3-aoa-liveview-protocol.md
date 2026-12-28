# The Goggles 3 / N3 USB liveview protocol: one tunnel, two port sets (issue #19)

Research for the phone-side reverse direction (goggles picture out over USB), step 1 of the plan in
[issue #19](https://github.com/AndriiShramko/shramko-goggles-link-mobile/issues/19). Read-only: three open-source
implementations were read, no code was copied, nothing was sent to any goggles. Every fact carries its source, the
date it was read (2026-12-28 unless noted), and a confidence.

Sources, with licences:

| source | device | transport | licence | what it contributes |
|---|---|---|---|---|
| [third-eye](https://github.com/wllm-rbnt/third-eye) (`pryer/` + `PROTOCOL.md`, local clone `work/repos/third-eye`) | Goggles 3 | Android AOA **and** iOS MFi | MIT (c) 2026 William Robinet | the full protocol, hardware-verified on a Pi 4B; byte-exact DUML/H.264 tests |
| [dji_protocol](https://github.com/samuelsadok/dji_protocol) (`usb_mobile_protocol.md`, local clone `work/repos/dji_protocol`) | N3 (+ Mavic Pro RC) | iOS MFi | none (facts only) | the N3 port table, the stream-start/keepalive packets, role-swap spoofing |
| [DJI-Unchained-VOC](https://github.com/jtm2kfpv-git/DJI-Unchained-VOC) v0.7.4 (local clone `work/repos/DJI-Unchained-VOC`) | N3 | Android AOA | Apache-2.0 | a working Android receiver: AOA discovery, LogicLink decoder, H.264 assembler, MP4 remux |

**Short answer to the plan's open question** ("is the third-eye `55 CC` tunnel the same as the `0x574a` logiclink
of DJI-Unchained-VOC/dji_protocol?"): **yes, it is the same byte stream with two readings of the header.** The
first two bytes are the magic `55 CC` in all three sources; bytes 2-3 are `49 57` / `4A 57` in all three. third-eye
reads them as *channel* (`0x49` control, `0x4A` video) plus a *version* byte (`0x57`); dji_protocol and
DJI-Unchained-VOC read them as one little-endian *port* number (`0x5749`, `0x574A`). Bytes 4-7 are the payload
length: third-eye reads a 32-bit little-endian length, dji_protocol/VOC read a 16-bit length plus two `00` bytes —
identical bytes for any payload under 64 KiB. Confidence: high (the byte dumps agree across all three sources).

**The one real difference is the port set.** Goggles 3 uses two ports (`0x5749` control in *both* directions,
`0x574A` video); the direction is told apart by the USB endpoint, not by the port. N3 uses three ports
(`0x5749` phone→goggles DUML, `0x7530` goggles→phone DUML, `0x574A` video); the direction is told apart by the
port. Confidence: high for both devices as documented by their respective sources; whether Goggles 3 also emits
`0x7530` is unverified (third-eye's strict demuxer would have dropped such packets, and it observed only
`0x49`/`0x4A` — section 13 of its PROTOCOL.md lists no such port).

---

## 1. The transports

The goggles' USB-C port is a **host** port. On Android it stays the host and the phone becomes an AOA accessory;
on iOS it hands the host role to the phone after a role swap. Both transports then carry the identical tunnel
(third-eye PROTOCOL.md §1.2-1.3, read 2026-12-28; confidence: high, hardware-verified).

**Android (AOA 2.0), Goggles 3** (third-eye §2): the goggles enumerates the phone as an ordinary Android device
(a Samsung handset identity `04e8:685d` is accepted; a minimal single-vendor-interface identity and a
`18d1:4ee0` "DJI"/"com.dji.logiclink" identity exist as profiles but are not hardware-confirmed), then sends the
standard AOA requests: `GET_PROTOCOL` (answer: version 2), six `SEND_STRING` identity requests, and
`START_ACCESSORY`. The strings the goggles sends are always `DJI` / `com.dji.logiclink` / `DJI glass` / `v0.0.0.0` /
`www.dji.com` / `000000000000000`. After `START_ACCESSORY` the phone re-enumerates as `18d1:2d01` (Google's AOA
vendor id, "accessory + adb" product id) with one vendor-specific interface (`ff/ff/00`) carrying a bulk pair:
EP `0x01` OUT = goggles→phone (video and telemetry), EP `0x81` IN = phone→goggles (DUML). Measured timing:
re-enumeration ~0.5 s after `START_ACCESSORY`, first tunnel byte ~1.2 s. The goggles never requests AOA audio or
HID modes. Confidence: high (handset identity verified on hardware; the `minimal` profile is validated offline
only).

**iOS (role swap + iAP2), Goggles 3 and N3** (third-eye §3; dji_protocol "Connection", verified on N3): the
goggles enumerates the phone (it recognises an Apple device by its VID:PID, `05ac:12a8`/`05ac:12ab`), then sends
Apple vendor request `0x51` asking the phone to take over as host. The phone releases the bus, the goggles
re-attaches as a USB device `2ca3:1002` (configuration string "MFI", strings "Dajiang Innovation" / "DJI_GOGGLES"),
and the phone enumerates it. Interface 0 is the iAP2 link (authentication is one-way: the goggles proves itself,
the phone is never challenged; the whole exchange is 1,240 bytes and is finished before the tunnel opens).
Interface 1 alternate setting 1 is "com.dji.logiclink"; the host sends `SET_INTERFACE(1, 1)` and only then does
the tunnel flow on its bulk pair (EP `0x82` IN = goggles→phone, EP `0x02` OUT = phone→goggles). dji_protocol
confirms the same `2ca3:1002` / interface-1-alt-1 / "com.dji.logiclink" layout on N3, and notes the endpoint
numbers can differ between DJI devices. Confidence: high (both sources, both devices).

For a phone app the practical consequence: on Android the app is the accessory and talks to the goggles' bulk
pair directly (DJI-Unchained-VOC does exactly this for N3 via `UsbAccessoryController` +
`accessory_filter.xml` matching `manufacturer="DJI"` — the model/version strings are not yet publicly captured
for N3's Android path, per the comment in that file); on iOS the app needs the External Accessory framework with
`com.dji.logiclink` declared, which is bound to a native transport component (not an iAP2 session).

## 2. The LogicLink tunnel framing

Inside the bulk pair, the byte stream is a length-prefixed multiplexer (third-eye §4, `pryer/tunnel.py`;
dji_protocol "Packet Format"; DJI-Unchained-VOC `LogicLinkDecoder.java`):

```
offset  size  field            third-eye reading        dji_protocol/VOC reading
0       2     magic 55 CC      magic                    magic
2       1     byte 2           channel 0x49/0x4A       port low byte  } port u16 LE:
3       1     byte 3           version 0x57            port high byte } 0x5749 / 0x574A / 0x7530
4       4     length           payload len, u32 LE     payload len u16 LE + two 00 bytes
8       n     payload          DUML or H.264 Annex-B   same
```

Observed behaviour, identical in all three sources (confidence: high):

* **Every tunnel packet is a USB transfer of its own**, ended with a short packet: a 4,096-byte video payload is
  4,104 bytes on the wire (eight 512-byte packets + one 8-byte one). A bulk read therefore returns at most one
  tunnel packet whatever its buffer size; keeping up with a burst means queueing the next read, not a bigger one.
* A **zero-length payload is legal**: it terminates a transfer and ends an access unit whose payload total is an
  exact multiple of 4,096.
* **Control packets interleave inside video access units** — a `0x49`/`0x5749` packet can appear between two
  4,096-byte video chunks of the same frame, so a control packet is never a frame boundary.
* The demuxer is a plain stateful byte-stream parser (the header carries an explicit length); a reader that loses
  bytes resynchronises on the next plausible `55 CC`. third-eye's strict mode rejects a `55 CC` hit whose version
  byte is not `0x57` or whose channel is not `0x49`/`0x4A` — note this is exactly what would reject an `0x7530`
  packet (high byte `0x75`), the reason the Goggles 3 "does it emit 0x7530?" question stays open.
* About 99.5% of the bytes flow from the goggles; the app's direction is small but carries everything the app
  says, including the registration (third-eye §4).

## 3. DUML framing (the control payload)

Channel `0x49`/port `0x5749`/`0x7530` carries DUML (a.k.a. "SerialTalk"/"V1 protocol"), the framing used across
DJI's product line. third-eye's codec (`pryer/duml.py`) verifies **byte for byte on every frame in every capture,
in both directions** (PROTOCOL.md §6.1, read 2026-12-28; confidence: high):

```
offset  size  field
0       1     magic    0x55
1       1     length, low 8 bits        (length counts the whole frame,
2       1     bits 0-1: length high;    so payload = length - 13)
              bits 2-7: protocol version
3       1     CRC-8 over bytes 0..2     reflected poly 0x8C, init 0x77
4       1     source   bits 0-4 device type, bits 5-7 device index
5       1     destination  same encoding
6       2     sequence number, little-endian
8       1     bit 7: 0 request / 1 response; bits 5-6 ack; bits 0-2 encryption (always 0)
9       1     cmd_set
10      1     cmd_id
11      n     payload
-2      2     CRC-16 over bytes 0..length-3, little-endian
                                       reflected poly 0x8408, init 0x3692
```

Addresses that matter for streaming (third-eye §6.2; the historic dji-firmware-tools names are labels only, the
numeric ids are what matter): `0x02` = `mobile_app.0` (the app), `0x3C` = `fpga_air.1` (registration and
heartbeat), `0xBC` = `fpga_air.5` (the goggles' once-per-second identity request `0x00/0x81`, answered by the app
with its own 64-byte record — name "APP" — after which the goggles follows with `0x00/0x82`). The goggles
re-sends a request that asked for a reply and got none after 194-229 ms. dji_protocol's `mb_protocol.md` is a stub
pointing at the o-gs Wireshark dissector and the push-force.dev format description; third-eye is the more precise
source. Confidence: high.

## 4. The video (channel `0x4A` / port `0x574A`)

The video is a bare **H.264 Annex-B elementary stream** — no DJI container, no timestamps, no per-frame header.
Concatenating every video-channel payload in arrival order yields a byte-exact, directly playable stream
(third-eye §5, `pryer/h264.py`; confidence: high, hardware-verified). Two shapes of access unit:

* **A picture**: one slice, then an access-unit delimiter at the **end** (DJI puts the AUD at the end of the
  frame as an end marker, against the H.264 spec): `00 00 00 01 61 <coded slice> 00 00 00 01 09 30`.
* **The parameter sets**: a 39-byte access unit, SPS then PPS, **no AUD**:

```
00 00 00 01 67 64 00 34 ac 4d 00 f0 04 4f cb 35 01 01 01 40
00 00 fa 00 00 3a 98 03 c7 0c a8          <- SPS, 27 bytes
00 00 00 01 68 ee 3c b0                    <- PPS, 4 bytes
```

The goggles sends SPS, PPS and an IDR **once per second** (measured SPS-to-SPS median period 1000.5-1002.2 ms),
the parameter sets arriving 1.8-18.4 ms (median 5.6 ms) ahead of the IDR that follows. The SPS is
**byte-identical in every session and on both transports** — exactly one distinct value — so a client never needs
to synthesise parameter sets: attaching at a random moment costs at most one second. Confidence: high.

What the parameter sets say (third-eye §5.3, decoded from the SPS above): High profile (100), level 5.2,
1920x1080 (1088 coded, cropped by 4 chroma rows), 30 fps (VUI `num_units_in_tick 1000`, `time_scale 60000`),
CABAC, `pic_init_qp` 26, `max_num_ref_frames` 1, `transform_8x8_mode` on, `pic_order_cnt_type` 2,
`log2_max_frame_num` 5. Measured rates: video bitrate 6.0-7.1 Mbit/s, median picture 22.6-26.2 kB, IDR picture
53-184 kB, access-unit interval 33.07-33.42 ms (p99 36-39 ms on a loss-free capture); an IDR arrives as up to 45
video packets back to back, once a second. Only NAL types 1, 5, 7, 8 and 9 occur; the codec is H.264, not H.265.
Every session is 1080p30 and no command selects a mode — the goggles appears to send its current display mode
(third-eye §13). Confidence: high for the measurements; the "why level 5.2" question is open.

## 5. Starting the stream: registration, and the N3 keepalive packets

**The goggles sends no video until the app registers with it** (third-eye §7). Registration is two `0x00/0x88`
requests from `mobile_app.0` (`0x02`) to `fpga_air.1` (`0x3C`), each with ack, each answered at once:

```
app  -> 0x3C  0x00/0x88 REQ  17 00 00 23 00 41 50 50 00 00 00 00 00 02   ("APP")
0x3C -> app   0x00/0x88 RSP  18 00 00 00
app  -> 0x3C  0x00/0x88 REQ  1d 00 01 00 00 00 00 01 07 00 31 2e 32 31 2e 31   ("1.21.1")
0x3C -> app   0x00/0x88 RSP  1d 00 00 00
              ... first video packet, 20-40 ms later ...
0x3C -> app   0x00/0x88 REQ  19 00           once a second from here on
app  -> 0x3C  0x00/0x88 RSP  1a 00 00 00 00
```

The `17` payload is op `0x17`, field1 `0x0000`, field2 `0x0023`, the app name "APP" (8 bytes, NUL-padded), role
`0x02`. The `1d` payload is op `0x1d`, field1 `0x00`, field2 `0x00000001`, field3 `0x0100`, length 7, and the
DJI Fly version string "1.21.1". The `18 00 00 00` answer means accepted. What the fields mean, and whether the
goggles checks the name or the version, is not known (third-eye §13). The DJI Fly app's ~156-request start-up
burst does **not** start the video and a client does not need it (third-eye §6.4, §7). Confidence: high (the
registration is what third-eye's own hardware runs send).

**The same registration appears in the N3 captures.** dji_protocol ("Starting the video stream", verified on
Goggles N3 + O4 Air Unit Pro) and DJI-Unchained-VOC (`N3ControlPackets.java`) both replay two captured packets to
start and keep N3 video; the second is exactly the `0x00/0x88` "APP" registration above (same payload
`17 00 00 23 00 41 50 50 ...`, addressed to `0x3C`). The first is a `0x00/0x99` named-topic request
(`55 2d 04 f2 02 28 f3 fe 40 00 99`, addressed to `0x28` = `dm36x_ground.1`) whose payload carries the ASCII
topic name `camcap_common` — one of the ~thirty `camcap_*` topics third-eye §6.4 lists from DJI Fly's burst.
dji_protocol's measurements: replaying both packets 1:1 starts the video; with no further action the stream stops
after 11 seconds; replaying both every 5 seconds keeps it going indefinitely (replaying only one does not). The
real device resends `0x99` once a second (byte 5 of the payload, `0xd5` in the capture, increments) and runs the
`0x88` heartbeat. Confidence: high (two independent sources, both from captures).

**A quirk of those two N3 packets, unresolved.** Both carry **two extra bytes after the DUML frame, outside the
logiclink length field** (`92 3a` after the `0x99` packet, `34 18` after the `0x88` packet). DJI-Unchained-VOC
labels them "the two final DUML CRC16 bytes ... not included in the outer logiclink length field" and replays them
verbatim. A byte-level check against third-eye's verified CRC parameters (run 2026-12-28) shows the DUML frames
themselves are complete and self-consistent *without* those bytes: the frame's own trailing CRC-16 is `d0 93` /
`58 a6`, and CRC-16(reflected 0x8408, init 0x3692) over the frame minus its last two bytes equals exactly that.
The trailing pair is **not** a CRC-16 with any fixed init over the frame, the whole logiclink packet, or the
payload alone, under either the reflected-0x8408 or the non-reflected-0x1021 polynomial (all 65536 inits tested
per packet). So either it is a second checksum under parameters not yet identified, or a transport-layer trailer,
or the dji_protocol/VOC label is a misreading of a capture. It does not block anything: DJI-Unchained-VOC
presents itself as a working N3 receiver (an alpha) and replays the bytes verbatim. Confidence: the bytes
themselves — high (both sources agree); their meaning — open.

## 6. What step 2 (the fake_receiver AOA emulation) has to reproduce

From the facts above, an emulator of the goggles side for `tools/fake_receiver.py` (mobile #26) needs, to make a
receiver developable without goggles:

1. the `55 CC` tunnel framing of section 2 — either port set works, since the framing is byte-identical; the
   Goggles 3 set (`0x5749` control both directions, `0x574A` video) is the one with hardware-verified
   documentation;
2. video access units of section 4: 4,096-byte packets followed by a short packet, the AUD `00 00 00 01 09 30`
   at the **end** of each picture, and the 39-byte parameter-set unit (the exact SPS/PPS bytes above) once per
   second ahead of an IDR — `check_h264` (mobile #25) can then validate the generated stream;
3. the control side of section 5: answer the app's identity request `0x00/0x81` with a 64-byte record, accept the
   two `0x00/0x88` registration requests with `18 00 00 00` / `1d 00 00 00`, and run the once-per-second
   `0x19`/`0x1a` heartbeat — a receiver that waits for registration before expecting video will otherwise see
   nothing;
4. the DUML CRC-8/CRC-16 parameters of section 3, so the emulated frames pass a strict receiver's checksums.

Nothing in the tunnel requires the DJI Fly start-up burst, the iAP2 exchange (Android transport), or MFi
authentication (the goggles authenticates itself and never challenges the phone — third-eye §3.8).

## 7. Open questions carried forward

* Does Goggles 3 emit a `0x7530` port like N3, or is control genuinely `0x5749` in both directions there?
  (third-eye observed only `0x49`/`0x4A`; its strict demuxer would drop `0x7530` as implausible.)
* What are the two trailing bytes of the N3 keepalive packets (section 5)?
* Does the "Share Liveview" tile / OTG setting gate the AOA path? third-eye's Pi 4B run received video with its
  own registration and no DJI Fly, but the captures that defined the handshake were made with a phone running
  DJI Fly; the tile question is not answered by any of the three sources. (The research doc of ggl #281 and the
  PR #20 doc both treat the tile as decisive for the *network* path, which is a different lane.)
* Video modes: every session is 1080p30 and no command selects a mode; CosmoStreamer advertises up to 1080p60 on
  Goggles 3, so other modes probably exist (third-eye §13).
* The meaning of the registration fields (`field1`, `field2`, `role`, the `1d` fields) and of the identity
  record's two 8-byte fields (third-eye §13).

## 8. Licences, for the record

* third-eye: MIT — code may be reused with notice (c) 2026 William Robinet.
* DJI-Unchained-VOC: Apache-2.0 — code may be reused with notice.
* dji_protocol: no licence — facts only, no code.
* gogglecast: GPL-3.0-or-later — read-only until the author is asked.
* This repository: AGPL-3.0-or-later. MIT and Apache-2.0 are compatible with notice.