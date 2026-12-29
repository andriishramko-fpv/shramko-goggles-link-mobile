/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * android/aoa-recv on synthetic data -- no goggles, no USB, no Android. The contract these checks
 * pin down, read off docs/research/goggles3-aoa-liveview-protocol.md section 2 and the stream
 * tools/fake_goggles_aoa.py (issue #19 step 2) emits: the LogicLink tunnel frames with nothing to
 * resynchronise, the video channel (0x4A) reconstructs the H.264 access units byte for byte (a
 * unit the goggles packetise as a run of 4096-byte packets plus one short ending packet), the
 * control channel (0x49) carries the DUML frames, and feeding the same stream in small USB-sized
 * chunks reassembles the identical output. Run: gradle test (the module is pure JVM).
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package org.shramko.goggleslink.aoarecv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AoaReceiverTest {

    /** One tunnel packet exactly as tools/fake_goggles_aoa.py builds it: magic, channel, 0x57, length, payload. */
    private fun packet(channel: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        out[0] = 0x55
        out[1] = 0xCC.toByte()
        out[2] = channel.toByte()
        out[3] = 0x57
        out[4] = (payload.size and 0xFF).toByte()
        out[5] = ((payload.size shr 8) and 0xFF).toByte()
        out[6] = ((payload.size shr 16) and 0xFF).toByte()
        out[7] = ((payload.size shr 24) and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    /** The goggles' packetisation of one access unit: 4096-byte packets then one short ending packet. */
    private fun videoPackets(unit: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var i = 0
        while (i < unit.size) {
            out.add(unit.copyOfRange(i, minOf(i + AoaReceiver.VIDEO_CHUNK, unit.size)))
            i += AoaReceiver.VIDEO_CHUNK
        }
        if (unit.size % AoaReceiver.VIDEO_CHUNK == 0) out.add(ByteArray(0))
        return out
    }

    private class Captured {
        val units = mutableListOf<ByteArray>()
        val control = mutableListOf<ByteArray>()
        fun receiver() = AoaReceiver({ units.add(it) }, { control.add(it) })
    }

    private fun fill(seed: Int, size: Int) = ByteArray(size) { ((it * seed + 1) and 0xFF).toByte() }

    @Test
    fun the_video_channel_reconstructs_the_access_units() {
        val cap = Captured()
        val recv = cap.receiver()
        val small = fill(7, 5120)                 // 4096 + 1024: ends on a short packet
        val tiny = fill(13, 100)                  // one short packet is a whole unit
        val stream = videoPackets(small).map { packet(0x4A, it) } +
                videoPackets(tiny).map { packet(0x4A, it) }
        recv.feed(stream.reduce { a, b -> a + b })
        assertEquals(2, cap.units.size)
        assertArrayEquals(small, cap.units[0])
        assertArrayEquals(tiny, cap.units[1])
    }

    @Test
    fun an_access_unit_that_is_an_exact_multiple_of_4096_is_reconstructed() {
        val cap = Captured()
        val recv = cap.receiver()
        val exact = fill(3, 8192)                 // 4096 + 4096 + a zero-length ending packet
        val stream = videoPackets(exact).map { packet(0x4A, it) }
        recv.feed(stream.reduce { a, b -> a + b })
        assertEquals(1, cap.units.size)
        assertArrayEquals(exact, cap.units[0])
    }

    @Test
    fun the_control_channel_carries_the_duml_frames() {
        val cap = Captured()
        val recv = cap.receiver()
        val register = byteArrayOf(0x55, 0x1A, 0x00, 0x77, 0x02, 0x3C, 0x01, 0x00,
                0x40, 0x00, 0x88.toByte(), 0x17, 0x00, 0x00, 0x23, 0x00, 0x41, 0x50, 0x50, 0x00)
        val stream = packet(0x49, register) + packet(0x49, register)
        recv.feed(stream)
        assertEquals(2, cap.control.size)
        assertArrayEquals(register, cap.control[0])
        assertArrayEquals(register, cap.control[1])
        assertEquals(0, cap.units.size)           // no video on this stream: no access unit
    }

    @Test
    fun feeding_the_stream_in_small_chunks_reassembles_the_same_output() {
        val whole = Captured()
        val chunked = Captured()
        val unit = fill(5, 6000)
        val control = byteArrayOf(0x55, 0x0E, 0x01, 0x77, 0x02, 0x3C, 0x01, 0x00, 0x40, 0x00, 0x88.toByte(), 0x19, 0x00)
        val stream = videoPackets(unit).map { packet(0x4A, it) } + packet(0x49, control)
        val bytes = stream.reduce { a, b -> a + b }
        whole.receiver().feed(bytes)
        val recv = chunked.receiver()
        var i = 0
        while (i < bytes.size) {                  // USB bulk reads do not line up with packet boundaries
            recv.feed(bytes.copyOfRange(i, minOf(i + 7, bytes.size)))
            i += 7
        }
        assertEquals(whole.units.size, chunked.units.size)
        assertArrayEquals(whole.units[0], chunked.units[0])
        assertEquals(whole.control.size, chunked.control.size)   // lists of ByteArray compare by identity, so by content
        for (idx in whole.control.indices) assertArrayEquals(whole.control[idx], chunked.control[idx])
    }

    @Test
    fun a_well_formed_stream_loses_nothing_to_resynchronise() {
        val cap = Captured()
        val recv = cap.receiver()
        val unit = fill(11, 4200)
        val control = byteArrayOf(0x55, 0x0E, 0x01, 0x77, 0x02, 0x3C, 0x01, 0x00, 0x40, 0x00, 0x88.toByte(), 0x19, 0x00)
        val stream = listOf(packet(0x49, control)) + videoPackets(unit).map { packet(0x4A, it) } +
                listOf(packet(0x49, control))
        val bytes = stream.reduce { a, b -> a + b }
        recv.feed(bytes)
        assertEquals(1, cap.units.size)
        assertArrayEquals(unit, cap.units[0])
        assertEquals(2, cap.control.size)         // both control frames, before and after the video
    }
}