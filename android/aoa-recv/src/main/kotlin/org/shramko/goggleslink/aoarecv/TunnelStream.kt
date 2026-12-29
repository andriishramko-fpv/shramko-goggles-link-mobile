/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * The LogicLink tunnel demultiplexer of the Goggles 3 AOA liveview receiver (#19 step 3), written
 * from docs/research/goggles3-aoa-liveview-protocol.md section 2 and the byte stream
 * tools/fake_goggles_aoa.py (step 2) emits: every packet is `55 CC | channel | 0x57 | length
 * (little-endian) | payload`, channel 0x4A carrying a slice of the H.264 Annex-B elementary
 * stream and channel 0x49 carrying a DUML control frame. The stream is continuous, so this walks
 * it packet by packet and resynchronises on the magic when a byte is not a packet start; a
 * plausible header whose payload has not arrived yet is kept for the next feed, so the receiver
 * can be fed the USB bulk reads in whatever chunks they happen to arrive.
 *
 * Pure Kotlin/JVM: no android.* imports, no UsbManager, no sockets.
 */
package org.shramko.goggleslink.aoarecv

import java.io.ByteArrayOutputStream

/** The LogicLink tunnel of the AOA phone route: channel routing in front of the H.264 and DUML payloads. */
class TunnelStream {
    private val pending = ByteArrayOutputStream()

    /**
     * Feed bytes of the tunnel stream. Each whole packet's payload is handed to [onVideo] (channel
     * 0x4A) or [onControl] (channel 0x49) in the order it arrived; a plausible header whose payload
     * has not arrived yet is kept for the next feed, and a byte that is not a packet start is
     * skipped so the stream resynchronises.
     */
    fun feed(data: ByteArray, onVideo: (ByteArray) -> Unit, onControl: (ByteArray) -> Unit) {
        pending.write(data)
        val buf = pending.toByteArray()
        var i = 0
        while (i + HEADER <= buf.size) {
            val isStart = buf[i] == MAGIC0 && buf[i + 1] == MAGIC1 && buf[i + 3] == VERSION &&
                    (buf[i + 2] == CH_VIDEO || buf[i + 2] == CH_CONTROL)
            if (!isStart) {
                i += 1
                continue
            }
            val length = (buf[i + 4].toInt() and 0xFF) or
                    ((buf[i + 5].toInt() and 0xFF) shl 8) or
                    ((buf[i + 6].toInt() and 0xFF) shl 16) or
                    ((buf[i + 7].toInt() and 0xFF) shl 24)
            if (length > MAX_PAYLOAD) {
                i += 1                    // a length the tunnel never uses: not a packet start
                continue
            }
            if (i + HEADER + length > buf.size) break   // the payload has not arrived: keep it for the next feed
            val payload = buf.copyOfRange(i + HEADER, i + HEADER + length)
            if (buf[i + 2] == CH_VIDEO) onVideo(payload) else onControl(payload)
            i += HEADER + length
        }
        pending.reset()
        pending.write(buf, i, buf.size - i)
    }

    companion object {
        private const val HEADER = 8
        private const val MAGIC0 = 0x55.toByte()
        private const val MAGIC1 = 0xCC.toByte()
        private const val VERSION = 0x57.toByte()

        /** The DUML control channel: the stream-start registration and the once-per-second heartbeat. */
        const val CH_CONTROL = 0x49.toByte()

        /** The video channel: a slice of the H.264 Annex-B elementary stream. */
        const val CH_VIDEO = 0x4A.toByte()

        private const val MAX_PAYLOAD = 0x10000

        /** Wraps one payload in a tunnel packet -- the sending half of [feed]. */
        fun encode(channel: Byte, payload: ByteArray): ByteArray {
            val out = ByteArray(HEADER + payload.size)
            out[0] = MAGIC0
            out[1] = MAGIC1
            out[2] = channel
            out[3] = VERSION
            out[4] = (payload.size and 0xFF).toByte()
            out[5] = ((payload.size shr 8) and 0xFF).toByte()
            out[6] = ((payload.size shr 16) and 0xFF).toByte()
            out[7] = ((payload.size shr 24) and 0xFF).toByte()
            System.arraycopy(payload, 0, out, HEADER, payload.size)
            return out
        }
    }
}