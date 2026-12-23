package com.astetris.linkerdroid

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.concurrent.Executors

object WebRtcScreenHost {

    @Volatile var isCapturing = false
        private set

    // ホスト側の個別トグル状態（接続中でもリアルタイム変更可能）
    @Volatile var hostBgmEnabled = true
    @Volatile var hostAllowRemoteControl = true
    @Volatile var hostMicEnabled = false
    @Volatile var hostCamEnabled = false
    @Volatile var hostCamFront = true
    @Volatile var viewerWantsBgm = true
    @Volatile var viewerCamActive = false
    @Volatile var remoteViewerCamTrack: VideoTrack? = null

    var onHostUiUpdate: (() -> Unit)? = null

    private val rtcExecutor = Executors.newSingleThreadExecutor()
    private val db by lazy { FirebaseFirestore.getInstance() }
    private var appCtx: Context? = null

    private var capturer: LinkerScreenCapturer? = null
    private var surfaceHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var bgmSender: SystemAudioSender? = null

    private var peerConnection: PeerConnection? = null
    private var screenSender: RtpSender? = null
    private var camSender: RtpSender? = null
    private var hostAudioSource: AudioSource? = null
    private var hostAudioTrack: AudioTrack? = null
    private var hostCamSession: LiveCameraSession? = null

    @Volatile private var controlChannel: DataChannel? = null
    @Volatile private var bgmChannel: DataChannel? = null
    private var viewerCandListener: ListenerRegistration? = null

    private var rawW = 1080
    private var rawH = 2400
    private var appliedFps = 60
    private var curMaxBitrateBps = 5_000_000
    private var curDegradation = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE

    fun startCapture(context: Context, projectionData: Intent, onStateChanged: () -> Unit = {}): Boolean {
        val ctx = context.applicationContext
        appCtx = ctx
        rtcExecutor.execute {
            val ok = startCaptureInternal(ctx, projectionData, onStateChanged)
            isCapturing = ok
            onStateChanged()
            onHostUiUpdate?.invoke()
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
            val screenCap = LinkerScreenCapturer(projectionData) {
                rtcExecutor.execute {
                    stopCaptureInternal()
                    onStateChanged()
                    onHostUiUpdate?.invoke()
                }
            }
            screenCap.initialize(helper, ctx, source.capturerObserver)
            screenCap.startCapture(baseW, baseH, 60)
            try { source.adaptOutputFormat(initW, initH, 60) } catch (_: Exception) {}

            val track = factory.createVideoTrack("ld_screen_v1", source)
            track.setEnabled(true)

            surfaceHelper = helper
            videoSource = source
            capturer = screenCap
            videoTrack = track

            // 同じMediaProjectionから内部BGM音声キャプチャも開始（Android 10+）
            screenCap.activeMediaProjection?.let { mp ->
                bgmSender = SystemAudioSender().also { sender ->
                    sender.start(
                        context = ctx,
                        projection = mp,
                        channelProvider = { bgmChannel },
                        shouldSend = { hostBgmEnabled && viewerWantsBgm }
                    )
                }
            }
            true
        } catch (_: Exception) {
            stopCaptureInternal()
            false
        }
    }

    // ===== ホスト側のリアルタイム切替メソッド =====
    fun setHostBgm(enabled: Boolean) {
        hostBgmEnabled = enabled
    }

    fun setHostAllowRemote(enabled: Boolean) {
        hostAllowRemoteControl = enabled
        sendControlToViewer(JSONObject().put("type", "host_remote_allowed").put("enabled", enabled))
    }

    fun setHostMic(enabled: Boolean) {
        hostMicEnabled = enabled
        rtcExecutor.execute { hostAudioTrack?.setEnabled(enabled) }
    }

    fun setHostCam(context: Context, enabled: Boolean) {
        hostCamEnabled = enabled
        val ctx = context.applicationContext
        appCtx = ctx
        rtcExecutor.execute {
            if (peerConnection != null) {
                syncHostCameraTrack(ctx)
            }
        }
    }

    fun switchHostCam() {
        hostCamFront = !hostCamFront
        rtcExecutor.execute { hostCamSession?.switchCamera() }
    }

