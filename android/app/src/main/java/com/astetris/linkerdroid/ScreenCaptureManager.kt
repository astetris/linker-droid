package com.astetris.linkerdroid

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream

object ScreenCaptureManager {
    @Volatile var isCapturing = false
        private set
    @Volatile var latestLanJpeg: ByteArray? = null
        private set
    @Volatile var latestCloudJpeg: ByteArray? = null
        private set
    @Volatile var lastFrameTime: Long = 0L
        private set

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var thread: HandlerThread? = null

    fun start(context: Context, resultCode: Int, data: Intent): Boolean {
        stop()
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = try { mpm.getMediaProjection(resultCode, data) } catch (_: Exception) { null } ?: return false

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val rawW: Int
        val rawH: Int
        val dpi = context.resources.displayMetrics.densityDpi
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            rawW = b.width(); rawH = b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            rawW = dm.widthPixels; rawH = dm.heightPixels
        }

        val scale = if (rawW > 540) 540f / rawW.toFloat() else 1f
        val capW = ((rawW * scale).toInt() / 2) * 2
        val capH = ((rawH * scale).toInt() / 2) * 2

        val ht = HandlerThread("LinkerScreenCap").apply { start() }
        val handler = Handler(ht.looper)

        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stop() }
        }, handler)

        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (now - lastFrameTime < 180L) return@setOnImageAvailableListener
                val plane = img.planes[0]
                val pixelStride = plane.pixelStride
                val rowPadding = plane.rowStride - pixelStride * capW
                val paddedW = capW + rowPadding / pixelStride
                val rawBmp = Bitmap.createBitmap(paddedW, capH, Bitmap.Config.ARGB_8888)
                rawBmp.copyPixelsFromBuffer(plane.buffer)
                val bmp = if (paddedW != capW) Bitmap.createBitmap(rawBmp, 0, 0, capW, capH).also { rawBmp.recycle() } else rawBmp

                val lanOut = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 60, lanOut)
                latestLanJpeg = lanOut.toByteArray()

                val cw = 320
                val ch = ((capH.toFloat() / capW.toFloat()) * cw).toInt().coerceAtLeast(1)
                val small = Bitmap.createScaledBitmap(bmp, cw, ch, true)
                val cloudOut = ByteArrayOutputStream()
                small.compress(Bitmap.CompressFormat.JPEG, 42, cloudOut)
                latestCloudJpeg = cloudOut.toByteArray()

                small.recycle(); bmp.recycle()
                lastFrameTime = now
            } catch (_: Exception) {
            } finally { img.close() }
        }, handler)

        virtualDisplay = mp.createVirtualDisplay(
            "LinkerDroidScreen", capW, capH, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, handler
        )
        projection = mp; imageReader = reader; thread = ht; isCapturing = true
        return true
    }

    fun stop() {
        isCapturing = false
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { thread?.quitSafely() } catch (_: Exception) {}
        virtualDisplay = null; imageReader = null; projection = null; thread = null
        latestLanJpeg = null; latestCloudJpeg = null
    }
}
