/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * The recording half of the AOA phone route (#19 step 3): the received H.264 access units are
 * written into an MP4 losslessly -- MediaMuxer in stream-copy mode, the codec data untouched, the
 * parameter sets carried once in the avc1 description (docs/research/goggles3-aoa-liveview-protocol.md
 * section 4: the goggles send SPS/PPS once a second, byte-identical in every session). Recording
 * waits for a keyframe so the file always starts on a sync point, and a storage that falls behind
 * drops the recording rather than blocking the USB thread. The shape follows the DJI-Unchained-VOC
 * recorder (Apache-2.0, read as prior art); the plan's BitrateController stays a stream copy by
 * default (work/_40_mobile19_phone_side_plan.md).
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package org.shramko.goggleslink.aoarecv

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Records the received access units into an MP4 by stream copy. */
class Mp4Recorder(private val onStatus: (String) -> Unit = {}) : Closeable {
    private val writer = Executors.newSingleThreadExecutor()
    private val recording = AtomicBoolean()
    private val queue = java.util.concurrent.ArrayBlockingQueue<ByteArray>(QUEUE_CAPACITY)
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var presentationTimeUs = 0L
    private var stopped = false

    /** True while a recording is running or winding down. */
    val isRecording: Boolean get() = recording.get()

    /**
     * Start a recording into [file]. The first access unit with parameter sets and a keyframe seeds
     * the avc1 description; units before that are held back so the file starts on a sync point.
     */
    fun start(file: File): Boolean {
        if (recording.get() || stopped) return false
        queue.clear()
        presentationTimeUs = 0
        recording.set(true)
        onStatus("Recording: waiting for SPS/PPS and an IDR keyframe")
        writer.execute { writerLoop(file) }
        return true
    }

    /** Feed one received access unit; dropped when the storage writer falls behind. */
    fun submit(unit: H264AccessUnit) {
        if (!recording.get()) return
        if (!queue.offer(unit.data)) {
            onStatus("Recording stopped: the storage writer could not keep up")
            recording.set(false)
        }
    }

    /** Ask the writer to finish; it finalises the MP4 once the queue drains. */
    fun stop() {
        if (recording.getAndSet(false)) {
            onStatus("Recording finishing")
        }
    }

    private fun writerLoop(file: File) {
        var muxer: MediaMuxer? = null
        var trackIndex = -1
        var seeded = false
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var timeUs = 0L
        val info = MediaCodec.BufferInfo()
        try {
            while (!Thread.currentThread().isInterrupted) {
                val data = queue.poll(100, TimeUnit.MILLISECONDS)
                if (data == null) {
                    if (!recording.get() && queue.isEmpty()) break
                    continue
                }
                val unit = H264AccessUnit.parse(data)
                if (!seeded) {
                    // The goggles send the parameter sets as their own unit ahead of the IDR
                    // (section 4), so remember them across units until a keyframe arrives.
                    if (unit.sps != null) sps = unit.sps
                    if (unit.pps != null) pps = unit.pps
                    if (!unit.keyFrame || sps == null || pps == null) continue
                    val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080)
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                    format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                    muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    trackIndex = muxer.addTrack(format)
                    muxer.start()
                    seeded = true
                    onStatus("Recording: stream copy into ${file.name}")
                }
                val buffer = ByteBuffer.wrap(data)
                info.offset = 0
                info.size = data.size
                info.presentationTimeUs = timeUs
                info.flags = if (unit.keyFrame) MediaCodec.BUFFER_FLAG_SYNC_FRAME else 0
                muxer!!.writeSampleData(trackIndex, buffer, info)
                timeUs += FRAME_INTERVAL_US
            }
        } catch (error: IOException) {
            onStatus("Recording failed: ${error.message}")
        } finally {
            try {
                if (muxer != null) {
                    if (seeded) muxer.stop()
                    muxer.release()
                }
            } catch (_: IllegalStateException) {
            }
            onStatus(if (seeded) "Recording saved: ${file.name}" else "Recording stopped")
        }
    }

    override fun close() {
        stopped = true
        recording.set(false)
        writer.shutdownNow()
    }

    private companion object {
        // About four seconds of 30 fps pictures: the buffer absorbs storage hiccups without
        // blocking the USB thread, and a genuinely slow disk ends the recording (see submit).
        const val QUEUE_CAPACITY = 120

        /** 1080p30: one picture every 33.33 ms, the cadence the goggles send (section 4). */
        const val FRAME_INTERVAL_US = 33_333L
    }
}