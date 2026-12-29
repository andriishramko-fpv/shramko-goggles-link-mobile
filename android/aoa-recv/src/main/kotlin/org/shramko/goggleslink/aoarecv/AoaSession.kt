/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * The Android half of the AOA phone route (#19 step 3): the USB accessory streams the caller opened
 * (UsbManager.openAccessory gives a ParcelFileDescriptor whose file descriptor carries the bulk
 * pair -- plain reads are the goggles-to-phone tunnel, plain writes the phone-to-goggles DUML) are
 * wired to the pure receiver and control session in this package. The read loop feeds the tunnel
 * demultiplexer whatever chunks arrive; every whole access unit goes to [onAccessUnit] and every
 * DUML frame to the [ControlSession], which registers the app and answers the goggles. Written
 * against the platform APIs the DJI-Unchained-VOC receiver uses (Apache-2.0, read as prior art);
 * the protocol facts are docs/research/goggles3-aoa-liveview-protocol.md.
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package org.shramko.goggleslink.aoarecv

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One liveview session over an open USB accessory: the read loop plus the control traffic. */
class AoaSession(
    private val input: InputStream,
    private val output: OutputStream,
    private val onAccessUnit: (H264AccessUnit) -> Unit,
    private val onStatus: (String) -> Unit = {},
    private val onFailure: (String, Throwable) -> Unit = { _, _ -> },
) : Closeable {
    private val receiver = AoaReceiver(
        onAccessUnit = { unit -> onAccessUnit(H264AccessUnit.parse(unit)) },
        onControl = { frame -> control.onControl(frame) },
    )
    private val control = ControlSession(send = ::writeTunnel)
    private val workers: ScheduledExecutorService = Executors.newScheduledThreadPool(2)
    private val closed = AtomicBoolean()
    private val writeLock = Any()

    /** Begin: register with the goggles and start reading the tunnel. */
    fun start() {
        onStatus("USB accessory open; registering with the goggles")
        control.start()
        workers.execute(this::readLoop)
        // The registration retry and the poll of the control session ride the same cadence.
        workers.scheduleWithFixedDelay({ control.poll() }, 1, 1, TimeUnit.SECONDS)
    }

    private fun readLoop() {
        val buffer = ByteArray(READ_BUFFER)
        try {
            while (!closed.get()) {
                val count = input.read(buffer)
                if (count < 0) throw IOException("USB accessory reached end of stream")
                if (count == 0) continue
                receiver.feed(buffer.copyOfRange(0, count))
            }
        } catch (error: IOException) {
            if (!closed.get()) {
                onFailure("USB read failed", error)
                close()
            }
        } catch (error: RuntimeException) {
            if (!closed.get()) {
                onFailure("USB read failed", error)
                close()
            }
        }
    }

    private fun writeTunnel(packet: ByteArray) {
        if (closed.get()) return
        try {
            synchronized(writeLock) {
                output.write(packet)
                output.flush()
            }
        } catch (error: IOException) {
            if (!closed.get()) onFailure("control write failed", error)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        workers.shutdownNow()
        try {
            input.close()
        } catch (_: IOException) {
        }
        try {
            output.close()
        } catch (_: IOException) {
        }
    }

    private companion object {
        // The goggles never send a tunnel packet larger than one 4096-byte video chunk plus the
        // header; 64 KiB is the buffer DJI-Unchained-VOC reads with and leaves headroom for.
        const val READ_BUFFER = 64 * 1024
    }
}