package com.astetris.linkerdroid

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RendererCommon
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.hypot

class RemoteControlActivity : AppCompatActivity() {

    private val auth by lazy { FirebaseAuth.getInstance() }
    private val db by lazy { FirebaseFirestore.getInstance() }
    private val statsHandler = Handler(Looper.getMainLooper())

    private lateinit var screenContainer: FrameLayout
    private lateinit var surfaceView: SurfaceViewRenderer
    private lateinit var txtStatus: TextView
    private lateinit var txtHint: TextView
    private lateinit var setupOverlay: ScrollView
    private lateinit var txtSetupSummary: TextView

    private lateinit var btnModeSmooth: Button
    private lateinit var btnModeQuality: Button
    private lateinit var btnRes540: Button
    private lateinit var btnRes720: Button
    private lateinit var btnRes1080: Button
    private lateinit var btnResNative: Button
    private lateinit var btnFps30: Button
    private lateinit var btnFps60: Button
    private lateinit var btnFps120: Button

    private var targetId = ""
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var remoteVideoTrack: VideoTrack? = null
    private var sessionListener: ListenerRegistration? = null
    private var hostCandListener: ListenerRegistration? = null

    private var selPriority = "smooth"
    private var selShortSide = 720
    private var selFps = 60

    private var videoW = 0
    private var videoH = 0
    private var prevBytes = 0L
    private var prevStatsTime = 0L

    private var downX = 0f; private var downY = 0f
    private var downRx = 0f; private var downRy = 0f
    private var downTime = 0L

    private val statsRunnable = object : Runnable {
        override fun run() {
            val pc = peerConnection ?: return
            pc.getStats { report ->
                for (st in report.statsMap.values) {
                    if (st.type == "inbound-rtp") {
                        val m = st.members
                        val kind = m["kind"] ?: m["mediaType"]
                        if (kind == "video") {
                            val fps = (m["framesPerSecond"] as? Number)?.toInt() ?: 0
                            val w = (m["frameWidth"] as? Number)?.toInt() ?: videoW
                            val h = (m["frameHeight"] as? Number)?.toInt() ?: videoH
                            val bytes = (m["bytesReceived"] as? Number)?.toLong() ?: 0L
                            val now = System.currentTimeMillis()
                            var mbps = 0.0
                            if (prevStatsTime > 0L && now > prevStatsTime && bytes >= prevBytes) {
                                mbps = ((bytes - prevBytes) * 8.0) / (((now - prevStatsTime) / 1000.0) * 1_000_000.0)
                            }
                            prevBytes = bytes; prevStatsTime = now
                            if (w > 0 && h > 0) {
                                runOnUiThread {
                                    txtHint.visibility = View.GONE
                                    val tag = if (selPriority == "quality") "💎" else "⚡"
                                    txtStatus.text = String.format(Locale.US, "%s %dx%d | %dfps | %.1fMbps", tag, w, h, fps, mbps)
                                    updateSurfaceLayout()
                                }
                            }
                            break
                        }
                    }
                }
            }
            statsHandler.postDelayed(this, 1000L)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestMaxRefreshRate()
        setContentView(R.layout.activity_remote_control)

        targetId = intent.getStringExtra("deviceId") ?: ""
        val targetName = intent.getStringExtra("deviceName") ?: "Android"

        screenContainer = findViewById(R.id.screenContainer)
        surfaceView = findViewById(R.id.surfaceRemoteScreen)
        txtStatus = findViewById(R.id.txtRcStatus)
        txtHint = findViewById(R.id.txtRcHint)
        setupOverlay = findViewById(R.id.setupOverlay)
        txtSetupSummary = findViewById(R.id.txtSetupSummary)
        findViewById<TextView>(R.id.txtRcTitle).text = "🖥️ $targetName"

        btnModeSmooth = findViewById(R.id.btnModeSmooth)
        btnModeQuality = findViewById(R.id.btnModeQuality)
        btnRes540 = findViewById(R.id.btnRes540)
        btnRes720 = findViewById(R.id.btnRes720)
        btnRes1080 = findViewById(R.id.btnRes1080)
        btnResNative = findViewById(R.id.btnResNative)
        btnFps30 = findViewById(R.id.btnFps30)
        btnFps60 = findViewById(R.id.btnFps60)
        btnFps120 = findViewById(R.id.btnFps120)

        val prefs = getSharedPreferences("linkerdroid_rtc", MODE_PRIVATE)
        selPriority = prefs.getString("priority", "smooth") ?: "smooth"
        selShortSide = prefs.getInt("shortSide", 720)
        selFps = prefs.getInt("fps", 60)

        WebRtcCore.ensureInit(this)
        surfaceView.init(WebRtcCore.eglBase(this).eglBaseContext, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                runOnUiThread {
                    txtHint.visibility = View.GONE
                    txtStatus.text = "🟢 映像受信開始..."
                    updateSurfaceLayout()
                }
            }
            override fun onFrameResolutionChanged(w: Int, h: Int, rotation: Int) {
                if (rotation == 90 || rotation == 270) { videoW = h; videoH = w }
                else { videoW = w; videoH = h }
                runOnUiThread { updateSurfaceLayout() }
            }
        })
        surfaceView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        surfaceView.setEnableHardwareScaler(false)