    private fun syncHostCameraTrack(ctx: Context) {
        val sender = camSender ?: return
        if (hostCamEnabled) {
            if (hostCamSession == null) {
                hostCamSession = LiveCameraSession()
            }
            val track = hostCamSession?.videoTrack ?: hostCamSession?.start(ctx, hostCamFront)
            try { sender.setTrack(track, false) } catch (_: Exception) {}
            applyCameraBitrate(sender)
            sendControlToViewer(JSONObject().put("type", "host_cam").put("enabled", track != null))
        } else {
            try { sender.setTrack(null, false) } catch (_: Exception) {}
            hostCamSession?.stop()
            hostCamSession = null
            sendControlToViewer(JSONObject().put("type", "host_cam").put("enabled", false))
        }
    }

    private fun applyCameraBitrate(sender: RtpSender) {
        try {
            val p = sender.parameters
            p.encodings?.forEach { enc ->
                enc.maxBitrateBps = 900_000
                enc.maxFramerate = 24
            }
            sender.parameters = p
        } catch (_: Exception) {}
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
            shortSide <= 720 -> when { fps >= 120 -> 8.0; fps >= 60 -> 5.0; else -> 3.0 }
            shortSide <= 1080 -> when { fps >= 120 -> 15.0; fps >= 60 -> 10.5; else -> 6.0 }
            else -> when { fps >= 120 -> 20.0; fps >= 60 -> 14.0; else -> 8.5 }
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
        curMaxBitrateBps = if (customBitrateKbps > 0) (customBitrateKbps * 1000).coerceIn(1_000_000, 24_000_000)
        else computeSafeBitrateBps(safeShort, safeFps, priority)

        val (w, h) = calcCaptureSize(safeShort)
        try { videoSource?.adaptOutputFormat(w, h, safeFps) } catch (_: Exception) {}
        applyScreenBitrateToSender()
    }

