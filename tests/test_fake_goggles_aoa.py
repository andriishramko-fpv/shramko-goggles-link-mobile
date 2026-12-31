"""tools/fake_goggles_aoa.py: the goggles-side AOA stand-in (issue #19, step 2).

The contract these checks pin down, all read off docs/research/goggles3-aoa-liveview-protocol.md:
the tunnel framing is the 55 CC LogicLink multiplexer (channel 0x4A video, 0x49 control,
version 0x57, little-endian length) and it frames cleanly with nothing to resynchronise;
the video channel concatenates into an H.264 Annex-B stream carrying the goggles' exact
SPS and PPS; the control channel carries the DUML registration ("APP", "1.21.1") and the
heartbeat, with the goggles' CRC-8/CRC-16 parameters. The extracted video channel is the
stream tools/check_h264.py (issue #25) validates -- run it on the video channel to confirm.
Run: python -m pytest -q tests. Part of Shramko Goggles Link Mobile (AGPL-3.0-or-later).
"""
import importlib.util
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
_spec = importlib.util.spec_from_file_location(
    "fake_goggles_aoa", ROOT / "tools" / "fake_goggles_aoa.py")
fg = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(fg)

_START = re.compile(rb"\x00\x00\x00\x01")


def _demux(stream):
    """The tunnel demuxer the protocol note describes: walk 55 CC packets, split the
    video (0x4A) payloads from the control (0x49) ones, count bytes dropped resyncing."""
    video = bytearray()
    control = []
    resync = 0
    i = 0
    n = len(stream)
    while i + 8 <= n:
        plausible = (stream[i] == 0x55 and stream[i + 1] == 0xCC
                     and stream[i + 3] == 0x57 and stream[i + 2] in (0x49, 0x4A))
        if plausible:
            length = int.from_bytes(stream[i + 4:i + 8], "little")
            if 0 <= length <= 0x10000 and i + 8 + length <= n:
                payload = stream[i + 8:i + 8 + length]
                if stream[i + 2] == 0x4A:
                    video += payload
                else:
                    control.append(payload)
                i += 8 + length
                continue
        i += 1
        resync += 1
    return bytes(video), control, resync


def test_stream_frames_with_nothing_to_resync():
    stream = fg.aoa_stream()
    video, control, resync = _demux(stream)
    assert resync == 0
    assert len(video) > 0
    assert len(control) > 0


def test_video_channel_carries_the_goggles_parameter_sets():
    stream = fg.aoa_stream()
    video, _, _ = _demux(stream)
    assert video.startswith(fg.START), "the stream is an Annex-B byte stream"
    assert fg.START + fg.SPS in video, "the goggles' exact SPS is present"
    assert fg.START + fg.PPS in video, "the goggles' exact PPS is present"
    # The documented 27-byte SPS and 4-byte PPS, with the right NAL types.
    assert len(fg.SPS) == 27 and fg.SPS[0] & 0x1F == 7
    assert len(fg.PPS) == 4 and fg.PPS[0] & 0x1F == 8


def test_video_channel_has_idr_p_slices_and_delimiters():
    stream = fg.aoa_stream(gops=2, frames_per_gop=5)
    video, _, _ = _demux(stream)
    types = {video[m.end()] & 0x1F for m in _START.finditer(video) if m.end() < len(video)}
    assert 5 in types, "an IDR slice (NAL 5)"
    assert 1 in types, "a non-IDR slice (NAL 1)"
    assert 9 in types, "an access unit delimiter (NAL 9)"


def test_control_channel_carries_the_registration():
    stream = fg.aoa_stream()
    _, control, _ = _demux(stream)
    joined = b"".join(control)
    # The "APP" registration request and the "1.21.1" version request (protocol note §5).
    assert bytes.fromhex("1700002300415050000000000002") in joined
    assert bytes.fromhex("1d000100000000010007312e32312e31") in joined


def test_duml_frames_carry_the_goggles_crc_parameters():
    for frame in fg.registration_control():
        assert frame[0] == 0x55
        length = frame[1] | ((frame[2] & 0x03) << 8)
        assert length == len(frame), "the length counts the whole frame"
        assert fg._crc8(frame[0:3]) == frame[3], "CRC-8 over the first three header bytes"
        assert fg._crc16(frame[:-2]).to_bytes(2, "little") == frame[-2:], \
            "CRC-16 over everything before it"


def test_no_control_emits_video_only():
    stream = fg.aoa_stream(with_control=False)
    video, control, resync = _demux(stream)
    assert resync == 0
    assert len(video) > 0
    assert control == []


def test_a_large_access_unit_is_packetised_into_4096_byte_chunks():
    # The goggles packetise each access unit as a run of 4096-byte video packets then a
    # short one; a unit that is an exact multiple of 4096 is ended by a zero-length one.
    unit = bytes((i * 7 + 1) & 0xFF for i in range(5120))
    packets = fg._video_packets(unit)
    assert len(packets[0]) == 4096
    assert len(packets[1]) == 5120 - 4096
    assert b"".join(packets) == unit
    exact = bytes(4096 * 2)
    assert fg._video_packets(exact)[-1] == b""


def test_video_file_carries_the_clip_own_frames_through_the_tunnel(tmp_path):
    # --video FILE (issue #19 step 2's follow-up) carries a recorded clip's own Annex-B
    # frames through the tunnel, unchanged, with the control channel still there. The clip
    # is built with non-default geometry so a tunnel that ignored the file and fell back to
    # the synthetic stream (gops=2, frames=30) would not match it.
    clip = fg.h264_stream(gops=1, frames_per_gop=3)
    assert clip != fg.h264_stream(), "the clip differs from the synthetic default"
    src = tmp_path / "clip.264"
    src.write_bytes(clip)
    out = tmp_path / "tunnel.bin"
    assert fg.main(["--video", str(src), "--out", str(out)]) == 0
    video, control, resync = _demux(out.read_bytes())
    assert resync == 0, "the tunnel frames cleanly with nothing to resynchronise"
    assert video == clip, "the tunnel carries the file's own frames, unchanged"
    assert control, "the control channel (registration + heartbeat) is unchanged"


def test_video_file_without_control_emits_the_clip_video_only(tmp_path):
    # --video with --no-control: the clip's frames still go through, control channel empty.
    clip = fg.h264_stream(gops=1, frames_per_gop=2)
    src = tmp_path / "clip.264"
    src.write_bytes(clip)
    out = tmp_path / "tunnel.bin"
    assert fg.main(["--video", str(src), "--no-control", "--out", str(out)]) == 0
    video, control, resync = _demux(out.read_bytes())
    assert resync == 0
    assert video == clip
    assert control == []