package com.astetris.linkerdroid

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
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
    private lateinit var txtStatus: TextView
    private lateinit var txtHint: TextView
    private lateinit var setupOverlay: ScrollView
    private lateinit var txtSetupSummary: TextView
    private lateinit var rcTopBar: LinearLayout
    private lateinit var rcLiveBar: LinearLayout
    private lateinit var rcControlBars: LinearLayout
    private lateinit var rcTextBar: LinearLayout
    private lateinit var btnExitFullscreen: Button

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
    private lateinit var btnLiveBgm: Button
    private lateinit var btnLiveMic: Button
    private lateinit var btnLiveCam: Button
    private lateinit var btnLiveCamFlip: Button

    private var targetId = ""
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

    private var viewOnlyMode = false
    private var hostAllowsRemote = true
    private var hostCamVisible = false
    private var pipExpanded = false
    private var isFullscreenUi = false
    private var showTextBar = true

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

    private var downX = 0f; private var downY = 0f
    private var downRx = 0f; private var downRy = 0f
    private var downTime = 0L

    private val callGuardRunnable = object : Runnable {
        override fun run() {
            try {
                val blocked = CallStateGuard.isExternalCallActive(this@RemoteControlActivity, ownVoiceActive)
                if (blocked != externalCallBlocked) {
                    externalCallBlocked = blocked
                    if (blocked && (micEnabled || camEnabled || ownVoiceActive)) {
                        val hadVoice = ownVoiceActive
                        micEnabled = false; camEnabled = false; hostNeedsVoice = false
                        viewerCamSession?.stop(); viewerCamSession = null
                        try { viewerCamSender?.setTrack(null, false) } catch (_: Throwable) {}
                        try { viewerAudioTrack?.setEnabled(false) } catch (_: Throwable) {}
                        sendControl(JSONObject().put("type", "viewer_cam").put("enabled", false), null, emptyMap())
                        Toast.makeText(this@RemoteControlActivity, "📞 通話中のためマイク・カメラを自動停止しました", Toast.LENGTH_SHORT).show()
                        if (hadVoice && peerConnection != null) {
                            ownVoiceActive = false
                            startWebRtcSession()
                        }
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
                            val tag = if (isControlActive()) "🎮" else "👀"
                            val callTag = if (externalCallBlocked) "📞" else ""
                            txtStatus.text = String.format(Locale.US, "%s%s %dx%d | %dfps | %.1fMbps", tag, callTag, bestW, bestH, bestFps, mbps)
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
        val targetName = intent.getStringExtra("deviceName") ?: "Android"

        screenContainer = findViewById(R.id.screenContainer)
        surfaceView = findViewById(R.id.surfaceRemoteScreen)
        surfaceHostCam = findViewById(R.id.surfaceHostCam)
        txtStatus = findViewById(R.id.txtRcStatus)
        txtHint = findViewById(R.id.txtRcHint)
        setupOverlay = findViewById(R.id.setupOverlay)
        txtSetupSummary = findViewById(R.id.txtSetupSummary)
        rcTopBar = findViewById(R.id.rcTopBar)
        rcLiveBar = findViewById(R.id.rcLiveBar)
        rcControlBars = findViewById(R.id.rcControlBars)
        rcTextBar = findViewById(R.id.rcTextBar)
        btnExitFullscreen = findViewById(R.id.btnExitFullscreen)
        showTextBar = (resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE)
        findViewById<TextView>(R.id.txtRcTitle).text = "🖥️ $targetName"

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
        btnLiveBgm = findViewById(R.id.btnLiveBgm)
        btnLiveMic = findViewById(R.id.btnLiveMic)
        btnLiveCam = findViewById(R.id.btnLiveCam)
        btnLiveCamFlip = findViewById(R.id.btnLiveCamFlip)

        val prefs = getSharedPreferences("linkerdroid_rtc", MODE_PRIVATE)
        selPriority = prefs.getString("priority", "smooth") ?: "smooth"
        selShortSide = prefs.getInt("shortSide", 720)
        selFps = prefs.getInt("fps", 60)
        viewOnlyMode = prefs.getBoolean("viewOnly", false)
        bgmEnabled = prefs.getBoolean("bgmEnabled", true)
        externalCallBlocked = CallStateGuard.isExternalCallActive(this, false)

        WebRtcCore.ensureInit(this)
        val eglCtx = WebRtcCore.eglBase(this).eglBaseContext

        surfaceView.init(eglCtx, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                runOnUiThread {
                    txtHint.visibility = View.GONE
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

        btnSessionControl.setOnClickListener { viewOnlyMode = false; refreshSetupUi(); refreshLiveBars() }
        btnSessionViewOnly.setOnClickListener { viewOnlyMode = true; refreshSetupUi(); refreshLiveBars() }
        btnPreBgm.setOnClickListener { bgmEnabled = !bgmEnabled; bgmPlayer.muted = !bgmEnabled; refreshSetupUi(); refreshLiveBars() }
        btnPreMic.setOnClickListener {
            if (externalCallBlocked) return@setOnClickListener Toast.makeText(this, "📞 他アプリ通話中はマイクを使えません", Toast.LENGTH_SHORT).show()
            if (!micEnabled && !hasPerm(Manifest.permission.RECORD_AUDIO)) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 401); return@setOnClickListener
            }
            micEnabled = !micEnabled; refreshSetupUi(); refreshLiveBars()
        }
        btnPreCam.setOnClickListener {
            if (externalCallBlocked) return@setOnClickListener Toast.makeText(this, "📞 他アプリ通話中はカメラを使えません", Toast.LENGTH_SHORT).show()
            if (!camEnabled && !hasPerm(Manifest.permission.CAMERA)) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 402); return@setOnClickListener
            }
            camEnabled = !camEnabled; refreshSetupUi(); refreshLiveBars()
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
                .putBoolean("viewOnly", viewOnlyMode)
                .putBoolean("bgmEnabled", bgmEnabled)
                .apply()
            hostNeedsVoice = false
            hostNeedsCam = false
            setupOverlay.visibility = View.GONE
            refreshLiveBars()
            startWebRtcSession()
        }

        btnLiveMode.setOnClickListener {
            viewOnlyMode = !viewOnlyMode
            refreshLiveBars()
            Toast.makeText(this, if (viewOnlyMode) "👀 見るだけモード" else "🎮 遠隔操作モード", Toast.LENGTH_SHORT).show()
        }
        btnLiveBgm.setOnClickListener {
            bgmEnabled = !bgmEnabled
            bgmPlayer.muted = !bgmEnabled
            sendControl(JSONObject().put("type", "bgm_pref").put("enabled", bgmEnabled), null, emptyMap())
            refreshLiveBars()
        }
        btnLiveMic.setOnClickListener {
            if (externalCallBlocked) return@setOnClickListener Toast.makeText(this, "📞 他アプリ通話中はマイクを使えません", Toast.LENGTH_SHORT).show()
            if (!micEnabled && !hasPerm(Manifest.permission.RECORD_AUDIO)) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 401); return@setOnClickListener
            }
            micEnabled = !micEnabled
            refreshLiveBars()
            if (peerConnection != null) {
                if (micEnabled && !ownVoiceActive) {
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
            refreshLiveBars()
            if (peerConnection != null) {
                if (camEnabled) {
                    Toast.makeText(this, "📷 カメラを接続中...", Toast.LENGTH_SHORT).show()
                    startWebRtcSession()
                } else {
                    try { viewerCamSender?.setTrack(null, false) } catch (_: Throwable) {}
                    viewerCamSession?.stop(); viewerCamSession = null
                    sendControl(JSONObject().put("type", "viewer_cam").put("enabled", false), null, emptyMap())
                }
            }
        }
        btnLiveCamFlip.setOnClickListener {
            camFront = !camFront
            viewerCamSession?.switchCamera()
        }

        findViewById<Button>(R.id.btnRcClose).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnRcOpenSetup).setOnClickListener {
            closeSession()
            txtHint.visibility = View.GONE
            surfaceHostCam.visibility = View.GONE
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
        findViewById<Button>(R.id.btnVolDown).setOnClickListener { sendVolume("down") }
        findViewById<Button>(R.id.btnVolUp).setOnClickListener { sendVolume("up") }
        findViewById<Button>(R.id.btnToggleTextBar).setOnClickListener {
            showTextBar = !showTextBar
            refreshLiveBars()
        }
        findViewById<Button>(R.id.btnRcRotate).setOnClickListener {
            val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            requestedOrientation = if (isLand) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        findViewById<Button>(R.id.btnRcFullscreen).setOnClickListener { setFullscreenUi(true) }
        btnExitFullscreen.setOnClickListener { setFullscreenUi(false) }

        findViewById<Button>(R.id.btnNavWake).setOnClickListener {
            sendControl(JSONObject().put("type", "wake"), "wake_screen", emptyMap())
            Toast.makeText(this, "画面点灯コマンド送信", Toast.LENGTH_SHORT).show()
        }

        val editInput = findViewById<EditText>(R.id.editRcInput)
        findViewById<Button>(R.id.btnRcSendText).setOnClickListener {
            if (!isControlActive()) return@setOnClickListener
            val txt = editInput.text.toString()
            if (txt.isNotEmpty()) {
                sendControl(JSONObject().put("type", "text").put("text", txt), "remote_text", mapOf("text" to txt))
                editInput.setText("")
            }
        }

        surfaceView.setOnTouchListener { _, event ->
            if (!isControlActive()) return@setOnTouchListener true
            val vw = surfaceView.width.toFloat(); val vh = surfaceView.height.toFloat()
            if (vw <= 1f || vh <= 1f) return@setOnTouchListener true
            val rx = (event.x / vw).coerceIn(0f, 1f)
            val ry = (event.y / vh).coerceIn(0f, 1f)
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

        setupOverlay.visibility = View.VISIBLE
        refreshSetupUi()
        refreshLiveBars()
        mainHandler.postDelayed(callGuardRunnable, 1200L)
    }

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
    private fun isControlActive() = !viewOnlyMode && hostAllowsRemote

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

        val ctlLabel = if (viewOnlyMode) "👀 見るだけ" else "🎮 遠隔操作"
        val resLabel = if (selShortSide >= 1440) "原寸" else "${selShortSide}p"
        val note = if (externalCallBlocked) "\n📞 他アプリ通話中のためマイク・カメラ自動ロック中" else ""
        txtSetupSummary.text = "$ctlLabel / $resLabel ${selFps}fps / BGM:${if (bgmEnabled) "ON" else "OFF"} / 🎤:${if (micEnabled) "ON" else "OFF"} / 📷:${if (camEnabled) "ON" else "OFF"}$note"
    }

    private fun refreshLiveBars() {
        val active = isControlActive()
        rcTopBar.visibility = if (isFullscreenUi) View.GONE else View.VISIBLE
        rcLiveBar.visibility = if (isFullscreenUi) View.GONE else View.VISIBLE
        rcControlBars.visibility = if (!isFullscreenUi && active) View.VISIBLE else View.GONE
        rcTextBar.visibility = if (showTextBar) View.VISIBLE else View.GONE
        btnExitFullscreen.visibility = if (isFullscreenUi && setupOverlay.visibility != View.VISIBLE) View.VISIBLE else View.GONE
        btnLiveMode.text = if (!hostAllowsRemote) "🔒閲覧専用" else if (viewOnlyMode) "👀見るだけ" else "🎮操作中"
        styleBtn(btnLiveMode, active)

        btnLiveBgm.text = if (bgmEnabled) "🔊BGM" else "🔇BGM"
        styleBtn(btnLiveBgm, bgmEnabled, "#10B981")

        btnLiveMic.text = if (externalCallBlocked) "📞通話中" else if (micEnabled) "🎤通話ON" else "🎤静音"
        styleBtn(btnLiveMic, !externalCallBlocked && micEnabled, "#10B981")

        btnLiveCam.text = if (externalCallBlocked) "📞通話中" else if (camEnabled) "📷ON" else "📷OFF"
        styleBtn(btnLiveCam, !externalCallBlocked && camEnabled, "#10B981")
        btnLiveCamFlip.visibility = if (!externalCallBlocked && camEnabled) View.VISIBLE else View.GONE

        surfaceHostCam.visibility = if (hostCamVisible && setupOverlay.visibility != View.VISIBLE) View.VISIBLE else View.GONE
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
        try {
            startWebRtcSessionInternal()
        } catch (t: Throwable) {
            showStep("🔴 接続エラー", "初期化エラー: ${t.message}")
        }
    }

    private fun routeRemoteVideoTrack(vt: VideoTrack, streamId: String? = null, mid: String? = null) {
        val tid = try { vt.id() } catch (_: Throwable) { "" }
        runOnUiThread {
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
        val sessionRef = db.collection("users").document(uid)
            .collection("devices").document(targetId)
            .collection("webrtc").document(sessionId)

        externalCallBlocked = CallStateGuard.isExternalCallActive(this, false)
        if (externalCallBlocked) {
            micEnabled = false; camEnabled = false; hostNeedsVoice = false
        }

        val wantVoice = !externalCallBlocked && (micEnabled || hostNeedsVoice)
        val wantCam = !externalCallBlocked && (camEnabled || hostNeedsCam)
        ownVoiceActive = wantVoice
        CallStateGuard.applySpeakerIfVoiceCall(this, wantVoice, externalCallBlocked)

        bgmPlayer.muted = !bgmEnabled
        bgmPlayer.start()
        refreshLiveBars()

        val resLabel = if (selShortSide >= 1440) "原寸" else "${selShortSide}p"
        showStep("🔄 ①接続準備 ($resLabel ${selFps}fps)", "① Offerを作成して相手スマホへ送信中...\n相手スマホで「🖥️ 画面共有ON」にしてください")

        val factory = WebRtcCore.factory(this)
        val pc = factory.createPeerConnection(WebRtcCore.createRtcConfig(), object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                runOnUiThread {
                    when (s) {
                        PeerConnection.IceConnectionState.CHECKING -> {
                            txtStatus.text = "🔄 ③P2P経路を探索中..."
                        }
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            txtStatus.text = "🟢 ④P2P直結・映像待機中..."
                            prevBytes = 0L; prevStatsTime = 0L
                            mainHandler.removeCallbacks(statsRunnable)
                            mainHandler.postDelayed(statsRunnable, 1000L)
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED -> txtStatus.text = "🟡 再接続中..."
                        PeerConnection.IceConnectionState.FAILED -> showStep("🔴 P2P接続失敗", "P2P通信が成立しませんでした。\n同じWi-Fiか確認し、右上の🔄を押してください。")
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

        // 0: 相手画面 (RECV_ONLY)
        pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))

        // 1: 双方向カメラ（必要な時だけ追加）
        if (wantCam) {
            if (camEnabled) {
                val camSess = LiveCameraSession()
                val camTrack = camSess.start(this, camFront)
                if (camTrack != null) {
                    viewerCamSession = camSess
                    viewerCamSender = pc.addTrack(camTrack, listOf("ld_vcam"))
                    try {
                        val p = viewerCamSender?.parameters
                        p?.encodings?.forEach { it.maxBitrateBps = 900_000; it.maxFramerate = 24 }
                        if (p != null) viewerCamSender?.parameters = p
                    } catch (_: Throwable) {}
                } else {
                    camEnabled = false
                    runOnUiThread { Toast.makeText(this, "カメラ起動失敗: ${camSess.lastError ?: "不明"}", Toast.LENGTH_SHORT).show(); refreshLiveBars() }
                    viewerCamSender = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)).sender
                }
            } else {
                viewerCamSender = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)).sender
            }
        }

        // 2: 双方向通話マイク（必要な時だけ追加）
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
                        "host_remote_allowed" -> {
                            hostAllowsRemote = j.optBoolean("enabled", true)
                            runOnUiThread { refreshLiveBars() }
                        }
                        "host_cam" -> {
                            hostCamVisible = j.optBoolean("enabled", false)
                            if (!hostCamVisible) hostNeedsCam = false
                            runOnUiThread { refreshLiveBars() }
                        }
                        "vol_state" -> {
                            val cur = j.optInt("cur", -1)
                            val max = j.optInt("max", -1)
                            if (cur >= 0 && max > 0) {
                                runOnUiThread { Toast.makeText(this@RemoteControlActivity, "🔊 相手音量: $cur / $max", Toast.LENGTH_SHORT).show() }
                            }
                        }
                        "host_mic_off" -> {
                            hostNeedsVoice = false
                            if (!micEnabled && ownVoiceActive) runOnUiThread { startWebRtcSession() }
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

        val bgmDc = pc.createDataChannel("bgm", DataChannel.Init().apply { ordered = false; maxRetransmits = 0 })
        bgmChannel = bgmDc
        bgmDc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(p0: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (!bgmEnabled) return
                try {
                    val arr = ByteArray(buffer.data.remaining())
                    buffer.data.get(arr)
                    bgmPlayer.feed(arr)
                } catch (_: Throwable) {}
            }
        })

        pc.createOffer(
            sdpObserver(
                onCreateOk = { offer ->
                    pc.setLocalDescription(
                        sdpObserver(
                            onSetOk = {
                                sessionRef.set(
                                    mapOf("offer" to mapOf("type" to offer.type.canonicalForm(), "sdp" to offer.description), "status" to "offering", "createdAt" to FieldValue.serverTimestamp())
                                ).addOnSuccessListener {
                                    showStep("🔄 ②相手スマホの応答待ち...", "② 相手スマホへ接続要求を送信しました。\n応答を待っています...")
                                    sendFirestoreCommand(
                                        "webrtc_join",
                                        mapOf(
                                            "sessionId" to sessionId,
                                            "shortSide" to selShortSide,
                                            "fps" to selFps,
                                            "priority" to selPriority,
                                            "wantBgm" to bgmEnabled,
                                            "wantVoice" to wantVoice
                                        )
                                    )
                                }.addOnFailureListener { e ->
                                    showStep("🔴 Firestore送信失敗", "Firestore書き込み失敗: ${e.message}")
                                }
                            },
                            onFail = { err -> showStep("🔴 Offer適用失敗", "setLocalDescription失敗: $err") }
                        ),
                        offer
                    )
                },
                onFail = { err -> showStep("🔴 Offer作成失敗", "createOffer失敗: $err") }
            ),
            MediaConstraints()
        )

        var answerApplied = false
        sessionListener = sessionRef.addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) return@addSnapshotListener
            val st = snap.getString("status")
            if (st == "screen_share_off") {
                val err = snap.getString("error")
                val detail = if (!err.isNullOrBlank()) "\n(理由: $err)" else ""
                showStep("⚪ 相手の画面共有がOFF", "相手スマホの画面共有がOFFです$detail\n相手スマホで「🖥️ 画面共有ON」を押してから右上の 🔄 をタップしてください。")
                return@addSnapshotListener
            }
            if (st == "error") {
                val err = snap.getString("error") ?: "不明なエラー"
                showStep("🔴 相手スマホ側エラー", "相手スマホでエラーが発生しました:\n$err")
                return@addSnapshotListener
            }
            if (!answerApplied) {
                @Suppress("UNCHECKED_CAST")
                val ansSdp = (snap.get("answer") as? Map<String, Any>)?.get("sdp") as? String ?: return@addSnapshotListener
                answerApplied = true
                val hf = snap.getLong("hostFrames") ?: -1L
                showStep("🔄 ③Answer受信・P2P接続中", "③ 相手スマホ応答あり (hostFrames=$hf)\n映像ストリームを待っています...")
                pc.setRemoteDescription(
                    sdpObserver(
                        onFail = { err -> showStep("🔴 Answer適用失敗", "setRemoteDescription失敗:\n$err") }
                    ),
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


    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        showTextBar = (newConfig.orientation != Configuration.ORIENTATION_LANDSCAPE)
        refreshLiveBars()
        screenContainer.post { updateSurfaceLayout() }
    }

    private fun setFullscreenUi(enable: Boolean) {
        isFullscreenUi = enable
        try {
            val ctrl = WindowCompat.getInsetsController(window, window.decorView)
            if (enable) {
                ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                ctrl.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                ctrl.show(WindowInsetsCompat.Type.systemBars())
            }
        } catch (_: Throwable) {}
        refreshLiveBars()
        screenContainer.post { updateSurfaceLayout() }
    }

    private fun sendVolume(dir: String) {
        if (!isControlActive()) {
            Toast.makeText(this, "🔒 見るだけモードまたは操作禁止中です", Toast.LENGTH_SHORT).show()
            return
        }
        sendControl(JSONObject().put("type", "vol").put("dir", dir), "adjust_volume", mapOf("dir" to dir))
    }

    private fun sendNav(action: String) {
        if (!isControlActive()) return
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
        db.collection("users").document(uid).collection("devices").document(targetId).collection("commands")
            .add(mapOf("type" to type, "payload" to payload, "status" to "pending", "createdAt" to FieldValue.serverTimestamp()))
    }

    private fun closeSession() {
        mainHandler.removeCallbacks(statsRunnable)
        sessionListener?.remove(); sessionListener = null
        hostCandListener?.remove(); hostCandListener = null
        try { remoteScreenTrack?.removeSink(surfaceView) } catch (_: Throwable) {}
        try { remoteHostCamTrack?.removeSink(surfaceHostCam) } catch (_: Throwable) {}
        remoteScreenTrack = null; remoteHostCamTrack = null
        hostCamVisible = false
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
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Toast.makeText(this, "権限が許可されませんでした", Toast.LENGTH_SHORT).show()
            return
        }
        if (requestCode == 401) {
            micEnabled = true
            refreshSetupUi()
            refreshLiveBars()
            if (peerConnection != null && setupOverlay.visibility != View.VISIBLE) startWebRtcSession()
        } else if (requestCode == 402) {
            camEnabled = true
            refreshSetupUi()
            refreshLiveBars()
            if (peerConnection != null && setupOverlay.visibility != View.VISIBLE) startWebRtcSession()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(callGuardRunnable)
        closeSession()
        try { surfaceView.release() } catch (_: Throwable) {}
        try { surfaceHostCam.release() } catch (_: Throwable) {}
        super.onDestroy()
    }
}
