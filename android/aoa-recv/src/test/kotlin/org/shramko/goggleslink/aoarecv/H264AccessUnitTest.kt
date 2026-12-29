/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * android/aoa-recv H264AccessUnit on synthetic Annex-B -- no goggles, no USB, no Android. The
 * contract these checks pin down, read off docs/research/goggles3-aoa-liveview-protocol.md section 4:
 * the 39-byte parameter-set unit yields the SPS and PPS NAL bytes without their start codes, an IDR
 * unit is flagged as a keyframe, a non-IDR slice is not, and the four-byte start-code form scans the
 * same. Run with gradle testDebugUnitTest (the parser is pure JVM).
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package org.shramko.goggleslink.aoarecv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class H264AccessUnitTest {

    private fun startCode(fourByte: Boolean) = if (fourByte) byteArrayOf(0, 0, 0, 1) else byteArrayOf(0, 0, 1)

    private fun nal(startCode: ByteArray, header: Int, payload: ByteArray): ByteArray =
        startCode + byteArrayOf(header.toByte()) + payload

    @Test
    fun the_parameter_set_unit_yields_the_sps_and_pps_without_start_codes() {
        val spsPayload = byteArrayOf(0x01, 0x02, 0x03)
        val ppsPayload = byteArrayOf(0x04, 0x05)
        // The goggles emit four-byte start codes (docs/research ... section 4: the AUD is
        // 00 00 00 01 09 30), so the test uses that form throughout.
        val unit = nal(startCode(true), 0x67, spsPayload) + nal(startCode(true), 0x68, ppsPayload)
        val parsed = H264AccessUnit.parse(unit)
        assertArrayEquals(byteArrayOf(0x67) + spsPayload, parsed.sps)
        assertArrayEquals(byteArrayOf(0x68) + ppsPayload, parsed.pps)
        assertFalse(parsed.keyFrame)               // a parameter-set unit is not a keyframe
        assertFalse(parsed.hasSlice)               // ... and carries no video slice for the metrics
        assertArrayEquals(unit, parsed.data)       // the unit itself is preserved verbatim
    }

    @Test
    fun an_idr_unit_is_flagged_as_a_keyframe() {
        val unit = nal(startCode(false), 0x65, byteArrayOf(0x0A, 0x0B)) +
                nal(startCode(false), 0x09, byteArrayOf(0xF0.toByte()))   // AUD at the end, as the goggles emit
        val parsed = H264AccessUnit.parse(unit)
        assertTrue(parsed.keyFrame)
        assertTrue(parsed.hasSlice)                // an IDR unit is a video slice
        assertNull(parsed.sps)
        assertNull(parsed.pps)
    }

    @Test
    fun a_non_idr_slice_is_not_a_keyframe() {
        val unit = nal(startCode(false), 0x61, byteArrayOf(0x0A, 0x0B)) +
                nal(startCode(false), 0x09, byteArrayOf(0xF0.toByte()))
        val parsed = H264AccessUnit.parse(unit)
        assertFalse(parsed.keyFrame)
        assertTrue(parsed.hasSlice)                // a non-IDR slice is still a video slice
    }

    @Test
    fun a_unit_without_start_codes_yields_nothing() {
        val parsed = H264AccessUnit.parse(byteArrayOf(0x67, 0x01, 0x02, 0x03))
        assertNull(parsed.sps)
        assertNull(parsed.pps)
        assertFalse(parsed.keyFrame)
        assertFalse(parsed.hasSlice)
    }

    @Test
    fun the_first_parameter_set_wins_when_a_unit_carries_two() {
        val unit = nal(startCode(false), 0x67, byteArrayOf(0x01)) +
                nal(startCode(false), 0x68, byteArrayOf(0x02)) +
                nal(startCode(false), 0x67, byteArrayOf(0x03))
        val parsed = H264AccessUnit.parse(unit)
        assertArrayEquals(byteArrayOf(0x67, 0x01), parsed.sps)
        assertArrayEquals(byteArrayOf(0x68, 0x02), parsed.pps)
    }
}