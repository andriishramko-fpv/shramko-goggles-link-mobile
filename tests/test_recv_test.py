"""tools/recv_test.py: the verdicts of a tiny Python phone sender — pairing, the saved stream and the
picture-shape checks, on a synthetic stream that needs no phone, no goggles and no ffmpeg.

The sender is a plain socket client in this file (the wire format is tools/recv_test.py itself: the
'G P' header, HELLO with the pairing code, ACK/REJECT, one VIDEO per access unit); the pictures are
hand-built Annex-B access units (AUD first, the keyframe carrying SPS+PPS+IDR) — the shape checks only
read NAL header bytes, so nothing has to decode. The receiver runs as a subprocess with --json, so the
test sees exactly what a user sees.
Run: python -m pytest -q tests. Part of Shramko Goggles Link Mobile (AGPL-3.0-or-later)."""
import importlib.util
import json
import socket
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


def _au(*nals):
    """One Annex-B access unit from whole NAL units (each the start code + the NAL header byte + payload)."""
    return b''.join(b'\x00\x00\x00\x01' + n for n in nals)


# Hand-built access units: the shape checks read NAL header bytes only (AUD 0x69, SPS 0x67, PPS 0x68,
# IDR 0x65, non-IDR slice 0x61 — nal_ref_idc 3), so the pictures do not have to decode.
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


def _send(port, aus, code=CODE, key_on_index=None, strip_aud_index=None):
    """One sender run: HELLO with the pairing code, wait for ACK or REJECT, then one VIDEO per access
    unit — the keyframe flag set when the picture is a keyframe, or with a planted fault (a keyframe
    flag on a non-IDR, a picture without its AUD) — then half-close and drain."""
    sock = socket.create_connection(('127.0.0.1', port), timeout=60)
    try:
        sock.sendall(recv_test.hello_msg(code, 1920, 1080, 30))
        resp = _recv_exact(sock, recv_test.HDR_SIZE)
        assert resp, 'the receiver closed without answering the HELLO'
        m0, m1, mtype, _flags, _len = recv_test._HDR.unpack(resp)
        assert (m0, m1) == (ord('G'), ord('P')), 'the answer is not a phone-stream message'
        if mtype == recv_test.PS_REJECT:
            return 'reject'
        assert mtype == recv_test.PS_ACK, 'expected ACK, got type %d' % mtype
        for i, au in enumerate(aus):
            if strip_aud_index == i:
                assert au.startswith(b'\x00\x00\x00\x01\x69'), \
                    'picture %d does not start with an AUD' % i
                au = au[5:]
            key = (i == key_on_index) if key_on_index is not None else recv_test.is_idr(au)
            sock.sendall(recv_test.video_msg(au, key))
        # half-close, then drain: closing with the answer unread could send a reset that discards the tail
        sock.shutdown(socket.SHUT_WR)
        sock.settimeout(30)
        while sock.recv(65536):
            pass
    finally:
        sock.close()
    return 'ok'


def _run_case(d, name, aus, **sender_kwargs):
    """Start the receiver as a subprocess, wait for its listening line, send one run, return the sender's
    verdict, the parsed --json (when it printed one), the exit code and the output path."""
    port = _free_port()
    out = d / ('received-%s.h264' % name)
    p = subprocess.Popen([sys.executable, str(TOOLS / 'recv_test.py'), '--code', str(CODE),
                          '--bind', '127.0.0.1', '--port', str(port), '--out', str(out), '--json'],
                         stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    try:
        line = p.stderr.readline()
        assert 'listening' in line, 'recv_test did not start listening: %r' % line
        verdict = _send(port, aus, **sender_kwargs)
        stdout, stderr = p.communicate(timeout=120)
    finally:
        if p.poll() is None:
            p.kill()
            p.communicate()
    return dict(verdict=verdict, result=json.loads(stdout) if stdout.strip() else None,
                returncode=p.returncode, out=out, stderr=stderr)


def test_good_run_pairs_and_saves_the_stream(tmp_path):
    aus = [KEY_AU, NONKEY_AU, NONKEY_AU]
    r = _run_case(tmp_path, 'good', aus)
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
    r = _run_case(tmp_path, 'reject', [KEY_AU], code=CODE + 1)
    assert r['verdict'] == 'reject'
    assert r['returncode'] == 2, r
    assert not r['out'].exists(), 'a rejected run must not write the .h264 file'


def test_keyframe_flag_on_non_idr_fails(tmp_path):
    r = _run_case(tmp_path, 'keyflag', [KEY_AU, NONKEY_AU], key_on_index=1)
    assert r['returncode'] == 1, r
    assert r['result']['checks']['keyframe flag == IDR'] is False


def test_picture_without_aud_fails(tmp_path):
    r = _run_case(tmp_path, 'no-aud', [KEY_AU, NONKEY_AU], strip_aud_index=1)
    assert r['returncode'] == 1, r
    assert r['result']['checks']['every picture starts with an AUD, keyframes carry SPS'] is False