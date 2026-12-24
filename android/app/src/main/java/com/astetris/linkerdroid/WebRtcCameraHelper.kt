package com.astetris.linkerdroid

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEnumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

class LiveCameraSession {
    var videoTrack: VideoTrack? = null
        private set
    var lastError: String? = null
        private set

    private var capturer: CameraVideoCapturer? = null
    private var source: VideoSource? = null
    private var helper: SurfaceTextureHelper? = null

    fun start(context: Context, useFront: Boolean = true): VideoTrack? {
        stop()
        val ctx = context.applicationContext
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            lastError = "カメラ権限がありません"
            return null
        }
        return try {
            WebRtcCore.ensureInit(ctx)
            val enumerator: CameraEnumerator = if (Camera2Enumerator.isSupported(ctx)) {
                Camera2Enumerator(ctx)
            } else {
                Camera1Enumerator(false)
            }
            val names = enumerator.deviceNames
            val chosen = names.firstOrNull { if (useFront) enumerator.isFrontFacing(it) else enumerator.isBackFacing(it) }
                ?: names.firstOrNull()
                ?: run {
                    lastError = "利用可能なカメラが見つかりません"
                    return null
                }

            val events = object : CameraVideoCapturer.CameraEventsHandler {
                override fun onCameraError(err: String?) { lastError = err }
                override fun onCameraDisconnected() { lastError = "カメラ切断" }
                override fun onCameraFreezed(err: String?) { lastError = err }
                override fun onCameraOpening(name: String?) {}
                override fun onFirstFrameAvailable() { lastError = null }
                override fun onCameraClosed() {}
            }

            val cap = enumerator.createCapturer(chosen, events) ?: run {
                lastError = "カメラキャプチャ作成失敗"
                return null
            }
            val h = SurfaceTextureHelper.create("LinkerLiveCam", WebRtcCore.eglBase(ctx).eglBaseContext)
            val src = WebRtcCore.factory(ctx).createVideoSource(false)
            cap.initialize(h, ctx, src.capturerObserver)
            // Camera2は横向き指定（640x480）が全機種で安定（回転情報はWebRTCが自動付与）
            cap.startCapture(640, 480, 24)
            val track = WebRtcCore.factory(ctx).createVideoTrack("ld_cam_${System.currentTimeMillis()}", src)
            track.setEnabled(true)

            capturer = cap
            helper = h
            source = src
            videoTrack = track
            lastError = null
            track
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            stop()
            null
        }
    }

    fun switchCamera() {
        try { capturer?.switchCamera(null) } catch (_: Throwable) {}
    }

    fun stop() {
        try { capturer?.stopCapture() } catch (_: Throwable) {}
        try { capturer?.dispose() } catch (_: Throwable) {}
        try { videoTrack?.dispose() } catch (_: Throwable) {}
        try { source?.dispose() } catch (_: Throwable) {}
        try { helper?.dispose() } catch (_: Throwable) {}
        capturer = null
        videoTrack = null
        source = null
        helper = null
    }
}
