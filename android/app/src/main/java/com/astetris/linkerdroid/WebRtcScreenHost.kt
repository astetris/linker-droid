package com.astetris.linkerdroid

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
    @Volatile var ownVoiceActive = false
        private set
    @Volatile var externalCallBlocked = false
        private set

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

    fun enforceExternalCallGuard(context: Context): Boolean {
        val ctx = context.applicationContext
        appCtx = ctx
        val ext = CallStateGuard.isExternalCallActive(ctx, ownVoiceActive)
        val changed = (ext != externalCallBlocked)
        externalCallBlocked = ext
        if (ext && (hostMicEnabled || hostCamEnabled || ownVoiceActive)) {
            hostMicEnabled = false
            hostCamEnabled = false
            rtcExecutor.execute {
                val hadVoice = ownVoiceActive
                ownVoiceActive = false
                try { camSender?.setTrack(null, false) } catch (_: Throwable) {}
                hostCamSession?.stop(); hostCamSession = null
                try { hostAudioTrack?.setEnabled(false) } catch (_: Throwable) {}
                sendControlToViewer(JSONObject().put("type", "host_cam").put("enabled", false))
                if (hadVoice) {
                    sendControlToViewer(JSONObject().put("type", "renegotiate").put("reason", "host_voice_off"))
                }
                onHostUiUpdate?.invoke()
            }
        } else if (changed) {
            onHostUiUpdate?.invoke()
        }
        return ext
    }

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
            try { source.adaptOutputFormat(initW, initH, 60) } catch (_: Throwable) {}

            val track = factory.createVideoTrack("ld_screen_v1", source)
            track.setEnabled(true)

            surfaceHelper = helper
            videoSource = source
            capturer = screenCap
            videoTrack = track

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
        } catch (_: Throwable) {
            stopCaptureInternal()
            false
        }
    }

    fun setHostBgm(enabled: Boolean) { hostBgmEnabled = enabled }

    fun setHostAllowRemote(enabled: Boolean) {
        hostAllowRemoteControl = enabled
        sendControlToViewer(JSONObject().put("type", "host_remote_allowed").put("enabled", enabled))
    }

    fun setHostMic(context: Context, enabled: Boolean): Boolean {
        val ctx = context.applicationContext
        appCtx = ctx
        if (enabled && enforceExternalCallGuard(ctx)) {
            hostMicEnabled = false
            return false
        }
        hostMicEnabled = enabled
        rtcExecutor.execute {
            if (peerConnection != null) {
                if (enabled && !ownVoiceActive) {
                    sendControlToViewer(JSONObject().put("type", "renegotiate").put("reason", "host_mic"))
                } else {
                    try { hostAudioTrack?.setEnabled(enabled) } catch (_: Throwable) {}
                    if (!enabled) sendControlToViewer(JSONObject().put("type", "host_mic_off"))
                }
            }
        }
        return true
    }

    fun setHostCam(context: Context, enabled: Boolean): Boolean {
        val ctx = context.applicationContext
        appCtx = ctx
        if (enabled && enforceExternalCallGuard(ctx)) {
            hostCamEnabled = false
            return false
        }
        hostCamEnabled = enabled
        rtcExecutor.execute {
            if (peerConnection != null) {
                if (enabled) {
                    sendControlToViewer(JSONObject().put("type", "renegotiate").put("reason", "host_cam"))
                } else {
                    try { camSender?.setTrack(null, false) } catch (_: Throwable) {}
                    hostCamSession?.stop(); hostCamSession = null
                    sendControlToViewer(JSONObject().put("type", "host_cam").put("enabled", false))
                }
            } else if (!enabled) {
                hostCamSession?.stop(); hostCamSession = null
            }
        }
        return true
    }

    fun switchHostCam() {
        hostCamFront = !hostCamFront
        rtcExecutor.execute { hostCamSession?.switchCamera() }
    }

    private fun applyCameraBitrate(sender: RtpSender) {
        try {
            val p = sender.parameters
            p.encodings?.forEach { enc -> enc.maxBitrateBps = 900_000; enc.maxFramerate = 24 }
            sender.parameters = p
        } catch (_: Throwable) {}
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
        try { videoSource?.adaptOutputFormat(w, h, safeFps) } catch (_: Throwable) {}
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
        } catch (_: Throwable) {}
    }

    private fun injectFirstVideoBitrateSdp(sdp: String, maxKbps: Int): String {
        val sep = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val lines = sdp.split(sep).toMutableList()
        var videoCount = 0
        var inFirstVideo = false
        var insertIdx = -1
        for (i in lines.indices) {
            val line = lines[i]
            if (line.startsWith("m=video")) { videoCount++; inFirstVideo = (videoCount == 1) }
            else if (line.startsWith("m=")) { inFirstVideo = false }
            else if (inFirstVideo && line.startsWith("b=AS:")) { lines[i] = "b=AS:$maxKbps"; return lines.joinToString(sep) }
            else if (inFirstVideo && line.startsWith("c=IN")) { insertIdx = i + 1 }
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
        wantBgm: Boolean = true,
        wantVoice: Boolean = false
    ) {
        val ctx = context.applicationContext
        appCtx = ctx
        rtcExecutor.execute {
            try {
                handleViewerJoinInternal(ctx, uid, deviceId, sessionId, shortSide, fps, priority, bitrateKbps, wantBgm, wantVoice)
            } catch (_: Throwable) {}
        }
    }

    private fun handleViewerJoinInternal(
        ctx: Context,
        uid: String,
        deviceId: String,
        sessionId: String,
        shortSide: Int,
        fps: Int,
        priority: String,
        bitrateKbps: Int,
        wantBgm: Boolean,
        wantVoice: Boolean
    ) {
        val sessionRef = db.collection("users").document(uid)
            .collection("devices").document(deviceId)
            .collection("webrtc").document(sessionId)

        val track = videoTrack
        if (!isCapturing || track == null) {
            sessionRef.set(mapOf("status" to "screen_share_off"), SetOptions.merge())
            return
        }

        closePeerOnlyInternal()
        viewerWantsBgm = wantBgm
        applyStreamConfigInternal(shortSide, fps, priority, bitrateKbps)

        val extCall = CallStateGuard.isExternalCallActive(ctx, false)
        externalCallBlocked = extCall
        if (extCall) {
            hostMicEnabled = false
            hostCamEnabled = false
        }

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
                                    try {
                                        if (dc.state() == DataChannel.State.OPEN) {
                                            sendControlToViewer(JSONObject().put("type", "host_remote_allowed").put("enabled", hostAllowRemoteControl))
                                            if (!externalCallBlocked && hostCamEnabled && camSender == null) {
                                                sendControlToViewer(JSONObject().put("type", "renegotiate").put("reason", "host_cam"))
                                            } else {
                                                sendControlToViewer(JSONObject().put("type", "host_cam").put("enabled", hostCamEnabled && hostCamSession?.videoTrack != null))
                                            }
                                            if (!externalCallBlocked && hostMicEnabled && !ownVoiceActive) {
                                                sendControlToViewer(JSONObject().put("type", "renegotiate").put("reason", "host_mic"))
                                            }
                                        }
                                    } catch (_: Throwable) {}
                                }
                                override fun onMessage(buffer: DataChannel.Buffer) {
                                    try {
                                        val bytes = ByteArray(buffer.data.remaining())
                                        buffer.data.get(bytes)
                                        handleControlJson(ctx, String(bytes, Charsets.UTF_8))
                                    } catch (_: Throwable) {}
                                }
                            })
                        }
                    }
                }
            }
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver?, ms: Array<out MediaStream>?) {}
            override fun onTrack(transceiver: RtpTransceiver?) {
                try {
                    val tr = transceiver ?: return
                    if (tr.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO) {
                        val vt = tr.receiver?.track() as? VideoTrack ?: return
                        remoteViewerCamTrack = vt
                        onHostUiUpdate?.invoke()
                    }
                } catch (_: Throwable) {}
            }
        }) ?: return

        createdPc = pc
        peerConnection = pc

        sessionRef.get().addOnSuccessListener { snap ->
            @Suppress("UNCHECKED_CAST")
            val offerSdp = (snap.get("offer") as? Map<String, Any>)?.get("sdp") as? String ?: return@addOnSuccessListener

            rtcExecutor.execute {
                try {
                    if (peerConnection !== createdPc) return@execute
                    pc.setRemoteDescription(simpleSdpObserver {
                        rtcExecutor.execute {
                            try {
                                if (peerConnection !== createdPc) return@execute
                                val videoTrs = pc.transceivers.filter { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }
                                val audioTrs = pc.transceivers.filter { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO }

                                // 0番目ビデオ：ホスト画面共有（常に存在）
                                videoTrs.getOrNull(0)?.also { tr ->
                                    tr.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
                                    tr.sender.setTrack(track, false)
                                    screenSender = tr.sender
                                }

                                // 1番目ビデオ：カメラ回線（カメラON時のみOfferに含まれる）
                                videoTrs.getOrNull(1)?.also { tr ->
                                    camSender = tr.sender
                                    if (!extCall && hostCamEnabled) {
                                        val camSess = LiveCameraSession()
                                        val camTrack = camSess.start(ctx, hostCamFront)
                                        if (camTrack != null) {
                                            hostCamSession = camSess
                                            tr.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
                                            tr.sender.setTrack(camTrack, false)
                                            applyCameraBitrate(tr.sender)
                                        } else {
                                            hostCamEnabled = false
                                            tr.setDirection(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
                                        }
                                    } else {
                                        tr.setDirection(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
                                    }
                                }

                                // 0番目オーディオ：通話回線（通話ON時のみOfferに含まれる）
                                val hasAudioTr = audioTrs.isNotEmpty()
                                val enableVoice = hasAudioTr && !extCall && (wantVoice || hostMicEnabled)
                                ownVoiceActive = enableVoice
                                CallStateGuard.applySpeakerIfVoiceCall(ctx, enableVoice, extCall)

                                audioTrs.getOrNull(0)?.also { tr ->
                                    if (enableVoice) {
                                        tr.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
                                        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                            val src = factory.createAudioSource(MediaConstraints())
                                            val aTrack = factory.createAudioTrack("ld_host_mic", src)
                                            aTrack.setEnabled(hostMicEnabled)
                                            hostAudioSource = src
                                            hostAudioTrack = aTrack
                                            tr.sender.setTrack(aTrack, false)
                                        }
                                    } else {
                                        tr.setDirection(RtpTransceiver.RtpTransceiverDirection.INACTIVE)
                                    }
                                }

                                applyScreenBitrateToSender()
                                onHostUiUpdate?.invoke()

                                pc.createAnswer(object : SdpObserver {
                                    override fun onCreateSuccess(ans: SessionDescription?) {
                                        ans ?: return
                                        rtcExecutor.execute {
                                            try {
                                                if (peerConnection !== createdPc) return@execute
                                                val boostedAns = SessionDescription(ans.type, injectFirstVideoBitrateSdp(ans.description, curMaxBitrateBps / 1000))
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
                                            } catch (_: Throwable) {}
                                        }
                                    }
                                    override fun onSetSuccess() {}
                                    override fun onCreateFailure(e: String?) {}
                                    override fun onSetFailure(e: String?) {}
                                }, MediaConstraints())
                            } catch (_: Throwable) {}
                        }
                    }, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
                } catch (_: Throwable) {}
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
                    try {
                        if (peerConnection !== createdPc) return@execute
                        added.forEach { pc.addIceCandidate(it) }
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun sendControlToViewer(json: JSONObject) {
        try {
            val dc = controlChannel ?: return
            if (dc.state() != DataChannel.State.OPEN) return
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(json.toString().toByteArray(Charsets.UTF_8)), false))
        } catch (_: Throwable) {}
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
                "tap" -> {
                    if (hostAllowRemoteControl) {
                        LinkerAccessibilityService.instance?.performTap(j.optDouble("x", 0.5).toFloat(), j.optDouble("y", 0.5).toFloat())
                    }
                }
                "swipe" -> {
                    if (hostAllowRemoteControl) {
                        LinkerAccessibilityService.instance?.performSwipe(
                            j.optDouble("x1", 0.5).toFloat(), j.optDouble("y1", 0.5).toFloat(),
                            j.optDouble("x2", 0.5).toFloat(), j.optDouble("y2", 0.5).toFloat(),
                            j.optLong("duration", 220L)
                        )
                    }
                }
                "nav" -> {
                    if (hostAllowRemoteControl) {
                        LinkerAccessibilityService.instance?.performNav(j.optString("action"))
                    }
                }
                "text" -> {
                    if (hostAllowRemoteControl) {
                        LinkerAccessibilityService.instance?.inputText(j.optString("text"))
                    }
                }
                "wake" -> wakeScreen(ctx)
            }
        } catch (_: Throwable) {}
    }

    @Suppress("DEPRECATION")
    fun wakeScreen(ctx: Context) {
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "LinkerDroid:Wake").acquire(4000L)
        } catch (_: Throwable) {}
    }

    private fun closePeerOnlyInternal() {
        viewerCandListener?.remove(); viewerCandListener = null
        val oldCtrl = controlChannel; controlChannel = null
        val oldBgm = bgmChannel; bgmChannel = null
        try { oldCtrl?.close() } catch (_: Throwable) {}
        try { oldBgm?.close() } catch (_: Throwable) {}
        screenSender = null; camSender = null
        viewerCamActive = false; remoteViewerCamTrack = null
        ownVoiceActive = false
        hostCamSession?.stop(); hostCamSession = null
        try { hostAudioTrack?.dispose() } catch (_: Throwable) {}
        try { hostAudioSource?.dispose() } catch (_: Throwable) {}
        hostAudioTrack = null; hostAudioSource = null
        val oldPc = peerConnection; peerConnection = null
        try { oldPc?.close() } catch (_: Throwable) {}
        appCtx?.let { CallStateGuard.applySpeakerIfVoiceCall(it, false, CallStateGuard.isExternalCallActive(it, false)) }
        onHostUiUpdate?.invoke()
    }

    fun stopCapture() {
        rtcExecutor.execute { stopCaptureInternal() }
    }

    private fun stopCaptureInternal() {
        isCapturing = false
        closePeerOnlyInternal()
        bgmSender?.stop(); bgmSender = null
        try { capturer?.stopCapture() } catch (_: Throwable) {}
        try { capturer?.dispose() } catch (_: Throwable) {}
        try { videoTrack?.dispose() } catch (_: Throwable) {}
        try { videoSource?.dispose() } catch (_: Throwable) {}
        try { surfaceHelper?.dispose() } catch (_: Throwable) {}
        capturer = null; videoTrack = null; videoSource = null; surfaceHelper = null
    }

    private fun simpleSdpObserver(onSuccess: () -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() { onSuccess() }
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }
}
