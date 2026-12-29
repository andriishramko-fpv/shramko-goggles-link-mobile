# The phone → computer stream (protocol v1)

The iPhone broadcast extension of #14 captures the screen with ReplayKit, encodes it to H.264 Annex-B
with VideoToolbox and sends it over the local network to the computer that runs Shramko Goggles Link,
which streams it on to the goggles. This document is the wire format both sides implement. The computer
side already exists as a test receiver, `tools/recv_test.py`, so the extension can be checked without
goggles and without the main project's mode.

## Transport

TCP. The computer listens on port **42421** (the Eyepiece cable route uses 42420); `recv_test.py` binds
to the machine's private (RFC 1918) local-network address by default and never to a public one —
`--bind` overrides it for a specific interface or for a loopback test. The phone connects to that
address. One sender per run: the listener accepts a single connection. Nothing is ever sent to another
host — the receiver only listens, and the stream stays on the local network.

## Pairing

The phone app shows a pairing code (a number up to six digits, carried as a 32-bit value). The user
types the same code on the computer (`recv_test.py --code N`, or it asks when the option is omitted).
The sender sends the code in its HELLO; the receiver compares it with the typed one and answers ACK or
REJECT and then closes. A wrong or missing code streams nothing and writes no file, so a random device
on the network can not inject a picture.

## Wire format

Every message starts with the same 8-byte little-endian header the Eyepiece protocol uses, with the
magic `G P` ('G' 0x47, 'P' 0x50) to tell the two routes apart:

| byte  | field  | meaning                                              |
|-------|--------|------------------------------------------------------|
| 0     | magic0 | 'G'                                                  |
| 1     | magic1 | 'P'                                                  |
| 2     | type   | the message type below                               |
| 3     | flags  | bit 0 of a VIDEO: the picture is a keyframe          |
| 4..7  | len    | payload length, little-endian, at most 4 MiB         |

| type        | direction         | payload                                                                  |
|-------------|-------------------|--------------------------------------------------------------------------|
| 0x01 HELLO  | phone → computer  | 10 bytes: u32 pairing code, u16 width, u16 height, u16 fps               |
| 0x02 ACK    | computer → phone  | empty: the code matched, the stream may start                            |
| 0x03 REJECT | computer → phone  | empty: the code did not match, the connection closes                     |
| 0x10 VIDEO  | phone → computer  | one H.264 Annex-B access unit; flags bit 0 = keyframe                    |

The sender sends HELLO first, waits for ACK, then one VIDEO per access unit, and closes when done.
The receiver writes every VIDEO payload, in order, to the .h264 file — the file is the Annex-B stream
itself, so `tools/check_h264.py` (PR #25) or the user's own ffprobe can check it rule by rule.

## The pictures

The encoder must give the stream the shape the goggles' decoder takes (the main project's
docs/ARCHITECTURE.md, "Encoder requirements"): H.264 Annex-B, every access unit starts with an access
unit delimiter (NAL 9), every keyframe carries its SPS (NAL 7) and PPS (NAL 8), no B-frames, one
reference frame, one slice per picture. `recv_test.py` checks the AUD shape and the keyframe flag of
every picture it receives and counts the flag against the real NAL types; the full rule check runs on
the saved file with `check_h264.py`.

## Testing without a phone

    python tools/recv_test.py --code 123456

prints the listening address, waits for the phone and, on finish, says PASS or FAIL per check and saves
the stream (`--out`, default phone-stream.h264 in the current directory; `--frames N` stops after N
pictures; `--json` for machines). `tests/test_recv_test.py` runs the whole thing over a synthetic
stream — no phone, no goggles, no network and no ffmpeg needed. `tests/test_phone_stream_sender.py`
does the same for the Swift side: it packs the synthetic stream with the algorithm of
`ios/Sources/BroadcastUpload/PhoneStreamProtocol.swift`, checks the bytes are identical to what
`recv_test.py` builds, and that the computer side accepts the stream and refuses a planted bad one.

## What is still open

- the Swift side is written: the ReplayKit broadcast upload extension lives in `ios/Sources/BroadcastUpload/`
  (stacked on #8 / PR #33) — `PhoneStreamBroadcastUploadHandler.swift` captures the screen and encodes it
  with VideoToolbox, `PhoneStreamProtocol.swift` is the wire format above, `PhoneStreamSender.swift` is the
  TCP side. The pairing code and the computer's address live in `ios/Sources/Shared/PhoneStreamSettings.swift`
  (compiled into both targets): the app writes them from `ios/Sources/PhoneStreamSettingsView.swift` — the
  app-side screen that shows the pairing code, takes the computer's address and carries the system broadcast
  button (`RPSystemBroadcastPickerView`) that starts the extension — and the extension reads them. The
  framing is pinned by `tests/test_phone_stream_sender.py`, the mirror pair of the Swift file.
  What the extension still waits for: an iPhone and a free Apple developer account for a device build.
  A note on the API: the iOS 27 SDK marks all of ReplayKit deprecated ("No longer supported", no replacement
  named); this issue and the design document pin `RPBroadcastSampleHandler` and the deployment target is
  iOS 15.0, so a move to ScreenCaptureKit is a follow-up decision for the maintainer.
- the iOS CI build (unsigned);
- a tester's report from a device build.

The computer side documented here is complete on its own: the protocol is fixed and `recv_test.py`
receives, pairs and saves it.