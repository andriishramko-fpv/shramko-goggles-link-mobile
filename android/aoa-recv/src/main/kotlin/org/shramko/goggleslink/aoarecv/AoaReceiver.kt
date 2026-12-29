/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * The Goggles 3 AOA liveview receiver (#19 step 3): it demultiplexes the LogicLink tunnel and
 * reconstructs the H.264 access units the goggles packetise -- a run of 4096-byte video packets
 * followed by one short packet that ends the unit (docs/research/goggles3-aoa-liveview-protocol.md
 * section 2, the packetisation tools/fake_goggles_aoa.py reproduces). Each whole access unit is
 * handed to [onAccessUnit] -- the MediaCodec input in the Android glue -- and each DUML control
 * frame to [onControl]. The USB, the decoder and the recorder are all on the Android side; this
 * is the pure part, so the JVM tests run on any computer with no goggles.
 *
 * Pure Kotlin/JVM: no android.* imports, no UsbManager, no sockets.
 */
package org.shramko.goggleslink.aoarecv

import java.io.ByteArrayOutputStream

/** The receiver of the AOA phone route: the tunnel demultiplexer plus the access-unit reconstruction. */
class AoaReceiver(
    private val onAccessUnit: (ByteArray) -> Unit,
    private val onControl: (ByteArray) -> Unit,
) {
    private val tunnel = TunnelStream()
    private val unit = ByteArrayOutputStream()

    /** Feed bytes of the tunnel stream as the USB bulk reads deliver them. */
    fun feed(data: ByteArray) {
        tunnel.feed(data, onVideo = { chunk ->
            unit.write(chunk)
            if (chunk.size < VIDEO_CHUNK) {       // the short packet that ends the access unit
                onAccessUnit(unit.toByteArray())
                unit.reset()
            }
        }, onControl = onControl)
    }

    companion object {
        /** A full video packet; the goggles end every access unit with one shorter packet. */
        const val VIDEO_CHUNK = 4096
    }
}