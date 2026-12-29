/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * The DUML (SerialTalk / V1) frame builder of the AOA control channel
 * (docs/research/goggles3-aoa-liveview-protocol.md section 3): the phone registers with the goggles
 * and answers their heartbeat and identity requests with these frames, and the goggles answers back
 * with the same framing. The parameters are the ones third-eye verifies byte for byte on every frame
 * in every capture: CRC-8 over the first three bytes (reflected polynomial 0x8C, init 0x77) and a
 * trailing CRC-16 over the whole frame minus its last two bytes (reflected polynomial 0x8408, init
 * 0x3692, little-endian). Written from the protocol description and the captured frames, not copied
 * code; the test pins the builder against a hardware-captured registration frame.
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package org.shramko.goggleslink.aoarecv

/** Builds and parses the DUML frames of the AOA control channel (0x49 / port 0x5749). */
object Duml {
    /** The frame overhead: magic, length (2), CRC-8, src, dst, seq (2), flags, cmd set, cmd id, CRC-16 (2). */
    const val OVERHEAD = 13

    /** The phone app's bus address (mobile_app.0). */
    const val DEV_MOBILE_APP = 0x02

    /** fpga_air.1: registration and the once-per-second heartbeat. */
    const val DEV_FPGA_AIR_1 = 0x3C

    /** fpga_air.5: the goggles' once-per-second identity request. */
    const val DEV_FPGA_AIR_5 = 0xBC

    /** CRC-8 over the frame's first three bytes: reflected polynomial 0x8C, init 0x77. */
    fun crc8(data: ByteArray): Int {
        var crc = 0x77
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc shr 1) xor 0x8C else crc shr 1 }
        }
        return crc and 0xFF
    }

    /** CRC-16 over a whole frame minus its last two bytes: reflected polynomial 0x8408, init 0x3692. */
    fun crc16(data: ByteArray): Int {
        var crc = 0x3692
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc shr 1) xor 0x8408 else crc shr 1 }
        }
        return crc and 0xFFFF
    }

    /**
     * Serialises one DUML frame. [ackType] 2 is the request-with-ack the handsets send; a response
     * carries ackType 0 and the request's sequence number (see [answer]).
     */
    fun build(
        src: Int,
        dst: Int,
        seq: Int,
        cmdSet: Int,
        cmdId: Int,
        payload: ByteArray = ByteArray(0),
        isResponse: Boolean = false,
        ackType: Int = 2,
        version: Int = 1,
    ): ByteArray {
        val length = OVERHEAD + payload.size
        require(length <= 0x3FF) { "DUML frame too long: $length" }
        val header = byteArrayOf(
            0x55,
            (length and 0xFF).toByte(),
            (((version and 0x3F) shl 2) or ((length shr 8) and 0x03)).toByte(),
        )
        val flags = ((if (isResponse) 1 else 0) shl 7) or ((ackType and 3) shl 5)
        val body = header + byteArrayOf(crc8(header).toByte()) + byteArrayOf(
            (src and 0xFF).toByte(),
            (dst and 0xFF).toByte(),
            (seq and 0xFF).toByte(),
            ((seq shr 8) and 0xFF).toByte(),
            flags.toByte(),
            (cmdSet and 0xFF).toByte(),
            (cmdId and 0xFF).toByte(),
        ) + payload
        val crc = crc16(body)
        return body + (crc and 0xFF).toByte() + ((crc shr 8) and 0xFF).toByte()
    }

    /**
     * The response to a request frame: the addresses swapped, the sequence echoed, the response bit
     * set and the ack type cleared -- third-eye's make_ack, which its hardware runs send.
     */
    fun answer(request: ByteArray, payload: ByteArray): ByteArray {
        require(request.size >= OVERHEAD) { "frame too short to be a DUML request" }
        val length = (request[1].toInt() and 0xFF) or ((request[2].toInt() and 0x03) shl 8)
        require(length == request.size) { "frame length field disagrees with its size" }
        val version = request[2].toInt() shr 2
        return build(
            src = request[5].toInt() and 0xFF,
            dst = request[4].toInt() and 0xFF,
            seq = (request[6].toInt() and 0xFF) or ((request[7].toInt() and 0xFF) shl 8),
            cmdSet = request[9].toInt() and 0xFF,
            cmdId = request[10].toInt() and 0xFF,
            payload = payload,
            isResponse = true,
            ackType = 0,
            version = version,
        )
    }

    /** True when the peer expects an answer: a request whose ack type is not zero. */
    fun wantsAck(frame: ByteArray): Boolean {
        if (frame.size < OVERHEAD) return false
        val flags = frame[8].toInt() and 0xFF
        return (flags and 0x80) == 0 && ((flags shr 5) and 3) != 0
    }
}