package com.astetris.linkerdroid

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.ThreadUtils
import org.webrtc.VideoCapturer

class LinkerScreenCapturer(
    private val projectionData: Intent,
    private val onProjectionStopped: () -> Unit
) : VideoCapturer {

    @Volatile var activeMediaProjection: MediaProjection? = null
        private set

    private var surfaceHelper: SurfaceTextureHelper? = null
    private var capturerObserver: CapturerObserver? = null
    private var appContext: Context? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var outputSurface: Surface? = null
    private var disposed = false

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper,
        applicationContext: Context,
        capturerObserver: CapturerObserver
    ) {
        this.surfaceHelper = surfaceTextureHelper
        this.appContext = applicationContext
        this.capturerObserver = capturerObserver
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        val ctx = appContext ?: return
        val helper = surfaceHelper ?: return
        val observer = capturerObserver ?: return
        if (disposed) return

        val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(Activity.RESULT_OK, projectionData) ?: return
        activeMediaProjection = mp

        val dpi = ctx.resources.displayMetrics.densityDpi
        ThreadUtils.invokeAtFrontUninterruptibly(helper.handler) {
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    onProjectionStopped()
                }
            }, helper.handler)

            helper.setTextureSize(width, height)
            val surf = Surface(helper.surfaceTexture)
            outputSurface = surf
            virtualDisplay = mp.createVirtualDisplay(
                "LinkerDroidScreen",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surf,
                null,
                helper.handler
            )
            observer.onCapturerStarted(true)
            helper.startListening { frame -> observer.onFrameCaptured(frame) }
        }
    }

    override fun stopCapture() {
        val helper = surfaceHelper
        if (helper != null) {
            try {
                ThreadUtils.invokeAtFrontUninterruptibly(helper.handler) {
                    try { helper.stopListening() } catch (_: Exception) {}
                    try { capturerObserver?.onCapturerStopped() } catch (_: Exception) {}
                    try { virtualDisplay?.release() } catch (_: Exception) {}
                    try { outputSurface?.release() } catch (_: Exception) {}
                    try { activeMediaProjection?.stop() } catch (_: Exception) {}
                    virtualDisplay = null
                    outputSurface = null
                    activeMediaProjection = null
                }
            } catch (_: Exception) {}
        }
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        // Android 14+ フリーズ防止のため VirtualDisplay 再生成は行わず adaptOutputFormat 側で制御
    }

    override fun dispose() {
        disposed = true
        stopCapture()
    }

    override fun isScreencast(): Boolean = false
}
