// SPDX-License-Identifier: MIT
package com.cui.self_monitor

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Camera
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.atomic.AtomicBoolean

/** Minimal QR scanner (Camera + ZXing core) used for one-click pairing. */
class QrScanActivity : Activity(), SurfaceHolder.Callback, Camera.PreviewCallback {
    private var camera: Camera? = null
    private var preview: SurfaceView? = null
    private var previewWidth = 1280
    private var previewHeight = 720
    private val decoding = AtomicBoolean(false)
    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
            )
        )
    }
    private var finished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        val sv = SurfaceView(this)
        preview = sv
        root.addView(sv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val tip = TextView(this).apply {
            text = "将控制台的配对二维码放入取景框"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            setPadding(24, 20, 24, 20)
        }
        root.addView(tip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setContentView(root)
        sv.holder.addCallback(this)
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 301)
        } else if (preview?.holder?.surface != null && camera == null) {
            openCamera()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 301) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                openCamera()
            } else {
                finishWith(null, "需要相机权限才能扫码，可改用下方「手动输入配对码」")
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openCamera()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        releaseCamera()
    }

    private fun openCamera() {
        try {
            releaseCamera()
            val cam = Camera.open() ?: run {
                finishWith(null, "无法打开相机")
                return
            }
            camera = cam
            val params = cam.parameters
            val sizes = params.supportedPreviewSizes ?: emptyList()
            val chosen = sizes.filter { it.width >= 640 && it.height >= 480 }
                .minByOrNull { kotlin.math.abs(it.width - 1280) + kotlin.math.abs(it.height - 720) }
                ?: sizes.firstOrNull()
            if (chosen != null) {
                previewWidth = chosen.width
                previewHeight = chosen.height
                params.setPreviewSize(previewWidth, previewHeight)
            }
            val focusModes = params.supportedFocusModes ?: emptyList()
            if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
            } else if (focusModes.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                params.focusMode = Camera.Parameters.FOCUS_MODE_AUTO
            }
            cam.parameters = params
            cam.setDisplayOrientation(90)
            cam.setPreviewDisplay(preview?.holder)
            cam.setPreviewCallback(this)
            cam.startPreview()
        } catch (t: Throwable) {
            finishWith(null, "打开相机失败：${t.message}")
        }
    }

    private fun releaseCamera() {
        val cam = camera ?: return
        camera = null
        try { cam.setPreviewCallback(null) } catch (_: Throwable) {}
        try { cam.stopPreview() } catch (_: Throwable) {}
        try { cam.release() } catch (_: Throwable) {}
    }

    override fun onPreviewFrame(data: ByteArray?, cam: Camera?) {
        if (data == null || finished) return
        if (!decoding.compareAndSet(false, true)) return
        val w = previewWidth
        val h = previewHeight
        Thread {
            try {
                var text = decode(data, w, h)
                if (text == null) {
                    val rotated = rotate90(data, w, h)
                    text = decode(rotated, h, w)
                }
                if (text == null) {
                    val rotated2 = rotate180(data, w, h)
                    text = decode(rotated2, w, h)
                }
                if (text != null) runOnUiThread { finishWith(text, null) }
            } catch (_: Throwable) {
            } finally {
                decoding.set(false)
            }
        }.start()
    }

    private fun decode(data: ByteArray, w: Int, h: Int): String? {
        return try {
            val source = PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            reader.decodeWithState(bitmap).text
        } catch (_: Throwable) {
            null
        } finally {
            reader.reset()
        }
    }

    private fun rotate90(data: ByteArray, w: Int, h: Int): ByteArray {
        val out = ByteArray(data.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                out[x * h + (h - 1 - y)] = data[y * w + x]
            }
        }
        return out
    }

    private fun rotate180(data: ByteArray, w: Int, h: Int): ByteArray {
        val out = ByteArray(data.size)
        val total = w * h
        for (i in 0 until total) out[total - 1 - i] = data[i]
        return out
    }

    private fun finishWith(text: String?, error: String?) {
        if (finished) return
        finished = true
        releaseCamera()
        val res = Intent()
        if (text != null) res.putExtra("text", text)
        if (error != null) res.putExtra("error", error)
        setResult(if (text != null) RESULT_OK else RESULT_CANCELED, res)
        finish()
    }

    override fun onPause() {
        super.onPause()
        releaseCamera()
    }

    override fun onDestroy() {
        releaseCamera()
        super.onDestroy()
    }
}
