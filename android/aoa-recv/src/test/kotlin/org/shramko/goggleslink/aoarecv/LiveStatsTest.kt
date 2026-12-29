/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * android/aoa-recv LiveStats on a fake clock -- no goggles, no USB, no Android. The contract these
 * checks pin down, per work/_40_mobile19_phone_side_plan.md step 4 ("the resolution/fps/bitrate/
 * latency log" of the first live run): the windowed line carries the fps and bitrate of the frames
 * that arrived in it, the resolution once the decoder reported one, the arrival gap and the decode
 * latency when they were recorded, and a window without frames yields null and restarts clean.
 * Run with gradle testDebugUnitTest (the class is pure JVM).
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package org.shramko.goggleslink.aoarecv

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStatsTest {

    private var now = 0L

    private fun stats() = LiveStats { now }

    @Test
    fun summary_is_null_until_a_frame_arrives() {
        assertNull(stats().summary())
    }

    @Test
    fun the_window_reports_the_fps_and_bitrate_of_its_frames() {
        val stats = stats()
        now = 0
        stats.recordFrame(50_000)
        now = 1000
        stats.recordFrame(50_000)
        val line = stats.summary()
        assertNotNull(line)
        assertTrue(line!!.contains("2.0 fps"))    // 2 frames in 1000 ms
        assertTrue(line.contains("800 kbps"))     // 100000 bytes * 8 bits / 1000 ms
        assertTrue(line.contains("res?"))         // the decoder has not reported a resolution yet
    }

    @Test
    fun the_line_carries_the_resolution_once_the_decoder_reported_it() {
        val stats = stats()
        stats.setResolution(1280, 720)
        now = 0
        stats.recordFrame(10)
        val line = stats.summary()
        assertTrue(line!!.contains("1280x720"))
    }

    @Test
    fun the_arrival_gap_and_the_decode_latency_ride_the_line() {
        val stats = stats()
        now = 0
        stats.recordFrame(10)
        now = 33
        stats.recordFrame(10)
        now = 67
        stats.recordFrame(10)
        stats.recordDecodeLatency(18)
        val line = stats.summary()
        assertTrue(line!!.contains("arrival gap 33-34 ms"))
        assertTrue(line.contains("decode 18 ms"))
    }

    @Test
    fun a_window_without_frames_is_null_and_the_next_window_restarts_clean() {
        val stats = stats()
        now = 0
        stats.recordFrame(10)
        assertNotNull(stats.summary())
        assertNull(stats.summary())               // nothing arrived in between
        now = 100
        stats.recordFrame(10)
        now = 200
        val line = stats.summary()
        assertTrue(line!!.contains("10.0 fps"))   // 1 frame in the 100 ms since it arrived
    }

    @Test
    fun the_decode_latency_reports_the_last_value_with_the_window_max() {
        val stats = stats()
        now = 0
        stats.recordFrame(10)
        stats.recordDecodeLatency(25)
        stats.recordDecodeLatency(5)
        val line = stats.summary()
        assertTrue(line!!.contains("decode 5 ms (max 25)"))
    }
}