    private fun applyScreenBitrateToSender() {
        val sender = screenSender ?: return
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

    // 1つ目の m=video（画面共有トラック）だけに高ビットレートを適用
    private fun injectFirstVideoBitrateSdp(sdp: String, maxKbps: Int): String {
        val sep = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val lines = sdp.split(sep).toMutableList()
        var videoCount = 0
        var inFirstVideo = false
        var insertIdx = -1
        for (i in lines.indices) {
            val line = lines[i]
            if (line.startsWith("m=video")) {
                videoCount++
                inFirstVideo = (videoCount == 1)
            } else if (line.startsWith("m=")) {
                inFirstVideo = false
            } else if (inFirstVideo && line.startsWith("b=AS:")) {
                lines[i] = "b=AS:$maxKbps"
                return lines.joinToString(sep)
            } else if (inFirstVideo && line.startsWith("c=IN")) {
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
        bitrateKbps: Int = 0,
        wantBgm: Boolean = true
    ) {
        val ctx = context.applicationContext
        appCtx = ctx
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
            viewerWantsBgm = wantBgm
            applyStreamConfigInternal(shortSide, fps, priority, bitrateKbps)

            try {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            } catch (_: Exception) {}

            val factory = WebRtcCore.factory(ctx)
            var createdPc: PeerConnection? = null

            val pc = factory.createPeerConnection(WebRtcCore.createRtcConfig(), object : PeerConnection.Observer {
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) {
                        rtcExecutor.execute { if (peerConnection === createdPc) applyScreenBitrateToSender() }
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
                        when (dc.label()) {
                            "bgm" -> bgmChannel = dc
                            else -> {
                                controlChannel = dc
                                dc.registerObserver(object : DataChannel.Observer {
                                    override fun onBufferedAmountChange(prev: Long) {}
                                    override fun onStateChange() {
                                        if (dc.state() == DataChannel.State.OPEN) {
                                            sendControlToViewer(JSONObject().put("type", "host_remote_allowed").put("enabled", hostAllowRemoteControl))
                                            sendControlToViewer(JSONObject().put("type", "host_cam").put("enabled", hostCamEnabled && hostCamSession?.videoTrack != null))
                                        }
                                    }
                                    override fun onMessage(buffer: DataChannel.Buffer) {
                                        val data = buffer.data
                                        val bytes = ByteArray(data.remaining())
                                        data.get(bytes)
                                        handleControlJson(ctx, String(bytes, Charsets.UTF_8))
                                    }
                                })
                            }
                        }
                    }
                }
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(r: RtpReceiver?, ms: Array<out MediaStream>?) {}
                override fun onTrack(transceiver: RtpTransceiver?) {
                    val tr = transceiver ?: return
                    if (tr.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO) {
                        val vt = tr.receiver?.track() as? VideoTrack ?: return
                        remoteViewerCamTrack = vt
                        onHostUiUpdate?.invoke()
                    }
                }
            }) ?: return@execute

            createdPc = pc
            peerConnection = pc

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
                            val videoTrs = pc.transceivers.filter { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }
                            val audioTrs = pc.transceivers.filter { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO }

                            // 0番目ビデオ：ホスト画面共有（SEND_ONLY）
                            videoTrs.getOrNull(0)?.let { tr ->
                                tr.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
                                tr.sender.setTrack(track, false)
                                screenSender = tr.sender
                            }
                            // 1番目ビデオ：双方向カメラ（SEND_RECV）
                            videoTrs.getOrNull(1)?.let { tr ->
                                tr.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
                                camSender = tr.sender
                                if (hostCamEnabled) syncHostCameraTrack(ctx)
                            }
                            // 0番目オーディオ：双方向通話マイク（SEND_RECV）
                            audioTrs.getOrNull(0)?.let { tr ->
                                tr.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
                                if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                    val src = factory.createAudioSource(MediaConstraints())
                                    val aTrack = factory.createAudioTrack("ld_host_mic", src)
                                    aTrack.setEnabled(hostMicEnabled)
                                    hostAudioSource = src
                                    hostAudioTrack = aTrack
                                    tr.sender.setTrack(aTrack, false)
                                }
                            }
                            applyScreenBitrateToSender()

                            pc.createAnswer(object : SdpObserver {
                                override fun onCreateSuccess(ans: SessionDescription?) {
                                    ans ?: return
                                    rtcExecutor.execute {
                                        if (peerConnection !== createdPc) return@execute
                                        val boostedSdp = injectFirstVideoBitrateSdp(ans.description, curMaxBitrateBps / 1000)
                                        val boostedAns = SessionDescription(ans.type, boostedSdp)
                                        pc.setLocalDescription(simpleSdpObserver {
                                            rtcExecutor.execute {
                                                if (peerConnection !== createdPc) return@execute
                                                applyScreenBitrateToSender()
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

    private fun sendControlToViewer(json: JSONObject) {
        val dc = controlChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        try {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(json.toString().toByteArray(Charsets.UTF_8)), false))
        } catch (_: Exception) {}
    }

    private fun handleControlJson(ctx: Context, raw: String) {
        try {
            val j = JSONObject(raw)
            when (j.optString("type")) {
                "bgm_pref" -> { viewerWantsBgm = j.optBoolean("enabled", true) }
                "viewer_cam" -> {
                    viewerCamActive = j.optBoolean("enabled", false)
                    onHostUiUpdate?.invoke()
                }
                "tap" -> if (hostAllowRemoteControl) LinkerAccessibilityService.instance?.performTap(
                    j.optDouble("x", 0.5).toFloat(), j.optDouble("y", 0.5).toFloat()
                )
                "swipe" -> if (hostAllowRemoteControl) LinkerAccessibilityService.instance?.performSwipe(
                    j.optDouble("x1", 0.5).toFloat(), j.optDouble("y1", 0.5).toFloat(),
                    j.optDouble("x2", 0.5).toFloat(), j.optDouble("y2", 0.5).toFloat(),
                    j.optLong("duration", 220L)
                )
                "nav" -> if (hostAllowRemoteControl) LinkerAccessibilityService.instance?.performNav(j.optString("action"))
                "text" -> if (hostAllowRemoteControl) LinkerAccessibilityService.instance?.inputText(j.optString("text"))
                "wake" -> wakeScreen(ctx)
            }
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    fun wakeScreen(ctx: Context) {
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "LinkerDroid:Wake")
            wl.acquire(4000L)
        } catch (_: Exception) {}
    }

    private fun closePeerOnlyInternal() {
        viewerCandListener?.remove(); viewerCandListener = null
        try { controlChannel?.close() } catch (_: Exception) {}
        try { bgmChannel?.close() } catch (_: Exception) {}
        controlChannel = null; bgmChannel = null
        screenSender = null; camSender = null
        viewerCamActive = false; remoteViewerCamTrack = null
        hostCamSession?.stop(); hostCamSession = null
        try { hostAudioTrack?.dispose() } catch (_: Exception) {}
        try { hostAudioSource?.dispose() } catch (_: Exception) {}
        hostAudioTrack = null; hostAudioSource = null
        val oldPc = peerConnection; peerConnection = null
        try { oldPc?.close() } catch (_: Exception) {}
        onHostUiUpdate?.invoke()
    }

    fun stopCapture() {
        rtcExecutor.execute { stopCaptureInternal() }
    }

    private fun stopCaptureInternal() {
        isCapturing = false
        closePeerOnlyInternal()
        bgmSender?.stop(); bgmSender = null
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
