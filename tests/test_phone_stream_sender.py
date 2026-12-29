"""The Swift side of the phone-stream protocol v1, checked against the computer side without a phone.

ios/Sources/BroadcastUpload/PhoneStreamProtocol.swift is the iPhone broadcast extension's wire format;
tools/recv_test.py is the computer side. This test is the mirror pair the Swift file names: it packs
synthetic H.264 access units into protocol v1 frames with the same algorithm the Swift code uses —
the 8-byte 'G P' header, the HELLO with the pairing code, one VIDEO per access unit, and the keyframe
flag read from the picture's own NAL types — and checks two things. First, that the bytes the Swift
algorithm produces are byte-for-byte the bytes tools/recv_test.py itself builds, so the two sides can
not drift apart. Second, that the computer side accepts the packed stream and refuses a planted bad one
with a clear message, so the extension's framing is proven without a phone, a Mac or goggles.

The pictures are hand-built Annex-B access units (the AUD first, the keyframe carrying SPS+PPS+IDR),
the same shape tools/recv_test.py and tests/test_recv_test.py use: the shape checks only read NAL
header bytes, so nothing has to decode. Run: python -X utf8 -m pytest -q tests. Part of Shramko
Goggles Link Mobile (AGPL-3.0-or-later)."""
import importlib.util
import json
import socket
import struct
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TOOLS = ROOT / 'tools'


def _load(name):
    spec = importlib.util.spec_from_file_location(name, TOOLS / (name + '.py'))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


recv_test = _load('recv_test')

CODE = 123456


# --- the Swift algorithm, ported byte for byte from PhoneStreamProtocol.swift -------------------
# These three functions are the Python mirror of the Swift code. If the Swift side changes, change
# these too and the reference-equality test below fails until they agree again.

def swift_header(msg_type, length, flags=0):
    """PhoneStream.header: 'G' 0x47, 'P' 0x50, type, flags, len little-endian."""
    return struct.pack('<BBBBI', 0x47, 0x50, msg_type, flags, length)


def swift_hello(code, width, height, fps):
    """PhoneStream.hello: the 10-byte payload (u32 code, u16 width, u16 height, u16 fps) under a HELLO header."""
    body = struct.pack('<IHHH', code & 0xFFFFFFFF, width & 0xFFFF, height & 0xFFFF, fps & 0xFFFF)
    return swift_header(0x01, len(body)) + body


def swift_nal_types(access_unit):
    """PhoneStream.nalTypes: the low 5 bits of each NAL header byte, at every 00 00 01 start code."""
    types = []
    i = 0
    n = len(access_unit)
    while i + 2 < n:
        if access_unit[i] == 0 and access_unit[i + 1] == 0 and access_unit[i + 2] == 1:
            if i + 3 < n:
                types.append(access_unit[i + 3] & 0x1F)
            i += 3
            continue
        i += 1
    return types


def swift_is_keyframe(access_unit):
    """PhoneStream.isKeyframe: the flag is set when the access unit contains an IDR slice (NAL type 5)."""
    return 5 in swift_nal_types(access_unit)


def swift_video(access_unit, keyframe):
    """PhoneStream.video: the header with the keyframe flag, then the Annex-B access unit."""
    flags = 0x01 if keyframe else 0
    return swift_header(0x10, len(access_unit), flags) + access_unit


# --- the synthetic pictures, the same shape tests/test_recv_test.py uses ------------------------

def _au(*nals):
    return b''.join(b'\x00\x00\x00\x01' + n for n in nals)


# AUD 0x69, SPS 0x67, PPS 0x68, IDR 0x65, non-IDR slice 0x61 (nal_ref_idc 3) — the shape checks read
# NAL header bytes only, so the pictures do not have to decode.
KEY_AU = _au(b'\x69\xe4\x60\x12', b'\x67\x42\x00\x1e', b'\x68\xce\x3c\x80', b'\x65\x88\x84\x00')
NONKEY_AU = _au(b'\x69\x81\x00\x20', b'\x61\x88\x84\x01')


def _free_port():
    s = socket.socket()
    s.bind(('127.0.0.1', 0))
    port = s.getsockname()[1]
    s.close()
    return port


def _recv_exact(sock, n):
    buf = b''
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            break
        buf += chunk
    return buf


def _send(port, packed_hello, aus, keyframe_override=None):
    """One sender run over the socket: the packed HELLO, wait for ACK or REJECT, then the packed VIDEO
    messages — the keyframe flag from the picture itself, or a planted one when keyframe_override says
    which index to force. Then half-close and drain."""
    sock = socket.create_connection(('127.0.0.1', port), timeout=60)
    try:
        sock.sendall(packed_hello)
        resp = _recv_exact(sock, recv_test.HDR_SIZE)
        assert resp, 'the receiver closed without answering the HELLO'
        m0, m1, mtype, _flags, _len = recv_test._HDR.unpack(resp)
        assert (m0, m1) == (ord('G'), ord('P')), 'the answer is not a phone-stream message'
        if mtype == recv_test.PS_REJECT:
            return 'reject'
        assert mtype == recv_test.PS_ACK, 'expected ACK, got type %d' % mtype
        for i, au in enumerate(aus):
            key = swift_is_keyframe(au)
            if keyframe_override == i:
                key = not key
            sock.sendall(swift_video(au, key))
        sock.shutdown(socket.SHUT_WR)
        sock.settimeout(30)
        while sock.recv(65536):
            pass
    finally:
        sock.close()
    return 'ok'


