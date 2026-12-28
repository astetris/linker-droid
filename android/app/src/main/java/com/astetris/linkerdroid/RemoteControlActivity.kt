package com.astetris.linkerdroid

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.EglRenderer
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RendererCommon
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.hypot

class RemoteControlActivity : AppCompatActivity() {

    private val auth by lazy { FirebaseAuth.getInstance() }
    private val db by lazy { FirebaseFirestore.getInstance() }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgmPlayer = BgmAudioPlayer()

    private lateinit var screenContainer: FrameLayout
    private lateinit var surfaceView: SurfaceViewRenderer
    private lateinit var surfaceHostCam: SurfaceViewRenderer
    private lateinit var privacyOverlay: LinearLayout
    private lateinit var txtRemotePointer: TextView
    private lateinit var barRcForeground: LinearLayout
    private lateinit var txtRcForegroundApp: TextView
    private lateinit var btnRcOpenFgUrl: Button

    private lateinit var txtStatus: TextView
    private lateinit var txtHint: TextView
    private lateinit var setupOverlay: ScrollView
    private lateinit var txtSetupSummary: TextView
    private lateinit var rcControlBars: LinearLayout
    private lateinit var liveCallToolbar: LinearLayout
    private lateinit var cameraLiveBars: LinearLayout
    private lateinit var btnOpenSetup: Button

    private lateinit var btnSessionControl: Button
    private lateinit var btnSessionViewOnly: Button
    private lateinit var btnPreBgm: Button
    private lateinit var btnPreMic: Button
    private lateinit var btnPreCam: Button
    private lateinit var btnModeSmooth: Button
    private lateinit var btnModeQuality: Button
    private lateinit var btnRes540: Button
    private lateinit var btnRes720: Button
    private lateinit var btnRes1080: Button
    private lateinit var btnResNative: Button
    private lateinit var btnFps30: Button
    private lateinit var btnFps60: Button
    private lateinit var btnFps120: Button

    private lateinit var btnLiveMode: Button
    private lateinit var btnLivePointer: Button
    private lateinit var btnLiveShot: Button
    private lateinit var btnLiveBgm: Button
    private lateinit var btnLiveMic: Button
    private lateinit var btnLiveCam: Button
    private lateinit var btnLiveCamFlip: Button

    private var targetId = ""
    private var targetName = "Android"
    private var sessionMode = "screen"
    private var accessPassHash = ""
    private var liveCamFacing = "back"
    private var activeSessionId = ""
    private var currentFgUrl = ""

    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var bgmChannel: DataChannel? = null
    private var remoteScreenTrack: VideoTrack? = null
    private var remoteHostCamTrack: VideoTrack? = null
    private var viewerCamSender: RtpSender? = null
    private var viewerCamSession: LiveCameraSession? = null
    private var viewerAudioSource: AudioSource? = null
    private var viewerAudioTrack: AudioTrack? = null

    private var sessionListener: ListenerRegistration? = null
    private var hostCandListener: ListenerRegistration? = null
    private var targetDeviceListener: ListenerRegistration? = null
    private var hidePointerRunnable: Runnable? = null

    private var viewOnlyMode = false
    private var pointerMode = false
    private var hostAllowsRemote = true
    private var hostPrivacyOn = false
    private var hostCamVisible = false
    private var pipExpanded = false

    private var bgmEnabled = true
    private var micEnabled = false
    private var camEnabled = false
    private var camFront = true

    private var ownVoiceActive = false
    private var hostNeedsVoice = false
    private var hostNeedsCam = false
    private var externalCallBlocked = false

    private var selPriority = "smooth"
    private var selShortSide = 720
    private var selFps = 60

    private var videoW = 0
    private var videoH = 0
    private var prevBytes = 0L
    private var prevStatsTime = 0L
    private var callStartedAt = 0L

    private var downX = 0f; private var downY = 0f
    private var downRx = 0f; private var downRy = 0f
    private var downTime = 0L

    private fun isCallOnly() = sessionMode == "voice_call" || sessionMode == "video_call"
    private fun isCameraLive() = sessionMode == "camera_live"
    private fun myViewerName() = DeviceInfoHelper.getDeviceNickname(this)

    private val callGuardRunnable = object : Runnable {
        override fun run() {
            try {
                val blocked = CallStateGuard.isExternalCallActive(this@RemoteControlActivity, ownVoiceActive)
                if (blocked != externalCallBlocked) {
                    externalCallBlocked = blocked
                    if (blocked && (ownVoiceActive || viewerCamSession != null || viewerAudioTrack != null)) {
                        val hadVoice = ownVoiceActive
                        hostNeedsVoice = false
                        viewerCamSession?.stop(); viewerCamSession = null
                        try { viewerCamSender?.setTrack(null, false) } catch (_: Throwable) {}
                        try { viewerAudioTrack?.setEnabled(false) } catch (_: Throwable) {}
                        sendControl(JSONObject().put("type", "viewer_cam").put("enabled", false), null, emptyMap())
                        Toast.makeText(this@RemoteControlActivity, "📞 他アプリ通話中のため自動停止しました", Toast.LENGTH_SHORT).show()
                        if (isCallOnly()) { finish(); return }
                        else if (hadVoice && peerConnection != null) { ownVoiceActive = false; startWebRtcSession() }
                    }
                    refreshSetupUi()
                    refreshLiveBars()
                }
            } catch (_: Throwable) {}
            mainHandler.postDelayed(this, 1500L)
        }
    }

