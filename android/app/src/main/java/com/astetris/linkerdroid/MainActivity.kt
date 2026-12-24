package com.astetris.linkerdroid

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

class MainActivity : AppCompatActivity() {

    companion object {
        private const val WEB_CLIENT_ID = "447858658087-3274q74748at83l6bbqja6sf0ihvt2m1.apps.googleusercontent.com"
    }

    data class RemoteDevice(
        val id: String, val name: String, val battery: Int, val temp: Double,
        val localIp: String, val serverPort: Int, val serverToken: String,
        val online: Boolean, val screenSharing: Boolean, val remoteControlReady: Boolean,
        val permCamera: Boolean, val permMic: Boolean, val permNotifListener: Boolean,
        val permPostNotif: Boolean, val permStorage: Boolean, val permDndPolicy: Boolean,
        val volMedia: Int, val volMediaMax: Int, val volRing: Int, val volRingMax: Int, val lastVolumeError: String,
        val hostBgmEnabled: Boolean, val hostAllowRemote: Boolean,
        val isBeingViewed: Boolean, val activeViewerName: String, val activeSessionMode: String,
        val appVersion: String
    )

    private val auth by lazy { FirebaseAuth.getInstance() }
    private val db by lazy { FirebaseFirestore.getInstance() }
    private lateinit var googleSignInClient: GoogleSignInClient

    private lateinit var hostAccessBanner: LinearLayout
    private lateinit var txtHostAccessBanner: TextView
    private lateinit var loginCard: LinearLayout
    private lateinit var mainCard: LinearLayout
    private lateinit var panelHost: LinearLayout
    private lateinit var panelControl: LinearLayout
    private lateinit var tabHostBtn: Button
    private lateinit var tabControlBtn: Button

    private lateinit var txtAccount: TextView
    private lateinit var txtStatus: TextView
    private lateinit var txtRemoteReady: TextView
    private lateinit var txtLanInfo: TextView

    private lateinit var swHostBgm: Switch
    private lateinit var swHostAllowRemote: Switch
    private lateinit var swHostMic: Switch
    private lateinit var swHostCam: Switch
    private lateinit var btnHostCamFlip: Button
    private lateinit var hostViewerCamCard: LinearLayout
    private lateinit var surfaceViewerCam: SurfaceViewRenderer
    private var attachedViewerCam: VideoTrack? = null
    private var viewerCamInitialized = false
    private var suppressSwitchEvents = false

    private lateinit var spinnerDevices: Spinner
    private lateinit var txtTargetInfo: TextView
    private lateinit var txtTargetPerms: TextView
    private lateinit var txtTargetVol: TextView
    private lateinit var imgLastSnap: ImageView
    private lateinit var txtRecentNotifs: TextView

    private val deviceList = mutableListOf<RemoteDevice>()
    private var selectedTargetIndex = 0
    private var devicesListener: ListenerRegistration? = null
    private var snapsListener: ListenerRegistration? = null
    private var notifsListener: ListenerRegistration? = null

