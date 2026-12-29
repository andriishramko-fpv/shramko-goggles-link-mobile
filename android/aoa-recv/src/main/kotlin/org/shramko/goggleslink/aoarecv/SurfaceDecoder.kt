/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * The preview half of the AOA phone route (#19 step 3): the H.264 access units the receiver
 * reconstructs go into a hardware MediaCodec decoder that renders into the Surface the app supplies
 * (a SurfaceView's surface). The decoder waits for the parameter sets the goggles send once a
 * second ahead of the IDR (docs/research/goggles3-aoa-liveview-protocol.md section 4), restarts when
 * they change, and drops frames until a keyframe arrives -- the same shape as the DJI-Unchained-VOC
 * receiver (Apache-2.0, read as prior art), written against the platform APIs. The low-latency hint
 * is requested only on API 30+ and retried without it when a device rejects it.
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package org.shramko.goggleslink.aoarecv

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Renders the received access units into a Surface with a hardware H.264 decoder. When [stats] is
 * given, the decoder feeds it the two metrics only it can see: the resolution from its output
 * format and the queue-to-release time of each rendered frame (the step-4 live-run log).
 */
class SurfaceDecoder(
    private val onStatus: (String) -> Unit = {},
    private val stats: LiveStats? = null,
) : Closeable {
    private val outputWorker = Executors.newSingleThreadExecutor()
    private val codecGeneration = AtomicLong()
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var configuredSps: ByteArray? = null
    private var configuredPps: ByteArray? = null
    private var receivedKeyFrame = false

    /** Point the decoder at the app's preview surface; null clears it and stops the codec. */
    fun setSurface(surface: Surface?) {
        stopCodec()
        this.surface = surface
        if (surface != null) onStatus("Display surface ready; waiting for SPS/PPS and IDR")
    }

    /** Feed one received access unit; units before the first keyframe are dropped. */
    fun submit(unit: H264AccessUnit) {
        val target = surface
        if (target == null || !target.isValid()) return
        val formatChanged = codec != null && unit.keyFrame &&
                unit.sps != null && unit.pps != null &&
                (!configuredSps.contentEquals(unit.sps) || !configuredPps.contentEquals(unit.pps))
        if (formatChanged) {
            onStatus("H.264 parameters changed; restarting decoder")
            stopCodec()
        }
        if (codec == null) {
            val sps = unit.sps ?: return          // no parameter set yet: nothing to configure with
            val pps = unit.pps ?: return
            try {
                startCodec(sps, pps)
            } catch (error: IOException) {
                onStatus("Could not start the Android H.264 decoder")
                return
            } catch (error: RuntimeException) {
                onStatus("Could not start the Android H.264 decoder")
                return
            }
        }
        if (!receivedKeyFrame && !unit.keyFrame) return
        receivedKeyFrame = receivedKeyFrame || unit.keyFrame
        queueInput(unit)
    }

    private fun startCodec(sps: ByteArray, pps: ByteArray) {
        try {
            configureCodec(sps, pps, Build.VERSION.SDK_INT >= 30)
        } catch (error: IllegalArgumentException) {
            if (Build.VERSION.SDK_INT < 30) throw error
            onStatus("Decoder rejected low-latency mode; retrying normally")
            configureCodec(sps, pps, false)
        } catch (error: MediaCodec.CodecException) {
            if (Build.VERSION.SDK_INT < 30) throw error
            onStatus("Decoder rejected low-latency mode; retrying normally")
            configureCodec(sps, pps, false)
        }
    }

    private fun configureCodec(sps: ByteArray, pps: ByteArray, lowLatency: Boolean) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
        format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        if (lowLatency) {
            // The stable wire key; only requested after an SDK 30 check (see startCodec).
            format.setInteger("low-latency", 1)
        }
        val candidate = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            candidate.configure(format, surface, null, 0)
            candidate.start()
        } catch (error: RuntimeException) {
            candidate.release()
            throw error
        }
        codec = candidate
        configuredSps = sps.copyOf()
        configuredPps = pps.copyOf()
        receivedKeyFrame = false
        val generation = codecGeneration.incrementAndGet()
        outputWorker.execute { drainOutput(generation) }
        onStatus("Android H.264 decoder started")
    }

    private fun queueInput(unit: H264AccessUnit) {
        val current = codec ?: return
        try {
            val index = current.dequeueInputBuffer(0)
            if (index < 0) return
            val buffer = current.getInputBuffer(index) ?: return
            if (buffer.capacity() < unit.data.size) {
                current.queueInputBuffer(index, 0, 0, System.nanoTime() / 1000, 0)
                return
            }
            buffer.clear()
            buffer.put(unit.data)
            val flags = if (unit.keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            current.queueInputBuffer(index, 0, unit.data.size, System.nanoTime() / 1000, flags)
        } catch (error: IllegalStateException) {
            onStatus("H.264 input queue failed")
            stopCodec()
        }
    }

    private fun drainOutput(generation: Long) {
        val info = MediaCodec.BufferInfo()
        while (generation == codecGeneration.get()) {
            val current = codec ?: return
            try {
                val index = current.dequeueOutputBuffer(info, 10_000)
                if (index >= 0) {
                    // The input timestamps are System.nanoTime()/1000 set in queueInput, so the
                    // difference at release is this frame's queue-to-screen time in milliseconds.
                    if (stats != null && info.presentationTimeUs > 0) {
                        stats.recordDecodeLatency(System.nanoTime() / 1000 - info.presentationTimeUs)
                    }
                    current.releaseOutputBuffer(index, true)
                } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val format = current.getOutputFormat()
                    val width = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
                    val height = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
                    if (width > 0 && height > 0) {
                        stats?.setResolution(width, height)
                        onStatus("Video active: ${width}x$height")
                    }
                }
            } catch (error: IllegalStateException) {
                if (generation == codecGeneration.get()) onStatus("H.264 output failed")
                return
            }
        }
    }

    private fun stopCodec() {
        codecGeneration.incrementAndGet()
        codec?.let {
            try {
                it.stop()
            } catch (_: IllegalStateException) {
            }
            it.release()
        }
        codec = null
        configuredSps = null
        configuredPps = null
        receivedKeyFrame = false
    }

    override fun close() {
        stopCodec()
        outputWorker.shutdownNow()
    }
}