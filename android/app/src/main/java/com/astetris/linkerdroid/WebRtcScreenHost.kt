package com.astetris.linkerdroid

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Build
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.Executors

object WebRtcScreenHost {

    @Volatile var isCapturing = false
        private set

    // WebRTC操作はすべてこの単一バックグラウンドスレッドに集約（メインスレッドを絶対に止めない）
    private val rtcExecutor = Executors.newSingleThreadExecutor()

    private var capturer: ScreenCapturerAndroid? = null
    private var surfaceHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null

    private var peerConnection: PeerConnection? = null
    private var videoSender: RtpSender? = null
    private var controlChannel: DataChannel? = null
    private var viewerCandListener: ListenerRegistration? = null

    private var rawW = 1080
    private var rawH = 2400
    private var appliedFps = 60
    private var curMaxBitrateBps = 5_000_000
    private var curDegradation = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE

    private val db by lazy { FirebaseFirestore.getInstance() }

    fun startCapture(context: Context, projectionData: Intent, onStateChanged: () -> Unit = {}): Boolean {
        val ctx = context.applicationContext
        rtcExecutor.execute {
            val ok = startCaptureInternal(ctx, projectionData, onStateChanged)
            isCapturing = ok
            onStateChanged()
        }
        return true
    }

    private fun startCaptureInternal(ctx: Context, projectionData: Intent, onStateChanged: () -> Unit): Boolean {
        stopCaptureInternal()
        WebRtcCore.ensureInit(ctx)

        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            rawW = b.width().coerceAtLeast(360)
            rawH = b.height().coerceAtLeast(360)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            rawW = dm.widthPixels.coerceAtLeast(360)
            rawH = dm.heightPixels.coerceAtLeast(360)
        }

        // VirtualDisplayは初回1回だけ作成し、以降は二度と作り直さない（Android 14〜16フリーズ防止）
        val (baseW, baseH) = calcCaptureSize(1280)
        val (initW, initH) = calcCaptureSize(720)
        appliedFps = 60
        curMaxBitrateBps = 5_000_000
        curDegradation = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE

