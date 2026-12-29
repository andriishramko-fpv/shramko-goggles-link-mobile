/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * One H.264 access unit as the goggles packetise it (docs/research/goggles3-aoa-liveview-protocol.md
 * section 4): an Annex-B run whose first keyframe units carry the 39-byte parameter set (SPS+PPS)
 * ahead of an IDR. The Android glue needs two facts per unit before it can act -- the SPS and PPS
 * NAL bytes (without start codes) for the decoder's csd and the recorder's avc1 format, and whether
 * the unit is a keyframe -- and both are plain Annex-B scanning, so this stays pure Kotlin and its
 * tests run on any computer. Written from the protocol description, not copied code.
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package org.shramko.goggleslink.aoarecv

/**
 * A parsed access unit: [data] is the unit exactly as the video channel carried it (Annex-B, start
 * codes included), [sps] and [pps] are the parameter-set NAL bytes without their start codes (null
 * when the unit carries no parameter set), [keyFrame] is true when the unit holds an IDR slice
 * (NAL type 5), and [hasSlice] is true when the unit carries at least one video slice (NAL type 1
 * or 5) -- the parameter-set unit the goggles send once a second ahead of the IDR carries none, so
 * the liveview metrics can count pictures without counting those.
 */
class H264AccessUnit private constructor(
    val data: ByteArray,
    val sps: ByteArray?,
    val pps: ByteArray?,
    val keyFrame: Boolean,
    val hasSlice: Boolean,
) {
    companion object {
        /** NAL unit types this parser classifies (H.264 7.4.1.2, table 7-1). */
        const val NAL_NON_IDR = 1
        const val NAL_IDR = 5
        const val NAL_SEI = 6
        const val NAL_SPS = 7
        const val NAL_PPS = 8
        const val NAL_AUD = 9

        /** Scans one access unit's Annex-B bytes and picks out the parameter sets and the keyframe flag. */
        fun parse(data: ByteArray): H264AccessUnit {
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            var keyFrame = false
            var hasSlice = false
            var i = 0
            while (i + 2 < data.size) {
                // A start code is 00 00 01 (the four-byte form 00 00 00 01 differs only by a
                // leading zero, and the NAL header follows the 01 either way).
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                    val header = i + 3
                    if (header >= data.size) break
                    val type = data[header].toInt() and 0x1F
                    var end = nextStartCodeAt(data, header + 1)
                    // A four-byte start code (00 00 00 01, the form the goggles emit) carries a
                    // zero_byte before the 00 00 01; that zero belongs to the start code, not to
                    // the NAL (H.264 spec B.1), and a well-formed payload never ends in a zero the
                    // encoder could confuse with it.
                    if (end - 1 >= header && data[end - 1] == 0.toByte()) end--
                    when (type) {
                        NAL_SPS -> if (sps == null) sps = data.copyOfRange(header, end)
                        NAL_PPS -> if (pps == null) pps = data.copyOfRange(header, end)
                        NAL_NON_IDR -> hasSlice = true
                        NAL_IDR -> {
                            keyFrame = true
                            hasSlice = true
                        }
                    }
                    i = end
                } else {
                    i++
                }
            }
            return H264AccessUnit(data, sps, pps, keyFrame, hasSlice)
        }

        /** The offset of the next start code at or after [offset], or the end of the buffer. */
        private fun nextStartCodeAt(data: ByteArray, offset: Int): Int {
            var i = offset
            while (i + 2 < data.size) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                    return i
                }
                i++
            }
            return data.size
        }
    }
}