    private val statsRunnable = object : Runnable {
        override fun run() {
            val pc = peerConnection ?: return
            try {
                if (sessionMode == "voice_call" && callStartedAt > 0L) {
                    val sec = (System.currentTimeMillis() - callStartedAt) / 1000L
                    val mm = sec / 60; val ss = sec % 60
                    runOnUiThread {
                        txtStatus.text = String.format(Locale.US, "📞 通話中 %02d:%02d", mm, ss)
                        txtHint.visibility = View.VISIBLE
                        txtHint.text = String.format(Locale.US, "📞 音声通話中\n%s\n\n%02d:%02d", targetName, mm, ss)
                    }
                    mainHandler.postDelayed(this, 1000L)
                    return
                }
                pc.getStats { report ->
                    var bestW = 0; var bestH = 0; var bestFps = 0; var bestBytes = 0L
                    for (st in report.statsMap.values) {
                        if (st.type == "inbound-rtp") {
                            val m = st.members
                            val kind = m["kind"] ?: m["mediaType"]
                            if (kind == "video") {
                                val w = (m["frameWidth"] as? Number)?.toInt() ?: 0
                                val h = (m["frameHeight"] as? Number)?.toInt() ?: 0
                                if (w * h >= bestW * bestH) {
                                    bestW = w; bestH = h
                                    bestFps = (m["framesPerSecond"] as? Number)?.toInt() ?: 0
                                    bestBytes = (m["bytesReceived"] as? Number)?.toLong() ?: 0L
                                }
                            }
                        }
                    }
                    val now = System.currentTimeMillis()
                    var mbps = 0.0
                    if (prevStatsTime > 0L && now > prevStatsTime && bestBytes >= prevBytes) {
                        mbps = ((bestBytes - prevBytes) * 8.0) / (((now - prevStatsTime) / 1000.0) * 1_000_000.0)
                    }
                    prevBytes = bestBytes; prevStatsTime = now
                    if (bestW > 0 && bestH > 0) {
                        runOnUiThread {
                            txtHint.visibility = View.GONE
                            val tag = when {
                                hostPrivacyOn -> "🙈"
                                isCameraLive() -> "📷"
                                sessionMode == "video_call" -> "📹"
                                pointerMode || !isControlActive() -> "🔴👀"
                                else -> "🎮"
                            }
                            txtStatus.text = String.format(Locale.US, "%s %dx%d | %dfps | %.1fMbps", tag, bestW, bestH, bestFps, mbps)
                            updateSurfaceLayout()
                        }
                    }
                }
            } catch (_: Throwable) {}
            mainHandler.postDelayed(this, 1000L)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestMaxRefreshRate()
        setContentView(R.layout.activity_remote_control)

        targetId = intent.getStringExtra("deviceId") ?: ""
        targetName = intent.getStringExtra("deviceName") ?: "Android"
        sessionMode = intent.getStringExtra("sessionMode") ?: "screen"
        accessPassHash = intent.getStringExtra("passHash") ?: ""
        liveCamFacing = intent.getStringExtra("camFacing") ?: "back"

        screenContainer = findViewById(R.id.screenContainer)
        surfaceView = findViewById(R.id.surfaceRemoteScreen)
        surfaceHostCam = findViewById(R.id.surfaceHostCam)
        privacyOverlay = findViewById(R.id.privacyOverlay)
        txtRemotePointer = findViewById(R.id.txtRemotePointer)
        barRcForeground = findViewById(R.id.barRcForeground)
        txtRcForegroundApp = findViewById(R.id.txtRcForegroundApp)
        btnRcOpenFgUrl = findViewById(R.id.btnRcOpenFgUrl)

        txtStatus = findViewById(R.id.txtRcStatus)
        txtHint = findViewById(R.id.txtRcHint)
        setupOverlay = findViewById(R.id.setupOverlay)
        txtSetupSummary = findViewById(R.id.txtSetupSummary)
        rcControlBars = findViewById(R.id.rcControlBars)
        liveCallToolbar = findViewById(R.id.liveCallToolbar)
        cameraLiveBars = findViewById(R.id.cameraLiveBars)
        btnOpenSetup = findViewById(R.id.btnRcOpenSetup)

        val titlePrefix = when (sessionMode) {
            "voice_call" -> "📞"
            "video_call" -> "📹"
            "camera_live" -> "📷"
            else -> "🖥️"
        }
        findViewById<TextView>(R.id.txtRcTitle).text = "$titlePrefix $targetName"

        btnSessionControl = findViewById(R.id.btnSessionControl)
        btnSessionViewOnly = findViewById(R.id.btnSessionViewOnly)
        btnPreBgm = findViewById(R.id.btnPreBgm)
        btnPreMic = findViewById(R.id.btnPreMic)
        btnPreCam = findViewById(R.id.btnPreCam)
        btnModeSmooth = findViewById(R.id.btnModeSmooth)
        btnModeQuality = findViewById(R.id.btnModeQuality)
        btnRes540 = findViewById(R.id.btnRes540)
        btnRes720 = findViewById(R.id.btnRes720)
        btnRes1080 = findViewById(R.id.btnRes1080)
        btnResNative = findViewById(R.id.btnResNative)
        btnFps30 = findViewById(R.id.btnFps30)
        btnFps60 = findViewById(R.id.btnFps60)
        btnFps120 = findViewById(R.id.btnFps120)

        btnLiveMode = findViewById(R.id.btnLiveMode)
        btnLivePointer = findViewById(R.id.btnLivePointer)
        btnLiveShot = findViewById(R.id.btnLiveShot)
        btnLiveBgm = findViewById(R.id.btnLiveBgm)
        btnLiveMic = findViewById(R.id.btnLiveMic)
        btnLiveCam = findViewById(R.id.btnLiveCam)
        btnLiveCamFlip = findViewById(R.id.btnLiveCamFlip)

        loadDevicePrefs()
        if (isCameraLive()) {
            liveCamFacing = getSharedPreferences("linkerdroid_rtc_devices", MODE_PRIVATE)
                .getString("dev_${targetId}_liveCamFacing", liveCamFacing) ?: liveCamFacing
        }
        externalCallBlocked = CallStateGuard.isExternalCallActive(this, false)

        if (isCameraLive()) {
            bgmEnabled = false; micEnabled = false; camEnabled = false; viewOnlyMode = true
            btnOpenSetup.visibility = View.GONE
            liveCallToolbar.visibility = View.GONE
            rcControlBars.visibility = View.GONE
            cameraLiveBars.visibility = View.VISIBLE
        } else if (isCallOnly()) {
            bgmEnabled = false; micEnabled = true
            camEnabled = (sessionMode == "video_call")
            viewOnlyMode = true
            btnOpenSetup.visibility = View.GONE
            btnLiveMode.visibility = View.GONE
            btnLivePointer.visibility = View.GONE
            btnLiveShot.visibility = View.GONE
            btnLiveBgm.visibility = View.GONE
        }

        // 相手の表示中アプリ＆ブラウザURLをリアルタイム購読
        subscribeTargetForegroundInfo()
        btnRcOpenFgUrl.setOnClickListener {
            if (currentFgUrl.isNotBlank()) {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(currentFgUrl))) } catch (_: Throwable) {}
            }
        }

        // ライブカメラ専用ボタン
        findViewById<Button>(R.id.btnCamLiveFlip).setOnClickListener {
            liveCamFacing = if (liveCamFacing == "back") "front" else "back"
            getSharedPreferences("linkerdroid_rtc_devices", MODE_PRIVATE).edit().putString("dev_${targetId}_liveCamFacing", liveCamFacing).apply()
            sendControl(JSONObject().put("type", "cam_flip"), null, emptyMap())
            Toast.makeText(this, "🔄 カメラを切り替えました (${if (liveCamFacing == "front") "前面" else "背面"})", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnCamLiveSnap).setOnClickListener { captureLiveFrameAndSave(saveToGallery = false) }

        WebRtcCore.ensureInit(this)
        val eglCtx = WebRtcCore.eglBase(this).eglBaseContext

        surfaceView.init(eglCtx, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                runOnUiThread {
                    if (sessionMode != "voice_call") txtHint.visibility = View.GONE
                    txtStatus.text = "🟢 映像受信開始！"
                    updateSurfaceLayout()
                }
            }
            override fun onFrameResolutionChanged(w: Int, h: Int, rotation: Int) {
                if (rotation == 90 || rotation == 270) { videoW = h; videoH = w } else { videoW = w; videoH = h }
                runOnUiThread { updateSurfaceLayout() }
            }
        })
        surfaceView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        surfaceView.setEnableHardwareScaler(false)

        try {
            surfaceHostCam.init(eglCtx, null)
            surfaceHostCam.setZOrderMediaOverlay(true)
            surfaceHostCam.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
        } catch (_: Throwable) {}

        surfaceHostCam.setOnClickListener {
            pipExpanded = !pipExpanded
            val d = resources.displayMetrics.density
            val lp = surfaceHostCam.layoutParams
            lp.width = ((if (pipExpanded) 170 else 108) * d).toInt()
            lp.height = ((if (pipExpanded) 235 else 148) * d).toInt()
            surfaceHostCam.layoutParams = lp
        }

        screenContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateSurfaceLayout() }

        btnSessionControl.setOnClickListener { viewOnlyMode = false; saveDevicePrefs(); refreshSetupUi(); refreshLiveBars() }
        btnSessionViewOnly.setOnClickListener { viewOnlyMode = true; saveDevicePrefs(); refreshSetupUi(); refreshLiveBars() }
        btnPreBgm.setOnClickListener { bgmEnabled = !bgmEnabled; bgmPlayer.muted = !bgmEnabled; saveDevicePrefs(); refreshSetupUi(); refreshLiveBars() }
        btnPreMic.setOnClickListener {
            if (externalCallBlocked) return@setOnClickListener Toast.makeText(this, "📞 他アプリ通話中はマイクを使えません", Toast.LENGTH_SHORT).show()
            if (!micEnabled && !hasPerm(Manifest.permission.RECORD_AUDIO)) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 401); return@setOnClickListener
            }
            micEnabled = !micEnabled; saveDevicePrefs(); refreshSetupUi(); refreshLiveBars()
        }
        btnPreCam.setOnClickListener {
            if (externalCallBlocked) return@setOnClickListener Toast.makeText(this, "📞 他アプリ通話中はカメラを使えません", Toast.LENGTH_SHORT).show()
            if (!camEnabled && !hasPerm(Manifest.permission.CAMERA)) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 402); return@setOnClickListener
            }
            camEnabled = !camEnabled; saveDevicePrefs(); refreshSetupUi(); refreshLiveBars()
        }

        findViewById<Button>(R.id.btnPreSmooth).setOnClickListener { applySelection("smooth", 720, 60) }
        findViewById<Button>(R.id.btnPreSharp).setOnClickListener { applySelection("quality", 1080, 30) }
        findViewById<Button>(R.id.btnPreMax).setOnClickListener { applySelection("smooth", 1440, 120) }
        findViewById<Button>(R.id.btnPreEco).setOnClickListener { applySelection("smooth", 540, 30) }

        btnModeSmooth.setOnClickListener { selPriority = "smooth"; saveDevicePrefs(); refreshSetupUi() }
        btnModeQuality.setOnClickListener { selPriority = "quality"; saveDevicePrefs(); refreshSetupUi() }
        btnRes540.setOnClickListener { selShortSide = 540; saveDevicePrefs(); refreshSetupUi() }
        btnRes720.setOnClickListener { selShortSide = 720; saveDevicePrefs(); refreshSetupUi() }
        btnRes1080.setOnClickListener { selShortSide = 1080; saveDevicePrefs(); refreshSetupUi() }
        btnResNative.setOnClickListener { selShortSide = 1440; saveDevicePrefs(); refreshSetupUi() }
        btnFps30.setOnClickListener { selFps = 30; saveDevicePrefs(); refreshSetupUi() }
        btnFps60.setOnClickListener { selFps = 60; saveDevicePrefs(); refreshSetupUi() }
        btnFps120.setOnClickListener { selFps = 120; saveDevicePrefs(); refreshSetupUi() }

        findViewById<Button>(R.id.btnStartConnect).setOnClickListener {
            saveDevicePrefs()
            hostNeedsVoice = false
            hostNeedsCam = false
            setupOverlay.visibility = View.GONE
            refreshLiveBars()
            startWebRtcSession()
        }

        btnLiveMode.setOnClickListener {
            viewOnlyMode = !viewOnlyMode
            saveDevicePrefs()
            refreshLiveBars()
            Toast.makeText(this, if (viewOnlyMode) "👀 見るだけモード（タップで赤ポインター）" else "🎮 遠隔操作モード", Toast.LENGTH_SHORT).show()
        }
        btnLivePointer.setOnClickListener {
            pointerMode = !pointerMode
            refreshLiveBars()
            Toast.makeText(this, if (pointerMode) "🔴 レーザーポインターON（画面タップで相手画面に指示）" else "ポインターOFF", Toast.LENGTH_SHORT).show()
        }
        btnLiveShot.setOnClickListener { captureLiveFrameAndSave(saveToGallery = true) }

        btnLiveBgm.setOnClickListener {
            bgmEnabled = !bgmEnabled
            bgmPlayer.muted = !bgmEnabled
            saveDevicePrefs()
            sendControl(JSONObject().put("type", "bgm_pref").put("enabled", bgmEnabled), null, emptyMap())
            refreshLiveBars()
        }
        btnLiveMic.setOnClickListener {
            if (externalCallBlocked) return@setOnClickListener Toast.makeText(this, "📞 他アプリ通話中はマイクを使えません", Toast.LENGTH_SHORT).show()
            if (!micEnabled && !hasPerm(Manifest.permission.RECORD_AUDIO)) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 401); return@setOnClickListener
            }
            micEnabled = !micEnabled
            saveDevicePrefs()
            refreshLiveBars()
            if (peerConnection != null) {
                if (isCallOnly()) {
                    try { viewerAudioTrack?.setEnabled(micEnabled) } catch (_: Throwable) {}
                } else if (micEnabled && !ownVoiceActive) {
                    Toast.makeText(this, "🎤 通話音声を接続中...", Toast.LENGTH_SHORT).show()
                    startWebRtcSession()
                } else if (!micEnabled && ownVoiceActive && !hostNeedsVoice) {
                    Toast.makeText(this, "🔇 通話OFF（高音質BGMモードへ復帰）", Toast.LENGTH_SHORT).show()
                    startWebRtcSession()
                } else {
                    try { viewerAudioTrack?.setEnabled(micEnabled) } catch (_: Throwable) {}
                }
            }
        }
        btnLiveCam.setOnClickListener {
            if (externalCallBlocked) return@setOnClickListener Toast.makeText(this, "📞 他アプリ通話中はカメラを使えません", Toast.LENGTH_SHORT).show()
            if (!camEnabled && !hasPerm(Manifest.permission.CAMERA)) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 402); return@setOnClickListener
            }
            camEnabled = !camEnabled
            saveDevicePrefs()
            if (sessionMode == "voice_call" && camEnabled) sessionMode = "video_call"
            refreshLiveBars()
            if (peerConnection != null) {
                if (camEnabled) {
                    Toast.makeText(this, "📷 カメラを接続中...", Toast.LENGTH_SHORT).show()
                    startWebRtcSession()
                } else {
                    try { viewerCamSender?.setTrack(null, false) } catch (_: Throwable) {}
                    try { viewerCamSession?.videoTrack?.removeSink(surfaceHostCam) } catch (_: Throwable) {}
                    viewerCamSession?.stop(); viewerCamSession = null
                    sendControl(JSONObject().put("type", "viewer_cam").put("enabled", false), null, emptyMap())
                    refreshLiveBars()
                }
            }
        }
        btnLiveCamFlip.setOnClickListener {
            camFront = !camFront
            saveDevicePrefs()
            viewerCamSession?.switchCamera()
        }

        findViewById<Button>(R.id.btnRcClose).setOnClickListener { finish() }
        btnOpenSetup.setOnClickListener {
            notifyLeaveAndClose()
            txtHint.visibility = View.GONE
            surfaceHostCam.visibility = View.GONE
            privacyOverlay.visibility = View.GONE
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
        findViewById<Button>(R.id.btnRcVolDown).setOnClickListener {
            sendControl(JSONObject().put("type", "vol_adjust").put("stream", "media").put("dir", "down"), "adjust_volume", mapOf("stream" to "media", "dir" to "down"))
        }
        findViewById<Button>(R.id.btnRcVolUp).setOnClickListener {
            sendControl(JSONObject().put("type", "vol_adjust").put("stream", "media").put("dir", "up"), "adjust_volume", mapOf("stream" to "media", "dir" to "up"))
        }

        val editInput = findViewById<EditText>(R.id.editRcInput)
        findViewById<Button>(R.id.btnRcSendText).setOnClickListener {
            if (!isControlActive()) return@setOnClickListener Toast.makeText(this, "見る専モードのため入力不可", Toast.LENGTH_SHORT).show()
            val txt = editInput.text.toString()
            if (txt.isNotEmpty()) {
                sendControl(JSONObject().put("type", "text").put("text", txt), "remote_text", mapOf("text" to txt))
                editInput.setText("")
            }
        }
        findViewById<Button>(R.id.btnRcSendUrl).setOnClickListener {
            var u = editInput.text.toString().trim()
            if (u.isEmpty()) return@setOnClickListener Toast.makeText(this, "URLを入力してください", Toast.LENGTH_SHORT).show()
            if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
            sendFirestoreCommand("open_url", mapOf("url" to u))
            editInput.setText("")
            Toast.makeText(this, "🌐 相手スマホでURLを開きました", Toast.LENGTH_SHORT).show()
        }

        surfaceView.setOnTouchListener { _, event ->
            val vw = surfaceView.width.toFloat(); val vh = surfaceView.height.toFloat()
            if (vw <= 1f || vh <= 1f || isCallOnly() || isCameraLive()) return@setOnTouchListener true
            val rx = (event.x / vw).coerceIn(0f, 1f)
            val ry = (event.y / vh).coerceIn(0f, 1f)

            // 見る専 or ポインターON時はレーザーポインターを送信（相手操作は一切しない）
            val usePointer = pointerMode || !isControlActive()
            if (usePointer) {
                if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_UP) {
                    val lbl = myViewerName()
                    showLocalPointer(rx, ry, lbl)
                    sendControl(
                        JSONObject().put("type", "pointer").put("x", rx.toDouble()).put("y", ry.toDouble()).put("label", lbl),
                        "remote_pointer",
                        mapOf("x" to rx, "y" to ry, "label" to lbl)
                    )
                }
                return@setOnTouchListener true
            }

            when (event.action) {
                MotionEvent.ACTION_DOWN -> { downX = event.x; downY = event.y; downRx = rx; downRy = ry; downTime = System.currentTimeMillis() }
                MotionEvent.ACTION_UP -> {
                    val dist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                    if (dist < 22.0) {
                        sendControl(JSONObject().put("type", "tap").put("x", rx.toDouble()).put("y", ry.toDouble()), "remote_tap", mapOf("x" to rx, "y" to ry))
                    } else {
                        val dur = (System.currentTimeMillis() - downTime).coerceIn(80L, 900L)
                        sendControl(
                            JSONObject().put("type", "swipe").put("x1", downRx.toDouble()).put("y1", downRy.toDouble()).put("x2", rx.toDouble()).put("y2", ry.toDouble()).put("duration", dur),
                            "remote_swipe", mapOf("x1" to downRx, "y1" to downRy, "x2" to rx, "y2" to ry, "duration" to dur)
                        )
                    }
                }
            }
            true
        }

        if (isCameraLive()) {
            setupOverlay.visibility = View.GONE
            startWebRtcSession()
        } else if (isCallOnly()) {
            setupOverlay.visibility = View.GONE
            refreshLiveBars()
            val needPerms = mutableListOf<String>()
            if (!hasPerm(Manifest.permission.RECORD_AUDIO)) needPerms.add(Manifest.permission.RECORD_AUDIO)
            if (sessionMode == "video_call" && !hasPerm(Manifest.permission.CAMERA)) needPerms.add(Manifest.permission.CAMERA)
            if (needPerms.isNotEmpty()) ActivityCompat.requestPermissions(this, needPerms.toTypedArray(), 403)
            else startWebRtcSession()
        } else {
            setupOverlay.visibility = View.VISIBLE
            refreshSetupUi()
            refreshLiveBars()
        }
        mainHandler.postDelayed(callGuardRunnable, 1200L)
    }

    private fun subscribeTargetForegroundInfo() {
        val uid = auth.currentUser?.uid ?: return
        if (targetId.isBlank() || isCameraLive()) return
        targetDeviceListener = db.collection("users").document(uid).collection("devices").document(targetId)
            .addSnapshotListener { snap, _ ->
                if (snap == null || !snap.exists()) return@addSnapshotListener
                val appName = snap.getString("currentAppName") ?: ""
                val url = snap.getString("currentBrowserUrl") ?: ""
                val priv = snap.getBoolean("privacyMode") == true
                currentFgUrl = url
                runOnUiThread {
                    if (priv != hostPrivacyOn) {
                        hostPrivacyOn = priv
                        privacyOverlay.visibility = if (priv && !isCallOnly() && !isCameraLive()) View.VISIBLE else View.GONE
                    }
                    if (appName.isNotBlank() || url.isNotBlank()) {
                        barRcForeground.visibility = View.VISIBLE
                        txtRcForegroundApp.text = if (url.isNotBlank()) "📱 $appName ｜ 🌐 $url" else "📱 表示中: $appName"
                        btnRcOpenFgUrl.visibility = if (url.isNotBlank()) View.VISIBLE else View.GONE
                    } else {
                        barRcForeground.visibility = View.GONE
                    }
                }
            }
    }

    private fun showLocalPointer(rx: Float, ry: Float, label: String) {
        runOnUiThread {
            val sx = surfaceView.left + surfaceView.width * rx
            val sy = surfaceView.top + surfaceView.height * ry
            txtRemotePointer.text = "🔴 ${label.ifBlank { "ここ" }}"
            txtRemotePointer.visibility = View.VISIBLE
            txtRemotePointer.post {
                val tx = (sx - txtRemotePointer.width / 2f).coerceIn(0f, (screenContainer.width - txtRemotePointer.width).coerceAtLeast(0).toFloat())
                val ty = (sy - txtRemotePointer.height / 2f).coerceIn(0f, (screenContainer.height - txtRemotePointer.height).coerceAtLeast(0).toFloat())
                txtRemotePointer.x = tx
                txtRemotePointer.y = ty
            }
            hidePointerRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable { txtRemotePointer.visibility = View.GONE }
            hidePointerRunnable = r
            mainHandler.postDelayed(r, 2500L)
        }
    }

    // ライブカメラシャッター(Firestore保存) または 画面共有ワンタップスクショ(端末ギャラリー保存)
    private fun captureLiveFrameAndSave(saveToGallery: Boolean) {
        val uid = auth.currentUser?.uid ?: return
        if (remoteScreenTrack == null) {
            Toast.makeText(this, "映像の受信待ちです", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, if (saveToGallery) "📸 スクショ保存中..." else "📸 シャッター撮影中...", Toast.LENGTH_SHORT).show()
        var handled = false
        val listener = object : EglRenderer.FrameListener {
            override fun onFrame(bitmap: Bitmap?) {
                if (handled) return
                handled = true
                mainHandler.post { try { surfaceView.removeFrameListener(this) } catch (_: Throwable) {} }
                val bmp = bitmap ?: return
                try {
                    if (saveToGallery) {
                        val fileName = "LinkerDroid_${System.currentTimeMillis()}.png"
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val cv = ContentValues().apply {
                                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/LinkerDroid")
                            }
                            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
                            if (uri != null) {
                                contentResolver.openOutputStream(uri)?.use { os -> bmp.compress(Bitmap.CompressFormat.PNG, 100, os) }
                            }
                        } else {
                            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "LinkerDroid").apply { mkdirs() }
                            FileOutputStream(File(dir, fileName)).use { os -> bmp.compress(Bitmap.CompressFormat.PNG, 100, os) }
                        }
                        runOnUiThread { Toast.makeText(this@RemoteControlActivity, "✅ スクショを端末に保存しました！(Pictures/LinkerDroid)", Toast.LENGTH_LONG).show() }
                    } else {
                        val out = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 78, out)
                        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                        val dataUrl = "data:image/jpeg;base64,$b64"
                        db.collection("users").document(uid).collection("camera_snaps").add(
                            mapOf("facing" to liveCamFacing, "deviceName" to targetName, "imageData" to dataUrl, "createdAt" to FieldValue.serverTimestamp())
                        ).addOnSuccessListener {
                            runOnUiThread { Toast.makeText(this@RemoteControlActivity, "✅ 写真を保存しました！（Web＆アプリ両方で確認可）", Toast.LENGTH_SHORT).show() }
                        }.addOnFailureListener { e ->
                            runOnUiThread { Toast.makeText(this@RemoteControlActivity, "保存失敗: ${e.message}", Toast.LENGTH_SHORT).show() }
                        }
                    }
                } catch (t: Throwable) {
                    runOnUiThread { Toast.makeText(this@RemoteControlActivity, "保存失敗: ${t.message}", Toast.LENGTH_SHORT).show() }
                }
            }
        }
        try { surfaceView.addFrameListener(listener, 1.0f) }
        catch (t: Throwable) { Toast.makeText(this, "撮影初期化エラー: ${t.message}", Toast.LENGTH_SHORT).show() }
    }

    private fun prefKey(name: String) = "dev_${targetId}_$name"

    private fun loadDevicePrefs() {
        val sp = getSharedPreferences("linkerdroid_rtc_devices", MODE_PRIVATE)
        val legacy = getSharedPreferences("linkerdroid_rtc", MODE_PRIVATE)
        selPriority = sp.getString(prefKey("priority"), null) ?: legacy.getString("priority", "smooth") ?: "smooth"
        selShortSide = sp.getInt(prefKey("shortSide"), legacy.getInt("shortSide", 720))
        selFps = sp.getInt(prefKey("fps"), legacy.getInt("fps", 60))
        viewOnlyMode = sp.getBoolean(prefKey("viewOnly"), legacy.getBoolean("viewOnly", false))
        bgmEnabled = sp.getBoolean(prefKey("bgmEnabled"), legacy.getBoolean("bgmEnabled", true))
        micEnabled = sp.getBoolean(prefKey("micEnabled"), false)
        camEnabled = sp.getBoolean(prefKey("camEnabled"), false)
        camFront = sp.getBoolean(prefKey("camFront"), true)
    }

    private fun saveDevicePrefs() {
        if (isCallOnly() || isCameraLive() || targetId.isBlank()) return
        getSharedPreferences("linkerdroid_rtc_devices", MODE_PRIVATE).edit()
            .putString(prefKey("priority"), selPriority)
            .putInt(prefKey("shortSide"), selShortSide)
            .putInt(prefKey("fps"), selFps)
            .putBoolean(prefKey("viewOnly"), viewOnlyMode)
            .putBoolean(prefKey("bgmEnabled"), bgmEnabled)
            .putBoolean(prefKey("micEnabled"), micEnabled)
            .putBoolean(prefKey("camEnabled"), camEnabled)
            .putBoolean(prefKey("camFront"), camFront)
            .apply()
    }

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
    private fun isControlActive() = !isCallOnly() && !isCameraLive() && !viewOnlyMode && hostAllowsRemote

    private fun showStep(status: String, hint: String) {
        runOnUiThread {
            txtStatus.text = status
            txtHint.visibility = View.VISIBLE
            txtHint.text = hint
        }
    }

    private fun updateSurfaceLayout() {
        val cw = screenContainer.width; val ch = screenContainer.height
        if (cw <= 0 || ch <= 0 || videoW <= 0 || videoH <= 0) return
        val ca = cw.toFloat() / ch.toFloat(); val va = videoW.toFloat() / videoH.toFloat()
        val tw: Int; val th: Int
        if (va > ca) { tw = cw; th = (cw / va).toInt().coerceAtLeast(1) }
        else { th = ch; tw = (ch * va).toInt().coerceAtLeast(1) }
        val lp = surfaceView.layoutParams
        if (lp.width != tw || lp.height != th) { lp.width = tw; lp.height = th; surfaceView.layoutParams = lp }
    }

    private fun applySelection(priority: String, shortSide: Int, fps: Int) {
        selPriority = priority; selShortSide = shortSide; selFps = fps
        saveDevicePrefs()
        refreshSetupUi()
    }

    private fun styleBtn(btn: Button, active: Boolean, activeColor: String = "#38BDF8") {
        btn.backgroundTintList = ColorStateList.valueOf(Color.parseColor(if (active) activeColor else "#1E293B"))
        btn.setTextColor(Color.parseColor(if (active) "#06101F" else "#E2E8F0"))
    }

    private fun refreshSetupUi() {
        styleBtn(btnSessionControl, !viewOnlyMode)
        styleBtn(btnSessionViewOnly, viewOnlyMode, "#A855F7")
        btnPreBgm.text = if (bgmEnabled) "🔊 BGM:ON" else "🔇 BGM:OFF"
        styleBtn(btnPreBgm, bgmEnabled, "#10B981")

        btnPreMic.text = if (externalCallBlocked) "📞通話中" else if (micEnabled) "🎤 マイク:ON" else "🎤 マイク:OFF"
        styleBtn(btnPreMic, !externalCallBlocked && micEnabled, "#10B981")
        btnPreCam.text = if (externalCallBlocked) "📞通話中" else if (camEnabled) "📷 カメラ:ON" else "📷 カメラ:OFF"
        styleBtn(btnPreCam, !externalCallBlocked && camEnabled, "#10B981")

        styleBtn(btnModeSmooth, selPriority == "smooth")
        styleBtn(btnModeQuality, selPriority == "quality")
        styleBtn(btnRes540, selShortSide == 540)
        styleBtn(btnRes720, selShortSide == 720)
        styleBtn(btnRes1080, selShortSide == 1080)
        styleBtn(btnResNative, selShortSide >= 1440)
        styleBtn(btnFps30, selFps == 30)
        styleBtn(btnFps60, selFps == 60)
        styleBtn(btnFps120, selFps == 120)

        val ctlLabel = if (viewOnlyMode) "👀 見るだけ(ポインター可)" else "🎮 遠隔操作"
        val resLabel = if (selShortSide >= 1440) "原寸" else "${selShortSide}p"
        val note = if (externalCallBlocked) "\n📞 他アプリ通話中のためマイク・カメラ自動ロック中" else ""
        txtSetupSummary.text = "$ctlLabel / $resLabel ${selFps}fps / BGM:${if (bgmEnabled) "ON" else "OFF"} / 🎤:${if (micEnabled) "ON" else "OFF"} / 📷:${if (camEnabled) "ON" else "OFF"}$note"
    }

    private fun refreshLiveBars() {
        if (isCameraLive()) {
            rcControlBars.visibility = View.GONE
            liveCallToolbar.visibility = View.GONE
            cameraLiveBars.visibility = View.VISIBLE
            surfaceHostCam.visibility = View.GONE
            return
        }
        val active = isControlActive()
        rcControlBars.visibility = if (isCallOnly()) View.GONE else View.VISIBLE
        btnLiveMode.text = if (!hostAllowsRemote) "🔒見る専" else if (viewOnlyMode) "👀見る専" else "🎮操作"
        styleBtn(btnLiveMode, active && !pointerMode)

        btnLivePointer.text = if (pointerMode || !active) "🔴指す中" else "🔴指す"
        styleBtn(btnLivePointer, pointerMode || !active, "#F43F5E")

        styleBtn(btnLiveShot, true, "#F59E0B")

        btnLiveBgm.text = if (bgmEnabled) "🔊BGM" else "🔇BGM"
        styleBtn(btnLiveBgm, bgmEnabled, "#10B981")

        btnLiveMic.text = if (externalCallBlocked) "📞通話" else if (micEnabled) "🎤ON" else "🎤静音"
        styleBtn(btnLiveMic, !externalCallBlocked && micEnabled, "#10B981")

        btnLiveCam.text = if (externalCallBlocked) "📞通話" else if (camEnabled) "📷ON" else "📷OFF"
        styleBtn(btnLiveCam, !externalCallBlocked && camEnabled, "#10B981")
        btnLiveCamFlip.visibility = if (!externalCallBlocked && camEnabled) View.VISIBLE else View.GONE

        val showPip = if (isCallOnly()) (camEnabled && viewerCamSession?.videoTrack != null) else (hostCamVisible && setupOverlay.visibility != View.VISIBLE)
        surfaceHostCam.visibility = if (showPip) View.VISIBLE else View.GONE
    }

    private fun requestMaxRefreshRate() {
        try {
            val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else @Suppress("DEPRECATION") windowManager.defaultDisplay
            val cur = disp?.mode ?: return
            val best = disp.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }.maxByOrNull { it.refreshRate } ?: return
            val lp = window.attributes; lp.preferredDisplayModeId = best.modeId; lp.preferredRefreshRate = best.refreshRate; window.attributes = lp
        } catch (_: Throwable) {}
    }

    private fun startWebRtcSession() {
        try { startWebRtcSessionInternal() }
        catch (t: Throwable) { showStep("🔴 接続エラー", "初期化エラー: ${t.message}") }
    }

    private fun routeRemoteVideoTrack(vt: VideoTrack, streamId: String? = null, mid: String? = null) {
        val tid = try { vt.id() } catch (_: Throwable) { "" }
        runOnUiThread {
            if (isCallOnly() || isCameraLive()) {
                attachScreenTrack(vt)
                return@runOnUiThread
            }
            val isCam = (mid == "1") || (streamId == "ld_hcam") || tid.startsWith("ld_cam_")
            val isScreen = (mid == "0") || (streamId == "ld_stream") || tid.startsWith("ld_screen")
            if (isCam) {
                attachHostCamTrack(vt)
                hostCamVisible = true
                refreshLiveBars()
            } else if (isScreen || remoteScreenTrack == null) {
                attachScreenTrack(vt)
            } else {
                attachHostCamTrack(vt)
                hostCamVisible = true
                refreshLiveBars()
            }
        }
    }

    private fun startWebRtcSessionInternal() {
        closeSession()
        val uid = auth.currentUser?.uid ?: return
        val sessionId = "s_${System.currentTimeMillis()}"
        activeSessionId = sessionId
        val sessionRef = db.collection("users").document(uid)
            .collection("devices").document(targetId)
            .collection("webrtc").document(sessionId)

        externalCallBlocked = CallStateGuard.isExternalCallActive(this, false)
        if (externalCallBlocked) {
            hostNeedsVoice = false
            if (isCallOnly()) {
                showStep("📞 他アプリ通話中", "別のアプリで通話中のため開始できません")
                return
            }
        }

        val wantVoice = !isCameraLive() && !externalCallBlocked && (isCallOnly() || micEnabled || hostNeedsVoice)
        val wantCam = !isCameraLive() && !externalCallBlocked && (sessionMode == "video_call" || camEnabled || hostNeedsCam)
        ownVoiceActive = wantVoice
        CallStateGuard.applySpeakerIfVoiceCall(this, wantVoice, externalCallBlocked)

        if (!isCallOnly() && !isCameraLive()) {
            bgmPlayer.muted = !bgmEnabled
            bgmPlayer.start()
        }
        refreshLiveBars()

        val initTitle = when (sessionMode) {
            "voice_call" -> "📞 音声通話を発信中..."
            "video_call" -> "📹 ビデオ通話を発信中..."
            "camera_live" -> "📷 リアルタイムカメラ接続中..."
            else -> "🔄 ①接続準備 (${if (selShortSide >= 1440) "原寸" else "${selShortSide}p"} ${selFps}fps)"
        }
        showStep(initTitle, "相手スマホへ接続要求を送信しています...")

        val factory = WebRtcCore.factory(this)
        val pc = factory.createPeerConnection(WebRtcCore.createRtcConfig(), object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                runOnUiThread {
                    when (s) {
                        PeerConnection.IceConnectionState.CHECKING -> txtStatus.text = "🔄 ③P2P経路を探索中..."
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            callStartedAt = System.currentTimeMillis()
                            txtStatus.text = if (isCallOnly()) "🟢 通話接続完了！" else "🟢 映像受信待機中..."
                            prevBytes = 0L; prevStatsTime = 0L
                            mainHandler.removeCallbacks(statsRunnable)
                            mainHandler.postDelayed(statsRunnable, 1000L)
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED -> txtStatus.text = "🟡 再接続中..."
                        PeerConnection.IceConnectionState.FAILED -> showStep("🔴 接続失敗", "P2P通信が成立しませんでした。右上の🔄を押してください。")
                        else -> {}
                    }
                }
            }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidate(c: IceCandidate?) {
                c ?: return
                sessionRef.collection("viewerCandidates").add(mapOf("sdpMid" to c.sdpMid, "sdpMLineIndex" to c.sdpMLineIndex, "candidate" to c.sdp))
            }
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onAddStream(s: MediaStream?) {
                s?.videoTracks?.firstOrNull()?.let { routeRemoteVideoTrack(it, s.id, null) }
                s?.audioTracks?.firstOrNull()?.let { at -> try { at.setEnabled(true); at.setVolume(1.5) } catch (_: Throwable) {} }
            }
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver?, ms: Array<out MediaStream>?) {
                when (val trk = r?.track()) {
                    is VideoTrack -> routeRemoteVideoTrack(trk, ms?.firstOrNull()?.id, null)
                    is AudioTrack -> try { trk.setEnabled(true); trk.setVolume(1.5) } catch (_: Throwable) {}
                }
            }
            override fun onTrack(transceiver: RtpTransceiver?) {
                try {
                    val mid = try { transceiver?.mid } catch (_: Throwable) { null }
                    when (val trk = transceiver?.receiver?.track()) {
                        is VideoTrack -> routeRemoteVideoTrack(trk, null, mid)
                        is AudioTrack -> try { trk.setEnabled(true); trk.setVolume(1.5) } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {}
            }
        }) ?: run {
            showStep("🔴 初期化失敗", "PeerConnectionの作成に失敗しました")
            return
        }
        peerConnection = pc

        if (!isCallOnly()) {
            pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))
        }

        if (wantCam) {
            if (camEnabled && hasPerm(Manifest.permission.CAMERA)) {
                val camSess = LiveCameraSession()
                val camTrack = camSess.start(this, camFront)
                if (camTrack != null) {
                    viewerCamSession = camSess
                    if (isCallOnly()) try { camTrack.addSink(surfaceHostCam) } catch (_: Throwable) {}
                    viewerCamSender = pc.addTrack(camTrack, listOf("ld_vcam"))
                    try {
                        val p = viewerCamSender?.parameters
                        p?.encodings?.forEach { it.maxBitrateBps = if (isCallOnly()) 1_800_000 else 900_000; it.maxFramerate = 24 }
                        if (p != null) viewerCamSender?.parameters = p
                    } catch (_: Throwable) {}
                } else {
                    runOnUiThread { Toast.makeText(this, "カメラ起動失敗: ${camSess.lastError ?: "不明"}", Toast.LENGTH_SHORT).show() }
                    viewerCamSender = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)).sender
                }
            } else {
                viewerCamSender = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)).sender
            }
            refreshLiveBars()
        }

        if (wantVoice) {
            if (micEnabled && hasPerm(Manifest.permission.RECORD_AUDIO)) {
                val aSrc = factory.createAudioSource(MediaConstraints())
                val aTrack = factory.createAudioTrack("ld_viewer_mic", aSrc)
                aTrack.setEnabled(true)
                viewerAudioSource = aSrc
                viewerAudioTrack = aTrack
                pc.addTrack(aTrack, listOf("ld_vaudio"))
            } else {
                pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))
            }
        }

        val ctrlDc = pc.createDataChannel("control", DataChannel.Init().apply { ordered = true })
        dataChannel = ctrlDc
        ctrlDc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(p0: Long) {}
            override fun onStateChange() {
                try {
                    if (ctrlDc.state() == DataChannel.State.OPEN) {
                        sendControl(JSONObject().put("type", "bgm_pref").put("enabled", bgmEnabled), null, emptyMap())
                        sendControl(JSONObject().put("type", "viewer_cam").put("enabled", camEnabled && viewerCamSession?.videoTrack != null), null, emptyMap())
                    }
                } catch (_: Throwable) {}
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                try {
                    val arr = ByteArray(buffer.data.remaining()); buffer.data.get(arr)
                    val j = JSONObject(String(arr, Charsets.UTF_8))
                    when (j.optString("type")) {
                        "host_kick" -> runOnUiThread {
                            Toast.makeText(this@RemoteControlActivity, "⛔ ${j.optString("reason", "相手側で接続が終了されました")}", Toast.LENGTH_LONG).show()
                            finish()
                        }
                        "host_remote_allowed" -> {
                            hostAllowsRemote = j.optBoolean("enabled", true)
                            runOnUiThread { refreshLiveBars() }
                        }
                        "privacy_mode" -> {
                            hostPrivacyOn = j.optBoolean("enabled", false)
                            runOnUiThread {
                                privacyOverlay.visibility = if (hostPrivacyOn && !isCallOnly() && !isCameraLive()) View.VISIBLE else View.GONE
                            }
                        }
                        "pointer" -> {
                            showLocalPointer(
                                j.optDouble("x", 0.5).toFloat(),
                                j.optDouble("y", 0.5).toFloat(),
                                j.optString("label", "")
                            )
                        }
                        "host_cam" -> {
                            hostCamVisible = j.optBoolean("enabled", false)
                            if (!hostCamVisible) hostNeedsCam = false
                            runOnUiThread { refreshLiveBars() }
                        }
                        "host_mic_off" -> {
                            hostNeedsVoice = false
                            if (!micEnabled && ownVoiceActive && !isCallOnly()) runOnUiThread { startWebRtcSession() }
                        }
                        "renegotiate" -> {
                            val reason = j.optString("reason")
                            if (reason == "host_mic" && !externalCallBlocked) hostNeedsVoice = true
                            if (reason == "host_cam" && !externalCallBlocked) hostNeedsCam = true
                            if (reason == "host_voice_off") hostNeedsVoice = false
                            runOnUiThread { startWebRtcSession() }
                        }
                    }
                } catch (_: Throwable) {}
            }
        })

        if (!isCallOnly() && !isCameraLive()) {
            val bgmDc = pc.createDataChannel("bgm", DataChannel.Init().apply { ordered = false; maxRetransmits = 0 })
            bgmChannel = bgmDc
            bgmDc.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(p0: Long) {}
                override fun onStateChange() {}
                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (!bgmEnabled || hostPrivacyOn) return
                    try {
                        val arr = ByteArray(buffer.data.remaining())
                        buffer.data.get(arr)
                        bgmPlayer.feed(arr)
                    } catch (_: Throwable) {}
                }
            })
        }

        pc.createOffer(
            sdpObserver(
                onCreateOk = { offer ->
                    pc.setLocalDescription(
                        sdpObserver(
                            onSetOk = {
                                sessionRef.set(
                                    mapOf("offer" to mapOf("type" to offer.type.canonicalForm(), "sdp" to offer.description), "status" to "offering", "createdAt" to FieldValue.serverTimestamp())
                                ).addOnSuccessListener {
                                    sendFirestoreCommand(
                                        "webrtc_join",
                                        mapOf(
                                            "sessionId" to sessionId,
                                            "shortSide" to selShortSide,
                                            "fps" to selFps,
                                            "priority" to selPriority,
                                            "wantBgm" to (!isCallOnly() && !isCameraLive() && bgmEnabled),
                                            "wantVoice" to wantVoice,
                                            "sessionMode" to sessionMode,
                                            "viewerName" to myViewerName(),
                                            "viewOnly" to viewOnlyMode,
                                            "passHash" to accessPassHash,
                                            "camFacing" to liveCamFacing
                                        )
                                    )
                                }.addOnFailureListener { e ->
                                    showStep("🔴 送信失敗", "Firestoreエラー: ${e.message}")
                                }
                            },
                            onFail = { err -> showStep("🔴 Offer適用失敗", err) }
                        ),
                        offer
                    )
                },
                onFail = { err -> showStep("🔴 Offer作成失敗", err) }
            ),
            MediaConstraints()
        )

        var answerApplied = false
        sessionListener = sessionRef.addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) return@addSnapshotListener
            val st = snap.getString("status")
            if (st == "auth_failed") {
                runOnUiThread {
                    Toast.makeText(this, "🔒 アクセスパスワードが違います。再認証してください。", Toast.LENGTH_LONG).show()
                    finish()
                }
                return@addSnapshotListener
            }
            if (st == "ended_by_host") {
                runOnUiThread {
                    Toast.makeText(this, "⛔ 相手側で接続が終了されました", Toast.LENGTH_LONG).show()
                    finish()
                }
                return@addSnapshotListener
            }
            if (st == "screen_share_off") {
                val err = snap.getString("error")
                val detail = if (!err.isNullOrBlank()) "\n(理由: $err)" else ""
                showStep("⚪ 相手の画面共有がOFF", "相手スマホの画面共有がOFFです$detail\n相手スマホで「🖥️ 画面共有ON」を押してから右上の 🔄 をタップしてください。")
                return@addSnapshotListener
            }
            if (st == "error") {
                showStep("🔴 相手スマホ側エラー", snap.getString("error") ?: "不明なエラー")
                return@addSnapshotListener
            }
            if (!answerApplied) {
                @Suppress("UNCHECKED_CAST")
                val ansSdp = (snap.get("answer") as? Map<String, Any>)?.get("sdp") as? String ?: return@addSnapshotListener
                answerApplied = true
                pc.setRemoteDescription(
                    sdpObserver(onFail = { err -> showStep("🔴 Answer適用失敗", err) }),
                    SessionDescription(SessionDescription.Type.ANSWER, ansSdp)
                )
            }
        }

        hostCandListener = sessionRef.collection("hostCandidates").addSnapshotListener { snaps, _ ->
            snaps?.documentChanges?.forEach { dc ->
                if (dc.type == DocumentChange.Type.ADDED) {
                    val d = dc.document
                    val mid = d.getString("sdpMid") ?: return@forEach
                    val idx = (d.getLong("sdpMLineIndex") ?: 0L).toInt()
                    val cand = d.getString("candidate") ?: return@forEach
                    try { pc.addIceCandidate(IceCandidate(mid, idx, cand)) } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun attachScreenTrack(track: VideoTrack) {
        if (remoteScreenTrack == track) return
        try { remoteScreenTrack?.removeSink(surfaceView) } catch (_: Throwable) {}
        remoteScreenTrack = track
        try { track.setEnabled(true); track.addSink(surfaceView) } catch (_: Throwable) {}
    }

    private fun attachHostCamTrack(track: VideoTrack) {
        if (remoteHostCamTrack == track) return
        try { remoteHostCamTrack?.removeSink(surfaceHostCam) } catch (_: Throwable) {}
        remoteHostCamTrack = track
        try { track.setEnabled(true); track.addSink(surfaceHostCam) } catch (_: Throwable) {}
    }

    private fun sendNav(action: String) {
        if (!isControlActive()) return Toast.makeText(this, "見る専モードのためナビ操作不可", Toast.LENGTH_SHORT).show()
        sendControl(JSONObject().put("type", "nav").put("action", action), "remote_nav", mapOf("action" to action))
    }

    private fun sendControl(dcJson: JSONObject, fsFallbackType: String?, fsPayload: Map<String, Any>) {
        try {
            val dc = dataChannel
            if (dc != null && dc.state() == DataChannel.State.OPEN) {
                if (dc.send(DataChannel.Buffer(ByteBuffer.wrap(dcJson.toString().toByteArray(Charsets.UTF_8)), false))) return
            }
        } catch (_: Throwable) {}
        if (fsFallbackType != null) sendFirestoreCommand(fsFallbackType, fsPayload)
    }

    private fun sendFirestoreCommand(type: String, payload: Map<String, Any>) {
        val uid = auth.currentUser?.uid ?: return
        val fullPayload = payload.toMutableMap()
        if (accessPassHash.isNotEmpty() && !fullPayload.containsKey("passHash")) fullPayload["passHash"] = accessPassHash
        if (!fullPayload.containsKey("viewerName")) fullPayload["viewerName"] = myViewerName()
        db.collection("users").document(uid).collection("devices").document(targetId).collection("commands")
            .add(mapOf("type" to type, "payload" to fullPayload, "status" to "pending", "createdAt" to FieldValue.serverTimestamp()))
    }

    private fun notifyLeaveAndClose() {
        val sid = activeSessionId
        if (sid.isNotEmpty()) {
            sendControl(JSONObject().put("type", "bye"), null, emptyMap())
            sendFirestoreCommand("webrtc_leave", mapOf("sessionId" to sid))
            activeSessionId = ""
        }
        closeSession()
    }

    private fun closeSession() {
        mainHandler.removeCallbacks(statsRunnable)
        sessionListener?.remove(); sessionListener = null
        hostCandListener?.remove(); hostCandListener = null
        try { remoteScreenTrack?.removeSink(surfaceView) } catch (_: Throwable) {}
        try { remoteHostCamTrack?.removeSink(surfaceHostCam) } catch (_: Throwable) {}
        try { viewerCamSession?.videoTrack?.removeSink(surfaceHostCam) } catch (_: Throwable) {}
        remoteScreenTrack = null; remoteHostCamTrack = null
        hostCamVisible = false
        callStartedAt = 0L
        val wasV = ownVoiceActive
        ownVoiceActive = false
        if (wasV) CallStateGuard.markOwnVoiceEnded()
        viewerCamSender = null
        viewerCamSession?.stop(); viewerCamSession = null
        try { viewerAudioTrack?.dispose() } catch (_: Throwable) {}
        try { viewerAudioSource?.dispose() } catch (_: Throwable) {}
        viewerAudioTrack = null; viewerAudioSource = null
        val oldDc = dataChannel; dataChannel = null
        val oldBgm = bgmChannel; bgmChannel = null
        try { oldDc?.close() } catch (_: Throwable) {}
        try { oldBgm?.close() } catch (_: Throwable) {}
        val oldPc = peerConnection; peerConnection = null
        try { oldPc?.close() } catch (_: Throwable) {}
        bgmPlayer.stop()
        CallStateGuard.applySpeakerIfVoiceCall(this, false, CallStateGuard.isExternalCallActive(this, false))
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

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 403) {
            if (hasPerm(Manifest.permission.RECORD_AUDIO)) {
                camEnabled = (sessionMode == "video_call" && hasPerm(Manifest.permission.CAMERA))
                startWebRtcSession()
            } else {
                Toast.makeText(this, "通話にはマイク権限が必要です", Toast.LENGTH_SHORT).show()
                finish()
            }
            return
        }
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        if (requestCode == 401) {
            micEnabled = true; saveDevicePrefs(); refreshSetupUi(); refreshLiveBars()
            if (peerConnection != null && setupOverlay.visibility != View.VISIBLE) startWebRtcSession()
        } else if (requestCode == 402) {
            camEnabled = true; saveDevicePrefs(); refreshSetupUi(); refreshLiveBars()
            if (peerConnection != null && setupOverlay.visibility != View.VISIBLE) startWebRtcSession()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(callGuardRunnable)
        hidePointerRunnable?.let { mainHandler.removeCallbacks(it) }
        targetDeviceListener?.remove(); targetDeviceListener = null
        notifyLeaveAndClose()
        try { surfaceView.release() } catch (_: Throwable) {}
        try { surfaceHostCam.release() } catch (_: Throwable) {}
        super.onDestroy()
    }
}
