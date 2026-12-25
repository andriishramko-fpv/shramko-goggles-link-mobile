#!/usr/bin/env python3
"""recv_test.py: the computer side of the phone -> computer stream (#14), a test receiver for the
iPhone broadcast extension — pairing code in, H.264 Annex-B file out.

The iPhone's ReplayKit broadcast upload extension captures the screen, encodes it with VideoToolbox and
sends it over the local network (the format is documented in docs/design/phone-stream.md). This tool
listens for that stream on the computer, checks the pairing code the phone shows and the user types
here, and saves everything it received to a .h264 file — so the extension can be tested without goggles
and without the main project's mode. The wire format is the project's own: the 8-byte little-endian
header of the Eyepiece protocol with the magic 'G P', a HELLO carrying the pairing code, ACK/REJECT,
then one VIDEO message per access unit (flags bit 0 = keyframe). The picture-shape checks follow
tools/fake_receiver.py and the main project's eyepiece-pc/selftest.py (malformed(), checks()); the
user's own ffprobe is only used for B-frames and reference frames.

    python tools/recv_test.py --code N [--bind ADDR] [--port 42421] [--out FILE] [--frames N] [--json]

By default it binds to the machine's private (RFC 1918) local-network address and never to a public one;
--bind overrides it (127.0.0.1 for a loopback test). One PASS/FAIL line per check and a short summary;
exit code 0 when every check passes, 1 on any FAIL, 2 when the pairing code is rejected or the stream
does not follow the protocol. A check that needs ffprobe prints SKIP and does not fail the run when
ffprobe is missing or the stream does not probe.

Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
"""
import argparse
import json
import re
import shutil
import socket
import struct
import subprocess
import sys
from pathlib import Path

PS_PORT = 42421
PS_VERSION = 1
PS_HELLO = 0x01    # phone -> computer: u32 code, u16 width, u16 height, u16 fps
PS_ACK = 0x02      # computer -> phone: empty, the code matched
PS_REJECT = 0x03   # computer -> phone: empty, the code did not match
PS_VIDEO = 0x10    # phone -> computer: one Annex-B access unit; flags bit0 = keyframe
PS_FLAG_KEY = 0x01
PS_MAX_PAYLOAD = 4 << 20

_HDR = struct.Struct('<BBBBI')          # magic0 'G', magic1 'P', type, flags, len
HDR_SIZE = _HDR.size                    # 8
_HELLO = struct.Struct('<IHHH')         # code, width, height, fps

_START = re.compile(rb'\x00\x00\x00\x01|\x00\x00\x01')


def header(msg_type, length, flags=0):
    return _HDR.pack(ord('G'), ord('P'), msg_type, flags, length)


def video_msg(access_unit, keyframe):
    """One VIDEO message: the header with the keyframe flag, then the Annex-B access unit itself."""
    flags = PS_FLAG_KEY if keyframe else 0
    return header(PS_VIDEO, len(access_unit), flags) + bytes(access_unit)


def hello_msg(code, width, height, fps):
    """The HELLO message: the pairing code and the shape of the stream, before any picture."""
    body = _HELLO.pack(code & 0xFFFFFFFF, width & 0xFFFF, height & 0xFFFF, fps & 0xFFFF)
    return header(PS_HELLO, len(body)) + body


class Reader:
    """Incremental parser of the phone -> computer direction (the Eyepiece protocol's Reader, magic 'G P')."""

    def __init__(self):
        self.buf = bytearray()

    def feed(self, data):
        """Append bytes, yield (msg_type, flags, payload) for each complete message."""
        self.buf.extend(data)
        out = []
        while len(self.buf) >= HDR_SIZE:
            m0, m1, mtype, flags, length = _HDR.unpack_from(self.buf, 0)
            if m0 != ord('G') or m1 != ord('P'):
                del self.buf[0]  # resync: drop one byte and retry
                continue
            if length > PS_MAX_PAYLOAD:
                raise ValueError('phone-stream payload too large: %d' % length)
            if len(self.buf) < HDR_SIZE + length:
                break
            payload = bytes(self.buf[HDR_SIZE:HDR_SIZE + length])
            del self.buf[:HDR_SIZE + length]
            out.append((mtype, flags, payload))
        return out


