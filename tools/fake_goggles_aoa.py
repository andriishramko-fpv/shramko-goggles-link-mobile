#!/usr/bin/env python3
"""fake_goggles_aoa.py: a stand-in for the DJI Goggles 3 AOA video source, so the
phone-side receiver can be built and tested without any goggles.

The goggles send their picture to a phone over the Android Open Accessory bulk pair
as one multiplexed byte stream -- the DJI "LogicLink" tunnel: every packet is
`55 CC | channel | 0x57 | length(u32 LE) | payload`, channel `0x4A` carrying a slice
of an H.264 Annex-B elementary stream and channel `0x49` carrying DUML control frames
(the stream-start registration and the once-per-second heartbeat). The full protocol,
with the exact parameter sets and the port numbering, is written up in
`docs/research/goggles3-aoa-liveview-protocol.md` (issue #19, step 1).

This tool plays the goggles' side of that stream on a computer: it emits the tunnel
bytes -- video access units packetised the way the goggles packetise them (a run of
4096-byte video packets followed by one short packet that ends the access unit) with
the registration and heartbeat interleaved on the control channel -- and writes them to
a file or stdout. The phone receiver (issue #19, step 3, `android/aoa-recv`) reads the
result; `tools/check_h264.py` (issue #25) validates the video channel it carries.

    python tools/fake_goggles_aoa.py [--out FILE] [--gops N] [--frames N] [--video FILE] [--json]

The H.264 it builds uses the goggles' exact SPS and PPS (1920x1080, High profile,
level 5.2, 30 fps, CABAC, one reference frame, no B-frames) and leads every access
unit with its access unit delimiter, the convention `check_h264.py` checks. The
goggles themselves put the delimiter at the *end* of each picture (see the protocol
note); a decoder does not care which side it is on, and the receiver takes its access
unit boundaries from the tunnel's short packets, not from the delimiter, so the two
are interchangeable for developing against. The slice payloads here are structurally
valid but carry no real picture -- a recorded or encoder-generated clip can be fed in
with `--video FILE` once a receiver needs real frames to decode.

Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
"""
import argparse
import json
import sys

# --------------------------------------------------------------------------- #
# The LogicLink tunnel (docs/research/goggles3-aoa-liveview-protocol.md section 2)
# --------------------------------------------------------------------------- #
MAGIC = b"\x55\xcc"
VERSION = 0x57
CH_CONTROL = 0x49          # DUML control frames
CH_VIDEO = 0x4A            # H.264 Annex-B slices
VIDEO_CHUNK = 4096         # a full video packet; a shorter one ends the access unit


def tunnel_packet(channel, payload):
    """One tunnel packet: magic, channel, version, little-endian length, payload."""
    return (MAGIC + bytes((channel, VERSION))
            + len(payload).to_bytes(4, "little") + payload)


# --------------------------------------------------------------------------- #
# The goggles' exact H.264 parameter sets (protocol note section 4)
# --------------------------------------------------------------------------- #
START = b"\x00\x00\x00\x01"
SPS = bytes.fromhex("67640034ac4d00f0044fcb35010101400000fa00003a9803c70ca8")
PPS = bytes.fromhex("68ee3cb0")
AUD = START + b"\x09\x30"          # access unit delimiter, primary_pic_type = 1
NAL_IDR = 0x65                     # nal_ref_idc 3, type 5
NAL_P = 0x61                       # nal_ref_idc 3, type 1


class _BitWriter:
    """MSB-first bit writer with Exp-Golomb, enough for a slice header."""

    def __init__(self):
        self.buf = bytearray()
        self.nbits = 0

    def bit(self, v):
        if self.nbits % 8 == 0:
            self.buf.append(0)
        if v:
            self.buf[-1] |= 1 << (7 - (self.nbits & 7))
        self.nbits += 1

    def bits(self, v, n):
        for i in range(n - 1, -1, -1):
            self.bit((v >> i) & 1)

    def ue(self, v):
        v += 1
        n = v.bit_length()
        self.bits(0, n - 1)
        self.bits(v, n)

    def se(self, v):
        self.ue(2 * v - 1 if v > 0 else -2 * v)

    def cabac_align(self):
        # cabac_alignment_one_bit: a run of 1-bits to the byte boundary.
        while self.nbits % 8:
            self.bit(1)

    def out(self):
        return bytes(self.buf)


