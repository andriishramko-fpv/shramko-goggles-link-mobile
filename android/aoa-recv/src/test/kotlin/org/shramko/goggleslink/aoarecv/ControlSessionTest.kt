/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * android/aoa-recv ControlSession with a fake sink and a fake clock -- no goggles, no USB, no Android.
 * The contract these checks pin down, read off docs/research/goggles3-aoa-liveview-protocol.md
 * section 5 and third-eye's hardware-verified app.py: start() sends the two 0x00/0x88 registration
 * requests wrapped in the 55 CC tunnel, the retry waits a second, the `18` acceptance stops it, and
 * the identity (0x00/0x81) and heartbeat (`19 00`) requests from the goggles are answered with the
 * 64-byte identity record and the `1a 00 00 00 00` reply. Run with gradle testDebugUnitTest.
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package org.shramko.goggleslink.aoarecv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlSessionTest {

    private val sent = mutableListOf<ByteArray>()
    private var now = 0L
    private val session = ControlSession(send = { sent.add(it) }, clock = { now })

    private val registerPayload = byteArrayOf(
        0x17, 0x00, 0x00, 0x23, 0x00, 0x41, 0x50, 0x50, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02,
    )
    private val versionPayload = byteArrayOf(
        0x1D, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x01, 0x07, 0x00,
        0x31, 0x2E, 0x32, 0x31, 0x2E, 0x31,
    )

    private fun tunnelPayload(packet: ByteArray): ByteArray = packet.copyOfRange(8, packet.size)

    @Test
    fun start_sends_the_two_registration_requests_wrapped_in_the_tunnel() {
        session.start()
        assertEquals(2, sent.size)
        for (packet in sent) {
            assertEquals(0x55, packet[0].toInt() and 0xFF)
            assertEquals(0xCC.toByte(), packet[1])
            assertEquals(TunnelStream.CH_CONTROL, packet[2])
            assertEquals(0x57.toByte(), packet[3])
            val length = (packet[4].toInt() and 0xFF) or ((packet[5].toInt() and 0xFF) shl 8)
            assertEquals(packet.size - 8, length)
        }
        // The first is the `17` registration, the second the `1d` version announcement, both
        // 0x00/0x88 to fpga_air.1 from the app, with the rolling sequence 0 and 1.
        assertArrayEquals(
            TunnelStream.encode(TunnelStream.CH_CONTROL,
                Duml.build(Duml.DEV_MOBILE_APP, Duml.DEV_FPGA_AIR_1, 0, 0x00, 0x88, registerPayload)),
            sent[0],
        )
        assertArrayEquals(
            TunnelStream.encode(TunnelStream.CH_CONTROL,
                Duml.build(Duml.DEV_MOBILE_APP, Duml.DEV_FPGA_AIR_1, 1, 0x00, 0x88, versionPayload)),
            sent[1],
        )
        assertFalse(session.isRegistered)
    }

    @Test
    fun the_registration_retry_waits_a_second() {
        session.start()
        now = 999
        session.poll()
        assertEquals(2, sent.size)               // still waiting: no resend
        now = 1000
        session.poll()
        assertEquals(4, sent.size)               // due: the pair goes out again
    }

    @Test
    fun the_acceptance_stops_the_retry() {
        session.start()
        session.onControl(Duml.build(Duml.DEV_FPGA_AIR_1, Duml.DEV_MOBILE_APP, 0, 0x00, 0x88,
            byteArrayOf(0x18, 0x00, 0x00, 0x00), isResponse = true, ackType = 0))
        assertTrue(session.isRegistered)
        now = 5000
        session.poll()
        assertEquals(2, sent.size)               // accepted: nothing more goes out
    }

    @Test
    fun the_heartbeat_request_is_answered_with_the_status_reply() {
        val request = Duml.build(Duml.DEV_FPGA_AIR_1, Duml.DEV_MOBILE_APP, 42, 0x00, 0x88,
            byteArrayOf(0x19, 0x00))
        session.onControl(request)
        assertEquals(1, sent.size)
        val reply = tunnelPayload(sent[0])
        assertEquals(Duml.DEV_MOBILE_APP, reply[4].toInt() and 0xFF)    // the app answers ...
        assertEquals(Duml.DEV_FPGA_AIR_1, reply[5].toInt() and 0xFF)    // ... to fpga_air.1
        assertEquals(42, (reply[6].toInt() and 0xFF) or ((reply[7].toInt() and 0xFF) shl 8))
        assertEquals(0x80, reply[8].toInt() and 0xFF)                    // response, no ack type
        assertArrayEquals(byteArrayOf(0x1A, 0x00, 0x00, 0x00, 0x00), reply.copyOfRange(11, reply.size - 2))
    }

    @Test
    fun the_identity_request_is_answered_with_the_sixty_four_byte_record() {
        val request = Duml.build(Duml.DEV_FPGA_AIR_5, Duml.DEV_MOBILE_APP, 43, 0x00, 0x81)
        session.onControl(request)
        assertEquals(1, sent.size)
        val reply = tunnelPayload(sent[0])
        assertEquals(43, (reply[6].toInt() and 0xFF) or ((reply[7].toInt() and 0xFF) shl 8))
        val payload = reply.copyOfRange(11, reply.size - 2)
        assertEquals(64, payload.size)
        assertEquals(0x00, payload[0].toInt() and 0xFF)                  // status
        assertEquals('A'.code.toByte(), payload[1])                      // "APP" ...
        assertEquals('P'.code.toByte(), payload[2])
        assertEquals('P'.code.toByte(), payload[3])
        assertEquals(0x02, payload[34].toInt() and 0xFF)                 // field_a: 00 02 ...
        assertEquals(0x05, payload[41].toInt() and 0xFF)                 // field_b: 05 1c ...
        assertEquals(0x1C, payload[42].toInt() and 0xFF)
    }

    @Test
    fun a_frame_addressed_to_another_device_is_ignored() {
        // The same heartbeat, but addressed to fpga_air.5's neighbour rather than the app.
        val request = Duml.build(Duml.DEV_FPGA_AIR_1, 0x28, 44, 0x00, 0x88, byteArrayOf(0x19, 0x00))
        session.onControl(request)
        assertTrue(sent.isEmpty())
    }
}