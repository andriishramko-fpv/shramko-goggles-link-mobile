/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (c) 2026 Andrii Shramko and the Shramko Goggles Link mobile contributors.
 *
 * The app shell's AOA live view (#19 step 3): the piece the aoa-recv facade is built to be
 * driven by. It owns what the module deliberately leaves to the shell -- the SurfaceView, the
 * USB permission dialog and the record button -- and turns a connected DJI accessory into a
 * live picture plus a lossless record-copy. It opens two ways: the system launches it when the
 * goggles enumerate (the USB_ACCESSORY_ATTACHED intent filter in the manifest), and the app
 * shell launches it when the goggles are already on the bus at startup. The permission flow
 * follows DJI-Unchained-VOC's UsbAccessoryController (Apache-2.0, read as prior art); the
 * protocol facts live in docs/research/goggles3-aoa-liveview-protocol.md.
 * Part of Shramko Goggles Link Mobile, AGPL-3.0-or-later.
 */
package com.shramko.goggleslink.mobile

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import org.shramko.goggleslink.aoarecv.AoaLiveView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The AOA live view: discovery, the USB permission dialog, the SurfaceView preview and the
 * record-copy button, all driven through the aoa-recv module's [AoaLiveView] facade.
 */
class AoaLiveActivity : Activity() {

    private lateinit var liveView: AoaLiveView
    private lateinit var usbManager: UsbManager
    private lateinit var statusText: TextView
    private lateinit var recordButton: Button
    private var recording = false
    private lateinit var permissionReceiver: BroadcastReceiver

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        liveView = AoaLiveView(this) { message ->
            // The module reports from its USB and writer threads; the status line is UI.
            runOnUiThread { statusText.text = message }
        }
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        val surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                liveView.setPreviewSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                // The decoder follows the surface; nothing to re-point here.
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                liveView.setPreviewSurface(null)
            }
        })
        root.addView(
            surfaceView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )

        statusText = TextView(this)
        statusText.setTextColor(Color.WHITE)
        statusText.setBackgroundColor(BAR_BACKGROUND)
        statusText.setPadding(24, 16, 24, 16)
        val statusParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        )
        statusParams.gravity = Gravity.BOTTOM
        root.addView(statusText, statusParams)

        recordButton = Button(this)
        recordButton.text = getString(R.string.aoa_record_start)
        recordButton.setOnClickListener { toggleRecording() }
        val buttonParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        )
        buttonParams.gravity = Gravity.TOP or Gravity.END
        root.addView(recordButton, buttonParams)

        setContentView(root)

        // The permission broadcast must arrive while the dialog is up; the receiver lives as
        // long as the activity (minSdk 33, so RECEIVER_NOT_EXPORTED is always available).
        val action = "$packageName.AOA_USB_PERMISSION"
        permissionReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, received: Intent) {
                val granted = received.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                val grantedAccessory =
                    received.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
                if (granted && grantedAccessory != null) {
                    liveView.connect(grantedAccessory)
                } else {
                    statusText.text = getString(R.string.aoa_permission_denied)
                }
            }
        }
        registerReceiver(permissionReceiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)

        startLive()
    }

    /** The accessory from the launch intent (system attach) or the first DJI one on the bus. */
    private fun startLive() {
        val accessory = intent?.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
            ?: liveView.findGoggles()
        if (accessory == null) {
            statusText.text = getString(R.string.aoa_no_goggles)
            return
        }
        if (usbManager.hasPermission(accessory)) {
            liveView.connect(accessory)
        } else {
            val pending = PendingIntent.getBroadcast(
                this,
                0,
                Intent("$packageName.AOA_USB_PERMISSION").setPackage(packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            statusText.text = getString(R.string.aoa_requesting_permission)
            usbManager.requestPermission(accessory, pending)
        }
    }

    private fun toggleRecording() {
        if (recording) {
            liveView.stopRecording()
            recording = false
            recordButton.text = getString(R.string.aoa_record_start)
            return
        }
        val dir = getExternalFilesDir(null) ?: getFilesDir()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        if (liveView.startRecording(File(dir, "aoa-liveview-$stamp.mp4"))) {
            recording = true
            recordButton.text = getString(R.string.aoa_record_stop)
        }
    }

    override fun onDestroy() {
        unregisterReceiver(permissionReceiver)
        liveView.close()
        super.onDestroy()
    }

    private companion object {
        // Semi-transparent black behind the status line, like a camera overlay.
        const val BAR_BACKGROUND = 0xB0000000.toInt()
    }
}