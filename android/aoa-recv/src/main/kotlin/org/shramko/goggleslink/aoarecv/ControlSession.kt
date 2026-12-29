/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * The control half of the AOA phone route (#19 step 3): the goggles send no video until the app
 * registers with them, and they ask "who are you" and send a heartbeat once a second that the app
 * answers (docs/research/goggles3-aoa-liveview-protocol.md section 5). The payloads are the ones
 * third-eye's hardware-verified Pi run sends and the handsets send on both transports; the retry
 * cadence (once a second until accepted) is theirs too. Written from the protocol description, not
 * copied code. The send sink and the clock are injected, so the JVM tests run on any computer with
 * no goggles: [send] receives complete tunnel packets for the accessory OUT endpoint.
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package org.shramko.goggleslink.aoarecv

/** The app's side of the DUML control channel: registration, the identity answer and the heartbeat. */
class ControlSession(
    private val send: (ByteArray) -> Unit,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private var seq = 0
    private var registered = false
    private var nextRegisterAt = 0L

    /** The 0x00/0x88 `17` registration payload: op, field1 0x0000, field2 0x0023, "APP" NUL-padded, role 0x02. */
    private val registerPayload = byteArrayOf(
        0x17, 0x00, 0x00, 0x23, 0x00, 0x41, 0x50, 0x50, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02,
    )

    /** The 0x00/0x88 `1d` version payload: op, field1 0x00, field2 1, field3 0x0100, length 7, "1.21.1". */
    private val versionPayload = byteArrayOf(
        0x1D, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x01, 0x07, 0x00,
        0x31, 0x2E, 0x32, 0x31, 0x2E, 0x31,
    )

    /** The answer to the `19 00` heartbeat: op 0x1a and a u32 status of zero. */
    private val heartbeatReply = byteArrayOf(0x1A, 0x00, 0x00, 0x00, 0x00)

    /**
     * The answer to fpga_air.5's 0x00/0x81 "who are you": status, the name "APP" NUL-padded to 32
     * bytes, the two 8-byte fields the handsets send (00 02 ... and 05 1c ...), then zeros -- 64 bytes.
     */
    private val identityReply: ByteArray = ByteArray(64).also { out ->
        System.arraycopy("APP".toByteArray(), 0, out, 1, 3)
        out[34] = 0x02                 // field_a: 00 02 + six zeros (bytes 33..40)
        out[41] = 0x05                 // field_b: 05 1c + six zeros (bytes 41..48)
        out[42] = 0x1C
    }

    /** True once the goggles answered the registration with its `18` acceptance. */
    val isRegistered: Boolean get() = registered

    /** Begin: send the two registration requests and schedule the retry. */
    fun start() {
        register()
    }

    /** Call from the read loop: resend the registration once a second until the goggles accept it. */
    fun poll() {
        if (!registered && clock() >= nextRegisterAt) {
            register()
        }
    }

    /**
     * Handle one DUML frame the goggles sent: notice the registration acceptance, and answer the
     * identity and heartbeat requests that ask for it. Frames addressed to another device are ignored.
     */
    fun onControl(frame: ByteArray) {
        if (frame.size < Duml.OVERHEAD) return
        val flags = frame[8].toInt() and 0xFF
        val isResponse = (flags and 0x80) != 0
        val cmdSet = frame[9].toInt() and 0xFF
        val cmdId = frame[10].toInt() and 0xFF
        val payload = frame.copyOfRange(11, frame.size - 2)
        if (isResponse) {
            // The `18` acceptance of the `17` registration: video follows within ~40 ms.
            if (cmdSet == 0x00 && cmdId == 0x88 && payload.isNotEmpty() && payload[0] == 0x18.toByte()) {
                registered = true
            }
            return
        }
        if (frame[5].toInt() and 0xFF != Duml.DEV_MOBILE_APP) return   // not addressed to the app
        if (!Duml.wantsAck(frame)) return
        when {
            cmdSet == 0x00 && cmdId == 0x81 -> sendTunnel(Duml.answer(frame, identityReply))
            cmdSet == 0x00 && cmdId == 0x88 && payload.isNotEmpty() && payload[0] == 0x19.toByte() ->
                sendTunnel(Duml.answer(frame, heartbeatReply))
        }
    }

    private fun register() {
        sendTunnel(Duml.build(Duml.DEV_MOBILE_APP, Duml.DEV_FPGA_AIR_1, seq++, 0x00, 0x88, registerPayload))
        sendTunnel(Duml.build(Duml.DEV_MOBILE_APP, Duml.DEV_FPGA_AIR_1, seq++, 0x00, 0x88, versionPayload))
        nextRegisterAt = clock() + REGISTER_RETRY_MILLIS
    }

    private fun sendTunnel(frame: ByteArray) {
        send(TunnelStream.encode(TunnelStream.CH_CONTROL, frame))
    }

    private companion object {
        /** third-eye's cadence: resend the registration once a second until the goggles answer it. */
        const val REGISTER_RETRY_MILLIS = 1000L
    }
}