/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * The step-4 live-run log of the AOA phone route (work/_40_mobile19_phone_side_plan.md step 4:
 * "the first run on Goggles 3 (or N3), the resolution/fps/bitrate/latency log"): one windowed
 * summary line the app reports while the liveview runs, so the tester's first run on real goggles
 * leaves the numbers behind. Resolution comes from the decoder's output format, fps and bitrate
 * from the video access units the USB thread delivers, the arrival gap from their cadence, and the
 * decode latency from the decoder's own queue-to-release time. Pure Kotlin with an injectable clock
 * so the tests run on any computer; the Android glue (AoaLiveView, SurfaceDecoder) feeds it.
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package org.shramko.goggleslink.aoarecv

import java.util.Locale

/**
 * Windowed liveview metrics. [setResolution] is fed by the decoder once its output format is known,
 * [recordFrame] by every video access unit that arrives (the caller excludes the parameter-set-only
 * units via [H264AccessUnit.hasSlice]), and [recordDecodeLatency] by the decoder per released
 * frame. [summary] renders the line for the window since the previous call, and returns null when
 * no frame arrived in it.
 */
class LiveStats(private val nowMs: () -> Long = { System.currentTimeMillis() }) {
    private var width = 0
    private var height = 0
    private var windowStartMs = -1L
    private var frames = 0
    private var bytes = 0L
    private var lastArrivalMs = -1L
    private var minGapMs = Long.MAX_VALUE
    private var maxGapMs = 0L
    private var lastDecodeLatencyMs = -1L
    private var maxDecodeLatencyMs = -1L

    fun setResolution(w: Int, h: Int) {
        width = w
        height = h
    }

    /** One video access unit of [sizeBytes] bytes arrived on the USB thread. */
    fun recordFrame(sizeBytes: Int) {
        val now = nowMs()
        if (windowStartMs < 0) windowStartMs = now
        if (lastArrivalMs >= 0) {
            val gap = now - lastArrivalMs
            if (gap < minGapMs) minGapMs = gap
            if (gap > maxGapMs) maxGapMs = gap
        }
        lastArrivalMs = now
        frames++
        bytes += sizeBytes
    }

    /** The decoder's queue-to-release time for one rendered frame, in milliseconds. */
    fun recordDecodeLatency(latencyMs: Long) {
        if (latencyMs < 0) return
        lastDecodeLatencyMs = latencyMs
        if (latencyMs > maxDecodeLatencyMs) maxDecodeLatencyMs = latencyMs
    }

    /** The windowed summary line, or null when no frame arrived since the previous call. */
    fun summary(): String? {
        if (frames == 0 || windowStartMs < 0) return null
        val now = nowMs()
        val elapsedMs = (now - windowStartMs).coerceAtLeast(1)
        val fps = frames * 1000.0 / elapsedMs
        val kbps = bytes * 8.0 / elapsedMs
        val resolution = if (width > 0 && height > 0) "${width}x$height" else "res?"
        val line = StringBuilder("Live: $resolution, ")
            .append(String.format(Locale.ROOT, "%.1f fps, %.0f kbps", fps, kbps))
        if (maxGapMs > 0) {
            line.append(String.format(Locale.ROOT, ", arrival gap %d-%d ms", minGapMs, maxGapMs))
        }
        if (lastDecodeLatencyMs >= 0) {
            line.append(String.format(Locale.ROOT, ", decode %d ms", lastDecodeLatencyMs))
            if (maxDecodeLatencyMs > lastDecodeLatencyMs) {
                line.append(String.format(Locale.ROOT, " (max %d)", maxDecodeLatencyMs))
            }
        }
        windowStartMs = -1L
        frames = 0
        bytes = 0
        minGapMs = Long.MAX_VALUE
        maxGapMs = 0
        lastDecodeLatencyMs = -1
        maxDecodeLatencyMs = -1
        return line.toString()
    }
}