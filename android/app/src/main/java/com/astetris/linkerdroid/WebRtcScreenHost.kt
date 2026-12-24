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
import com.google.firebase.firestore.DocumentReference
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

    // 現在のアクセス状態
    @Volatile var isSessionActive = false
        private set
    @Volatile var activeViewerName: String = ""
        private set
    @Volatile var activeSessionMode: String = "" // "screen" | "voice_call" | "video_call" | "camera_live"
        private set
    @Volatile var activeViewOnly: Boolean = false
        private set

    @Volatile var hostBgmEnabled = true
    @Volatile var hostAllowRemoteControl = true
    @Volatile var hostMicEnabled = false
    @Volatile var hostCamEnabled = false
    @Volatile var hostCamFront = true
    @Volatile var viewerWantsBgm = true
    @Volatile var viewerCamActive = false
    @Volatile var remoteViewerCamTrack: VideoTrack? = null
    @Volatile var lastCamError: String? = null

    var onHostUiUpdate: (() -> Unit)? = null
    var onAccessStateChanged: ((active: Boolean, viewerName: String, mode: String, viewOnly: Boolean) -> Unit)? = null

    private val rtcExecutor = Executors.newSingleThreadExecutor()
    private val db by lazy { FirebaseFirestore.getInstance() }
    private var appCtx: Context? = null

    private var capturer: LinkerScreenCapturer? = null
    private var surfaceHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var bgmSender: SystemAudioSender? = null

    private var peerConnection: PeerConnection? = null
    private var activeSessionRef: DocumentReference? = null
    private var activeSessionId: String = ""
    private var activeUid: String = ""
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

    fun modeLabelForLog(mode: String, viewOnly: Boolean): String = when (mode) {
        "voice_call" -> "📞 音声通話"
        "video_call" -> "📹 ビデオ通話"
        "camera_live" -> "📷 リアルタイムカメラ"
        else -> if (viewOnly || !hostAllowRemoteControl) "👀 画面閲覧のみ" else "🎮 画面閲覧・遠隔操作"
    }

    fun enforceExternalCallGuard(context: Context): Boolean {
        val ctx = context.applicationContext
        appCtx = ctx
        val ext = CallStateGuard.isExternalCallActive(ctx, ownVoiceActive)
        val changed = (ext != externalCallBlocked)
        externalCallBlocked = ext
        if (ext && (hostMicEnabled || hostCamEnabled || ownVoiceActive || activeSessionMode == "camera_live")) {
            hostMicEnabled = false
            hostCamEnabled = false
            rtcExecutor.execute {
                val hadVoice = ownVoiceActive
                ownVoiceActive = false
                try { camSender?.setTrack(null, false) } catch (_: Throwable) {}
                hostCamSession?.stop(); hostCamSession = null
                try { hostAudioTrack?.setEnabled(false) } catch (_: Throwable) {}
                sendControlToViewer(JSONObject().put("type", "host_cam").put("enabled", false))
                if (activeSessionMode == "voice_call" || activeSessionMode == "video_call" || activeSessionMode == "camera_live") {
                    kickCurrentViewerInternal("外部通話開始のため終了")
                } else if (hadVoice) {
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
            if (screenCap.activeMediaProjection == null) {
                stopCaptureInternal()
                return false
            }
            try { source.adaptOutputFormat(initW, initH, 60) } catch (_: Throwable) {}

            val track = factory.createVideoTrack("ld_screen_v1", source)
            track.setEnabled(true)

            surfaceHelper = helper
            videoSource = source
            capturer = screenCap
            videoTrack = track

            try {
                screenCap.activeMediaProjection?.let { mp ->
                    bgmSender = SystemAudioSender().also { sender ->
                        sender.start(
                            context = ctx,
                            projection = mp,
                            channelProvider = { bgmChannel },
                            shouldSend = { activeSessionMode == "screen" && hostBgmEnabled && viewerWantsBgm }
                        )
                    }
                }
            } catch (_: Throwable) {}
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
                if (enabled && hostAudioTrack == null) {
                    sendControlToViewer(JSONObject().put("type", "renegotiate").put("reason", "host_mic"))
                } else {
                    try { hostAudioTrack?.setEnabled(enabled) } catch (_: Throwable) {}
                    if (!enabled && activeSessionMode == "screen") {
                        sendControlToViewer(JSONObject().put("type", "host_mic_off"))
                    }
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

    fun kickCurrentViewer(reason: String = "ホスト側で終了しました") {
        rtcExecutor.execute { kickCurrentViewerInternal(reason) }
    }

    private fun kickCurrentViewerInternal(reason: String) {
        sendControlToViewer(JSONObject().put("type", "host_kick").put("reason", reason))
        try {
            activeSessionRef?.set(mapOf("status" to "ended_by_host", "reason" to reason), SetOptions.merge())
        } catch (_: Throwable) {}
        closePeerOnlyInternal()
    }

    fun handleViewerLeave(sessionId: String) {
        rtcExecutor.execute {
            if (sessionId.isEmpty() || sessionId == activeSessionId) {
                closePeerOnlyInternal()
            }
        }
    }

    private fun applyCameraBitrate(sender: RtpSender, maxBps: Int = 1_500_000) {
        try {
            val p = sender.parameters
            p.encodings?.forEach { enc -> enc.maxBitrateBps = maxBps; enc.maxFramerate = 24 }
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

    private fun handleRemoteMediaTrack(track: MediaStreamTrack?) {
        when (track) {
            is VideoTrack -> {
                try { track.setEnabled(true) } catch (_: Throwable) {}
                remoteViewerCamTrack = track
                viewerCamActive = true
                onHostUiUpdate?.invoke()
            }
            is AudioTrack -> {
                try { track.setEnabled(true); track.setVolume(1.5) } catch (_: Throwable) {}
            }
        }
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
        wantVoice: Boolean = false,
        sessionMode: String = "screen",
        viewerName: String = "別端末",
        viewOnly: Boolean = false,
        passHash: String? = null,
        camFacing: String = "back"
    ) {
        val ctx = context.applicationContext
        appCtx = ctx
        rtcExecutor.execute {
            val sessionRef = db.collection("users").document(uid)
                .collection("devices").document(deviceId)
                .collection("webrtc").document(sessionId)
            try {
                // ホスト側パスワード検証
                if (!AccessSecurityManager.verifyAccessHash(ctx, passHash)) {
                    AccessSecurityManager.logAccess(ctx, uid, viewerName, "🔒 パスワード不一致 (${modeLabelForLog(sessionMode, viewOnly)})", "auth_failed", authType = "access", authSuccess = false)
                    sessionRef.set(mapOf("status" to "auth_failed", "error" to "アクセスパスワードが違います"), SetOptions.merge())
                    return@execute
                }
                handleViewerJoinInternal(
                    ctx, uid, sessionRef, sessionId, shortSide, fps, priority,
                    bitrateKbps, wantBgm, wantVoice, sessionMode, viewerName, viewOnly, camFacing
                )
            } catch (t: Throwable) {
                sessionRef.set(mapOf("status" to "error", "error" to (t.message ?: t.javaClass.simpleName)), SetOptions.merge())
            }
        }
    }

    private fun handleViewerJoinInternal(
        ctx: Context,
        uid: String,
        sessionRef: DocumentReference,
        sessionId: String,
        shortSide: Int,
        fps: Int,
        priority: String,
        bitrateKbps: Int,
        wantBgm: Boolean,
        wantVoice: Boolean,
        sessionMode: String,
        viewerName: String,
        viewOnly: Boolean,
        camFacing: String
    ) {
        val isCallOnly = (sessionMode == "voice_call" || sessionMode == "video_call")
        val isCameraLive = (sessionMode == "camera_live")
        val isScreenMode = !isCallOnly && !isCameraLive

        val track = videoTrack
        if (isScreenMode && (!isCapturing || track == null)) {
            val capErr = capturer?.lastStartError
            val map = mutableMapOf<String, Any>("status" to "screen_share_off")
            if (capErr != null) map["error"] = capErr
            sessionRef.set(map, SetOptions.merge())
            return
        }

        val prevVoice = ownVoiceActive
        if (prevVoice) CallStateGuard.markOwnVoiceEnded()
        closePeerOnlyInternal(notifyEnd = false)

        val extCall = CallStateGuard.isExternalCallActive(ctx, false)
        externalCallBlocked = extCall
        if (extCall) {
            hostMicEnabled = false
            hostCamEnabled = false
            if (isCallOnly || isCameraLive) {
                sessionRef.set(mapOf("status" to "error", "error" to "相手スマホは別のアプリで通話中です"), SetOptions.merge())
                return
            }
        }

        if (isCameraLive) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                sessionRef.set(mapOf("status" to "error", "error" to "相手スマホでカメラ権限が許可されていません"), SetOptions.merge())
                return
            }
            hostCamFront = (camFacing == "front")
            hostCamEnabled = true
        } else if (isCallOnly) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                sessionRef.set(mapOf("status" to "error", "error" to "相手スマホでマイク権限が許可されていません"), SetOptions.merge())
                return
            }
            hostMicEnabled = true
            if (sessionMode == "video_call" && ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                hostCamEnabled = true
            }
        }

        WebRtcCore.ensureInit(ctx)
        activeUid = uid
        activeSessionRef = sessionRef
        activeSessionId = sessionId
        activeViewerName = viewerName
        activeSessionMode = sessionMode
        activeViewOnly = viewOnly
        isSessionActive = true
        viewerWantsBgm = wantBgm

        AccessSecurityManager.logAccess(ctx, uid, viewerName, modeLabelForLog(sessionMode, viewOnly), "start")
        onAccessStateChanged?.invoke(true, viewerName, sessionMode, viewOnly)

        if (isScreenMode) {
            applyStreamConfigInternal(shortSide, fps, priority, bitrateKbps)
        }

        val factory = WebRtcCore.factory(ctx)
        var createdPc: PeerConnection? = null

        val pc = factory.createPeerConnection(WebRtcCore.createRtcConfig(), object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) {
                    rtcExecutor.execute { if (peerConnection === createdPc && isScreenMode) applyScreenBitrateToSender() }
                } else if (s == PeerConnection.IceConnectionState.FAILED ||
                    s == PeerConnection.IceConnectionState.CLOSED ||
                    s == PeerConnection.IceConnectionState.DISCONNECTED
                ) {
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
            override fun onAddStream(s: MediaStream?) {
                s?.videoTracks?.firstOrNull()?.let { handleRemoteMediaTrack(it) }
                s?.audioTracks?.firstOrNull()?.let { handleRemoteMediaTrack(it) }
            }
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
                                            sendControlToViewer(JSONObject().put("type", "host_cam").put("enabled", hostCamEnabled && hostCamSession?.videoTrack != null))
                                            if (isScreenMode) {
                                                if (!externalCallBlocked && hostCamEnabled && camSender == null) {
                                                    sendControlToViewer(JSONObject().put("type", "renegotiate").put("reason", "host_cam"))
                                                }
                                                if (!externalCallBlocked && hostMicEnabled && hostAudioTrack == null) {
                                                    sendControlToViewer(JSONObject().put("type", "renegotiate").put("reason", "host_mic"))
                                                }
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
            override fun onAddTrack(r: RtpReceiver?, ms: Array<out MediaStream>?) {
                handleRemoteMediaTrack(r?.track())
            }
            override fun onTrack(transceiver: RtpTransceiver?) {
                handleRemoteMediaTrack(transceiver?.receiver?.track())
            }
        }) ?: run {
            closePeerOnlyInternal()
            sessionRef.set(mapOf("status" to "error", "error" to "Host PeerConnection作成失敗"), SetOptions.merge())
            return
        }

        createdPc = pc
        peerConnection = pc

        if (isScreenMode && track != null) {
            screenSender = pc.addTrack(track, listOf("ld_stream"))
            applyScreenBitrateToSender()
        }

        sessionRef.get().addOnSuccessListener { snap ->
            @Suppress("UNCHECKED_CAST")
            val offerSdp = (snap.get("offer") as? Map<String, Any>)?.get("sdp") as? String ?: run {
                sessionRef.set(mapOf("status" to "error", "error" to "Offer SDPが見つかりません"), SetOptions.merge())
                return@addOnSuccessListener
            }

            rtcExecutor.execute {
                try {
                    if (peerConnection !== createdPc) return@execute
                    val offerVideoCount = Regex("^m=video", RegexOption.MULTILINE).findAll(offerSdp).count()
                    val offerHasAudio = Regex("^m=audio", RegexOption.MULTILINE).containsMatchIn(offerSdp)

                    val needCamSlot = if (isCallOnly || isCameraLive) (offerVideoCount >= 1) else (offerVideoCount >= 2)
                    if (!extCall && hostCamEnabled && needCamSlot) {
                        val camSess = LiveCameraSession()
                        val camTrack = camSess.start(ctx, hostCamFront)
                        if (camTrack != null) {
                            hostCamSession = camSess
                            lastCamError = null
                            val streamTag = if (isCameraLive) "ld_livecam" else "ld_hcam"
                            camSender = pc.addTrack(camTrack, listOf(streamTag))
                            camSender?.let { applyCameraBitrate(it, if (isCameraLive || isCallOnly) 2_200_000 else 900_000) }
                        } else {
                            lastCamError = camSess.lastError
                            hostCamEnabled = false
                            if (isCameraLive) {
                                sessionRef.set(mapOf("status" to "error", "error" to "カメラ起動失敗: ${camSess.lastError ?: "不明"}"), SetOptions.merge())
                                closePeerOnlyInternal()
                                return@execute
                            }
                        }
                    }

                    val voiceSessionActive = !isCameraLive && offerHasAudio && !extCall && (isCallOnly || wantVoice || hostMicEnabled)
                    ownVoiceActive = voiceSessionActive
                    CallStateGuard.applySpeakerIfVoiceCall(ctx, voiceSessionActive, extCall)

                    if (voiceSessionActive && hostMicEnabled &&
                        ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    ) {
                        val src = factory.createAudioSource(MediaConstraints())
                        val aTrack = factory.createAudioTrack("ld_host_mic", src)
                        aTrack.setEnabled(true)
                        hostAudioSource = src
                        hostAudioTrack = aTrack
                        pc.addTrack(aTrack, listOf("ld_haudio"))
                    }
                    onHostUiUpdate?.invoke()

                    pc.setRemoteDescription(
                        sdpObserver(
                            onSetOk = {
                                rtcExecutor.execute {
                                    if (peerConnection !== createdPc) return@execute
                                    pc.createAnswer(
                                        sdpObserver(
                                            onCreateOk = { ans ->
                                                rtcExecutor.execute {
                                                    if (peerConnection !== createdPc) return@execute
                                                    val finalSdp = if (isScreenMode) injectFirstVideoBitrateSdp(ans.description, curMaxBitrateBps / 1000) else ans.description
                                                    val boostedAns = SessionDescription(ans.type, finalSdp)
                                                    pc.setLocalDescription(
                                                        sdpObserver(
                                                            onSetOk = {
                                                                rtcExecutor.execute {
                                                                    if (peerConnection !== createdPc) return@execute
                                                                    if (isScreenMode) applyScreenBitrateToSender()
                                                                    sessionRef.set(
                                                                        mapOf(
                                                                            "answer" to mapOf("type" to boostedAns.type.canonicalForm(), "sdp" to boostedAns.description),
                                                                            "status" to "answered",
                                                                            "hostFrames" to (capturer?.capturedFrameCount ?: 0L),
                                                                            "updatedAt" to FieldValue.serverTimestamp()
                                                                        ),
                                                                        SetOptions.merge()
                                                                    )
                                                                }
                                                            },
                                                            onFail = { err -> sessionRef.set(mapOf("status" to "error", "error" to "Host setLocal失敗: $err"), SetOptions.merge()) }
                                                        ),
                                                        boostedAns
                                                    )
                                                }
                                            },
                                            onFail = { err -> sessionRef.set(mapOf("status" to "error", "error" to "Host createAnswer失敗: $err"), SetOptions.merge()) }
                                        ),
                                        MediaConstraints()
                                    )
                                }
                            },
                            onFail = { err -> sessionRef.set(mapOf("status" to "error", "error" to "Host setRemote失敗: $err"), SetOptions.merge()) }
                        ),
                        SessionDescription(SessionDescription.Type.OFFER, offerSdp)
                    )
                } catch (t: Throwable) {
                    sessionRef.set(mapOf("status" to "error", "error" to "Host接続例外: ${t.message}"), SetOptions.merge())
                }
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
                "bye" -> rtcExecutor.execute { closePeerOnlyInternal() }
                "cam_flip" -> {
                    hostCamFront = !hostCamFront
                    rtcExecutor.execute { hostCamSession?.switchCamera() }
                }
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
                "vol_adjust" -> RemoteVolumeHelper.adjustVolume(ctx, j.optString("stream", "media"), j.optString("dir", "up"))
                "set_volume" -> RemoteVolumeHelper.setVolume(ctx, j.optString("stream", "media"), j.optInt("level", 5))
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

    private fun closePeerOnlyInternal(notifyEnd: Boolean = true) {
        val wasActive = isSessionActive
        val prevViewer = activeViewerName
        val prevMode = activeSessionMode
        val prevViewOnly = activeViewOnly
        val prevUid = activeUid

        viewerCandListener?.remove(); viewerCandListener = null
        val oldCtrl = controlChannel; controlChannel = null
        val oldBgm = bgmChannel; bgmChannel = null
        try { oldCtrl?.close() } catch (_: Throwable) {}
        try { oldBgm?.close() } catch (_: Throwable) {}
        activeSessionRef = null
        activeSessionId = ""
        screenSender = null; camSender = null
        viewerCamActive = false; remoteViewerCamTrack = null

        val wasVoice = ownVoiceActive
        ownVoiceActive = false
        if (wasVoice) CallStateGuard.markOwnVoiceEnded()

        if (prevMode == "voice_call" || prevMode == "video_call" || prevMode == "camera_live") {
            hostMicEnabled = false
            hostCamEnabled = false
        }

        isSessionActive = false
        activeViewerName = ""
        activeSessionMode = ""
        activeViewOnly = false

        hostCamSession?.stop(); hostCamSession = null
        try { hostAudioTrack?.dispose() } catch (_: Throwable) {}
        try { hostAudioSource?.dispose() } catch (_: Throwable) {}
        hostAudioTrack = null; hostAudioSource = null
        val oldPc = peerConnection; peerConnection = null
        try { oldPc?.close() } catch (_: Throwable) {}
        appCtx?.let { CallStateGuard.applySpeakerIfVoiceCall(it, false, CallStateGuard.isExternalCallActive(it, false)) }

        if (notifyEnd && wasActive) {
            appCtx?.let { ctx ->
                if (prevUid.isNotEmpty()) {
                    AccessSecurityManager.logAccess(ctx, prevUid, prevViewer, "${modeLabelForLog(prevMode, prevViewOnly)} (終了)", "end")
                }
            }
            onAccessStateChanged?.invoke(false, prevViewer, prevMode, false)
        }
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

    private fun sdpObserver(
        onCreateOk: (SessionDescription) -> Unit = {},
        onSetOk: () -> Unit = {},
        onFail: (String) -> Unit = {}
    ) = object : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) { if (p0 != null) onCreateOk(p0) }
        override fun onSetSuccess() { onSetOk() }
        override fun onCreateFailure(p0: String?) { onFail(p0 ?: "create failed") }
        override fun onSetFailure(p0: String?) { onFail(p0 ?: "set failed") }
    }
}
