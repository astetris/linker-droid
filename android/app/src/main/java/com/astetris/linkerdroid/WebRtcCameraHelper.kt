package com.astetris.linkerdroid

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

class LiveCameraSession {
    var videoTrack: VideoTrack? = null
        private set
    private var capturer: CameraVideoCapturer? = null
    private var source: VideoSource? = null
    private var helper: SurfaceTextureHelper? = null

    fun start(context: Context, useFront: Boolean = true): VideoTrack? {
        stop()
        val ctx = context.applicationContext
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        return try {
            WebRtcCore.ensureInit(ctx)
            val enumerator = Camera2Enumerator(ctx)
            val names = enumerator.deviceNames
            val chosen = names.firstOrNull { if (useFront) enumerator.isFrontFacing(it) else enumerator.isBackFacing(it) }
                ?: names.firstOrNull()
                ?: return null

            val cap = enumerator.createCapturer(chosen, null) ?: return null
            val h = SurfaceTextureHelper.create("LinkerLiveCam", WebRtcCore.eglBase(ctx).eglBaseContext)
            val src = WebRtcCore.factory(ctx).createVideoSource(false)
            cap.initialize(h, ctx, src.capturerObserver)
            cap.startCapture(480, 640, 24)
            val track = WebRtcCore.factory(ctx).createVideoTrack("ld_cam_${System.currentTimeMillis()}", src)
            track.setEnabled(true)

            capturer = cap
            helper = h
            source = src
            videoTrack = track
            track
        } catch (_: Exception) {
            stop()
            null
        }
    }

    fun switchCamera() {
        try { capturer?.switchCamera(null) } catch (_: Exception) {}
    }

    fun stop() {
        try { capturer?.stopCapture() } catch (_: Exception) {}
        try { capturer?.dispose() } catch (_: Exception) {}
        try { videoTrack?.dispose() } catch (_: Exception) {}
        try { source?.dispose() } catch (_: Exception) {}
        try { helper?.dispose() } catch (_: Exception) {}
        capturer = null
        videoTrack = null
        source = null
        helper = null
    }
}