def _escape(payload):
    """Insert emulation-prevention bytes so the payload carries no fake start code."""
    out = bytearray()
    zeros = 0
    for b in payload:
        if zeros >= 2 and b <= 0x03:
            out.append(0x03)
            zeros = 0
        elif b == 0:
            zeros += 1
        else:
            zeros = 0
        out.append(b)
    return bytes(out)


def _slice(nal_header, is_idr, frame_num):
    """One slice NAL: a valid header under the goggles' SPS/PPS plus a minimal RBSP.

    The goggles' SPS has log2_max_frame_num 5 and pic_order_cnt_type 2; its PPS uses
    CABAC with deblocking_filter_control_present and no redundant_pic_cnt. The header
    is written to match, so a decoder parses it consistently; the RBSP is a short
    placeholder (see the module docstring about real picture content).
    """
    w = _BitWriter()
    w.ue(0)                                  # first_mb_in_slice
    w.ue(7 if is_idr else 5)                 # slice_type: I for the IDR, P otherwise
    w.ue(0)                                  # pps_id
    w.bits(frame_num, 5)                     # frame_num
    if is_idr:
        w.ue(0)                              # idr_pic_id
        w.bit(0)                             # no_output_of_prior_pics_flag
        w.bit(0)                             # long_term_reference_flag
    else:
        w.bit(0)                             # num_ref_idx_active_override_flag
        w.bit(0)                             # ref_pic_list_modification_flag_l0
        w.bit(0)                             # adaptive_ref_pic_marking_mode_flag
        w.ue(0)                              # cabac_init_idc (P slices parse it)
    w.se(0)                                  # slice_qp_delta
    w.ue(0)                                  # disable_deblocking_filter_idc
    w.se(0)                                  # slice_alpha_c0_offset_div2
    w.se(0)                                  # slice_beta_offset_div2
    w.cabac_align()
    return START + bytes((nal_header,)) + w.out() + _escape(b"\x00" * 4)


def h264_stream(gops=2, frames_per_gop=30):
    """An H.264 Annex-B stream: each access unit led by its delimiter, the parameter
    sets re-sent ahead of every IDR (once per GOP, as the goggles do once per second).

    `check_h264.py` wants every access unit to start with an AUD and every keyframe to
    carry its SPS and PPS, and no access unit to be empty -- so the delimiter leads each
    unit and the stream does not end on a lone delimiter.
    """
    s = bytearray()
    for _ in range(max(1, gops)):
        s += AUD + START + SPS + START + PPS
        s += _slice(NAL_IDR, True, 0)
        for fn in range(1, max(1, frames_per_gop)):
            s += AUD + _slice(NAL_P, False, fn % 32)
    return bytes(s)


# --------------------------------------------------------------------------- #
# DUML control frames: the registration and the heartbeat (protocol note section 5)
# --------------------------------------------------------------------------- #
def _crc8(data):
    crc = 0x77
    for b in data:
        crc ^= b
        for _ in range(8):
            crc = (crc >> 1) ^ 0x8C if crc & 1 else crc >> 1
    return crc & 0xFF


def _crc16(data):
    crc = 0x3692
    for b in data:
        crc ^= b
        for _ in range(8):
            crc = (crc >> 1) ^ 0x8408 if crc & 1 else crc >> 1
    return crc & 0xFFFF


def duml_frame(src, dst, seq, cmd_set, cmd_id, payload):
    """One DUML frame (protocol note section 3): the length counts the whole frame,
    CRC-8 over the first three header bytes, CRC-16 over everything before it."""
    length = 13 + len(payload)
    head = bytes((0x55, length & 0xFF, (1 << 2) | ((length >> 8) & 0x03)))
    head += bytes((_crc8(head), src, dst, seq & 0xFF, (seq >> 8) & 0xFF,
                   0x40, cmd_set, cmd_id))       # 0x40: request, ack, no encryption
    body = head + payload
    return body + _crc16(body).to_bytes(2, "little")


