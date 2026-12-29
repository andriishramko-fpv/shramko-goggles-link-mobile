/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * The AOA liveview facade of the phone route (#19 step 3): it finds the DJI accessory on the bus,
 * opens it, and wires the session to the preview decoder and the recorder -- the minimal "receive +
 * preview + record-copy" the plan asks for (work/_40_mobile19_phone_side_plan.md step 3). The app
 * shell owns the activity, the SurfaceView and the USB permission dialog; this is the piece the
 * shell drives. The accessory identity check follows DJI-Unchained-VOC (Apache-2.0, read as prior
 * art): manufacturer contains "dji" or model contains "logiclink" -- the Goggles 3 handset identity
 * and the AOA re-enumerated identity both match (docs/research/goggles3-aoa-liveview-protocol.md
 * section 1).
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package org.shramko.goggleslink.aoarecv

import android.content.Context
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Surface
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Drives the AOA liveview: discovery, the open accessory, the preview and the recording. While a
 * session runs it also reports the step-4 live-run log -- a [LiveStats] window line every two
 * seconds to [onStatus] and to logcat, so the tester's first run on real goggles leaves the
 * resolution/fps/bitrate/latency numbers behind (work/_40_mobile19_phone_side_plan.md step 4).
 */
class AoaLiveView(private val context: Context, private val onStatus: (String) -> Unit = {}) {
    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val stats = LiveStats()
    private val decoder = SurfaceDecoder(onStatus, stats)
    private val recorder = Mp4Recorder(onStatus)
    private var session: AoaSession? = null
    private var descriptor: ParcelFileDescriptor? = null

    private val ticker = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "aoa-liveview-stats").apply { isDaemon = true }
    }

    init {
        // The summary is null between frames, so an idle session stays quiet on its own.
        ticker.scheduleWithFixedDelay({
            stats.summary()?.let { line ->
                Log.i(TAG, line)
                onStatus(line)
            }
        }, STATS_INTERVAL_S, STATS_INTERVAL_S, TimeUnit.SECONDS)
    }

    /** The first accessory on the bus that identifies as a DJI logiclink device, or null. */
    fun findGoggles(): UsbAccessory? {
        val accessories = usbManager.accessoryList ?: return null
        return accessories.firstOrNull { isGoggles(it) }
    }

    /**
     * Open [accessory] and start the session. The caller must hold USB permission for it (the app
     * shell's permission dialog); a null return means Android could not open the accessory.
     */
    fun connect(accessory: UsbAccessory): Boolean {
        if (session != null) return true
        if (!isGoggles(accessory)) {
            onStatus("Refusing to talk to a non-DJI accessory")
            return false
        }
        val opened = usbManager.openAccessory(accessory)
        if (opened == null) {
            onStatus("Android could not open the USB accessory")
            return false
        }
        descriptor = opened
        val fd = opened.fileDescriptor
        val live = AoaSession(
            input = FileInputStream(fd),
            output = FileOutputStream(fd),
            onAccessUnit = { unit ->
                // The parameter-set unit the goggles send once a second carries no slice and
                // must not count as a picture in the fps/bitrate window.
                if (unit.hasSlice) stats.recordFrame(unit.data.size)
                decoder.submit(unit)
                recorder.submit(unit)
            },
            onStatus = onStatus,
            onFailure = { message, _ ->
                onStatus(message)
                closeTransport()
            },
        )
        session = live
        live.start()
        return true
    }

    /** Point the preview at the app's SurfaceView surface; null stops the decoder. */
    fun setPreviewSurface(surface: Surface?) {
        decoder.setSurface(surface)
    }

    /** Start the lossless MP4 record-copy; false when one is already running. */
    fun startRecording(file: File): Boolean = recorder.start(file)

    /** Finish the current recording. */
    fun stopRecording() {
        recorder.stop()
    }

    /** Tear the session and the decoder down; the accessory can be reconnected afterwards. */
    fun close() {
        closeTransport()
        decoder.close()
        recorder.close()
        ticker.shutdownNow()
    }

    private fun closeTransport() {
        session?.close()
        session = null
        try {
            descriptor?.close()
        } catch (_: java.io.IOException) {
        }
        descriptor = null
    }

    private fun isGoggles(accessory: UsbAccessory): Boolean {
        val manufacturer = accessory.manufacturer?.lowercase(Locale.ROOT)
        val model = accessory.model?.lowercase(Locale.ROOT)
        return (manufacturer != null && manufacturer.contains("dji")) ||
                (model != null && model.contains("logiclink"))
    }

    private companion object {
        const val TAG = "AoaLiveView"

        // The step-4 log line cadence: two seconds is frequent enough for the tester to see the
        // numbers move on the status bar and in logcat without flooding either.
        const val STATS_INTERVAL_S = 2L
    }
}