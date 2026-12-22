package com.astetris.linkerdroid

import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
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

    private lateinit var surfaceView: SurfaceViewRenderer
    private lateinit var txtStatus: TextView
    private lateinit var txtHint: TextView
    private lateinit var btnQuality: Button

    private var targetId = ""
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var remoteVideoTrack: VideoTrack? = null
    private var sessionListener: ListenerRegistration? = null
    private var hostCandListener: ListenerRegistration? = null

    private var videoW = 0
    private var videoH = 0
    // 0=max120(原寸120fps), 1=ultra(1080p60), 2=high(720p60), 3=eco(540p30)
    private var qualityIdx = 0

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
                                val dtSec = (now - prevStatsTime) / 1000.0
                                mbps = ((bytes - prevBytes) * 8.0) / (dtSec * 1_000_000.0)
                            }
                            prevBytes = bytes
                            prevStatsTime = now
                            if (w > 0 && h > 0) {
                                runOnUiThread {
                                    txtHint.visibility = View.GONE
                                    txtStatus.text = String.format(
                                        Locale.US,
                                        "🟢 %dx%d | %dfps | %.1fMbps",
                                        w, h, fps, mbps
                                    )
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

        surfaceView = findViewById(R.id.surfaceRemoteScreen)
        txtStatus = findViewById(R.id.txtRcStatus)
        txtHint = findViewById(R.id.txtRcHint)
        btnQuality = findViewById(R.id.btnRcQuality)
        btnQuality.text = "🚀原寸120"
        findViewById<TextView>(R.id.txtRcTitle).text = "🖥️ $targetName"

        WebRtcCore.ensureInit(this)
        surfaceView.init(WebRtcCore.eglBase(this).eglBaseContext, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                runOnUiThread {
                    txtHint.visibility = View.GONE
                    txtStatus.text = "🟢 映像受信開始..."
                }
            }
            override fun onFrameResolutionChanged(w: Int, h: Int, rotation: Int) {
                if (rotation == 90 || rotation == 270) { videoW = h; videoH = w }
                else { videoW = w; videoH = h }
            }
        })
        surfaceView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        surfaceView.setEnableHardwareScaler(true)

        findViewById<Button>(R.id.btnRcClose).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnRcReconnect).setOnClickListener { startWebRtcSession() }

        btnQuality.setOnClickListener {
            qualityIdx = (qualityIdx + 1) % 4
            val (preset, label) = presetInfo(qualityIdx)
            btnQuality.text = label
            sendControl(JSONObject().put("type", "quality").put("preset", preset), null, emptyMap())
            Toast.makeText(this, "画質切替: $label", Toast.LENGTH_SHORT).show()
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

        surfaceView.setOnTouchListener { _, event ->
            val ratio = mapTouchToVideoRatio(event.x, event.y) ?: return@setOnTouchListener true
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x; downY = event.y
                    downRx = ratio.first; downRy = ratio.second
                    downTime = System.currentTimeMillis()
                }
                MotionEvent.ACTION_UP -> {
                    val dist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                    if (dist < 22.0) {
                        sendControl(
                            JSONObject().put("type", "tap").put("x", ratio.first.toDouble()).put("y", ratio.second.toDouble()),
                            "remote_tap", mapOf("x" to ratio.first, "y" to ratio.second)
                        )
                    } else {
                        val dur = (System.currentTimeMillis() - downTime).coerceIn(80L, 900L)
                        sendControl(
                            JSONObject().put("type", "swipe")
                                .put("x1", downRx.toDouble()).put("y1", downRy.toDouble())
                                .put("x2", ratio.first.toDouble()).put("y2", ratio.second.toDouble())
                                .put("duration", dur),
                            "remote_swipe",
                            mapOf("x1" to downRx, "y1" to downRy, "x2" to ratio.first, "y2" to ratio.second, "duration" to dur)
                        )
                    }
                }
            }
            true
        }

        startWebRtcSession()
    }

    private fun presetInfo(idx: Int): Pair<String, String> = when (idx) {
        0 -> "max120" to "🚀原寸120"
        1 -> "ultra" to "💎1080p60"
        2 -> "high" to "⚡720p60"
        else -> "eco" to "🍃540p30"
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

    private fun mapTouchToVideoRatio(vx: Float, vy: Float): Pair<Float, Float>? {
        val vw = surfaceView.width.toFloat()
        val vh = surfaceView.height.toFloat()
        if (vw <= 1f || vh <= 1f) return null
        if (videoW <= 0 || videoH <= 0) return (vx / vw).coerceIn(0f, 1f) to (vy / vh).coerceIn(0f, 1f)

        val viewAspect = vw / vh
        val videoAspect = videoW.toFloat() / videoH.toFloat()
        val drawW: Float; val drawH: Float; val left: Float; val top: Float
        if (videoAspect > viewAspect) {
            drawW = vw; drawH = vw / videoAspect; left = 0f; top = (vh - drawH) / 2f
        } else {
            drawH = vh; drawW = vh * videoAspect; top = 0f; left = (vw - drawW) / 2f
        }
        return ((vx - left) / drawW).coerceIn(0f, 1f) to ((vy - top) / drawH).coerceIn(0f, 1f)
    }

    private fun startWebRtcSession() {
        closeSession()
        val uid = auth.currentUser?.uid ?: return
        val sessionId = "s_${System.currentTimeMillis()}"
        val sessionRef = db.collection("users").document(uid)
            .collection("devices").document(targetId)
            .collection("webrtc").document(sessionId)

        txtHint.visibility = View.VISIBLE
        txtHint.text = "WebRTC 原寸120fps 接続中...\n相手スマホで「🖥️ 画面共有ON」にしてください"
        txtStatus.text = "🔄 接続中..."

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
                        PeerConnection.IceConnectionState.FAILED -> txtStatus.text = "🔴 接続失敗（右上🔄で再試行）"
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

        val (preset, _) = presetInfo(qualityIdx)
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
                        sendFirestoreCommand("webrtc_join", mapOf("sessionId" to sessionId, "preset" to preset))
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