        return try {
            val factory = WebRtcCore.factory(ctx)
            val egl = WebRtcCore.eglBase(ctx)
            val helper = SurfaceTextureHelper.create("LinkerWebRtcCap", egl.eglBaseContext)
            val source = factory.createVideoSource(false)
            val screenCap = ScreenCapturerAndroid(projectionData, object : MediaProjection.Callback() {
                override fun onStop() {
                    rtcExecutor.execute {
                        stopCaptureInternal()
                        onStateChanged()
                    }
                }
            })
            screenCap.initialize(helper, ctx, source.capturerObserver)
            screenCap.startCapture(baseW, baseH, 60)
            try { source.adaptOutputFormat(initW, initH, 60) } catch (_: Exception) {}

            val track = factory.createVideoTrack("ld_screen_v1", source)
            track.setEnabled(true)

            surfaceHelper = helper
            videoSource = source
            capturer = screenCap
            videoTrack = track
            true
        } catch (_: Exception) {
            stopCaptureInternal()
            false
        }
    }

    private fun calcCaptureSize(maxShortSide: Int): Pair<Int, Int> {
        val shortSide = minOf(rawW, rawH)
        val scale = if (maxShortSide in 1 until shortSide) maxShortSide.toFloat() / shortSide.toFloat() else 1f
        val w = (((rawW * scale).toInt() / 16) * 16).coerceAtLeast(320)
        val h = (((rawH * scale).toInt() / 16) * 16).coerceAtLeast(320)
        return w to h
    }

    private fun computeSafeBitrateBps(shortSide: Int, fps: Int, priority: String): Int {
        val baseMbps = when {
            shortSide <= 540 -> if (fps >= 60) 3.0 else 1.8
            shortSide <= 720 -> when {
                fps >= 120 -> 8.0
                fps >= 60 -> 5.0
                else -> 3.0
            }
            shortSide <= 1080 -> when {
                fps >= 120 -> 15.0
                fps >= 60 -> 10.5
                else -> 6.0
            }
            else -> when {
                fps >= 120 -> 20.0
                fps >= 60 -> 14.0
                else -> 8.5
            }
        }
        val boosted = if (priority == "quality") baseMbps * 1.25 else baseMbps
        return (boosted * 1_000_000.0).toInt().coerceIn(1_200_000, 24_000_000)
    }

    private fun applyStreamConfigInternal(shortSide: Int, fps: Int, priority: String, customBitrateKbps: Int) {
        val safeShort = shortSide.coerceIn(360, 1280)
        val safeFps = fps.coerceIn(15, 120)
        appliedFps = safeFps
        curDegradation = when (priority) {
            "quality" -> RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            "balanced" -> RtpParameters.DegradationPreference.BALANCED
            else -> RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
        }
        curMaxBitrateBps = if (customBitrateKbps > 0) {
            (customBitrateKbps * 1000).coerceIn(1_000_000, 24_000_000)
        } else {
            computeSafeBitrateBps(safeShort, safeFps, priority)
        }

        // changeCaptureFormatは使わず、WebRTC内部スケーラーのみで安全に解像度・FPS変更
        val (w, h) = calcCaptureSize(safeShort)
        try { videoSource?.adaptOutputFormat(w, h, safeFps) } catch (_: Exception) {}
        applyBitrateToSender()
    }

    private fun applyBitrateToSender() {
        val sender = videoSender ?: return
        try {
            val params = sender.parameters
            params.degradationPreference = curDegradation
            params.encodings?.forEach { enc ->
                enc.maxBitrateBps = curMaxBitrateBps
                enc.minBitrateBps = 300_000
                enc.maxFramerate = appliedFps
                enc.scaleResolutionDownBy = 1.0
            }
            sender.parameters = params
        } catch (_: Exception) {}
    }

    private fun injectBitrateSdp(sdp: String, maxKbps: Int): String {
        val sep = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val lines = sdp.split(sep).toMutableList()
        var inVideo = false
        var insertIdx = -1
        for (i in lines.indices) {
            val line = lines[i]
            if (line.startsWith("m=video")) inVideo = true
            else if (line.startsWith("m=")) inVideo = false
            else if (inVideo && line.startsWith("b=AS:")) {
                lines[i] = "b=AS:$maxKbps"
                return lines.joinToString(sep)
            } else if (inVideo && line.startsWith("c=IN")) {
                insertIdx = i + 1
            }
        }
        if (insertIdx > 0) lines.add(insertIdx, "b=AS:$maxKbps")
        return lines.joinToString(sep)
    }

    fun handleViewerJoin(
        context: Context,
        uid: String,
        deviceId: String,
        sessionId: String,
        shortSide: Int = 720,
        fps: Int = 60,
        priority: String = "smooth",
        bitrateKbps: Int = 0
    ) {
        val ctx = context.applicationContext
        rtcExecutor.execute {
            val sessionRef = db.collection("users").document(uid)
                .collection("devices").document(deviceId)
                .collection("webrtc").document(sessionId)

            val track = videoTrack
            if (!isCapturing || track == null) {
                sessionRef.set(mapOf("status" to "screen_share_off"), SetOptions.merge())
                return@execute
            }

            closePeerOnlyInternal()
            applyStreamConfigInternal(shortSide, fps, priority, bitrateKbps)

            val factory = WebRtcCore.factory(ctx)
            var createdPc: PeerConnection? = null

            val pc = factory.createPeerConnection(WebRtcCore.createRtcConfig(), object : PeerConnection.Observer {
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) {
                        rtcExecutor.execute { if (peerConnection === createdPc) applyBitrateToSender() }
                    } else if (s == PeerConnection.IceConnectionState.FAILED || s == PeerConnection.IceConnectionState.CLOSED) {
                        rtcExecutor.execute { if (peerConnection === createdPc) closePeerOnlyInternal() }
                    }
                }
                override fun onIceConnectionReceivingChange(b: Boolean) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidate(c: IceCandidate?) {
                    c ?: return
                    sessionRef.collection("hostCandidates").add(
                        mapOf("sdpMid" to c.sdpMid, "sdpMLineIndex" to c.sdpMLineIndex, "candidate" to c.sdp)
                    )
                }
                override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                override fun onAddStream(s: MediaStream?) {}
                override fun onRemoveStream(s: MediaStream?) {}
                override fun onDataChannel(dc: DataChannel?) {
                    dc ?: return
                    rtcExecutor.execute {
                        if (peerConnection !== createdPc) return@execute
                        controlChannel = dc
                        dc.registerObserver(object : DataChannel.Observer {
                            override fun onBufferedAmountChange(prev: Long) {}
                            override fun onStateChange() {}
                            override fun onMessage(buffer: DataChannel.Buffer) {
                                val data = buffer.data
                                val bytes = ByteArray(data.remaining())
                                data.get(bytes)
                                handleControlJson(ctx, String(bytes, Charsets.UTF_8))
                            }
                        })
                    }
                }
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(r: RtpReceiver?, ms: Array<out MediaStream>?) {}
            }) ?: return@execute

            createdPc = pc
            peerConnection = pc
            videoSender = pc.addTrack(track, listOf("ld_stream"))
            applyBitrateToSender()

            sessionRef.get().addOnSuccessListener { snap ->
                @Suppress("UNCHECKED_CAST")
                val offerMap = snap.get("offer") as? Map<String, Any> ?: return@addOnSuccessListener
                val offerSdp = offerMap["sdp"] as? String ?: return@addOnSuccessListener

                rtcExecutor.execute {
                    if (peerConnection !== createdPc) return@execute
                    val remoteSdp = SessionDescription(SessionDescription.Type.OFFER, offerSdp)
                    pc.setRemoteDescription(simpleSdpObserver {
                        rtcExecutor.execute {
                            if (peerConnection !== createdPc) return@execute
                            pc.createAnswer(object : SdpObserver {
                                override fun onCreateSuccess(ans: SessionDescription?) {
                                    ans ?: return
                                    rtcExecutor.execute {
                                        if (peerConnection !== createdPc) return@execute
                                        val boostedSdp = injectBitrateSdp(ans.description, curMaxBitrateBps / 1000)
                                        val boostedAns = SessionDescription(ans.type, boostedSdp)
                                        pc.setLocalDescription(simpleSdpObserver {
                                            rtcExecutor.execute {
                                                if (peerConnection !== createdPc) return@execute
                                                applyBitrateToSender()
                                                sessionRef.set(
                                                    mapOf(
                                                        "answer" to mapOf("type" to boostedAns.type.canonicalForm(), "sdp" to boostedAns.description),
                                                        "status" to "answered",
                                                        "updatedAt" to FieldValue.serverTimestamp()
                                                    ),
                                                    SetOptions.merge()
                                                )
                                            }
                                        }, boostedAns)
                                    }
                                }
                                override fun onSetSuccess() {}
                                override fun onCreateFailure(e: String?) {}
                                override fun onSetFailure(e: String?) {}
                            }, MediaConstraints())
                        }
                    }, remoteSdp)
                }
            }

            viewerCandListener = sessionRef.collection("viewerCandidates").addSnapshotListener { snaps, _ ->
                val added = snaps?.documentChanges?.filter { it.type == DocumentChange.Type.ADDED }?.mapNotNull { dc ->
                    val d = dc.document
                    val mid = d.getString("sdpMid") ?: return@mapNotNull null
                    val idx = (d.getLong("sdpMLineIndex") ?: 0L).toInt()
                    val cand = d.getString("candidate") ?: return@mapNotNull null
                    IceCandidate(mid, idx, cand)
                } ?: return@addSnapshotListener
                if (added.isNotEmpty()) {
                    rtcExecutor.execute {
                        if (peerConnection !== createdPc) return@execute
                        added.forEach { pc.addIceCandidate(it) }
                    }
                }
            }
        }
    }

    private fun handleControlJson(ctx: Context, raw: String) {
        try {
            val j = JSONObject(raw)
            when (j.optString("type")) {
                "tap" -> LinkerAccessibilityService.instance?.performTap(
                    j.optDouble("x", 0.5).toFloat(),
                    j.optDouble("y", 0.5).toFloat()
                )
                "swipe" -> LinkerAccessibilityService.instance?.performSwipe(
                    j.optDouble("x1", 0.5).toFloat(), j.optDouble("y1", 0.5).toFloat(),
                    j.optDouble("x2", 0.5).toFloat(), j.optDouble("y2", 0.5).toFloat(),
                    j.optLong("duration", 220L)
                )
                "nav" -> LinkerAccessibilityService.instance?.performNav(j.optString("action"))
                "text" -> LinkerAccessibilityService.instance?.inputText(j.optString("text"))
                "wake" -> wakeScreen(ctx)
            }
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    fun wakeScreen(ctx: Context) {
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "LinkerDroid:Wake"
            )
            wl.acquire(4000L)
        } catch (_: Exception) {}
    }

    private fun closePeerOnlyInternal() {
        viewerCandListener?.remove(); viewerCandListener = null
        try { controlChannel?.close() } catch (_: Exception) {}
        controlChannel = null
        videoSender = null
        val oldPc = peerConnection
        peerConnection = null
        try { oldPc?.close() } catch (_: Exception) {}
    }

    fun stopCapture() {
        rtcExecutor.execute { stopCaptureInternal() }
    }

    private fun stopCaptureInternal() {
        isCapturing = false
        closePeerOnlyInternal()
        try { capturer?.stopCapture() } catch (_: Exception) {}
        try { capturer?.dispose() } catch (_: Exception) {}
        try { videoTrack?.dispose() } catch (_: Exception) {}
        try { videoSource?.dispose() } catch (_: Exception) {}
        try { surfaceHelper?.dispose() } catch (_: Exception) {}
        capturer = null; videoTrack = null; videoSource = null; surfaceHelper = null
    }

    private fun simpleSdpObserver(onSuccess: () -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() { onSuccess() }
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }
}