        // 親枠のサイズ変化（キーボード開閉・画面回転）でも常に映像比率へ自動フィット
        screenContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateSurfaceLayout()
        }

        findViewById<Button>(R.id.btnPreSmooth).setOnClickListener { applySelection("smooth", 720, 60) }
        findViewById<Button>(R.id.btnPreSharp).setOnClickListener { applySelection("quality", 1080, 30) }
        findViewById<Button>(R.id.btnPreMax).setOnClickListener { applySelection("smooth", 1440, 120) }
        findViewById<Button>(R.id.btnPreEco).setOnClickListener { applySelection("smooth", 540, 30) }

        btnModeSmooth.setOnClickListener { selPriority = "smooth"; refreshSetupUi() }
        btnModeQuality.setOnClickListener { selPriority = "quality"; refreshSetupUi() }
        btnRes540.setOnClickListener { selShortSide = 540; refreshSetupUi() }
        btnRes720.setOnClickListener { selShortSide = 720; refreshSetupUi() }
        btnRes1080.setOnClickListener { selShortSide = 1080; refreshSetupUi() }
        btnResNative.setOnClickListener { selShortSide = 1440; refreshSetupUi() }
        btnFps30.setOnClickListener { selFps = 30; refreshSetupUi() }
        btnFps60.setOnClickListener { selFps = 60; refreshSetupUi() }
        btnFps120.setOnClickListener { selFps = 120; refreshSetupUi() }

        findViewById<Button>(R.id.btnStartConnect).setOnClickListener {
            prefs.edit()
                .putString("priority", selPriority)
                .putInt("shortSide", selShortSide)
                .putInt("fps", selFps)
                .apply()
            setupOverlay.visibility = View.GONE
            startWebRtcSession()
        }

        findViewById<Button>(R.id.btnRcClose).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnRcOpenSetup).setOnClickListener {
            closeSession()
            txtHint.visibility = View.GONE
            txtStatus.text = "接続設定を選んで開始"
            setupOverlay.visibility = View.VISIBLE
            refreshSetupUi()
        }
        findViewById<Button>(R.id.btnRcReconnect).setOnClickListener {
            setupOverlay.visibility = View.GONE
            startWebRtcSession()
        }

        findViewById<Button>(R.id.btnNavBack).setOnClickListener { sendNav("back") }
        findViewById<Button>(R.id.btnNavHome).setOnClickListener { sendNav("home") }
        findViewById<Button>(R.id.btnNavRecents).setOnClickListener { sendNav("recents") }
        findViewById<Button>(R.id.btnNavNotif).setOnClickListener { sendNav("notifications") }
        findViewById<Button>(R.id.btnNavLock).setOnClickListener { sendNav("lock") }
        findViewById<Button>(R.id.btnNavWake).setOnClickListener {
            sendControl(JSONObject().put("type", "wake"), "wake_screen", emptyMap())
            Toast.makeText(this, "画面点灯コマンド送信", Toast.LENGTH_SHORT).show()
        }

        val editInput = findViewById<EditText>(R.id.editRcInput)
        findViewById<Button>(R.id.btnRcSendText).setOnClickListener {
            val txt = editInput.text.toString()
            if (txt.isNotEmpty()) {
                sendControl(JSONObject().put("type", "text").put("text", txt), "remote_text", mapOf("text" to txt))
                editInput.setText("")
            }
        }

        // surfaceView自体が映像と完全一致サイズになるため、そのまま比率変換すればズレゼロ
        surfaceView.setOnTouchListener { _, event ->
            val vw = surfaceView.width.toFloat()
            val vh = surfaceView.height.toFloat()
            if (vw <= 1f || vh <= 1f) return@setOnTouchListener true
            val rx = (event.x / vw).coerceIn(0f, 1f)
            val ry = (event.y / vh).coerceIn(0f, 1f)
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x; downY = event.y
                    downRx = rx; downRy = ry
                    downTime = System.currentTimeMillis()
                }
                MotionEvent.ACTION_UP -> {
                    val dist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                    if (dist < 22.0) {
                        sendControl(
                            JSONObject().put("type", "tap").put("x", rx.toDouble()).put("y", ry.toDouble()),
                            "remote_tap", mapOf("x" to rx, "y" to ry)
                        )
                    } else {
                        val dur = (System.currentTimeMillis() - downTime).coerceIn(80L, 900L)
                        sendControl(
                            JSONObject().put("type", "swipe")
                                .put("x1", downRx.toDouble()).put("y1", downRy.toDouble())
                                .put("x2", rx.toDouble()).put("y2", ry.toDouble())
                                .put("duration", dur),
                            "remote_swipe",
                            mapOf("x1" to downRx, "y1" to downRy, "x2" to rx, "y2" to ry, "duration" to dur)
                        )
                    }
                }
            }
            true
        }

        setupOverlay.visibility = View.VISIBLE
        refreshSetupUi()
    }

    private fun updateSurfaceLayout() {
        val cw = screenContainer.width
        val ch = screenContainer.height
        if (cw <= 0 || ch <= 0 || videoW <= 0 || videoH <= 0) return

        val containerAspect = cw.toFloat() / ch.toFloat()
        val videoAspect = videoW.toFloat() / videoH.toFloat()

        val targetW: Int
        val targetH: Int
        if (videoAspect > containerAspect) {
            targetW = cw
            targetH = (cw / videoAspect).toInt().coerceAtLeast(1)
        } else {
            targetH = ch
            targetW = (ch * videoAspect).toInt().coerceAtLeast(1)
        }

        val lp = surfaceView.layoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            surfaceView.layoutParams = lp
        }
    }

    private fun applySelection(priority: String, shortSide: Int, fps: Int) {
        selPriority = priority; selShortSide = shortSide; selFps = fps
        refreshSetupUi()
    }

    private fun styleBtn(btn: Button, active: Boolean) {
        btn.backgroundTintList = ColorStateList.valueOf(Color.parseColor(if (active) "#38BDF8" else "#1E293B"))
        btn.setTextColor(Color.parseColor(if (active) "#06101F" else "#E2E8F0"))
    }

    private fun refreshSetupUi() {
        styleBtn(btnModeSmooth, selPriority == "smooth")
        styleBtn(btnModeQuality, selPriority == "quality")
        styleBtn(btnRes540, selShortSide == 540)
        styleBtn(btnRes720, selShortSide == 720)
        styleBtn(btnRes1080, selShortSide == 1080)
        styleBtn(btnResNative, selShortSide >= 1440)
        styleBtn(btnFps30, selFps == 30)
        styleBtn(btnFps60, selFps == 60)
        styleBtn(btnFps120, selFps == 120)

        val modeLabel = if (selPriority == "quality") "💎 画質・文字優先" else "⚡ 動き・速さ優先"
        val resLabel = if (selShortSide >= 1440) "原寸" else "${selShortSide}p"
        val advice = when {
            selShortSide >= 1440 && selFps >= 120 -> "（自宅5GHz Wi-Fi推奨・最大負荷）"
            selPriority == "smooth" -> "（固まりにくく反応重視）"
            else -> "（細かい文字が読みやすい）"
        }
        txtSetupSummary.text = "選択中：$modeLabel / $resLabel / ${selFps}fps\n$advice"
    }

    private fun requestMaxRefreshRate() {
        try {
            val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else @Suppress("DEPRECATION") windowManager.defaultDisplay
            val cur = disp?.mode ?: return
            val best = disp.supportedModes
                .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                .maxByOrNull { it.refreshRate } ?: return
            val lp = window.attributes
            lp.preferredDisplayModeId = best.modeId
            lp.preferredRefreshRate = best.refreshRate
            window.attributes = lp
        } catch (_: Exception) {}
    }

    private fun startWebRtcSession() {
        closeSession()
        val uid = auth.currentUser?.uid ?: return
        val sessionId = "s_${System.currentTimeMillis()}"
        val sessionRef = db.collection("users").document(uid)
            .collection("devices").document(targetId)
            .collection("webrtc").document(sessionId)

        val resLabel = if (selShortSide >= 1440) "原寸" else "${selShortSide}p"
        txtHint.visibility = View.VISIBLE
        txtHint.text = "接続中（$resLabel / ${selFps}fps）...\n相手スマホで「🖥️ 画面共有ON」にしてください"
        txtStatus.text = "🔄 接続中 ($resLabel ${selFps}fps)..."

        val factory = WebRtcCore.factory(this)
        val pc = factory.createPeerConnection(WebRtcCore.createRtcConfig(), object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                runOnUiThread {
                    when (s) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            prevBytes = 0L; prevStatsTime = 0L
                            statsHandler.removeCallbacks(statsRunnable)
                            statsHandler.postDelayed(statsRunnable, 1000L)
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED -> txtStatus.text = "🟡 再接続中..."
                        PeerConnection.IceConnectionState.FAILED -> txtStatus.text = "🔴 接続失敗（⚙️設定を下げるか🔄で再試行）"
                        else -> {}
                    }
                }
            }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidate(c: IceCandidate?) {
                c ?: return
                sessionRef.collection("viewerCandidates").add(
                    mapOf("sdpMid" to c.sdpMid, "sdpMLineIndex" to c.sdpMLineIndex, "candidate" to c.sdp)
                )
            }
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onAddStream(s: MediaStream?) { s?.videoTracks?.firstOrNull()?.let { attachTrack(it) } }
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver?, ms: Array<out MediaStream>?) { (r?.track() as? VideoTrack)?.let { attachTrack(it) } }
            override fun onTrack(transceiver: RtpTransceiver?) { (transceiver?.receiver?.track() as? VideoTrack)?.let { attachTrack(it) } }
        }) ?: return
        peerConnection = pc

        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        )
        dataChannel = pc.createDataChannel("control", DataChannel.Init().apply { ordered = true })

        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(offer: SessionDescription?) {
                offer ?: return
                pc.setLocalDescription(simpleSdpObserver {
                    sessionRef.set(
                        mapOf(
                            "offer" to mapOf("type" to offer.type.canonicalForm(), "sdp" to offer.description),
                            "status" to "offering",
                            "createdAt" to FieldValue.serverTimestamp()
                        )
                    ).addOnSuccessListener {
                        sendFirestoreCommand(
                            "webrtc_join",
                            mapOf(
                                "sessionId" to sessionId,
                                "shortSide" to selShortSide,
                                "fps" to selFps,
                                "priority" to selPriority
                            )
                        )
                    }
                }, offer)
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(e: String?) {}
            override fun onSetFailure(e: String?) {}
        }, MediaConstraints())

        var answerApplied = false
        sessionListener = sessionRef.addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) return@addSnapshotListener
            if (snap.getString("status") == "screen_share_off") {
                runOnUiThread {
                    txtHint.visibility = View.VISIBLE
                    txtHint.text = "相手スマホの画面共有がOFFです。\n相手スマホで「🖥️ 画面共有ON」を押してから右上の 🔄 をタップしてください。"
                    txtStatus.text = "⚪ 相手の画面共有がOFF"
                }
                return@addSnapshotListener
            }
            if (!answerApplied) {
                @Suppress("UNCHECKED_CAST")
                val ansMap = snap.get("answer") as? Map<String, Any> ?: return@addSnapshotListener
                val ansSdp = ansMap["sdp"] as? String ?: return@addSnapshotListener
                answerApplied = true
                pc.setRemoteDescription(simpleSdpObserver {}, SessionDescription(SessionDescription.Type.ANSWER, ansSdp))
            }
        }

        hostCandListener = sessionRef.collection("hostCandidates").addSnapshotListener { snaps, _ ->
            snaps?.documentChanges?.forEach { dc ->
                if (dc.type == DocumentChange.Type.ADDED) {
                    val d = dc.document
                    val mid = d.getString("sdpMid") ?: return@forEach
                    val idx = (d.getLong("sdpMLineIndex") ?: 0L).toInt()
                    val cand = d.getString("candidate") ?: return@forEach
                    pc.addIceCandidate(IceCandidate(mid, idx, cand))
                }
            }
        }
    }

    private fun attachTrack(track: VideoTrack) {
        if (remoteVideoTrack == track) return
        remoteVideoTrack?.removeSink(surfaceView)
        remoteVideoTrack = track
        track.setEnabled(true)
        track.addSink(surfaceView)
    }

    private fun sendNav(action: String) {
        sendControl(JSONObject().put("type", "nav").put("action", action), "remote_nav", mapOf("action" to action))
    }

    private fun sendControl(dcJson: JSONObject, fsFallbackType: String?, fsPayload: Map<String, Any>) {
        val dc = dataChannel
        if (dc != null && dc.state() == DataChannel.State.OPEN) {
            val buf = DataChannel.Buffer(ByteBuffer.wrap(dcJson.toString().toByteArray(Charsets.UTF_8)), false)
            if (dc.send(buf)) return
        }
        if (fsFallbackType != null) sendFirestoreCommand(fsFallbackType, fsPayload)
    }

    private fun sendFirestoreCommand(type: String, payload: Map<String, Any>) {
        val uid = auth.currentUser?.uid ?: return
        db.collection("users").document(uid).collection("devices").document(targetId).collection("commands")
            .add(mapOf("type" to type, "payload" to payload, "status" to "pending", "createdAt" to FieldValue.serverTimestamp()))
    }

    private fun closeSession() {
        statsHandler.removeCallbacks(statsRunnable)
        sessionListener?.remove(); sessionListener = null
        hostCandListener?.remove(); hostCandListener = null
        try { remoteVideoTrack?.removeSink(surfaceView) } catch (_: Exception) {}
        remoteVideoTrack = null
        try { dataChannel?.close() } catch (_: Exception) {}
        dataChannel = null
        try { peerConnection?.close() } catch (_: Exception) {}
        peerConnection = null
    }

    private fun simpleSdpObserver(onSuccess: () -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() { onSuccess() }
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }

    override fun onDestroy() {
        closeSession()
        try { surfaceView.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