def nal_types(access_unit):
    """The NAL unit types of one access unit (the low 5 bits of each NAL header byte), in order —
    the approach of tools/fake_receiver.py, following the main project's eyepiece-pc/annexb.py
    (Shramko Goggles Link, AGPL-3.0-or-later)."""
    return [access_unit[m.end()] & 0x1F for m in _START.finditer(access_unit)
            if m.end() < len(access_unit)]


def is_idr(access_unit):
    return 5 in nal_types(access_unit)


def malformed(access_unit, key):
    """Is this access unit not what the decoder takes? Every picture must start with an access unit
    delimiter (NAL 9) and every keyframe must carry its SPS (NAL 7) — tools/fake_receiver.py
    malformed(), from the main project's eyepiece-pc/selftest.py."""
    types = nal_types(access_unit)
    return not types or types[0] != 9 or (key and 7 not in types)


def lan_address():
    """The machine's private (RFC 1918) local-network address, or None. The UDP connect sends nothing;
    it only asks the OS which interface a local-network packet would leave by."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(('192.0.2.1', 1))
        ip = s.getsockname()[0]
    except OSError:
        return None
    finally:
        s.close()
    if ip.startswith('10.') or ip.startswith('192.168.'):
        return ip
    parts = ip.split('.')
    if len(parts) == 4 and parts[0] == '172' and parts[1].isdigit() and 16 <= int(parts[1]) <= 31:
        return ip
    return None


def probe(path):
    """The user's own ffprobe on the saved stream: has_b_frames and refs, or None — the same probe as
    tools/fake_receiver.py (a raw stream reports refs only when the frames are counted)."""
    ffprobe = shutil.which('ffprobe')
    if ffprobe is None:
        return None
    r = subprocess.run([ffprobe, '-v', 'error', '-count_frames', '-select_streams', 'v:0',
                        '-show_entries', 'stream=width,height,refs,has_b_frames',
                        '-of', 'json', str(path)], capture_output=True, text=True)
    if r.returncode != 0:
        return None
    try:
        return json.loads(r.stdout)['streams'][0]
    except (KeyError, IndexError, ValueError):
        return None


def serve(bind, port, code, out_path, frames=0):
    """Listen on bind:port, accept one phone sender, check the pairing code and record the stream.

    Returns the session dict: what arrived and how it looked. The .h264 file is only opened once the
    pairing code matched, so a rejected run writes nothing. `frames` stops after that many pictures
    (0 = until the sender closes the connection)."""
    s = dict(hello=None, rejected=False, error=None, video=0, keys=0, key_mismatch=0, malformed=0,
             bytes=0, out=str(out_path), port=port)
    srv = socket.socket()
    srv.bind((bind, port))
    srv.listen(1)
    s['port'] = srv.getsockname()[1]
    print('recv_test: listening on %s:%d, waiting for the phone (Ctrl-C to stop)' % (bind, s['port']),
          file=sys.stderr, flush=True)
    conn, _ = srv.accept()
    rd = Reader()
    out = None
    try:
        paired = False
        while True:
            try:
                data = conn.recv(1 << 20)
            except OSError:
                break
            if not data:
                break
            try:
                msgs = rd.feed(data)
            except ValueError as exc:
                s['error'] = str(exc)
                break
            for mtype, flags, payload in msgs:
                if not paired:
                    if mtype != PS_HELLO or len(payload) != _HELLO.size:
                        s['error'] = 'the first message must be the HELLO with the pairing code'
                        break
                    pcode, width, height, fps = _HELLO.unpack(payload)
                    if pcode != code:
                        s['rejected'] = True
                        conn.sendall(header(PS_REJECT, 0))
                        break
                    s['hello'] = dict(code=pcode, width=width, height=height, fps=fps)
                    out = open(out_path, 'wb')
                    conn.sendall(header(PS_ACK, 0))
                    paired = True
                    continue
                if mtype != PS_VIDEO:
                    continue
                au = payload
                key = bool(flags & PS_FLAG_KEY)
                s['video'] += 1
                s['keys'] += key
                s['key_mismatch'] += key != is_idr(au)
                s['malformed'] += bool(malformed(au, key))
                s['bytes'] += len(au)
                out.write(au)
                if frames and s['video'] >= frames:
                    break
            if s['error'] or s['rejected'] or (frames and s['video'] >= frames):
                break
    finally:
        if out is not None:
            out.close()
        conn.close()
        srv.close()
    return s


def checks(s, pr):
    """Named PASS/FAIL checks of one run — the same names tools/fake_receiver.py prints for the parts
    that do not need the sender's own statistics. A check is None (SKIP) when it needs ffprobe and the
    probe did not run."""
    out = {
        'pairing code matched': s['hello'] is not None and not s['rejected'],
        'keyframe flag == IDR': s['key_mismatch'] == 0,
        'every picture starts with an AUD, keyframes carry SPS': s['malformed'] == 0,
    }
    if pr is None:
        out['no B-frames'] = None
        out['one reference frame'] = None
    else:
        out['no B-frames'] = str(pr.get('has_b_frames', '0')) == '0'
        out['one reference frame'] = str(pr.get('refs', '1')) == '1'
    return out


def main(argv=None):
    ap = argparse.ArgumentParser(
        description='The computer side of the phone -> computer stream (#14): a test receiver for the '
                    'iPhone broadcast extension.')
    ap.add_argument('--code', type=int, default=None,
                    help='the pairing code shown on the phone (asked for when omitted)')
    ap.add_argument('--bind', default=None,
                    help="the address to listen on (default: the machine's private local-network "
                         'address; 127.0.0.1 for a loopback test)')
    ap.add_argument('--port', type=int, default=PS_PORT,
                    help='the TCP port to listen on (default 42421)')
    ap.add_argument('--out', default=None,
                    help='where to save the received Annex-B stream (default phone-stream.h264 here)')
    ap.add_argument('--frames', type=int, default=0,
                    help='stop after N pictures (0 = until the sender closes the connection)')
    ap.add_argument('--json', action='store_true', help='machine-readable output')
    args = ap.parse_args(argv)

    code = args.code
    if code is None:
        try:
            code = int(input('pairing code shown on the phone: ').strip())
        except ValueError:
            print('recv_test: the pairing code must be a number', file=sys.stderr)
            return 2
    bind = args.bind
    if bind is None:
        bind = lan_address()
        if bind is None:
            print('recv_test: no private local-network address found: connect this machine to the '
                  'local network or pass --bind', file=sys.stderr)
            return 2
    out_path = Path(args.out) if args.out else Path.cwd() / 'phone-stream.h264'

    s = serve(bind, args.port, code, out_path, args.frames)
    if s['error']:
        print('recv_test: %s' % s['error'], file=sys.stderr)
        return 2
    if s['rejected']:
        print('recv_test: pairing code rejected, it does not match the one on the phone',
              file=sys.stderr)
        return 2

    pr = probe(out_path) if s['video'] else None
    result = checks(s, pr)
    failed = any(v is False for v in result.values())

    if args.json:
        print(json.dumps({'port': s['port'], 'hello': s['hello'], 'video': s['video'],
                          'keys': s['keys'], 'bytes': s['bytes'], 'out': s['out'],
                          'probe': pr, 'checks': result, 'ok': not failed}, indent=2))
    else:
        for name, passed in result.items():
            verdict = 'SKIP' if passed is None else ('PASS' if passed else 'FAIL')
            print('%-4s %s' % (verdict, name))
        print('Received %d pictures (%d keyframes, %d bytes); saved to %s'
              % (s['video'], s['keys'], s['bytes'], s['out']))
    return 1 if failed else 0


if __name__ == '__main__':
    sys.exit(main())