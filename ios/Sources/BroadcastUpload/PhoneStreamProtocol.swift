// Shramko Goggles Link for iPhone — the phone-stream protocol v1 wire format (issue #14).
//
// Part of Shramko Goggles Link Mobile (AGPL-3.0-or-later). The format is documented in
// docs/design/phone-stream.md and implemented on the computer side by tools/recv_test.py;
// this file is the Swift side of the same bytes, so the extension and the test receiver
// agree on every byte. The host test tests/test_phone_stream_sender.py packs the same
// synthetic access units with the same algorithm and checks that recv_test.py accepts
// the stream — the two files are a mirror pair, change one and change the other.

import Foundation

enum PhoneStream {
    // The computer listens here (docs/design/phone-stream.md, "Transport").
    static let port: UInt16 = 42421

    // Message types (docs/design/phone-stream.md, "Wire format").
    static let helloType: UInt8 = 0x01  // phone -> computer: u32 code, u16 width, u16 height, u16 fps
    static let ackType: UInt8 = 0x02    // computer -> phone: empty, the code matched
    static let rejectType: UInt8 = 0x03 // computer -> phone: empty, the code did not match
    static let videoType: UInt8 = 0x10  // phone -> computer: one Annex-B access unit
    static let keyframeFlag: UInt8 = 0x01
    static let maxPayload = 4 << 20

    // The 8-byte little-endian header the Eyepiece protocol uses, with the magic 'G P':
    // 'G' 0x47, 'P' 0x50, type, flags, len (u32 LE). Same bytes as recv_test.py header().
    static func header(_ type: UInt8, _ length: UInt32, _ flags: UInt8 = 0) -> Data {
        var bytes = [UInt8](repeating: 0, count: 8)
        bytes[0] = 0x47 // 'G'
        bytes[1] = 0x50 // 'P'
        bytes[2] = type
        bytes[3] = flags
        bytes[4] = UInt8(truncatingIfNeeded: length)
        bytes[5] = UInt8(truncatingIfNeeded: length >> 8)
        bytes[6] = UInt8(truncatingIfNeeded: length >> 16)
        bytes[7] = UInt8(truncatingIfNeeded: length >> 24)
        return Data(bytes)
    }

    // The HELLO message: the pairing code and the shape of the stream, before any picture.
    // Payload is 10 bytes: u32 pairing code, u16 width, u16 height, u16 fps, all LE —
    // the same bytes as recv_test.py hello_msg().
    static func hello(code: UInt32, width: UInt16, height: UInt16, fps: UInt16) -> Data {
        var body = Data(capacity: 10)
        appendLE(&body, value: code, bytes: 4)
        appendLE(&body, value: UInt32(width), bytes: 2)
        appendLE(&body, value: UInt32(height), bytes: 2)
        appendLE(&body, value: UInt32(fps), bytes: 2)
        return header(helloType, UInt32(body.count)) + body
    }

    // One VIDEO message: the header with the keyframe flag, then the Annex-B access unit
    // itself — the same bytes as recv_test.py video_msg().
    static func video(accessUnit: Data, keyframe: Bool) -> Data {
        let flags: UInt8 = keyframe ? keyframeFlag : 0
        return header(videoType, UInt32(accessUnit.count), flags) + accessUnit
    }

    // The keyframe flag comes from the picture itself, never from a guess: the flag is set
    // when the access unit contains an IDR slice (NAL unit type 5). This is the rule the
    // receiver counts against (recv_test.py is_idr), so the flag can not disagree with
    // the stream it carries.
    static func isKeyframe(_ accessUnit: Data) -> Bool {
        for nalType in nalTypes(accessUnit) where nalType == 5 {
            return true
        }
        return false
    }

    // The NAL unit types of one access unit (the low 5 bits of each NAL header byte), in
    // order — the approach of recv_test.py nal_types(): every 3- or 4-byte start code
    // introduces a NAL unit.
    static func nalTypes(_ accessUnit: Data) -> [UInt8] {
        var types: [UInt8] = []
        let bytes = [UInt8](accessUnit)
        var i = 0
        while i + 2 < bytes.count {
            // A start code is 00 00 01, possibly preceded by a fourth zero byte.
            if bytes[i] == 0, bytes[i + 1] == 0, bytes[i + 2] == 1 {
                if i + 3 < bytes.count {
                    types.append(bytes[i + 3] & 0x1F)
                }
                i += 3
                continue
            }
            i += 1
        }
        return types
    }

    private static func appendLE(_ data: inout Data, value: UInt32, bytes: Int) {
        for shift in 0..<bytes {
            data.append(UInt8(truncatingIfNeeded: value >> (8 * shift)))
        }
    }
}