def _run_case(d, name, packed_hello, aus, **sender_kwargs):
    """Start the receiver as a subprocess, wait for its listening line, send one run, return the sender's
    verdict, the parsed --json, the exit code and the output path."""
    port = _free_port()
    out = d / ('received-%s.h264' % name)
    p = subprocess.Popen([sys.executable, str(TOOLS / 'recv_test.py'), '--code', str(CODE),
                          '--bind', '127.0.0.1', '--port', str(port), '--out', str(out), '--json'],
                         stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    try:
        line = p.stderr.readline()
        assert 'listening' in line, 'recv_test did not start listening: %r' % line
        verdict = _send(port, packed_hello, aus, **sender_kwargs)
        stdout, stderr = p.communicate(timeout=120)
    finally:
        if p.poll() is None:
            p.kill()
            p.communicate()
    return dict(verdict=verdict, result=json.loads(stdout) if stdout.strip() else None,
                returncode=p.returncode, out=out, stderr=stderr)


# --- the tests ----------------------------------------------------------------------------------

def test_swift_packing_is_byte_identical_to_the_reference():
    """The Swift algorithm and tools/recv_test.py build the same bytes, so the two sides can not drift."""
    assert swift_hello(CODE, 1920, 1080, 30) == recv_test.hello_msg(CODE, 1920, 1080, 30)
    for au, key in ((KEY_AU, True), (NONKEY_AU, False)):
        assert swift_is_keyframe(au) == key, 'the Swift keyframe rule disagrees with the picture'
        assert swift_video(au, key) == recv_test.video_msg(au, key)


def test_good_stream_packed_by_the_swift_algorithm_is_accepted(tmp_path):
    """The computer side accepts the stream the Swift sender would send: pairing, the saved bytes and the
    picture-shape checks all pass."""
    aus = [KEY_AU, NONKEY_AU, NONKEY_AU]
    r = _run_case(tmp_path, 'good', swift_hello(CODE, 1920, 1080, 30), aus)
    assert r['verdict'] == 'ok'
    assert r['returncode'] == 0, r
    res = r['result']
    assert res is not None
    for name in ('pairing code matched', 'keyframe flag == IDR',
                 'every picture starts with an AUD, keyframes carry SPS'):
        assert res['checks'][name] is True, (name, res)
    assert res['video'] == 3
    assert res['keys'] == 1
    assert res['hello'] == {'code': CODE, 'width': 1920, 'height': 1080, 'fps': 30}
    assert r['out'].read_bytes() == b''.join(aus)


def test_wrong_pairing_code_is_rejected(tmp_path):
    """Negative control: a wrong pairing code streams nothing and the receiver answers REJECT."""
    r = _run_case(tmp_path, 'reject', swift_hello(CODE + 1, 1920, 1080, 30), [KEY_AU])
    assert r['verdict'] == 'reject'
    assert r['returncode'] == 2, r
    assert not r['out'].exists(), 'a rejected run must not write the .h264 file'


def test_keyframe_flag_that_disagrees_with_the_picture_fails(tmp_path):
    """Negative control: the Swift sender reads the flag from the picture, so it can not disagree; if a
    planted flag does (a keyframe flag on a non-IDR), the receiver catches it."""
    r = _run_case(tmp_path, 'keyflag', swift_hello(CODE, 1920, 1080, 30), [KEY_AU, NONKEY_AU],
                  keyframe_override=1)
    assert r['returncode'] == 1, r
    assert r['result']['checks']['keyframe flag == IDR'] is False


def test_picture_without_an_aud_fails(tmp_path):
    """Negative control: every access unit must start with an access unit delimiter; a picture that lost
    its AUD is refused with a clear message."""
    # Drop the 5-byte AUD (start code + the NAL header byte 0x69) from the second picture, the same way
    # tests/test_recv_test.py does: the picture then no longer starts with an access unit delimiter.
    assert NONKEY_AU.startswith(b'\x00\x00\x00\x01\x69')
    stripped = [KEY_AU, NONKEY_AU[5:]]
    r = _run_case(tmp_path, 'no-aud', swift_hello(CODE, 1920, 1080, 30), stripped)
    assert r['returncode'] == 1, r
    assert r['result']['checks']['every picture starts with an AUD, keyframes carry SPS'] is False