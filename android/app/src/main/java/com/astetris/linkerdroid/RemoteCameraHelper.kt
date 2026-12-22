package com.astetris.linkerdroid

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object RemoteCameraHelper {

    @Suppress("DEPRECATION")
    fun captureJpeg(context: Context, useFront: Boolean, flashOn: Boolean, maxWidth: Int = 640): ByteArray? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val targetFacing = if (useFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val camId = cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
        } ?: cm.cameraIdList.firstOrNull() ?: return null

        val sensorOrientation = cm.getCameraCharacteristics(camId)
            .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

        val thread = HandlerThread("LinkerCam").apply { start() }
        val handler = Handler(thread.looper)
        val latch = CountDownLatch(1)
        var rawBytes: ByteArray? = null
        var openedCamera: CameraDevice? = null
        var openedSession: CameraCaptureSession? = null

        val reader = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2)
        reader.setOnImageAvailableListener({ r ->
            try {
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                val buf = img.planes[0].buffer
                val arr = ByteArray(buf.remaining())
                buf.get(arr)
                img.close()
                rawBytes = arr
            } catch (_: Exception) {
            } finally {
                latch.countDown()
            }
        }, handler)

        try {
            cm.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    openedCamera = camera
                    try {
                        camera.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                openedSession = session
                                try {
                                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                        addTarget(reader.surface)
                                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                        if (flashOn && !useFront) {
                                            set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                                        }
                                    }
                                    session.capture(req.build(), null, handler)
                                } catch (_: Exception) { latch.countDown() }
                            }
                            override fun onConfigureFailed(session: CameraCaptureSession) { latch.countDown() }
                        }, handler)
                    } catch (_: Exception) { latch.countDown() }
                }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); latch.countDown() }
                override fun onError(camera: CameraDevice, error: Int) { camera.close(); latch.countDown() }
            }, handler)

            latch.await(7, TimeUnit.SECONDS)
        } catch (_: Exception) {
        } finally {
            try { openedSession?.close() } catch (_: Exception) {}
            try { openedCamera?.close() } catch (_: Exception) {}
            try { reader.close() } catch (_: Exception) {}
            thread.quitSafely()
        }

        val data = rawBytes ?: return null
        return try {
            val orig = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return data
            val matrix = Matrix().apply { postRotate(sensorOrientation.toFloat()) }
            val rotated = Bitmap.createBitmap(orig, 0, 0, orig.width, orig.height, matrix, true)
            val scale = if (rotated.width > maxWidth) maxWidth.toFloat() / rotated.width else 1f
            val finalBmp = if (scale < 1f) {
                Bitmap.createScaledBitmap(rotated, maxWidth, (rotated.height * scale).toInt(), true)
            } else rotated
            val out = ByteArrayOutputStream()
            finalBmp.compress(Bitmap.CompressFormat.JPEG, 68, out)
            out.toByteArray()
        } catch (_: Exception) { data }
    }
}
