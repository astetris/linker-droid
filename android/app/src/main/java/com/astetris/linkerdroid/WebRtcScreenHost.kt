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

    data class ActiveViewerInfo(
        val sessionId: String,
        val viewerName: String,
        val sessionMode: String,
        val viewOnly: Boolean,
        val canControl: Boolean,
        val isGuest: Boolean
    )

    private const val HOST_PREFS = "linkerdroid_host_prefs"
    const val MAX_SCREEN_VIEWERS = 4

    @Volatile private var prefsLoaded = false

    @Volatile var isCapturing = false
        private set
    @Volatile var privacyMode = false
        private set
    @Volatile var ownVoiceActive = false
        private set
    @Volatile var externalCallBlocked = false
        private set

    @Volatile var isSessionActive = false
        private set
    @Volatile var activeViewerCount = 0
        private set
    @Volatile var activeViewerName: String = ""
        private set
    @Volatile var activeSessionMode: String = ""
        private set
    @Volatile var activeViewOnly: Boolean = false
        private set

    @Volatile var hostBgmEnabled = true
    @Volatile var hostAllowRemoteControl = true
    @Volatile var hostMicEnabled = false
    @Volatile var hostCamEnabled = false
    @Volatile var hostCamFront = true

    @Volatile var viewerCamActive = false
    @Volatile var remoteViewerCamTrack: VideoTrack? = null
    @Volatile var lastCamError: String? = null
    @Volatile var activeViewersSnapshot: List<ActiveViewerInfo> = emptyList()
        private set

    var onHostUiUpdate: (() -> Unit)? = null
    var onAccessStateChanged: ((active: Boolean, viewerName: String, mode: String, viewOnly: Boolean) -> Unit)? = null
    var onViewerDisconnected: ((viewerName: String, mode: String, byHost: Boolean, remainingCount: Int) -> Unit)? = null

    private class ViewerPeer(
        val sessionId: String,
        val uid: String,
        val viewerName: String,
        val sessionMode: String,
        val viewOnly: Boolean,
        val isGuest: Boolean,
        val inviteCode: String = "",
        val sessionRef: DocumentReference,
        var pc: PeerConnection? = null,
        var screenSender: RtpSender? = null,
        var camSender: RtpSender? = null,
        var audioSender: RtpSender? = null,
        var controlChannel: DataChannel? = null,
        var bgmChannel: DataChannel? = null,
        var viewerCandListener: ListenerRegistration? = null,
        @Volatile var wantsBgm: Boolean = true,
        @Volatile var canControl: Boolean = true,
        @Volatile var hasVoice: Boolean = false,
        @Volatile var hasCam: Boolean = false,
        @Volatile var remoteCamTrack: VideoTrack? = null
    )

    private val rtcExecutor = Executors.newSingleThreadExecutor()
    private val db by lazy { FirebaseFirestore.getInstance() }
    private var appCtx: Context? = null

    private val peers: LinkedHashMap<String, ViewerPeer> = LinkedHashMap()
    @Volatile private var activeBgmChannels: List<DataChannel> = emptyList()

    private var capturer: LinkerScreenCapturer? = null
    private var surfaceHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var bgmSender: SystemAudioSender? = null

    private var hostAudioSource: AudioSource? = null
    private var hostAudioTrack: AudioTrack? = null
    private var hostCamSession: LiveCameraSession? = null

    private var rawW = 1080
    private var rawH = 2400
    private var requestedShortSide = 720
    private var requestedFps = 60
    private var requestedPriority = "smooth"
    private var requestedBitrateKbps = 0
    private var appliedFps = 60
    private var curMaxBitrateBps = 5_000_000
    private var curDegradation = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE

    @Synchronized
    fun loadPrefs(context: Context) {
        val ctx = context.applicationContext
        appCtx = ctx
        if (prefsLoaded) return
        val sp = ctx.getSharedPreferences(HOST_PREFS, Context.MODE_PRIVATE)
        hostBgmEnabled = sp.getBoolean("hostBgmEnabled", true)
        hostAllowRemoteControl = sp.getBoolean("hostAllowRemoteControl", true)
        hostMicEnabled = sp.getBoolean("hostMicEnabled", false)
        hostCamEnabled = sp.getBoolean("hostCamEnabled", false)
        hostCamFront = sp.getBoolean("hostCamFront", true)
        prefsLoaded = true
    }

    private fun savePrefs(context: Context? = null) {
        val c = (context ?: appCtx)?.applicationContext ?: return
        c.getSharedPreferences(HOST_PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("hostBgmEnabled", hostBgmEnabled)
            .putBoolean("hostAllowRemoteControl", hostAllowRemoteControl)
            .putBoolean("hostMicEnabled", hostMicEnabled)
            .putBoolean("hostCamEnabled", hostCamEnabled)
            .putBoolean("hostCamFront", hostCamFront)
            .apply()
    }

    fun getActiveViewersForFirestore(): List> {
        val snapshot: List<ActiveViewerInfo> = activeViewersSnapshot
        val items: ArrayList> = ArrayList(snapshot.size)
        for (viewer in snapshot) {
            val entry: LinkedHashMap<String, Any> = LinkedHashMap()
            entry["sessionId"] = viewer.sessionId
            entry["viewerName"] = viewer.viewerName
            entry["sessionMode"] = viewer.sessionMode
            entry["viewOnly"] = viewer.viewOnly
            entry["canControl"] = (hostAllowRemoteControl && viewer.canControl && !viewer.viewOnly)
            entry["isGuest"] = viewer.isGuest
            items.add(entry)
        }
        return items
    }

    fun modeLabelForLog(mode: String, viewOnly: Boolean): String = when (mode) {
        "voice_call" -> "📞 音声通話"
        "video_call" -> "📹 ビデオ通話"
        "camera_live" -> "📷 リアルタイムカメラ"
        else -> if (viewOnly || !hostAllowRemoteControl) "👀 画面閲覧のみ" else "🎮 画面閲覧・遠隔操作"
    }

    private fun refreshBgmChannelsSnapshot() {
        val list: MutableList<DataChannel> = mutableListOf()
        for (p in peers.values) {
            val dc = p.bgmChannel
            if (p.sessionMode == "screen" && p.wantsBgm && dc != null) {
                list.add(dc)
            }
        }
        activeBgmChannels = list
    }

    private fun refreshActiveSummary(notifyAlert: Boolean = false) {
        val count = peers.size
        activeViewerCount = count
        isSessionActive = count > 0

        val snapList: MutableList<ActiveViewerInfo> = mutableListOf()
        val distinctNames: LinkedHashSet<String> = linkedSetOf()
        var lastMode = ""
        var allViewOnly = true
        var lastCamTrack: VideoTrack? = null

        for (p in peers.values) {
            snapList.add(ActiveViewerInfo(p.sessionId, p.viewerName, p.sessionMode, p.viewOnly, p.canControl, p.isGuest))
            distinctNames.add(p.viewerName)
            lastMode = p.sessionMode
            if (!p.viewOnly && p.canControl) {
                allViewOnly = false
            }
            if (p.remoteCamTrack != null) {
                lastCamTrack = p.remoteCamTrack
            }
        }
        activeViewersSnapshot = snapList

        if (count == 0) {
            activeViewerName = ""
            activeSessionMode = ""
            activeViewOnly = false
            viewerCamActive = false
            remoteViewerCamTrack = null
        } else {
            val names = distinctNames.joinToString(" / ")
            activeViewerName = if (count >= 2) "$names (${count}人)" else names
            activeSessionMode = lastMode
            activeViewOnly = allViewOnly
            remoteViewerCamTrack = lastCamTrack
            viewerCamActive = (lastCamTrack != null)
        }
        refreshBgmChannelsSnapshot()
        if (count > 0 && notifyAlert) {
            onAccessStateChanged?.invoke(true, activeViewerName, activeSessionMode, activeViewOnly)
        }
        onHostUiUpdate?.invoke()
    }

    private fun cleanupUnusedHostMedia(ctx: Context) {
        var needCam = false
        var needVoice = false
        for (p in peers.values) {
            if (p.hasCam) needCam = true
            if (p.hasVoice) needVoice = true
        }
        if (!needCam && hostCamSession != null) {
            hostCamSession?.stop()
            hostCamSession = null
        }
        val wasVoice = ownVoiceActive
        ownVoiceActive = needVoice
        if (!needVoice) {
            if (wasVoice) CallStateGuard.markOwnVoiceEnded()
            try { hostAudioTrack?.dispose() } catch (_: Throwable) {}
            try { hostAudioSource?.dispose() } catch (_: Throwable) {}
            hostAudioTrack = null
            hostAudioSource = null
            CallStateGuard.applySpeakerIfVoiceCall(ctx, false, CallStateGuard.isExternalCallActive(ctx, false))
        }
    }

    fun enforceExternalCallGuard(context: Context): Boolean {
        loadPrefs(context)
        val ctx = context.applicationContext
        val ext = CallStateGuard.isExternalCallActive(ctx, ownVoiceActive)
        val changed = (ext != externalCallBlocked)
        externalCallBlocked = ext

        var hasNonScreen = false
        for (p in peers.values) {
            if (p.sessionMode != "screen") {
                hasNonScreen = true
                break
            }
        }

        if (ext && (ownVoiceActive || hostCamSession != null || hostAudioTrack != null || hasNonScreen)) {
            rtcExecutor.execute {
                val nonScreenIds: MutableList<String> = mutableListOf()
                for (p in peers.values) {
                    if (p.sessionMode != "screen") nonScreenIds.add(p.sessionId)
                }
                for (sid in nonScreenIds) {
                    kickPeerInternal(sid, "外部通話開始のため終了")
                }

                val hadVoice = ownVoiceActive
                ownVoiceActive = false
                for (p in peers.values) {
                    if (p.hasCam) {
                        try { p.camSender?.setTrack(null, false) } catch (_: Throwable) {}
                        p.hasCam = false
                        sendControlToPeer(p, JSONObject().put("type", "host_cam").put("enabled", false))
                    }
                    if (p.hasVoice) {
                        p.hasVoice = false
                        if (hadVoice) {
                            sendControlToPeer(p, JSONObject().put("type", "renegotiate").put("reason", "host_voice_off"))
                        }
                    }
                }
                hostCamSession?.stop()
                hostCamSession = null
                try { hostAudioTrack?.setEnabled(false) } catch (_: Throwable) {}
                cleanupUnusedHostMedia(ctx)
                onHostUiUpdate?.invoke()
            }
        } else if (changed) {
            onHostUiUpdate?.invoke()
        }
        return ext
    }

    fun startCapture(context: Context, projectionData: Intent, onStateChanged: () -> Unit = {}): Boolean {
        loadPrefs(context)
        val ctx = context.applicationContext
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
            track.setEnabled(!privacyMode)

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
                            channelsProvider = { activeBgmChannels },
                            shouldSend = { hostBgmEnabled && !privacyMode && activeBgmChannels.isNotEmpty() }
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

    fun setPrivacyMode(enabled: Boolean) {
        privacyMode = enabled
        rtcExecutor.execute {
            try { videoTrack?.setEnabled(!enabled) } catch (_: Throwable) {}
            broadcastControl(JSONObject().put("type", "privacy_mode").put("enabled", enabled))
        }
        onHostUiUpdate?.invoke()
    }

    fun setHostBgm(enabled: Boolean, context: Context? = null) {
        if (context != null) loadPrefs(context)
        hostBgmEnabled = enabled
        savePrefs(context)
        onHostUiUpdate?.invoke()
    }

    fun setHostAllowRemote(enabled: Boolean, context: Context? = null) {
        if (context != null) loadPrefs(context)
        hostAllowRemoteControl = enabled
        savePrefs(context)
        rtcExecutor.execute {
            for (p in peers.values) {
                sendControlToPeer(p, JSONObject().put("type", "host_remote_allowed").put("enabled", enabled && p.canControl && !p.viewOnly))
            }
            refreshActiveSummary(notifyAlert = false)
        }
    }

    fun setViewerCanControl(sessionId: String, allowed: Boolean) {
        rtcExecutor.execute {
            val p = peers[sessionId] ?: return@execute
            p.canControl = allowed
            sendControlToPeer(p, JSONObject().put("type", "host_remote_allowed").put("enabled", hostAllowRemoteControl && allowed && !p.viewOnly))
            refreshActiveSummary(notifyAlert = false)
        }
    }

    fun kickViewerById(sessionId: String, reason: String = "ホスト側で切断されました") {
        rtcExecutor.execute { kickPeerInternal(sessionId, reason) }
    }

    fun kickGuestsByInvite(inviteCode: String, reason: String = "招待リンクが無効化されました") {
        if (inviteCode.isBlank()) return
        rtcExecutor.execute {
            val targets: MutableList<String> = mutableListOf()
            for (p in peers.values) {
                if (p.inviteCode == inviteCode) targets.add(p.sessionId)
            }
            for (sid in targets) {
                kickPeerInternal(sid, reason)
            }
        }
    }

    fun setHostMic(context: Context, enabled: Boolean): Boolean {
        loadPrefs(context)
        if (enabled && enforceExternalCallGuard(context)) return false
        hostMicEnabled = enabled
        savePrefs(context)
        rtcExecutor.execute {
            val screenPeers: MutableList<ViewerPeer> = mutableListOf()
            for (p in peers.values) {
                if (p.sessionMode == "screen") screenPeers.add(p)
            }
            if (screenPeers.isNotEmpty()) {
                if (enabled && hostAudioTrack == null) {
                    for (p in screenPeers) {
                        sendControlToPeer(p, JSONObject().put("type", "renegotiate").put("reason", "host_mic"))
                    }
                } else {
                    try { hostAudioTrack?.setEnabled(enabled) } catch (_: Throwable) {}
                    if (!enabled) {
                        for (p in screenPeers) {
                            sendControlToPeer(p, JSONObject().put("type", "host_mic_off"))
                        }
                    }
                }
            }
        }
        return true
    }

    fun setHostCam(context: Context, enabled: Boolean): Boolean {
        loadPrefs(context)
        if (enabled && enforceExternalCallGuard(context)) return false
        hostCamEnabled = enabled
        savePrefs(context)
        rtcExecutor.execute {
            val screenPeers: MutableList<ViewerPeer> = mutableListOf()
            for (p in peers.values) {
                if (p.sessionMode == "screen") screenPeers.add(p)
            }
            if (screenPeers.isNotEmpty()) {
                if (enabled) {
                    for (p in screenPeers) {
                        sendControlToPeer(p, JSONObject().put("type", "renegotiate").put("reason", "host_cam"))
                    }
                } else {
                    for (p in screenPeers) {
                        try { p.camSender?.setTrack(null, false) } catch (_: Throwable) {}
                        p.hasCam = false
                        sendControlToPeer(p, JSONObject().put("type", "host_cam").put("enabled", false))
                    }
                    appCtx?.let { cleanupUnusedHostMedia(it) }
                }
            } else if (!enabled) {
                appCtx?.let { cleanupUnusedHostMedia(it) }
            }
        }
        return true
    }

    fun switchHostCam(context: Context? = null) {
        if (context != null) loadPrefs(context)
        hostCamFront = !hostCamFront
        savePrefs(context)
        rtcExecutor.execute { hostCamSession?.switchCamera() }
    }

    fun kickCurrentViewer(reason: String = "ホスト側で終了しました") {
        rtcExecutor.execute {
            val ids: MutableList<String> = mutableListOf()
            ids.addAll(peers.keys)
            for (sid in ids) {
                kickPeerInternal(sid, reason)
            }
        }
    }

    private fun kickPeerInternal(sessionId: String, reason: String) {
        val p = peers[sessionId] ?: return
        sendControlToPeer(p, JSONObject().put("type", "host_kick").put("reason", reason))
        try {
            p.sessionRef.set(mapOf<String, Any>("status" to "ended_by_host", "reason" to reason), SetOptions.merge())
        } catch (_: Throwable) {}
        closeSinglePeerInternal(sessionId, notifyEnd = true, byHost = true)
    }

    fun handleViewerLeave(sessionId: String) {
        rtcExecutor.execute {
            if (sessionId.isNotEmpty()) {
                closeSinglePeerInternal(sessionId, notifyEnd = true)
            } else {
                val ids: MutableList<String> = mutableListOf()
                ids.addAll(peers.keys)
                for (sid in ids) {
                    closeSinglePeerInternal(sid, notifyEnd = true)
                }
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

    private fun applyStreamConfigForCurrentViewers() {
        var screenCount = 0
        for (p in peers.values) {
            if (p.sessionMode == "screen") screenCount++
        }
        if (screenCount < 1) screenCount = 1

        val multi = screenCount >= 2
        val safeShort = if (multi) requestedShortSide.coerceIn(360, 720) else requestedShortSide.coerceIn(360, 1280)
        val safeFps = if (multi) requestedFps.coerceIn(15, 60) else requestedFps.coerceIn(15, 120)
        appliedFps = safeFps
        curDegradation = when (requestedPriority) {
            "quality" -> RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            "balanced" -> RtpParameters.DegradationPreference.BALANCED
            else -> RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
        }
        val rawBps = if (requestedBitrateKbps > 0) (requestedBitrateKbps * 1000).coerceIn(1_000_000, 24_000_000)
        else computeSafeBitrateBps(safeShort, safeFps, requestedPriority)
        curMaxBitrateBps = if (multi) rawBps.coerceAtMost(4_000_000) else rawBps

        val (w, h) = calcCaptureSize(safeShort)
        try { videoSource?.adaptOutputFormat(w, h, safeFps) } catch (_: Throwable) {}
        for (p in peers.values) {
            if (p.sessionMode == "screen") applyScreenBitrateToSender(p.screenSender)
        }
    }

    private fun applyScreenBitrateToSender(sender: RtpSender?) {
        sender ?: return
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

    private fun handleRemoteMediaTrack(peer: ViewerPeer, track: MediaStreamTrack?) {
        when (track) {
            is VideoTrack -> {
                try { track.setEnabled(true) } catch (_: Throwable) {}
                peer.remoteCamTrack = track
                remoteViewerCamTrack = track
                viewerCamActive = true
                onHostUiUpdate?.invoke()
            }
            is AudioTrack -> {
                try { track.setEnabled(true); track.setVolume(1.5) } catch (_: Throwable) {}
            }
        }
    }

    private fun ensureHostCamTrack(ctx: Context, useFront: Boolean): VideoTrack? {
        val existing = hostCamSession?.videoTrack
        if (existing != null) return existing
        val camSess = LiveCameraSession()
        val camTrack = camSess.start(ctx, useFront)
        if (camTrack != null) {
            hostCamSession = camSess
            lastCamError = null
            return camTrack
        }
        lastCamError = camSess.lastError
        return null
    }

    private fun ensureHostAudioTrack(ctx: Context): AudioTrack? {
        val existing = hostAudioTrack
        if (existing != null) {
            try { existing.setEnabled(true) } catch (_: Throwable) {}
            return existing
        }
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return null
        val factory = WebRtcCore.factory(ctx)
        val src = factory.createAudioSource(MediaConstraints())
        val aTrack = factory.createAudioTrack("ld_host_mic", src)
        aTrack.setEnabled(true)
        hostAudioSource = src
        hostAudioTrack = aTrack
        return aTrack
    }

    fun handleGuestJoin(
        context: Context,
        hostUid: String,
        inviteCode: String,
        sessionId: String,
        viewerName: String,
        allowControl: Boolean,
        wantBgm: Boolean = true
    ) {
        loadPrefs(context)
        val ctx = context.applicationContext
        rtcExecutor.execute {
            val sessionRef = db.collection("invites").document(inviteCode)
                .collection("sessions").document(sessionId)
            try {
                handleViewerJoinInternal(
                    ctx = ctx,
                    uid = hostUid,
                    sessionRef = sessionRef,
                    sessionId = sessionId,
                    shortSide = 720,
                    fps = 60,
                    priority = "smooth",
                    bitrateKbps = 0,
                    wantBgm = wantBgm,
                    wantVoice = false,
                    sessionMode = "screen",
                    viewerName = "🎫 $viewerName",
                    viewOnly = !allowControl,
                    camFacing = "back",
                    isGuest = true,
                    inviteCode = inviteCode
                )
            } catch (t: Throwable) {
                sessionRef.set(mapOf<String, Any>("status" to "error", "error" to (t.message ?: t.javaClass.simpleName)), SetOptions.merge())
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
        loadPrefs(context)
        val ctx = context.applicationContext
        rtcExecutor.execute {
            val sessionRef = db.collection("users").document(uid)
                .collection("devices").document(deviceId)
                .collection("webrtc").document(sessionId)
            try {
                if (!AccessSecurityManager.verifyAccessHash(ctx, passHash)) {
                    AccessSecurityManager.logAccess(
                        ctx, uid, viewerName,
                        "🔒 パスワード不一致 (${modeLabelForLog(sessionMode, viewOnly)})",
                        "auth_failed", authType = "access", authSuccess = false
                    )
                    sessionRef.set(mapOf<String, Any>("status" to "auth_failed", "error" to "アクセスパスワードが違います"), SetOptions.merge())
                    return@execute
                }
                handleViewerJoinInternal(
                    ctx = ctx,
                    uid = uid,
                    sessionRef = sessionRef,
                    sessionId = sessionId,
                    shortSide = shortSide,
                    fps = fps,
                    priority = priority,
                    bitrateKbps = bitrateKbps,
                    wantBgm = wantBgm,
                    wantVoice = wantVoice,
                    sessionMode = sessionMode,
                    viewerName = viewerName,
                    viewOnly = viewOnly,
                    camFacing = camFacing,
                    isGuest = false,
                    inviteCode = ""
                )
            } catch (t: Throwable) {
                sessionRef.set(mapOf<String, Any>("status" to "error", "error" to (t.message ?: t.javaClass.simpleName)), SetOptions.merge())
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
        camFacing: String,
        isGuest: Boolean,
        inviteCode: String = ""
    ) {
        val isCallOnly = (sessionMode == "voice_call" || sessionMode == "video_call")
        val isCameraLive = (sessionMode == "camera_live")
        val isScreenMode = !isCallOnly && !isCameraLive

        val track = videoTrack
        if (isScreenMode && (!isCapturing || track == null)) {
            val capErr = capturer?.lastStartError
            val map: MutableMap<String, Any> = mutableMapOf("status" to "screen_share_off")
            if (capErr != null) map["error"] = capErr
            sessionRef.set(map, SetOptions.merge())
            return
        }

        if (peers.containsKey(sessionId)) {
            closeSinglePeerInternal(sessionId, notifyEnd = false)
        }

        if (isScreenMode) {
            val screenIds: MutableList<String> = mutableListOf()
            for (p in peers.values) {
                if (p.sessionMode == "screen") screenIds.add(p.sessionId)
            }
            if (screenIds.size >= MAX_SCREEN_VIEWERS) {
                closeSinglePeerInternal(screenIds[0], notifyEnd = true)
            }
        } else {
            val nonScreenIds: MutableList<String> = mutableListOf()
            for (p in peers.values) {
                if (p.sessionMode != "screen") nonScreenIds.add(p.sessionId)
            }
            for (sid in nonScreenIds) {
                closeSinglePeerInternal(sid, notifyEnd = false)
            }
        }

        val extCall = CallStateGuard.isExternalCallActive(ctx, ownVoiceActive)
        externalCallBlocked = extCall
        if (extCall && (isCallOnly || isCameraLive)) {
            sessionRef.set(mapOf<String, Any>("status" to "error", "error" to "相手スマホは別のアプリで通話中です"), SetOptions.merge())
            return
        }

        val hasCamPerm = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val hasMicPerm = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        if (isCameraLive && !hasCamPerm) {
            sessionRef.set(mapOf<String, Any>("status" to "error", "error" to "相手スマホでカメラ権限が許可されていません"), SetOptions.merge())
            return
        }
        if (isCallOnly && !hasMicPerm) {
            sessionRef.set(mapOf<String, Any>("status" to "error", "error" to "相手スマホでマイク権限が許可されていません"), SetOptions.merge())
            return
        }

        val sessionUseCam = when {
            extCall -> false
            isCameraLive -> hasCamPerm
            sessionMode == "video_call" -> hasCamPerm
            sessionMode == "voice_call" -> false
            else -> !isGuest && hostCamEnabled && hasCamPerm
        }
        val sessionCamFront = if (isCameraLive) (camFacing == "front") else hostCamFront
        val sessionUseMic = when {
            extCall || isCameraLive || isGuest -> false
            isCallOnly -> hasMicPerm
            else -> hostMicEnabled && hasMicPerm
        }

        WebRtcCore.ensureInit(ctx)
        val peer = ViewerPeer(
            sessionId = sessionId,
            uid = uid,
            viewerName = viewerName,
            sessionMode = sessionMode,
            viewOnly = viewOnly,
            isGuest = isGuest,
            inviteCode = inviteCode,
            sessionRef = sessionRef,
            wantsBgm = wantBgm,
            canControl = !viewOnly
        )

        var hasExistingScreen = false
        for (p in peers.values) {
            if (p.sessionMode == "screen") {
                hasExistingScreen = true
                break
            }
        }
        if (isScreenMode && !hasExistingScreen) {
            requestedShortSide = shortSide
            requestedFps = fps
            requestedPriority = priority
            requestedBitrateKbps = bitrateKbps
        }

        val factory = WebRtcCore.factory(ctx)
        val pc = factory.createPeerConnection(WebRtcCore.createRtcConfig(), object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) {
                    rtcExecutor.execute {
                        if (peers[sessionId] === peer && isScreenMode) applyScreenBitrateToSender(peer.screenSender)
                    }
                } else if (s == PeerConnection.IceConnectionState.FAILED || s == PeerConnection.IceConnectionState.CLOSED) {
                    rtcExecutor.execute {
                        if (peers[sessionId] === peer) closeSinglePeerInternal(sessionId, notifyEnd = true)
                    }
                }
            }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidate(c: IceCandidate?) {
                c ?: return
                sessionRef.collection("hostCandidates").add(
                    mapOf<String, Any>("sdpMid" to c.sdpMid, "sdpMLineIndex" to c.sdpMLineIndex, "candidate" to c.sdp)
                )
            }
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onAddStream(s: MediaStream?) {
                s?.videoTracks?.firstOrNull()?.let { handleRemoteMediaTrack(peer, it) }
                s?.audioTracks?.firstOrNull()?.let { handleRemoteMediaTrack(peer, it) }
            }
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {
                dc ?: return
                rtcExecutor.execute {
                    if (peers[sessionId] !== peer) return@execute
                    when (dc.label()) {
                        "bgm" -> {
                            peer.bgmChannel = dc
                            refreshBgmChannelsSnapshot()
                        }
                        else -> {
                            peer.controlChannel = dc
                            dc.registerObserver(object : DataChannel.Observer {
                                override fun onBufferedAmountChange(prev: Long) {}
                                override fun onStateChange() {
                                    try {
                                        if (dc.state() == DataChannel.State.OPEN) {
                                            sendControlToPeer(peer, JSONObject().put("type", "host_remote_allowed").put("enabled", hostAllowRemoteControl && peer.canControl && !peer.viewOnly))
                                            sendControlToPeer(peer, JSONObject().put("type", "privacy_mode").put("enabled", privacyMode))
                                            sendControlToPeer(peer, JSONObject().put("type", "host_cam").put("enabled", peer.hasCam && hostCamSession?.videoTrack != null))
                                            if (isScreenMode && !isGuest) {
                                                if (!externalCallBlocked && hostCamEnabled && peer.camSender == null) {
                                                    sendControlToPeer(peer, JSONObject().put("type", "renegotiate").put("reason", "host_cam"))
                                                }
                                                if (!externalCallBlocked && hostMicEnabled && peer.audioSender == null) {
                                                    sendControlToPeer(peer, JSONObject().put("type", "renegotiate").put("reason", "host_mic"))
                                                }
                                            }
                                        }
                                    } catch (_: Throwable) {}
                                }
                                override fun onMessage(buffer: DataChannel.Buffer) {
                                    try {
                                        val bytes = ByteArray(buffer.data.remaining())
                                        buffer.data.get(bytes)
                                        handleControlJson(ctx, peer, String(bytes, Charsets.UTF_8))
                                    } catch (_: Throwable) {}
                                }
                            })
                        }
                    }
                }
            }
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver?, ms: Array<out MediaStream>?) {
                handleRemoteMediaTrack(peer, r?.track())
            }
            override fun onTrack(transceiver: RtpTransceiver?) {
                handleRemoteMediaTrack(peer, transceiver?.receiver?.track())
            }
        }) ?: run {
            sessionRef.set(mapOf<String, Any>("status" to "error", "error" to "Host PeerConnection作成失敗"), SetOptions.merge())
            return
        }

        peer.pc = pc
        peers[sessionId] = peer

        if (isScreenMode && track != null) {
            peer.screenSender = pc.addTrack(track, listOf("ld_stream"))
            applyStreamConfigForCurrentViewers()
        }

        AccessSecurityManager.logAccess(ctx, uid, viewerName, modeLabelForLog(sessionMode, viewOnly), "start")
        refreshActiveSummary(notifyAlert = true)

        sessionRef.get().addOnSuccessListener { snap ->
            @Suppress("UNCHECKED_CAST")
            val offerSdp = (snap.get("offer") as? Map<String, Any>)?.get("sdp") as? String ?: run {
                sessionRef.set(mapOf<String, Any>("status" to "error", "error" to "Offer SDPが見つかりません"), SetOptions.merge())
                return@addOnSuccessListener
            }

            rtcExecutor.execute {
                try {
                    if (peers[sessionId] !== peer) return@execute
                    val offerVideoCount = Regex("^m=video", RegexOption.MULTILINE).findAll(offerSdp).count()
                    val offerHasAudio = Regex("^m=audio", RegexOption.MULTILINE).containsMatchIn(offerSdp)

                    val needCamSlot = if (isCallOnly || isCameraLive) (offerVideoCount >= 1) else (offerVideoCount >= 2)
                    if (sessionUseCam && needCamSlot) {
                        val camTrack = ensureHostCamTrack(ctx, sessionCamFront)
                        if (camTrack != null) {
                            peer.hasCam = true
                            val streamTag = if (isCameraLive) "ld_livecam" else "ld_hcam"
                            peer.camSender = pc.addTrack(camTrack, listOf(streamTag))
                            peer.camSender?.let { applyCameraBitrate(it, if (isCameraLive || isCallOnly) 2_200_000 else 900_000) }
                        } else if (isCameraLive) {
                            sessionRef.set(mapOf<String, Any>("status" to "error", "error" to "カメラ起動失敗: ${lastCamError ?: "不明"}"), SetOptions.merge())
                            closeSinglePeerInternal(sessionId, notifyEnd = true)
                            return@execute
                        }
                    }

                    val voiceSessionActive = !isCameraLive && !isGuest && offerHasAudio && !extCall && (isCallOnly || wantVoice || sessionUseMic)
                    if (voiceSessionActive) {
                        peer.hasVoice = true
                        ownVoiceActive = true
                        CallStateGuard.applySpeakerIfVoiceCall(ctx, true, extCall)
                        if (sessionUseMic) {
                            val aTrack = ensureHostAudioTrack(ctx)
                            if (aTrack != null) peer.audioSender = pc.addTrack(aTrack, listOf("ld_haudio"))
                        }
                    }
                    onHostUiUpdate?.invoke()

                    pc.setRemoteDescription(
                        sdpObserver(
                            onSetOk = {
                                rtcExecutor.execute {
                                    if (peers[sessionId] !== peer) return@execute
                                    pc.createAnswer(
                                        sdpObserver(
                                            onCreateOk = { ans ->
                                                rtcExecutor.execute {
                                                    if (peers[sessionId] !== peer) return@execute
                                                    val finalSdp = if (isScreenMode) injectFirstVideoBitrateSdp(ans.description, curMaxBitrateBps / 1000) else ans.description
                                                    val boostedAns = SessionDescription(ans.type, finalSdp)
                                                    pc.setLocalDescription(
                                                        sdpObserver(
                                                            onSetOk = {
                                                                rtcExecutor.execute {
                                                                    if (peers[sessionId] !== peer) return@execute
                                                                    if (isScreenMode) applyScreenBitrateToSender(peer.screenSender)
                                                                    sessionRef.set(
                                                                        mapOf<String, Any>(
                                                                            "answer" to mapOf<String, Any>("type" to boostedAns.type.canonicalForm(), "sdp" to boostedAns.description),
                                                                            "status" to "answered",
                                                                            "hostFrames" to (capturer?.capturedFrameCount ?: 0L),
                                                                            "viewerCount" to peers.size,
                                                                            "updatedAt" to FieldValue.serverTimestamp()
                                                                        ),
                                                                        SetOptions.merge()
                                                                    )
                                                                }
                                                            },
                                                            onFail = { err -> sessionRef.set(mapOf<String, Any>("status" to "error", "error" to "Host setLocal失敗: $err"), SetOptions.merge()) }
                                                        ),
                                                        boostedAns
                                                    )
                                                }
                                            },
                                            onFail = { err -> sessionRef.set(mapOf<String, Any>("status" to "error", "error" to "Host createAnswer失敗: $err"), SetOptions.merge()) }
                                        ),
                                        MediaConstraints()
                                    )
                                }
                            },
                            onFail = { err -> sessionRef.set(mapOf<String, Any>("status" to "error", "error" to "Host setRemote失敗: $err"), SetOptions.merge()) }
                        ),
                        SessionDescription(SessionDescription.Type.OFFER, offerSdp)
                    )
                } catch (t: Throwable) {
                    sessionRef.set(mapOf<String, Any>("status" to "error", "error" to "Host接続例外: ${t.message}"), SetOptions.merge())
                }
            }
        }

        peer.viewerCandListener = sessionRef.collection("viewerCandidates").addSnapshotListener { snaps, _ ->
            val changes = snaps?.documentChanges ?: return@addSnapshotListener
            val added: MutableList<IceCandidate> = mutableListOf()
            for (dc in changes) {
                if (dc.type == DocumentChange.Type.ADDED) {
                    val d = dc.document
                    val mid = d.getString("sdpMid") ?: continue
                    val idx = (d.getLong("sdpMLineIndex") ?: 0L).toInt()
                    val cand = d.getString("candidate") ?: continue
                    added.add(IceCandidate(mid, idx, cand))
                }
            }
            if (added.isNotEmpty()) {
                rtcExecutor.execute {
                    try {
                        if (peers[sessionId] !== peer) return@execute
                        for (ice in added) {
                            pc.addIceCandidate(ice)
                        }
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun sendControlToPeer(peer: ViewerPeer, json: JSONObject) {
        try {
            val dc = peer.controlChannel ?: return
            if (dc.state() != DataChannel.State.OPEN) return
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(json.toString().toByteArray(Charsets.UTF_8)), false))
        } catch (_: Throwable) {}
    }

    private fun broadcastControl(json: JSONObject) {
        for (p in peers.values) sendControlToPeer(p, json)
    }

    private fun handleControlJson(ctx: Context, peer: ViewerPeer, raw: String) {
        try {
            val j = JSONObject(raw)
            val allowTouch = hostAllowRemoteControl && peer.canControl && !peer.viewOnly
            when (j.optString("type")) {
                "bye" -> rtcExecutor.execute { closeSinglePeerInternal(peer.sessionId, notifyEnd = true) }
                "cam_flip" -> rtcExecutor.execute { hostCamSession?.switchCamera() }
                "bgm_pref" -> {
                    peer.wantsBgm = j.optBoolean("enabled", true)
                    rtcExecutor.execute { refreshBgmChannelsSnapshot() }
                }
                "viewer_cam" -> {
                    if (!j.optBoolean("enabled", false)) peer.remoteCamTrack = null
                    rtcExecutor.execute { refreshActiveSummary(notifyAlert = false) }
                }
                "pointer" -> {
                    val px = j.optDouble("x", 0.5).toFloat()
                    val py = j.optDouble("y", 0.5).toFloat()
                    val lbl = j.optString("label").ifBlank { peer.viewerName }
                    LinkerAccessibilityService.instance?.showLaserPointer(px, py, lbl)
                    rtcExecutor.execute {
                        broadcastControl(JSONObject().put("type", "pointer").put("x", px.toDouble()).put("y", py.toDouble()).put("label", lbl))
                    }
                }
                "tap" -> if (allowTouch) {
                    LinkerAccessibilityService.instance?.performTap(j.optDouble("x", 0.5).toFloat(), j.optDouble("y", 0.5).toFloat())
                }
                "swipe" -> if (allowTouch) {
                    LinkerAccessibilityService.instance?.performSwipe(
                        j.optDouble("x1", 0.5).toFloat(), j.optDouble("y1", 0.5).toFloat(),
                        j.optDouble("x2", 0.5).toFloat(), j.optDouble("y2", 0.5).toFloat(),
                        j.optLong("duration", 220L)
                    )
                }
                "nav" -> if (allowTouch) {
                    LinkerAccessibilityService.instance?.performNav(j.optString("action"))
                }
                "text" -> if (allowTouch) {
                    LinkerAccessibilityService.instance?.inputText(j.optString("text"))
                }
                "wake" -> if (!peer.isGuest || allowTouch) wakeScreen(ctx)
                "vol_adjust" -> if (!peer.isGuest) RemoteVolumeHelper.adjustVolume(ctx, j.optString("stream", "media"), j.optString("dir", "up"))
                "set_volume" -> if (!peer.isGuest) RemoteVolumeHelper.setVolume(ctx, j.optString("stream", "media"), j.optInt("level", 5))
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

    private fun closeSinglePeerInternal(sessionId: String, notifyEnd: Boolean, byHost: Boolean = false) {
        val peer = peers.remove(sessionId) ?: return
        peer.viewerCandListener?.remove()
        peer.viewerCandListener = null
        val oldCtrl = peer.controlChannel
        peer.controlChannel = null
        val oldBgm = peer.bgmChannel
        peer.bgmChannel = null
        refreshBgmChannelsSnapshot()
        try { oldCtrl?.close() } catch (_: Throwable) {}
        try { oldBgm?.close() } catch (_: Throwable) {}
        peer.screenSender = null
        peer.camSender = null
        peer.audioSender = null
        peer.remoteCamTrack = null
        val oldPc = peer.pc
        peer.pc = null
        try { oldPc?.close() } catch (_: Throwable) {}

        appCtx?.let { ctx ->
            cleanupUnusedHostMedia(ctx)
            if (notifyEnd && peer.uid.isNotEmpty()) {
                AccessSecurityManager.logAccess(ctx, peer.uid, peer.viewerName, "${modeLabelForLog(peer.sessionMode, peer.viewOnly)} (終了)", "end")
            }
        }
        var hasScreen = false
        for (p in peers.values) {
            if (p.sessionMode == "screen") {
                hasScreen = true
                break
            }
        }
        if (hasScreen) {
            applyStreamConfigForCurrentViewers()
        }
        refreshActiveSummary(notifyAlert = false)
        if (notifyEnd) {
            onViewerDisconnected?.invoke(peer.viewerName, peer.sessionMode, byHost, peers.size)
        }
    }

    private fun closeAllPeersInternal(notifyEnd: Boolean = true) {
        val ids: MutableList<String> = mutableListOf()
        ids.addAll(peers.keys)
        for (sid in ids) {
            closeSinglePeerInternal(sid, notifyEnd)
        }
    }

    fun stopCapture() {
        rtcExecutor.execute { stopCaptureInternal() }
    }

    private fun stopCaptureInternal() {
        isCapturing = false
        privacyMode = false
        closeAllPeersInternal(notifyEnd = true)
        bgmSender?.stop()
        bgmSender = null
        try { capturer?.stopCapture() } catch (_: Throwable) {}
        try { capturer?.dispose() } catch (_: Throwable) {}
        try { videoTrack?.dispose() } catch (_: Throwable) {}
        try { videoSource?.dispose() } catch (_: Throwable) {}
        try { surfaceHelper?.dispose() } catch (_: Throwable) {}
        capturer = null
        videoTrack = null
        videoSource = null
        surfaceHelper = null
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
