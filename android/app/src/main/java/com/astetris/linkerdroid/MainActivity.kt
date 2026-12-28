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
import android.text.InputType
import android.util.Base64
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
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
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.text.SimpleDateFormat
import java.util.Locale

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
        val volMedia: Int, val volMediaMax: Int, val volRing: Int, val volRingMax: Int,
        val lastVolumeError: String,
        val hostBgmEnabled: Boolean, val hostAllowRemote: Boolean,
        val accessPassEnabled: Boolean, val accessPassHash: String,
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

    // ホスト側パスワード保護・履歴
    private lateinit var txtAccessPassState: TextView
    private lateinit var swAccessPassEnabled: Switch
    private lateinit var txtAccessHistory: TextView

    // ホスト側共有・通話スイッチ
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

    // コントロール側（機種選択ゲート＆展開ワークスペース）
    private lateinit var spinnerDevices: Spinner
    private lateinit var txtSelectPrompt: TextView
    private lateinit var btnConnectTarget: Button
    private lateinit var btnLockTarget: Button
    private lateinit var controlWorkspace: LinearLayout
    private lateinit var txtTargetInfo: TextView
    private lateinit var txtTargetPerms: TextView
    private lateinit var txtTargetVol: TextView
    private lateinit var imgLastSnap: ImageView
    private lateinit var txtRecentNotifs: TextView

    private val deviceList = mutableListOf<RemoteDevice>()
    private var selectedTargetIndex = 0
    private var unlockedDeviceId: String? = null
    private var unlockedPassHash: String = ""

    private var devicesListener: ListenerRegistration? = null
    private var snapsListener: ListenerRegistration? = null
    private var notifsListener: ListenerRegistration? = null
    private var accessLogsListener: ListenerRegistration? = null
    private var securityListener: ListenerRegistration? = null
    private var sharedAccessPassHash: String = ""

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
        WebRtcScreenHost.loadPrefs(this)

        googleSignInClient = GoogleSignIn.getClient(this, GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN).requestIdToken(WEB_CLIENT_ID).requestEmail().build())

        hostAccessBanner = findViewById(R.id.hostAccessBanner)
        txtHostAccessBanner = findViewById(R.id.txtHostAccessBanner)
        loginCard = findViewById(R.id.loginCard); mainCard = findViewById(R.id.mainCard)
        panelHost = findViewById(R.id.panelHost); panelControl = findViewById(R.id.panelControl)
        tabHostBtn = findViewById(R.id.tabHostBtn); tabControlBtn = findViewById(R.id.tabControlBtn)
        txtAccount = findViewById(R.id.txtAccount); txtStatus = findViewById(R.id.txtStatus)
        txtRemoteReady = findViewById(R.id.txtRemoteReady); txtLanInfo = findViewById(R.id.txtLanInfo)

        txtAccessPassState = findViewById(R.id.txtAccessPassState)
        swAccessPassEnabled = findViewById(R.id.swAccessPassEnabled)
        txtAccessHistory = findViewById(R.id.txtAccessHistory)

        swHostBgm = findViewById(R.id.swHostBgm)
        swHostAllowRemote = findViewById(R.id.swHostAllowRemote)
        swHostMic = findViewById(R.id.swHostMic)
        swHostCam = findViewById(R.id.swHostCam)
        btnHostCamFlip = findViewById(R.id.btnHostCamFlip)
        hostViewerCamCard = findViewById(R.id.hostViewerCamCard)
        surfaceViewerCam = findViewById(R.id.surfaceViewerCam)

        spinnerDevices = findViewById(R.id.spinnerDevices)
        txtSelectPrompt = findViewById(R.id.txtSelectPrompt)
        btnConnectTarget = findViewById(R.id.btnConnectTarget)
        btnLockTarget = findViewById(R.id.btnLockTarget)
        controlWorkspace = findViewById(R.id.controlWorkspace)
        txtTargetInfo = findViewById(R.id.txtTargetInfo)
        txtTargetPerms = findViewById(R.id.txtTargetPerms)
        txtTargetVol = findViewById(R.id.txtTargetVol)
        imgLastSnap = findViewById(R.id.imgLastSnap)
        txtRecentNotifs = findViewById(R.id.txtRecentNotifs)

        findViewById<Button>(R.id.btnHostKickViewer).setOnClickListener {
            WebRtcScreenHost.kickCurrentViewer("アプリ画面から切断されました")
            toast("接続を終了しました")
        }

        // アクセスパスワード保護（ON/OFFのみ・パスワード本体は全端末共通）
        syncAccessPassUi()
        swAccessPassEnabled.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            AccessSecurityManager.setAccessPassEnabled(this, checked)
            syncAccessPassUi()
            refreshServiceStatus()
            toast(if (checked) "🔒 共通アクセスパスワードをONにしました" else "🔓 アクセスパスワードをOFFにしました")
        }

        // ホスト側 共有・通話スイッチ
        swHostBgm.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            if (checked && !hasPerm(Manifest.permission.RECORD_AUDIO)) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 301)
                toast("BGM共有にはマイク権限が必要です")
            }
            WebRtcScreenHost.setHostBgm(checked, this)
            refreshServiceStatus()
        }
        swHostAllowRemote.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            WebRtcScreenHost.setHostAllowRemote(checked, this)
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
        btnHostCamFlip.setOnClickListener { WebRtcScreenHost.switchHostCam(this) }

        WebRtcScreenHost.onHostUiUpdate = { runOnUiThread { syncAccessPassUi(); syncHostSwitches(); syncViewerCamPreview(); refreshUi() } }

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
        findViewById<Button>(R.id.btnCamMicPerm).setOnClickListener {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 300)
        }
        findViewById<Button>(R.id.btnDndPerm).setOnClickListener {
            try { startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) }
            catch (_: Exception) { toast("設定画面を開けませんでした") }
        }
        findViewById<Button>(R.id.btnNotifAccess).setOnClickListener {
            AlertDialog.Builder(this).setTitle("通知アクセス権限の許可")
                .setMessage("「リンカードロイド通知連携」をONにしてください。\n※押せない場合はアプリ情報右上「⋮」→「制限付き設定を許可」を先にONにします。")
                .setPositiveButton("設定を開く") { _, _ -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                .setNegativeButton("キャンセル", null).show()
        }
        findViewById<Button>(R.id.btnStoragePerm).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (!Environment.isExternalStorageManager()) startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply { data = Uri.parse("package:$packageName") })
                else toast("すでに許可済みです！")
            } else ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 200)
        }
        findViewById<Button>(R.id.btnPushClipboard).setOnClickListener {
            val user = auth.currentUser ?: return@setOnClickListener
            val text = (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            if (text.isNullOrBlank()) return@setOnClickListener toast("クリップボードが空です")
            db.collection("users").document(user.uid).collection("clipboard").add(mapOf("text" to text, "source" to Build.MODEL, "createdAt" to FieldValue.serverTimestamp()))
                .addOnSuccessListener { toast("送信しました！") }
        }
        findViewById<Button>(R.id.btnOpenWeb).setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://astetris.github.io/linker-droid/"))) }
        findViewById<Button>(R.id.btnOpenAdmin).setOnClickListener { promptAdminPasswordAndOpen() }
        findViewById<Button>(R.id.btnCheckUpdate).setOnClickListener { checkAppUpdate() }
        findViewById<Button>(R.id.btnLogout).setOnClickListener {
            stopService(Intent(this, LinkerService::class.java)); clearListeners(); auth.signOut(); googleSignInClient.signOut(); refreshUi(); toast("ログアウトしました")
        }

        // 機種選択ゲート処理
        spinnerDevices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedTargetIndex = position
                deviceList.getOrNull(position)?.id?.let { devId ->
                    getSharedPreferences("linkerdroid_ui_prefs", MODE_PRIVATE).edit().putString("last_target_device_id", devId).apply()
                }
                updateSelectedTargetText()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        btnConnectTarget.setOnClickListener {
            val t = currentTarget() ?: return@setOnClickListener toast("接続する機種がありません")
            val uid = auth.currentUser?.uid ?: return@setOnClickListener toast("ログインしてください")
            if (t.accessPassEnabled) {
                val expectedHash = sharedAccessPassHash.ifEmpty {
                    t.accessPassHash.ifEmpty { AccessSecurityManager.getEffectiveAccessPassHash(this) }
                }
                val inp = EditText(this).apply {
                    hint = "共通アクセスパスワードを入力"
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                AlertDialog.Builder(this)
                    .setTitle("🔒 パスワード認証 (${t.name})")
                    .setMessage("この端末はパスワード保護されています。全端末共通パスワードを入力してください。")
                    .setView(inp)
                    .setPositiveButton("アクセス") { _, _ ->
                        val h = AccessSecurityManager.hashAccessPassword(inp.text.toString().trim())
                        if (h == expectedHash) {
                            unlockedDeviceId = t.id
                            unlockedPassHash = h
                            AccessSecurityManager.logAccessForDevice(
                                uid, t.id, Build.MODEL,
                                "🔓 アクセスパスワード認証 成功",
                                status = "auth_success", authType = "access", authSuccess = true
                            )
                            updateSelectedTargetText()
                            toast("🔓 認証しました！")
                        } else {
                            AccessSecurityManager.logAccessForDevice(
                                uid, t.id, Build.MODEL,
                                "🔒 アクセスパスワード認証 失敗",
                                status = "auth_failed", authType = "access", authSuccess = false
                            )
                            toast("❌ パスワードが違います")
                        }
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            } else {
                unlockedDeviceId = t.id
                unlockedPassHash = ""
                AccessSecurityManager.logAccessForDevice(
                    uid, t.id, Build.MODEL,
                    "🔓 端末へアクセス (パス保護OFF)",
                    status = "start", authType = "none"
                )
                updateSelectedTargetText()
                toast("🔓 ${t.name} にアクセスしました")
            }
        }

        btnLockTarget.setOnClickListener {
            val uid = auth.currentUser?.uid
            val prevId = unlockedDeviceId
            if (uid != null && !prevId.isNullOrBlank()) {
                AccessSecurityManager.logAccessForDevice(uid, prevId, Build.MODEL, "🔒 アクセス終了", "end")
            }
            unlockedDeviceId = null
            unlockedPassHash = ""
            updateSelectedTargetText()
            toast("🔒 端末操作パネルを閉じました")
        }

        // 展開ワークスペース内の各種機能ボタン
        findViewById<Button>(R.id.btnStartVoiceCall).setOnClickListener { launchRemote("voice_call") }
        findViewById<Button>(R.id.btnStartVideoCall).setOnClickListener { launchRemote("video_call") }
        findViewById<Button>(R.id.btnOpenRemoteScreen).setOnClickListener { launchRemote("screen") }
        findViewById<Button>(R.id.btnOpenLiveCamera).setOnClickListener { launchRemote("camera_live", "back") }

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
        switchTab(getSharedPreferences("linkerdroid_ui_prefs", MODE_PRIVATE).getBoolean("last_tab_control", false))
        showLastCrashIfAny()
    }

    private fun syncAccessPassUi() {
        val enabled = AccessSecurityManager.isAccessPassEnabled(this)
        suppressSwitchEvents = true
        swAccessPassEnabled.isChecked = enabled
        suppressSwitchEvents = false
        txtAccessPassState.text = if (enabled) "現在：🔒 ON（全端末共通パスワードを要求します）" else "現在：🔓 OFF（パスワード不要でアクセス可）"
        txtAccessPassState.setTextColor(Color.parseColor(if (enabled) "#10B981" else "#94A3B8"))
    }

    private fun promptAdminPasswordAndOpen() {
        val uid = auth.currentUser?.uid ?: return toast("ログインしてください")
        db.collection("users").document(uid).collection("settings").document("security").get()
            .addOnSuccessListener { snap ->
                val savedAdminHash = snap.getString("adminPassHash")?.takeIf { it.isNotBlank() } ?: ""
                if (savedAdminHash.isNotEmpty()) {
                    AccessSecurityManager.updateSharedAdminPassHash(this, savedAdminHash)
                }
                val expectedHash = savedAdminHash.ifEmpty { AccessSecurityManager.getEffectiveAdminPassHash(this) }
                val curNotice = snap.getString("notice") ?: ""
                val curVer = snap.getString("latestVersion") ?: "1.6.7"
                showAdminAuthPrompt(expectedHash, curNotice, curVer)
            }
            .addOnFailureListener {
                showAdminAuthPrompt(AccessSecurityManager.getEffectiveAdminPassHash(this), "", "1.6.7")
            }
    }

    private fun showAdminAuthPrompt(expectedHash: String, curNotice: String, curVer: String) {
        val inp = EditText(this).apply {
            hint = "管理者パスワードを入力"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("🛡️ 管理者認証")
            .setMessage("全端末共通の管理者パスワードを入力してください。")
            .setView(inp)
            .setPositiveButton("開く") { _, _ ->
                val uid = auth.currentUser?.uid
                val enteredHash = AccessSecurityManager.hashAdminPassword(inp.text.toString().trim())
                val ok = (enteredHash == expectedHash)
                if (uid != null) {
                    val myId = DeviceInfoHelper.getDeviceId(this)
                    val targetIds = (deviceList.map { it.id } + myId).distinct()
                    targetIds.forEach { devId ->
                        AccessSecurityManager.logAccessForDevice(
                            uid, devId, Build.MODEL,
                            if (ok) "🛡️ 管理者パスワード認証 成功" else "🛡️ 管理者パスワード認証 失敗",
                            status = if (ok) "auth_success" else "auth_failed",
                            authType = "admin",
                            authSuccess = ok
                        )
                    }
                }
                if (ok) {
                    showAdminPanelDialog(curNotice, curVer)
                } else {
                    toast("❌ 管理者パスワードが違います")
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showAdminPanelDialog(curNotice: String, curVer: String) {
        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(42, 24, 42, 14)
        }
        val noticeEdit = EditText(this).apply { hint = "全端末向けお知らせバナー"; setText(curNotice) }
        val verEdit = EditText(this).apply { hint = "推奨バージョン (例: 1.6.3)"; setText(curVer) }
        val newAccessPassEdit = EditText(this).apply {
            hint = "新しい共通アクセスパスワード（空欄で変更なし）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val newAdminPassEdit = EditText(this).apply {
            hint = "新しい管理者パスワード（空欄で変更なし）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        container.addView(TextView(this).apply { text = "📢 お知らせ" })
        container.addView(noticeEdit)
        container.addView(TextView(this).apply { text = "📦 推奨バージョン" })
        container.addView(verEdit)
        container.addView(TextView(this).apply { text = "🔐 全端末共通アクセスパスワード変更" })
        container.addView(newAccessPassEdit)
        container.addView(TextView(this).apply { text = "🛡️ 全端末共通 管理者パスワード変更" })
        container.addView(newAdminPassEdit)

        container.addView(TextView(this).apply {
            text = "\n📜 アクセス履歴の管理（管理者専用）"
            textSize = 14f
            setPadding(0, 12, 0, 6)
        })

        val myId = DeviceInfoHelper.getDeviceId(this)
        val targets = if (deviceList.isNotEmpty()) deviceList.map { it.id to "${it.name} (${if (it.online) "🟢" else "⚪"} / 🔋${it.battery}% / v${it.appVersion})" }
        else listOf(myId to "この端末 (${Build.MODEL})")

        targets.forEach { (devId, label) ->
            container.addView(TextView(this).apply {
                text = "・$label"
                textSize = 12f
                setPadding(0, 6, 0, 2)
            })
            container.addView(Button(this).apply {
                text = "🗑️ この端末のアクセス履歴を消去"
                textSize = 11f
                setOnClickListener { clearAccessLogsAsAdmin(listOf(devId), label.substringBefore(" (")) }
            })
        }

        container.addView(Button(this).apply {
            text = "🗑️ 全端末のアクセス履歴を一括消去"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#E11D48"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                val allIds = (deviceList.map { it.id } + myId).distinct()
                clearAccessLogsAsAdmin(allIds, "全端末 (${allIds.size}台)")
            }
        })

        scroll.addView(container)

        AlertDialog.Builder(this)
            .setTitle("🛡️ 管理者パネル")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                val uid = auth.currentUser?.uid ?: return@setPositiveButton toast("ログインしてください")
                val secMap = mutableMapOf<String, Any>(
                    "notice" to noticeEdit.text.toString().trim(),
                    "latestVersion" to verEdit.text.toString().trim().ifEmpty { "1.6.7" },
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                val nAdmin = newAdminPassEdit.text.toString().trim()
                val newAdminHash = if (nAdmin.isNotEmpty()) AccessSecurityManager.hashAdminPassword(nAdmin) else ""
                if (newAdminHash.isNotEmpty()) {
                    secMap["adminPassHash"] = newAdminHash
                }
                val nAccess = newAccessPassEdit.text.toString().trim()
                val newAccessHash = if (nAccess.isNotEmpty()) AccessSecurityManager.hashAccessPassword(nAccess) else ""
                if (newAccessHash.isNotEmpty()) {
                    secMap["accessPassHash"] = newAccessHash
                }

                db.collection("users").document(uid).collection("settings").document("security")
                    .set(secMap, SetOptions.merge())
                    .addOnSuccessListener {
                        if (newAdminHash.isNotEmpty()) {
                            AccessSecurityManager.updateSharedAdminPassHash(this, newAdminHash)
                        }
                        if (newAccessHash.isNotEmpty()) {
                            AccessSecurityManager.updateSharedAccessPassHash(this, newAccessHash)
                            sharedAccessPassHash = newAccessHash
                            refreshServiceStatus()
                        }
                        toast("✅ 管理者設定を保存しました（全端末に反映）")
                    }
                    .addOnFailureListener { e ->
                        toast("❌ 保存失敗: ${e.message}")
                    }
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun clearAccessLogsAsAdmin(deviceIds: List<String>, label: String) {
        val uid = auth.currentUser?.uid ?: return
        if (deviceIds.isEmpty()) return toast("対象端末がありません")
        AlertDialog.Builder(this)
            .setTitle("🗑️ アクセス履歴の消去（管理者）")
            .setMessage("$label のアクセス履歴をすべて消去しますか？")
            .setPositiveButton("消去する") { _, _ ->
                deviceIds.distinct().forEach { devId ->
                    db.collection("users").document(uid).collection("devices").document(devId)
                        .collection("access_logs").get().addOnSuccessListener { snaps ->
                            snaps.documents.forEach { it.reference.delete() }
                        }
                }
                toast("✅ $label のアクセス履歴を消去しました")
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun launchRemote(sessionMode: String, camFacing: String = "back") {
        val t = currentTarget() ?: return toast("接続する端末がありません")
        if (!isTargetUnlocked(t)) return toast("先に「この機種にアクセス」を押してください")
        startActivity(Intent(this, RemoteControlActivity::class.java).apply {
            putExtra("deviceId", t.id)
            putExtra("deviceName", t.name)
            putExtra("localIp", t.localIp)
            putExtra("serverPort", t.serverPort)
            putExtra("serverToken", t.serverToken)
            putExtra("sessionMode", sessionMode)
            putExtra("passHash", unlockedPassHash)
            putExtra("camFacing", camFacing)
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
        swHostMic.isChecked = WebRtcScreenHost.hostMicEnabled
        swHostCam.isChecked = WebRtcScreenHost.hostCamEnabled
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
        syncAccessPassUi()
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
        getSharedPreferences("linkerdroid_ui_prefs", MODE_PRIVATE).edit().putBoolean("last_tab_control", showControl).apply()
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

        if (WebRtcScreenHost.isSessionActive) {
            val modeLabel = WebRtcScreenHost.modeLabelForLog(WebRtcScreenHost.activeSessionMode, WebRtcScreenHost.activeViewOnly)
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
        accessLogsListener?.remove(); accessLogsListener = null
        securityListener?.remove(); securityListener = null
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
                    accessPassEnabled = d.getBoolean("accessPassEnabled") == true,
                    accessPassHash = d.getString("accessPassHash") ?: "",
                    isBeingViewed = d.getBoolean("isBeingViewed") == true,
                    activeViewerName = d.getString("activeViewerName") ?: "",
                    activeSessionMode = d.getString("activeSessionMode") ?: "",
                    appVersion = d.getString("appVersion") ?: "1.6.7"
                )
            }?.sortedBy { if (it.id == myId) 1 else 0 } ?: emptyList()

            val prevTargetId = currentTarget()?.id
            deviceList.clear(); deviceList.addAll(list)
            val labels = list.map {
                val lockIcon = if (it.accessPassEnabled) " 🔒" else ""
                "${if (it.online) "🟢" else "⚪"} ${it.name}${if (it.id == myId) " (この端末)" else ""}$lockIcon [🔋${it.battery}%]"
            }
            val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            spinnerDevices.adapter = adapter
            val savedTargetId = getSharedPreferences("linkerdroid_ui_prefs", MODE_PRIVATE).getString("last_target_device_id", null)
            val preferredId = prevTargetId ?: savedTargetId
            val keepIdx = if (preferredId != null) deviceList.indexOfFirst { it.id == preferredId } else -1
            selectedTargetIndex = when {
                keepIdx >= 0 -> keepIdx
                selectedTargetIndex in deviceList.indices -> selectedTargetIndex
                else -> 0
            }
            if (deviceList.isNotEmpty()) spinnerDevices.setSelection(selectedTargetIndex)
            updateSelectedTargetText()
        }

        // 全端末共通のアクセス／管理者パスワードハッシュを購読
        securityListener = db.collection("users").document(uid).collection("settings").document("security")
            .addSnapshotListener { snap, _ ->
                val h = snap?.getString("accessPassHash") ?: ""
                val ah = snap?.getString("adminPassHash") ?: ""
                sharedAccessPassHash = h
                AccessSecurityManager.updateSharedAccessPassHash(this, h)
                AccessSecurityManager.updateSharedAdminPassHash(this, ah)
                updateSelectedTargetText()
            }

        // この端末のアクセス履歴をリアルタイム購読（パスワード成功／失敗バッジ付き）
        val fmt = SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN)
        accessLogsListener = db.collection("users").document(uid).collection("devices").document(myId)
            .collection("access_logs").orderBy("createdAt", Query.Direction.DESCENDING).limit(30)
            .addSnapshotListener { snaps, _ ->
                val lines = snaps?.documents?.map { doc ->
                    val tStr = (doc.get("createdAt") as? Timestamp)?.toDate()?.let { fmt.format(it) } ?: "たった今"
                    val v = doc.getString("viewerName") ?: "別端末"
                    val a = doc.getString("action") ?: "アクセス"
                    val authSuccess = doc.getBoolean("authSuccess")
                    val badge = when (authSuccess) {
                        true -> "【✅成功】"
                        false -> "【❌失敗】"
                        null -> ""
                    }
                    "・[$tStr] $badge$v — $a"
                } ?: emptyList()
                txtAccessHistory.text = if (lines.isEmpty()) "アクセス履歴はまだありません" else lines.joinToString("\n")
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

    private fun isTargetUnlocked(t: RemoteDevice?): Boolean {
        if (t == null || unlockedDeviceId != t.id) return false
        if (t.accessPassEnabled) {
            val expectedHash = sharedAccessPassHash.ifEmpty {
                t.accessPassHash.ifEmpty { AccessSecurityManager.getEffectiveAccessPassHash(this) }
            }
            if (expectedHash.isNotEmpty() && unlockedPassHash != expectedHash) {
                unlockedDeviceId = null
                unlockedPassHash = ""
                return false
            }
        }
        return true
    }

    private fun okMark(v: Boolean) = if (v) "🟢 許可" else "⚪ 未許可"

    private fun updateSelectedTargetText() {
        val t = currentTarget()
        if (t == null) {
            controlWorkspace.visibility = View.GONE
            btnLockTarget.visibility = View.GONE
            txtSelectPrompt.text = "他のスマホにもリンカードロイドを入れて同じアカウントでログインしてください。"
            return
        }

        val unlocked = isTargetUnlocked(t)
        controlWorkspace.visibility = if (unlocked) View.VISIBLE else View.GONE
        btnLockTarget.visibility = if (unlocked) View.VISIBLE else View.GONE
        btnConnectTarget.text = when {
            unlocked -> "✅ アクセス中 (${t.name})"
            t.accessPassEnabled -> "🔒 パスワード入力してアクセス"
            else -> "🔓 この機種にアクセス"
        }
        txtSelectPrompt.text = when {
            unlocked -> "操作パネルを展開中（別機種を選ぶか「閉じる」でロック）"
            t.accessPassEnabled -> "🔒 この端末はパスワード保護がONです。認証後に全機能が表示されます。"
            else -> "「この機種にアクセス」を押すと画面共有・通話・カメラ等の全機能が表示されます。"
        }
        if (!unlocked) return

        val activeLine = if (t.isBeingViewed) "\n🔴 現在アクセス中: ${t.activeViewerName} (${t.activeSessionMode})" else ""
        val volErr = if (t.lastVolumeError.isNotBlank()) "\n⚠️ ${t.lastVolumeError}" else ""
        txtTargetVol.text = "🔊 メディア: ${t.volMedia}/${t.volMediaMax} ｜ 🔔 着信: ${t.volRing}/${t.volRingMax}$volErr"
        txtTargetInfo.text = "${if (t.online) "🟢 オンライン" else "⚪ オフライン"} | 🔋${t.battery}% (${t.temp}°C)\nIP: ${t.localIp.ifEmpty { "未取得" }} (v${t.appVersion})$activeLine"

        txtTargetPerms.text = buildString {
            append("🔐 パスワード保護：${if (t.accessPassEnabled) "🔒 ON" else "🔓 OFF"}\n")
            append("🖥️ 画面共有：${if (t.screenSharing) "🟢 共有ON" else "⚪ OFF"}\n")
            append("👆 遠隔タッチ(ユーザー補助)：${okMark(t.remoteControlReady)} / 相手許可SW:${if (t.hostAllowRemote) "ON" else "OFF"}\n")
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
        if (!isTargetUnlocked(t)) return toast("先に「この機種にアクセス」を押してください")
        val fullPayload = payload.toMutableMap()
        if (unlockedPassHash.isNotEmpty()) fullPayload["passHash"] = unlockedPassHash
        fullPayload["viewerName"] = Build.MODEL
        db.collection("users").document(user.uid).collection("devices").document(t.id).collection("commands")
            .add(mapOf("type" to type, "payload" to fullPayload, "status" to "pending", "createdAt" to FieldValue.serverTimestamp()))
            .addOnSuccessListener { toast("送信しました！") }
    }

    private fun checkAppUpdate() {
        toast("確認中...")
        CoroutineScope(Dispatchers.Main).launch {
            val rel = UpdateChecker.fetchLatest() ?: return@launch toast("取得失敗")
            val cur = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "1.6.7" } catch (_: Exception) { "1.6.7" }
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
