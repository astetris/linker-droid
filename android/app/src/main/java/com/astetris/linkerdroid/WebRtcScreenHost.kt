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

object WebRtcScreenHost {

    @Volatile var isCapturing = false
        private set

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
    private var curMaxShortSide = 1440
    private var curFps = 120
    private var curMaxBitrateBps = 25_000_000
    private var curDegradation = RtpParameters.DegradationPreference.DISABLED

    private val db by lazy { FirebaseFirestore.getInstance() }

    @Synchronized
    fun startCapture(context: Context, projectionData: Intent, onStopped: () -> Unit = {}): Boolean {
        stopCapture()
        val ctx = context.applicationContext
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

        val (capW, capH) = calcCaptureSize(curMaxShortSide)
        return try {
            val factory = WebRtcCore.factory(ctx)
            val egl = WebRtcCore.eglBase(ctx)
            val helper = SurfaceTextureHelper.create("LinkerWebRtcCap", egl.eglBaseContext)
            // isScreencast = false にして WebRTC のフレームレート抑制を解除
            val source = factory.createVideoSource(false)
            val screenCap = ScreenCapturerAndroid(projectionData, object : MediaProjection.Callback() {
                override fun onStop() {
                    stopCapture()
                    onStopped()
                }
            })
            screenCap.initialize(helper, ctx, source.capturerObserver)
            screenCap.startCapture(capW, capH, curFps)
            try { source.adaptOutputFormat(capW, capH, curFps) } catch (_: Exception) {}

            val track = factory.createVideoTrack("ld_screen_v1", source)
            track.setEnabled(true)

            surfaceHelper = helper
            videoSource = source
            capturer = screenCap
            videoTrack = track
            isCapturing = true
            true
        } catch (_: Exception) {
            stopCapture()
            false
        }
    }

    private fun calcCaptureSize(maxShortSide: Int): Pair<Int, Int> {
        val shortSide = minOf(rawW, rawH)
        val scale = if (shortSide > maxShortSide) maxShortSide.toFloat() / shortSide.toFloat() else 1f
        val w = (((rawW * scale).toInt() / 16) * 16).coerceAtLeast(320)
        val h = (((rawH * scale).toInt() / 16) * 16).coerceAtLeast(320)
        return w to h
    }

    fun applyQualityPreset(preset: String) {
        when (preset) {
            "max120" -> {
                curMaxShortSide = 1440
                curFps = 120
                curMaxBitrateBps = 25_000_000
                curDegradation = RtpParameters.DegradationPreference.DISABLED
            }
            "ultra" -> {
                curMaxShortSide = 1080
                curFps = 60
                curMaxBitrateBps = 14_000_000
                curDegradation = RtpParameters.DegradationPreference.DISABLED
            }
            "eco" -> {
                curMaxShortSide = 540
                curFps = 30
                curMaxBitrateBps = 2_000_000
                curDegradation = RtpParameters.DegradationPreference.BALANCED
            }
            else -> { // high
                curMaxShortSide = 720
                curFps = 60
                curMaxBitrateBps = 6_000_000
                curDegradation = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            }
        }
        val (w, h) = calcCaptureSize(curMaxShortSide)
        try { capturer?.changeCaptureFormat(w, h, curFps) } catch (_: Exception) {}
        try { videoSource?.adaptOutputFormat(w, h, curFps) } catch (_: Exception) {}
        applyBitrateToSender()
    }

    private fun applyBitrateToSender() {
        val sender = videoSender ?: return
        try {
            val params = sender.parameters
            params.degradationPreference = curDegradation
            params.encodings?.forEach { enc ->
                enc.maxBitrateBps = curMaxBitrateBps
                enc.minBitrateBps = (curMaxBitrateBps / 5).coerceAtLeast(500_000)
                enc.maxFramerate = curFps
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

    fun handleViewerJoin(context: Context, uid: String, deviceId: String, sessionId: String, preset: String = "max120") {
        val sessionRef = db.collection("users").document(uid)
            .collection("devices").document(deviceId)
            .collection("webrtc").document(sessionId)

        if (!isCapturing || videoTrack == null) {
            sessionRef.set(mapOf("status" to "screen_share_off"), SetOptions.merge())
            return
        }

        applyQualityPreset(preset)
        closePeerOnly()

        val ctx = context.applicationContext
        val factory = WebRtcCore.factory(ctx)

        val pc = factory.createPeerConnection(WebRtcCore.createRtcConfig(), object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) {
                    applyBitrateToSender()
                } else if (s == PeerConnection.IceConnectionState.FAILED || s == PeerConnection.IceConnectionState.CLOSED) {
                    closePeerOnly()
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
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver?, ms: Array<out MediaStream>?) {}
        }) ?: return

        peerConnection = pc
        videoSender = pc.addTrack(videoTrack, listOf("ld_stream"))
        applyBitrateToSender()

        sessionRef.get().addOnSuccessListener { snap ->
            @Suppress("UNCHECKED_CAST")
            val offerMap = snap.get("offer") as? Map<String, Any> ?: return@addOnSuccessListener
            val offerSdp = offerMap["sdp"] as? String ?: return@addOnSuccessListener
            val remoteSdp = SessionDescription(SessionDescription.Type.OFFER, offerSdp)

            pc.setRemoteDescription(simpleSdpObserver {
                pc.createAnswer(object : SdpObserver {
                    override fun onCreateSuccess(ans: SessionDescription?) {
                        ans ?: return
                        val boostedSdp = injectBitrateSdp(ans.description, curMaxBitrateBps / 1000)
                        val boostedAns = SessionDescription(ans.type, boostedSdp)
                        pc.setLocalDescription(simpleSdpObserver {
                            applyBitrateToSender()
                            sessionRef.set(
                                mapOf(
                                    "answer" to mapOf("type" to boostedAns.type.canonicalForm(), "sdp" to boostedAns.description),
                                    "status" to "answered",
                                    "updatedAt" to FieldValue.serverTimestamp()
                                ),
                                SetOptions.merge()
                            )
                        }, boostedAns)
                    }
                    override fun onSetSuccess() {}
                    override fun onCreateFailure(e: String?) {}
                    override fun onSetFailure(e: String?) {}
                }, MediaConstraints())
            }, remoteSdp)
        }

        viewerCandListener = sessionRef.collection("viewerCandidates").addSnapshotListener { snaps, _ ->
            snaps?.documentChanges?.forEach { dc ->
                if (dc.type == DocumentChange.Type.ADDED) {
                    val d = dc.document
                    val sdpMid = d.getString("sdpMid") ?: return@forEach
                    val idx = (d.getLong("sdpMLineIndex") ?: 0L).toInt()
                    val cand = d.getString("candidate") ?: return@forEach
                    peerConnection?.addIceCandidate(IceCandidate(sdpMid, idx, cand))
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
                "quality" -> applyQualityPreset(j.optString("preset", "max120"))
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

    @Synchronized
    fun closePeerOnly() {
        viewerCandListener?.remove(); viewerCandListener = null
        try { controlChannel?.close() } catch (_: Exception) {}
        controlChannel = null
        videoSender = null
        try { peerConnection?.close() } catch (_: Exception) {}
        peerConnection = null
    }

    @Synchronized
    fun stopCapture() {
        isCapturing = false
        closePeerOnly()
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
