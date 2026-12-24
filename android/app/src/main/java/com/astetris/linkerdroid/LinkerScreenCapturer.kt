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
    @Volatile var capturedFrameCount: Long = 0L
        private set
    @Volatile var lastStartError: String? = null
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

        val dpi = ctx.resources.displayMetrics.densityDpi
        ThreadUtils.invokeAtFrontUninterruptibly(helper.handler) {
            try {
                val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val mp = mpm.getMediaProjection(Activity.RESULT_OK, projectionData)
                if (mp == null) {
                    lastStartError = "MediaProjection取得失敗(null)"
                    observer.onCapturerStarted(false)
                    return@invokeAtFrontUninterruptibly
                }
                activeMediaProjection = mp
                mp.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        onProjectionStopped()
                    }
                }, helper.handler)

                helper.setTextureSize(width, height)
                val surf = Surface(helper.surfaceTexture)
                outputSurface = surf

                // ScreenCapturerAndroidと同一フラグで作成
                val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                virtualDisplay = mp.createVirtualDisplay(
                    "WebRTC_ScreenCapture",
                    width,
                    height,
                    dpi,
                    flags,
                    surf,
                    null,
                    null
                )
                capturedFrameCount = 0L
                lastStartError = null
                observer.onCapturerStarted(true)
                helper.startListening { frame ->
                    capturedFrameCount += 1L
                    observer.onFrameCaptured(frame)
                }
            } catch (t: Throwable) {
                lastStartError = t.message ?: t.javaClass.simpleName
                try { observer.onCapturerStarted(false) } catch (_: Throwable) {}
            }
        }
    }

    override fun stopCapture() {
        val helper = surfaceHelper ?: return
        try {
            ThreadUtils.invokeAtFrontUninterruptibly(helper.handler) {
                try { helper.stopListening() } catch (_: Throwable) {}
                try { capturerObserver?.onCapturerStopped() } catch (_: Throwable) {}
                try { virtualDisplay?.release() } catch (_: Throwable) {}
                try { outputSurface?.release() } catch (_: Throwable) {}
                try { activeMediaProjection?.stop() } catch (_: Throwable) {}
                virtualDisplay = null
                outputSurface = null
                activeMediaProjection = null
            }
        } catch (_: Throwable) {}
    }


    fun resizeCapture(width: Int, height: Int) {
        val helper = surfaceHelper ?: return
        val ctx = appContext ?: return
        if (disposed || virtualDisplay == null) return
        val dpi = ctx.resources.displayMetrics.densityDpi
        helper.handler.post {
            try {
                helper.setTextureSize(width, height)
                virtualDisplay?.resize(width, height, dpi)
            } catch (_: Throwable) {}
        }
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        // Android 14〜16フリーズ防止のためVirtualDisplay再生成はせずadaptOutputFormatに委譲
    }

    override fun dispose() {
        disposed = true
        stopCapture()
    }

    override fun isScreencast(): Boolean = false
}