def registration_control():
    """The control-channel bytes the goggles expect before it starts sending video:
    the app's two registration requests answered, then the once-per-second heartbeat.
    Returned as a list of (channel-payload) tuples ready to wrap in tunnel packets."""
    app = 0x02          # mobile_app.0
    fpga = 0x3C         # fpga_air.1 -- registration and heartbeat
    register = duml_frame(app, fpga, 0x0001, 0x00, 0x88,
                          bytes.fromhex("1700002300415050000000000002"))      # "APP"
    version = duml_frame(app, fpga, 0x0002, 0x00, 0x88,
                         bytes.fromhex("1d000100000000010007312e32312e31"))   # "1.21.1"
    heartbeat_req = duml_frame(fpga, app, 0x0003, 0x00, 0x88, bytes.fromhex("1900"))
    heartbeat_rsp = duml_frame(app, fpga, 0x0004, 0x00, 0x88,
                               bytes.fromhex("1a00000000"))
    return [register, version, heartbeat_req, heartbeat_rsp]


# --------------------------------------------------------------------------- #
# Packetising the tunnel the way the goggles do
# --------------------------------------------------------------------------- #
def _video_packets(payload):
    """Split one access unit into the goggles' video packets: a run of 4096-byte
    packets then one short packet that ends the access unit (a unit whose size is an
    exact multiple of 4096 is ended by a zero-length packet)."""
    out = []
    i = 0
    n = len(payload)
    while i < n:
        chunk = payload[i:i + VIDEO_CHUNK]
        out.append(chunk)
        i += VIDEO_CHUNK
    if n % VIDEO_CHUNK == 0:
        out.append(b"")            # zero-length terminator
    return out


def aoa_stream(gops=2, frames_per_gop=30, with_control=True, video=None):
    """The whole goggles-side byte stream: video access units packetised into the
    tunnel, with the registration/heartbeat control packets interleaved (a control
    packet may sit between the video packets of one access unit, as on the real link).

    `video` is an Annex-B byte stream to carry through the tunnel as it is (the
    `--video FILE` clip, issue #19 step 2's follow-up); without it the tool builds
    its own synthetic stream (h264_stream). The control channel is the same either
    way. The clip is expected to be check_h264-clean -- each access unit led by its
    delimiter, as the synthetic stream is -- so the units are found by delimiter.
    """
    data = video if video is not None else h264_stream(gops, frames_per_gop)
    packets = []
    control = registration_control() if with_control else []
    ci = 0
    # The control registration goes out first, then the video, heartbeat interleaved.
    for p in control[:2]:
        packets.append(tunnel_packet(CH_CONTROL, p))
    # Split the video into access units (each starts with an AUD) and packetise each.
    units = []
    # The stream always starts with an AUD (the synthetic one, and a check_h264-clean
    # clip both do), so walk it unit by unit.
    starts = [m for m in range(len(data)) if data.startswith(AUD, m)]
    for idx, st in enumerate(starts):
        end = starts[idx + 1] if idx + 1 < len(starts) else len(data)
        units.append(data[st:end])
    for unit in units:
        for chunk in _video_packets(unit):
            packets.append(tunnel_packet(CH_VIDEO, chunk))
        # interleave one control packet between access units (heartbeat after the first)
        if with_control and ci < len(control):
            packets.append(tunnel_packet(CH_CONTROL, control[ci]))
            ci += 1
    return b"".join(packets)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[1])
    ap.add_argument("--out", help="write the tunnel bytes here (default: stdout)")
    ap.add_argument("--gops", type=int, default=2, help="number of keyframe groups")
    ap.add_argument("--frames", type=int, default=30,
                    help="frames per group (the IDR plus this many P slices)")
    ap.add_argument("--video",
                    help="carry a recorded H.264 Annex-B clip's own frames through the "
                         "tunnel (instead of the synthetic stream); --gops/--frames are "
                         "then ignored, and the control channel is unchanged")
    ap.add_argument("--no-control", action="store_true",
                    help="emit video only, no registration/heartbeat")
    ap.add_argument("--json", action="store_true", help="print a summary as JSON")
    args = ap.parse_args(argv)

    video = None
    if args.video:
        with open(args.video, "rb") as f:
            video = f.read()
    stream = aoa_stream(args.gops, args.frames, not args.no_control, video=video)
    if args.out:
        with open(args.out, "wb") as f:
            f.write(stream)
    else:
        sys.stdout.buffer.write(stream)
    if args.json:
        summary = {"bytes": len(stream), "gops": args.gops,
                   "frames_per_gop": args.frames, "control": not args.no_control}
        if video is not None:
            summary["video"] = args.video
        print(json.dumps(summary), file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())