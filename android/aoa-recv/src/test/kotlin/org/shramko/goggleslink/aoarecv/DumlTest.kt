/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * android/aoa-recv Duml against a hardware-captured frame -- no goggles, no USB, no Android. The
 * registration frame below is the exact byte sequence DJI-Unchained-VOC replays on N3 and third-eye
 * verifies on every capture (docs/research/goggles3-aoa-liveview-protocol.md section 5): the builder
 * must reproduce it byte for byte, CRC-8 and CRC-16 included, and answer() must turn a request into
 * the response shape third-eye's hardware runs send (addresses swapped, sequence echoed, response
 * bit set, ack type cleared). Run with gradle testDebugUnitTest (the builder is pure JVM).
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package org.shramko.goggleslink.aoarecv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DumlTest {

    /** The captured N3/Goggles 3 registration request: 0x00/0x88 "APP" to fpga_air.1, seq 0xfef4. */
    private val capturedRegistration = byteArrayOf(
        0x55, 0x1B, 0x04, 0x75, 0x02, 0x3C, 0xF4.toByte(), 0xFE.toByte(), 0x40, 0x00, 0x88.toByte(),
        0x17, 0x00, 0x00, 0x23, 0x00, 0x41, 0x50, 0x50, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02,
        0x58.toByte(), 0xA6.toByte(),
    )

    /** The 0x00/0x88 `17` registration payload: op, field1 0x0000, field2 0x0023, "APP" NUL-padded, role 0x02. */
    private val registerPayload = byteArrayOf(
        0x17, 0x00, 0x00, 0x23, 0x00, 0x41, 0x50, 0x50, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02,
    )

    @Test
    fun the_builder_reproduces_the_hardware_captured_registration_frame() {
        val built = Duml.build(
            src = Duml.DEV_MOBILE_APP,
            dst = Duml.DEV_FPGA_AIR_1,
            seq = 0xFEF4,
            cmdSet = 0x00,
            cmdId = 0x88,
            payload = registerPayload,
        )
        assertArrayEquals(capturedRegistration, built)
    }

    @Test
    fun the_crc_parameters_match_the_capture() {
        // CRC-8 over the first three bytes of the capture is 0x75; CRC-16 over the frame minus its
        // last two bytes is 0xA658 (little-endian 58 A6 in the frame).
        assertEquals(0x75, Duml.crc8(capturedRegistration.copyOfRange(0, 3)))
        assertEquals(0xA658, Duml.crc16(capturedRegistration.copyOfRange(0, capturedRegistration.size - 2)))
    }

    @Test
    fun answer_swaps_the_addresses_echoes_the_sequence_and_sets_the_response_bit() {
        val reply = Duml.answer(capturedRegistration, byteArrayOf(0x18, 0x00, 0x00, 0x00))
        assertEquals(0x3C, reply[4].toInt() and 0xFF)          // src: the goggles answer from fpga_air.1
        assertEquals(Duml.DEV_MOBILE_APP, reply[5].toInt() and 0xFF)  // dst: to the app
        assertEquals(0xFEF4, (reply[6].toInt() and 0xFF) or ((reply[7].toInt() and 0xFF) shl 8))
        assertEquals(0x80, reply[8].toInt() and 0xFF)          // response bit set, ack type cleared
        assertEquals(0x00, reply[9].toInt() and 0xFF)          // same cmd set ...
        assertEquals(0x88.toByte(), reply[10])                 // ... and same cmd id
        // The reply is a well-formed frame: its own length field and CRCs agree with its bytes.
        val length = (reply[1].toInt() and 0xFF) or ((reply[2].toInt() and 0x03) shl 8)
        assertEquals(reply.size, length)
        assertEquals(reply[3].toInt() and 0xFF, Duml.crc8(reply.copyOfRange(0, 3)))
        val crc = Duml.crc16(reply.copyOfRange(0, reply.size - 2))
        assertEquals(crc and 0xFF, reply[reply.size - 2].toInt() and 0xFF)
        assertEquals((crc shr 8) and 0xFF, reply[reply.size - 1].toInt() and 0xFF)
    }

    @Test
    fun wants_ack_is_true_for_a_request_with_an_ack_type_and_false_otherwise() {
        assertTrue(Duml.wantsAck(capturedRegistration))        // flags 0x40: request, ack type 2
        val reply = Duml.answer(capturedRegistration, byteArrayOf(0x18))
        assertFalse(Duml.wantsAck(reply))                      // flags 0x80: response
        val noAck = Duml.build(Duml.DEV_MOBILE_APP, Duml.DEV_FPGA_AIR_1, 0, 0x00, 0x01, ackType = 0)
        assertFalse(Duml.wantsAck(noAck))                      // request, ack type 0
    }
}