    private val googleLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        try {
            val idToken = task.getResult(ApiException::class.java).idToken ?: return@registerForActivityResult toast("トークン取得失敗（FirebaseのSHA-1を確認）")
            auth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null))
                .addOnSuccessListener { toast("Googleログイン成功！"); refreshUi(); startLinkerService() }
                .addOnFailureListener { toast("認証失敗: ${it.message}") }
        } catch (e: ApiException) { toast("Googleログイン失敗 (code=${e.statusCode})") }
    }

    private val screenShareLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val i = Intent(this, LinkerService::class.java).apply {
                action = LinkerService.ACTION_START_SCREEN
                putExtra(LinkerService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(LinkerService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, i)
            txtStatus.postDelayed({ refreshUi() }, 700)
        } else toast("画面共有がキャンセルされました")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        googleSignInClient = GoogleSignIn.getClient(this, GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN).requestIdToken(WEB_CLIENT_ID).requestEmail().build())

        hostAccessBanner = findViewById(R.id.hostAccessBanner)
        txtHostAccessBanner = findViewById(R.id.txtHostAccessBanner)
        loginCard = findViewById(R.id.loginCard); mainCard = findViewById(R.id.mainCard)
        panelHost = findViewById(R.id.panelHost); panelControl = findViewById(R.id.panelControl)
        tabHostBtn = findViewById(R.id.tabHostBtn); tabControlBtn = findViewById(R.id.tabControlBtn)
        txtAccount = findViewById(R.id.txtAccount); txtStatus = findViewById(R.id.txtStatus)
        txtRemoteReady = findViewById(R.id.txtRemoteReady); txtLanInfo = findViewById(R.id.txtLanInfo)

        swHostBgm = findViewById(R.id.swHostBgm)
        swHostAllowRemote = findViewById(R.id.swHostAllowRemote)
        swHostMic = findViewById(R.id.swHostMic)
        swHostCam = findViewById(R.id.swHostCam)
        btnHostCamFlip = findViewById(R.id.btnHostCamFlip)
        hostViewerCamCard = findViewById(R.id.hostViewerCamCard)
        surfaceViewerCam = findViewById(R.id.surfaceViewerCam)

        spinnerDevices = findViewById(R.id.spinnerDevices)
        txtTargetInfo = findViewById(R.id.txtTargetInfo)
        txtTargetPerms = findViewById(R.id.txtTargetPerms)
        txtTargetVol = findViewById(R.id.txtTargetVol)
        imgLastSnap = findViewById(R.id.imgLastSnap)
        txtRecentNotifs = findViewById(R.id.txtRecentNotifs)

        findViewById<Button>(R.id.btnHostKickViewer).setOnClickListener {
            WebRtcScreenHost.kickCurrentViewer("アプリ画面から切断されました")
            toast("接続を終了しました")
        }

        swHostBgm.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            if (checked && !hasPerm(Manifest.permission.RECORD_AUDIO)) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 301)
                toast("BGM共有にはマイク権限が必要です")
            }
            WebRtcScreenHost.setHostBgm(checked)
            refreshServiceStatus()
        }
        swHostAllowRemote.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            WebRtcScreenHost.setHostAllowRemote(checked)
            refreshServiceStatus()
            toast(if (checked) "👆 遠隔タッチを許可しました" else "👀 見るだけ専用にしました")
        }
        swHostMic.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            if (checked && !hasPerm(Manifest.permission.RECORD_AUDIO)) {
                syncHostSwitches(); ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 301); return@setOnCheckedChangeListener
            }
            if (checked) refreshServiceStatus()
            val ok = WebRtcScreenHost.setHostMic(this, checked)
            if (!ok) toast("📞 他アプリ通話中のためマイクは使えません")
            syncHostSwitches()
        }
        swHostCam.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            if (checked && !hasPerm(Manifest.permission.CAMERA)) {
                syncHostSwitches(); ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 302); return@setOnCheckedChangeListener
            }
            if (checked) refreshServiceStatus()
            val ok = WebRtcScreenHost.setHostCam(this, checked)
            if (!ok) toast("📞 他アプリ通話中のためカメラは使えません")
            syncHostSwitches()
        }
        btnHostCamFlip.setOnClickListener { WebRtcScreenHost.switchHostCam() }

        WebRtcScreenHost.onHostUiUpdate = { runOnUiThread { syncHostSwitches(); syncViewerCamPreview(); refreshUi() } }

        tabHostBtn.setOnClickListener { switchTab(false) }
        tabControlBtn.setOnClickListener { switchTab(true) }

        val editEmail = findViewById<EditText>(R.id.editEmail)
        val editPassword = findViewById<EditText>(R.id.editPassword)
        findViewById<Button>(R.id.btnGoogleLogin).setOnClickListener {
            googleSignInClient.signOut().addOnCompleteListener { googleLauncher.launch(googleSignInClient.signInIntent) }
        }
        findViewById<Button>(R.id.btnLogin).setOnClickListener {
            val e = editEmail.text.toString().trim(); val p = editPassword.text.toString()
            if (e.isEmpty() || p.length < 6) return@setOnClickListener toast("メールと6文字以上のパスワードを入力")
            auth.signInWithEmailAndPassword(e, p).addOnSuccessListener { refreshUi(); startLinkerService() }.addOnFailureListener { toast("失敗: ${it.message}") }
        }
        findViewById<Button>(R.id.btnSignup).setOnClickListener {
            val e = editEmail.text.toString().trim(); val p = editPassword.text.toString()
            if (e.isEmpty() || p.length < 6) return@setOnClickListener toast("メールと6文字以上のパスワードを入力")
            auth.createUserWithEmailAndPassword(e, p).addOnSuccessListener { toast("登録しました！"); refreshUi(); startLinkerService() }.addOnFailureListener { toast("失敗: ${it.message}") }
        }

        findViewById<Button>(R.id.btnStartService).setOnClickListener { startLinkerService() }
        findViewById<Button>(R.id.btnStopService).setOnClickListener { stopService(Intent(this, LinkerService::class.java)); txtStatus.postDelayed({ refreshUi() }, 300) }
        findViewById<Button>(R.id.btnStartScreen).setOnClickListener {
            screenShareLauncher.launch((getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).createScreenCaptureIntent())
        }
        findViewById<Button>(R.id.btnStopScreen).setOnClickListener {
            startService(Intent(this, LinkerService::class.java).apply { action = LinkerService.ACTION_STOP_SCREEN }); txtStatus.postDelayed({ refreshUi() }, 300)
        }
        findViewById<Button>(R.id.btnStopAlarm).setOnClickListener {
            startService(Intent(this, LinkerService::class.java).apply { action = LinkerService.ACTION_STOP_ALARM }); toast("停止しました")
        }
        findViewById<Button>(R.id.btnAccessPerm).setOnClickListener {
            AlertDialog.Builder(this).setTitle("遠隔操作（ユーザー補助）の有効化")
                .setMessage("「ダウンロードしたアプリ」→「リンカードロイド遠隔操作」をONにしてください。\n※押せない場合は、アプリ情報画面の右上「⋮」→「制限付き設定を許可」を先にONにします。")
                .setPositiveButton("設定を開く") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .setNegativeButton("キャンセル", null).show()
        }
        findViewById<Button>(R.id.btnPushClipboard).setOnClickListener {
            val user = auth.currentUser ?: return@setOnClickListener
            val text = (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            if (text.isNullOrBlank()) return@setOnClickListener toast("クリップボードが空です")
            db.collection("users").document(user.uid).collection("clipboard").add(mapOf("text" to text, "source" to Build.MODEL, "createdAt" to FieldValue.serverTimestamp()))
                .addOnSuccessListener { toast("送信しました！") }
        }
        findViewById<Button>(R.id.btnCamMicPerm).setOnClickListener {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 300)
        }
        findViewById<Button>(R.id.btnNotifAccess).setOnClickListener {
            AlertDialog.Builder(this).setTitle("通知アクセス権限の許可")
                .setMessage("「リンカードロイド通知連携」をONにしてください。\n※押せない場合はアプリ情報右上「⋮」→「制限付き設定を許可」を先にONにします。")
                .setPositiveButton("設定を開く") { _, _ -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                .setNegativeButton("キャンセル", null).show()
        }
        findViewById<Button>(R.id.btnDndPerm).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            } catch (_: Exception) {
                toast("設定画面を開けませんでした")
            }
        }
        findViewById<Button>(R.id.btnStoragePerm).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (!Environment.isExternalStorageManager()) startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply { data = Uri.parse("package:$packageName") })
                else toast("すでに許可済みです！")
            } else ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 200)
        }
        findViewById<Button>(R.id.btnOpenWeb).setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://astetris.github.io/linker-droid/"))) }
        findViewById<Button>(R.id.btnCheckUpdate).setOnClickListener { checkAppUpdate() }
        findViewById<Button>(R.id.btnLogout).setOnClickListener {
            stopService(Intent(this, LinkerService::class.java)); clearListeners(); auth.signOut(); googleSignInClient.signOut(); refreshUi(); toast("ログアウトしました")
        }

        spinnerDevices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { selectedTargetIndex = position; updateSelectedTargetText() }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // 通話・ビデ通・画面共有起動ボタン
        findViewById<Button>(R.id.btnStartVoiceCall).setOnClickListener { launchRemote("voice_call") }
        findViewById<Button>(R.id.btnStartVideoCall).setOnClickListener { launchRemote("video_call") }
        findViewById<Button>(R.id.btnOpenRemoteScreen).setOnClickListener { launchRemote("screen") }

        findViewById<Button>(R.id.btnOpenTargetFiles).setOnClickListener {
            val t = currentTarget() ?: return@setOnClickListener toast("端末未選択")
            if (t.localIp.isBlank()) return@setOnClickListener toast("相手スマホのローカルIPが未取得です")
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://${t.localIp}:${t.serverPort}/?token=${t.serverToken}")))
        }

        findViewById<Button>(R.id.btnCtrlFindStart).setOnClickListener { sendToTarget("find_device_start") }
        findViewById<Button>(R.id.btnCtrlFindStop).setOnClickListener { sendToTarget("find_device_stop") }
        findViewById<Button>(R.id.btnCtrlPrev).setOnClickListener { sendToTarget("media_control", mapOf("action" to "prev")) }
        findViewById<Button>(R.id.btnCtrlPlay).setOnClickListener { sendToTarget("media_control", mapOf("action" to "play_pause")) }
        findViewById<Button>(R.id.btnCtrlNext).setOnClickListener { sendToTarget("media_control", mapOf("action" to "next")) }
        findViewById<Button>(R.id.btnCtrlVolDown).setOnClickListener { sendToTarget("adjust_volume", mapOf("stream" to "media", "dir" to "down")) }
        findViewById<Button>(R.id.btnCtrlVolUp).setOnClickListener { sendToTarget("adjust_volume", mapOf("stream" to "media", "dir" to "up")) }
        findViewById<Button>(R.id.btnCtrlVolMute).setOnClickListener { sendToTarget("adjust_volume", mapOf("stream" to "media", "dir" to "mute")) }
        findViewById<Button>(R.id.btnCtrlRingDown).setOnClickListener { sendToTarget("adjust_volume", mapOf("stream" to "ring", "dir" to "down")) }
        findViewById<Button>(R.id.btnCtrlRingUp).setOnClickListener { sendToTarget("adjust_volume", mapOf("stream" to "ring", "dir" to "up")) }

        val editCtrlText = findViewById<EditText>(R.id.editCtrlText)
        findViewById<Button>(R.id.btnCtrlToast).setOnClickListener { sendToTarget("toast_vibrate", mapOf("text" to editCtrlText.text.toString().trim().ifEmpty { "LinkerDroid!" })); editCtrlText.setText("") }
        findViewById<Button>(R.id.btnCtrlTts).setOnClickListener { val t = editCtrlText.text.toString().trim(); if (t.isNotEmpty()) { sendToTarget("speak_text", mapOf("text" to t)); editCtrlText.setText("") } }
        findViewById<Button>(R.id.btnCtrlUrl).setOnClickListener { val u = editCtrlText.text.toString().trim(); if (u.isNotEmpty()) { sendToTarget("open_url", mapOf("url" to u)); editCtrlText.setText("") } }
        findViewById<Button>(R.id.btnCtrlClip).setOnClickListener { val t = editCtrlText.text.toString().trim(); if (t.isNotEmpty()) { sendToTarget("set_clipboard", mapOf("text" to t)); editCtrlText.setText("") } }

        findViewById<Button>(R.id.btnCtrlCamBack).setOnClickListener { sendToTarget("camera_snap", mapOf("facing" to "back", "flash" to false)); toast("背面カメラ撮影中...") }
        findViewById<Button>(R.id.btnCtrlCamFront).setOnClickListener { sendToTarget("camera_snap", mapOf("facing" to "front", "flash" to false)); toast("前面カメラ撮影中...") }
        findViewById<Button>(R.id.btnCtrlRec5).setOnClickListener { sendToTarget("record_audio", mapOf("seconds" to 5)); toast("5秒録音開始！") }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasPerm(Manifest.permission.POST_NOTIFICATIONS)) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
        syncHostSwitches()
        refreshUi()
        showLastCrashIfAny()
    }

    private fun launchRemote(sessionMode: String) {
        val t = currentTarget() ?: return toast("接続する端末がありません")
        startActivity(Intent(this, RemoteControlActivity::class.java).apply {
            putExtra("deviceId", t.id)
            putExtra("deviceName", t.name)
            putExtra("localIp", t.localIp)
            putExtra("serverPort", t.serverPort)
            putExtra("serverToken", t.serverToken)
            putExtra("sessionMode", sessionMode)
        })
    }

    private fun refreshServiceStatus() {
        if (LinkerService.isRunning) {
            ContextCompat.startForegroundService(this, Intent(this, LinkerService::class.java).apply { action = LinkerService.ACTION_REFRESH_FGS })
        }
    }

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun syncHostSwitches() {
        val ext = WebRtcScreenHost.enforceExternalCallGuard(this)
        suppressSwitchEvents = true
        swHostBgm.isChecked = WebRtcScreenHost.hostBgmEnabled
        swHostAllowRemote.isChecked = WebRtcScreenHost.hostAllowRemoteControl
        swHostMic.isChecked = !ext && WebRtcScreenHost.hostMicEnabled
        swHostCam.isChecked = !ext && WebRtcScreenHost.hostCamEnabled
        swHostMic.isEnabled = !ext
        swHostCam.isEnabled = !ext
        swHostMic.text = if (ext) "📞 他アプリ通話中のためマイク自動ロック" else "🎤 このスマホのマイク（通話）"
        swHostCam.text = if (ext) "📞 他アプリ通話中のためカメラ自動ロック" else "📷 このスマホのカメラを相手に映す"
        btnHostCamFlip.visibility = if (!ext && WebRtcScreenHost.hostCamEnabled) View.VISIBLE else View.GONE
        suppressSwitchEvents = false
    }

    private fun syncViewerCamPreview() {
        val show = WebRtcScreenHost.viewerCamActive && WebRtcScreenHost.remoteViewerCamTrack != null
        hostViewerCamCard.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            if (!viewerCamInitialized) {
                WebRtcCore.ensureInit(this)
                surfaceViewerCam.init(WebRtcCore.eglBase(this).eglBaseContext, null)
                surfaceViewerCam.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                viewerCamInitialized = true
            }
            val vt = WebRtcScreenHost.remoteViewerCamTrack
            if (vt != null && vt != attachedViewerCam) {
                attachedViewerCam?.removeSink(surfaceViewerCam)
                attachedViewerCam = vt
                vt.addSink(surfaceViewerCam)
            }
        } else {
            attachedViewerCam?.removeSink(surfaceViewerCam)
            attachedViewerCam = null
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshServiceStatus()
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        if (requestCode == 301) {
            WebRtcScreenHost.setHostMic(this, true)
            syncHostSwitches()
            toast("🎤 マイクをONにしました")
        } else if (requestCode == 302) {
            WebRtcScreenHost.setHostCam(this, true)
            syncHostSwitches()
            toast("📷 カメラをONにしました")
        }
    }

    override fun onResume() {
        super.onResume()
        syncHostSwitches()
        syncViewerCamPreview()
        refreshUi()
        refreshServiceStatus()
    }

    override fun onDestroy() {
        WebRtcScreenHost.onHostUiUpdate = null
        attachedViewerCam?.removeSink(surfaceViewerCam)
        if (viewerCamInitialized) try { surfaceViewerCam.release() } catch (_: Exception) {}
        clearListeners()
        super.onDestroy()
    }

    private fun switchTab(showControl: Boolean) {
        panelHost.visibility = if (showControl) View.GONE else View.VISIBLE
        panelControl.visibility = if (showControl) View.VISIBLE else View.GONE
        tabHostBtn.setBackgroundColor(Color.parseColor(if (showControl) "#1E293B" else "#38BDF8"))
        tabHostBtn.setTextColor(Color.parseColor(if (showControl) "#E2E8F0" else "#06101F"))
        tabControlBtn.setBackgroundColor(Color.parseColor(if (showControl) "#38BDF8" else "#1E293B"))
        tabControlBtn.setTextColor(Color.parseColor(if (showControl) "#06101F" else "#E2E8F0"))
    }

    private fun startLinkerService() {
        ContextCompat.startForegroundService(this, Intent(this, LinkerService::class.java))
        txtStatus.postDelayed({ refreshUi() }, 600)
    }

    private fun refreshUi() {
        val user = auth.currentUser
        loginCard.visibility = if (user == null) View.VISIBLE else View.GONE
        mainCard.visibility = if (user == null) View.GONE else View.VISIBLE
        if (user == null) {
            hostAccessBanner.visibility = View.GONE
            clearListeners()
            return
        }

        // アクセス中ライブバナーの更新
        if (WebRtcScreenHost.isSessionActive) {
            val modeLabel = when (WebRtcScreenHost.activeSessionMode) {
                "voice_call" -> "📞 音声通話中"
                "video_call" -> "📹 ビデオ通話中"
                else -> if (WebRtcScreenHost.activeViewOnly || !WebRtcScreenHost.hostAllowRemoteControl) "👀 閲覧中" else "🎮 遠隔操作中"
            }
            hostAccessBanner.visibility = View.VISIBLE
            txtHostAccessBanner.text = "🔴 ${WebRtcScreenHost.activeViewerName} が接続中\n$modeLabel"
        } else {
            hostAccessBanner.visibility = View.GONE
        }

        txtAccount.text = "ログイン中：${user.email ?: user.uid}"
        txtStatus.text = "常駐：${if (LinkerService.isRunning) "🟢 稼働中" else "⚪ 停止中"} ／ 画面：${if (WebRtcScreenHost.isCapturing) "🖥️ 共有ON" else "共有OFF"}"
        txtRemoteReady.text = "ユーザー補助：${if (LinkerAccessibilityService.instance != null) "🟢 遠隔タッチ許可済み" else "⚪ 遠隔タッチ未許可"}"
        val ip = DeviceInfoHelper.getLocalIpAddress(); val tok = LinkerService.currentToken
        txtLanInfo.text = if (ip.isNotEmpty() && tok.isNotEmpty()) "LAN: http://$ip:${LinkerService.PORT}/?token=$tok" else "LAN: 常駐ON後に表示"
        if (devicesListener == null) subscribeControllerData(user.uid)
    }

    private fun clearListeners() {
        devicesListener?.remove(); devicesListener = null
        snapsListener?.remove(); snapsListener = null
        notifsListener?.remove(); notifsListener = null
    }

    private fun subscribeControllerData(uid: String) {
        val myId = DeviceInfoHelper.getDeviceId(this)
        devicesListener = db.collection("users").document(uid).collection("devices").addSnapshotListener { snaps, _ ->
            val list = snaps?.documents?.map { d ->
                val ts = (d.get("lastSeen") as? Timestamp)?.toDate()?.time ?: 0L
                RemoteDevice(
                    id = d.id, name = d.getString("name") ?: d.getString("model") ?: d.id,
                    battery = (d.getLong("battery") ?: 0L).toInt(), temp = d.getDouble("batteryTemp") ?: 0.0,
                    localIp = d.getString("localIp") ?: "", serverPort = (d.getLong("serverPort") ?: 8080L).toInt(),
                    serverToken = d.getString("serverToken") ?: "", online = (d.getBoolean("online") == true) && (System.currentTimeMillis() - ts < 95_000L),
                    screenSharing = d.getBoolean("screenSharing") == true,
                    remoteControlReady = d.getBoolean("remoteControlReady") == true,
                    permCamera = d.getBoolean("permCamera") == true,
                    permMic = d.getBoolean("permMic") == true,
                    permNotifListener = d.getBoolean("permNotifListener") == true,
                    permPostNotif = d.getBoolean("permPostNotif") == true,
                    permStorage = d.getBoolean("permStorage") == true,
                    permDndPolicy = d.getBoolean("permDndPolicy") == true,
                    volMedia = (d.getLong("volMedia") ?: 0L).toInt(),
                    volMediaMax = (d.getLong("volMediaMax") ?: 15L).toInt(),
                    volRing = (d.getLong("volRing") ?: 0L).toInt(),
                    volRingMax = (d.getLong("volRingMax") ?: 7L).toInt(),
                    lastVolumeError = d.getString("lastVolumeError") ?: "",
                    hostBgmEnabled = d.getBoolean("hostBgmEnabled") != false,
                    hostAllowRemote = d.getBoolean("hostAllowRemote") != false,
                    isBeingViewed = d.getBoolean("isBeingViewed") == true,
                    activeViewerName = d.getString("activeViewerName") ?: "",
                    activeSessionMode = d.getString("activeSessionMode") ?: "",
                    appVersion = d.getString("appVersion") ?: "1.5.1"
                )
            }?.sortedBy { if (it.id == myId) 1 else 0 } ?: emptyList()

            deviceList.clear(); deviceList.addAll(list)
            val labels = list.map { "${if (it.online) "🟢" else "⚪"} ${it.name}${if (it.id == myId) " (この端末)" else ""} [🔋${it.battery}%]" }
            val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            spinnerDevices.adapter = adapter
            if (selectedTargetIndex in deviceList.indices) spinnerDevices.setSelection(selectedTargetIndex)
            updateSelectedTargetText()
        }

        snapsListener = db.collection("users").document(uid).collection("camera_snaps")
            .orderBy("createdAt", Query.Direction.DESCENDING).limit(1).addSnapshotListener { snaps, _ ->
                val b64 = snaps?.documents?.firstOrNull()?.getString("imageData")?.substringAfter("base64,", "") ?: ""
                if (b64.isNotEmpty()) try {
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { imgLastSnap.visibility = View.VISIBLE; imgLastSnap.setImageBitmap(it) }
                } catch (_: Exception) {}
            }

        notifsListener = db.collection("users").document(uid).collection("notifications")
            .orderBy("createdAt", Query.Direction.DESCENDING).limit(8).addSnapshotListener { snaps, _ ->
                val lines = snaps?.documents?.map { "・[${it.getString("appName") ?: ""}] ${it.getString("title") ?: ""}\n   ${it.getString("text") ?: ""}" } ?: emptyList()
                txtRecentNotifs.text = if (lines.isEmpty()) "通知はまだありません" else lines.joinToString("\n\n")
            }
    }

    private fun currentTarget(): RemoteDevice? =
        if (selectedTargetIndex in deviceList.indices) deviceList[selectedTargetIndex] else deviceList.firstOrNull()

    private fun okMark(v: Boolean) = if (v) "🟢 許可" else "⚪ 未許可"

    private fun updateSelectedTargetText() {
        val t = currentTarget() ?: run {
            val volErr = if (t.lastVolumeError.isNotBlank()) "\n⚠️ ${t.lastVolumeError}" else ""
        txtTargetVol.text = "🔊 メディア: ${t.volMedia}/${t.volMediaMax} ｜ 🔔 着信: ${t.volRing}/${t.volRingMax}$volErr"
        txtTargetInfo.text = "他のスマホにもリンカードロイドを入れて同じアカウントでログインしてください。"
            txtTargetPerms.text = "端末未選択"
            txtTargetVol.text = "🔊 メディア: -- / 🔔 着信: --"
            return
        }
        val activeLine = if (t.isBeingViewed) "\n🔴 現在アクセス中: ${t.activeViewerName} (${t.activeSessionMode})" else ""
        val volErr = if (t.lastVolumeError.isNotBlank()) "\n⚠️ ${t.lastVolumeError}" else ""
        txtTargetVol.text = "🔊 メディア: ${t.volMedia}/${t.volMediaMax} ｜ 🔔 着信: ${t.volRing}/${t.volRingMax}$volErr"
        txtTargetInfo.text = "${if (t.online) "🟢 オンライン" else "⚪ オフライン"} | 🔋${t.battery}% (${t.temp}°C)\nIP: ${t.localIp.ifEmpty { "未取得" }} (v${t.appVersion})$activeLine"

        txtTargetPerms.text = buildString {
            append("🖥️ 画面共有：${if (t.screenSharing) "🟢 共有ON" else "⚪ OFF"}\n")
            append("👆 遠隔タッチ(ユーザー補助)：${okMark(t.remoteControlReady)} / 相手許可スイッチ:${if (t.hostAllowRemote) "ON" else "OFF"}\n")
            append("🎤 マイク権限：${okMark(t.permMic)} / 🔊 BGM送信:${if (t.hostBgmEnabled) "ON" else "OFF"}\n")
            append("📷 カメラ権限：${okMark(t.permCamera)}\n")
            append("🔔 通知連携：${okMark(t.permNotifListener)} / 通知表示：${okMark(t.permPostNotif)}\n")
            append("📁 全ファイルアクセス：${okMark(t.permStorage)}\n")
            append("🔕 音量/マナー制御権限：${okMark(t.permDndPolicy)}")
        }
    }

    private fun sendToTarget(type: String, payload: Map<String, Any> = emptyMap()) {
        val user = auth.currentUser ?: return
        val t = currentTarget() ?: return toast("端末を選択してください")
        db.collection("users").document(user.uid).collection("devices").document(t.id).collection("commands")
            .add(mapOf("type" to type, "payload" to payload, "status" to "pending", "createdAt" to FieldValue.serverTimestamp()))
            .addOnSuccessListener { toast("送信しました！") }
    }

    private fun checkAppUpdate() {
        toast("確認中...")
        CoroutineScope(Dispatchers.Main).launch {
            val rel = UpdateChecker.fetchLatest() ?: return@launch toast("取得失敗")
            val cur = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "1.5.1" } catch (_: Exception) { "1.5.1" }
            if (rel.tag == "v$cur" || rel.tag == cur) toast("最新バージョン (v$cur) です！")
            else AlertDialog.Builder(this@MainActivity).setTitle("アップデートあり (${rel.tag})").setMessage("最新APKをダウンロードしますか？")
                .setPositiveButton("更新") { _, _ -> CoroutineScope(Dispatchers.Main).launch { UpdateChecker.downloadAndInstall(this@MainActivity, rel.apkUrl) } }
                .setNegativeButton("あとで", null).show()
        }
    }

    private fun showLastCrashIfAny() {
        val sp = getSharedPreferences("linkerdroid_crash", MODE_PRIVATE)
        val log = sp.getString("last_crash", null) ?: return
        AlertDialog.Builder(this)
            .setTitle("⚠️ 前回の停止エラー記録")
            .setMessage(log.take(1500))
            .setPositiveButton("コピーして閉じる") { _, _ ->
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("LinkerDroidCrash", log))
                sp.edit().remove("last_crash").apply()
                toast("エラーログをコピーしました！")
            }
            .setNegativeButton("閉じる") { _, _ -> sp.edit().remove("last_crash").apply() }
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
