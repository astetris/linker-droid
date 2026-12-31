package com.astetris.linkerdroid

import android.Manifest
import android.app.Activity
import android.app.TimePickerDialog
import java.util.Calendar
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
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
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.WindowManager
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
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val WEB_CLIENT_ID = "447858658087-3274q74748at83l6bbqja6sf0ihvt2m1.apps.googleusercontent.com"
        private const val WEB_BASE_URL = "https://astetris.github.io/linker-droid/"
    }

    data class RemoteDevice(
        val id: String, val name: String, val battery: Int, val temp: Double,
        val localIp: String, val serverPort: Int, val serverToken: String,
        val online: Boolean, val screenSharing: Boolean, val privacyMode: Boolean,
        val remoteControlReady: Boolean,
        val currentAppPkg: String, val currentAppName: String, val currentBrowserUrl: String,
        val permCamera: Boolean, val permMic: Boolean, val permNotifListener: Boolean,
        val permPostNotif: Boolean, val permStorage: Boolean, val permDndPolicy: Boolean,
        val volMedia: Int, val volMediaMax: Int, val volRing: Int, val volRingMax: Int,
        val lastVolumeError: String,
        val hostBgmEnabled: Boolean, val hostAllowRemote: Boolean,
        val accessPassEnabled: Boolean, val accessPassHash: String,
        val isBeingViewed: Boolean, val activeViewerCount: Int,
        val activeViewerName: String, val activeSessionMode: String,
        val appVersion: String,
        val nickname: String = "",
        val detailedName: String = "",
        val deviceType: String = "phone",
        val androidVersion: String = ""
    )

    data class InviteRecord(
        val code: String,
        val name: String = "",
        val hostDeviceId: String,
        val hostDeviceName: String,
        val allowControl: Boolean,
        val status: String, // "active" | "paused" | "revoked"
        val timeMode: String,
        val durationLabel: String,
        val expiresAtMs: Long,
        val createdAtMs: Long
    )

    data class LoggedSession(
        val id: String,
        val displayName: String,
        val model: String,
        val platform: String,
        val os: String,
        val online: Boolean,
        val lastSeenMs: Long,
        val nickname: String = "",
        val detailedName: String = "",
        val deviceType: String = ""
    )

    private val auth by lazy { FirebaseAuth.getInstance() }
    private val db by lazy { FirebaseFirestore.getInstance() }
    private lateinit var googleSignInClient: GoogleSignInClient

    private lateinit var adminModeBanner: LinearLayout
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

    // ホスト側UI
    private lateinit var hostActiveViewersCard: LinearLayout
    private lateinit var hostActiveViewersContainer: LinearLayout
    private lateinit var txtMyDetailedDevice: TextView
    private lateinit var rowMyNicknameEditor: LinearLayout
    private lateinit var btnEditMyNickname: Button
    private lateinit var editDeviceNickname: EditText
    private lateinit var txtLoggedInSessions: TextView
    private lateinit var adminSessionsContainer: LinearLayout
    private lateinit var btnInvPermView: Button
    private lateinit var btnInvPermCtrl: Button
    private lateinit var btnInvModeDuration: Button
    private lateinit var btnInvModeUntil: Button
    private lateinit var btnInvTimePicker: Button
    private lateinit var editInvName: EditText
    private lateinit var txtInviteDeleteLockNote: TextView
    private lateinit var btnAdminDeleteAllInvites: Button
    private lateinit var inviteHistoryContainer: LinearLayout

    // 管理者モード（インラインUI）
    private lateinit var txtAccessHistoryLockNote: TextView
    private lateinit var btnAdminClearMyHistory: Button
    private lateinit var cardAdminSettings: LinearLayout
    private lateinit var editAdminNotice: EditText
    private lateinit var editAdminVer: EditText
    private lateinit var editAdminNewAccessPass: EditText
    private lateinit var editAdminNewAdminPass: EditText
    private lateinit var adminHistoryDevicesContainer: LinearLayout
    private lateinit var btnToggleAdminMode: Button

    // パスワード保護・履歴・共有スイッチ
    private lateinit var txtAccessPassState: TextView
    private lateinit var swAccessPassEnabled: Switch
    private lateinit var txtAccessHistory: TextView

    private lateinit var btnToggleLocalPointer: Button
    private lateinit var swFloatingPointerIcon: Switch
    private lateinit var swHostPrivacy: Switch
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

    // コントロール側
    private lateinit var spinnerDevices: Spinner
    private lateinit var txtSelectPrompt: TextView
    private lateinit var btnConnectTarget: Button
    private lateinit var btnLockTarget: Button
    private lateinit var controlWorkspace: LinearLayout
    private lateinit var cardTargetForeground: LinearLayout
    private lateinit var txtTargetApp: TextView
    private lateinit var txtTargetUrl: TextView
    private lateinit var rowTargetUrlActions: LinearLayout
    private lateinit var txtTargetInfo: TextView
    private lateinit var txtTargetPerms: TextView
    private lateinit var txtTargetVol: TextView
    private lateinit var imgLastSnap: ImageView
    private lateinit var txtRecentNotifs: TextView

    private val deviceList = mutableListOf<RemoteDevice>()
    private val sessionList = mutableListOf<LoggedSession>()
    private var selectedTargetIndex = 0
    private var unlockedDeviceId: String? = null
    private var unlockedPassHash: String = ""
    private val inviteList = mutableListOf<InviteRecord>()
    private var invAllowControl = false
    private var invTimeMode = "duration" // "duration" | "until"
    private var invDurHour = 0
    private var invDurMin = 30
    private var invUntilHour = Calendar.getInstance().apply { add(Calendar.MINUTE, 30) }.get(Calendar.HOUR_OF_DAY)
    private var invUntilMin = Calendar.getInstance().apply { add(Calendar.MINUTE, 30) }.get(Calendar.MINUTE)
    private var activeSecureDialogCount = 0

    private var currentAdminNotice: String = ""
    private var currentAdminVer: String = "1.8.1"

    private var devicesListener: ListenerRegistration? = null
    private var snapsListener: ListenerRegistration? = null
    private var notifsListener: ListenerRegistration? = null
    private var accessLogsListener: ListenerRegistration? = null
    private var securityListener: ListenerRegistration? = null
    private var sessionsListener: ListenerRegistration? = null
    private var myInviteListener: ListenerRegistration? = null
    private var sharedAccessPassHash: String = ""

    private val googleLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        try {
            val idToken = task.getResult(ApiException::class.java).idToken ?: return@registerForActivityResult toast("トークン取得失敗（FirebaseのSHA-1を確認）")
            auth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null))
                .addOnSuccessListener { toast("Googleログイン成功！"); completeLoginAndStartService() }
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

    // 🔒 パスワード表示・入力がある画面ではOSレベル(FLAG_SECURE)で画面共有＆スクショから完全遮断
    private fun updateWindowSecurityFlag() {
        val needSecure = (auth.currentUser == null) ||
            AccessSecurityManager.isAdminModeEnabled(this) ||
            (activeSecureDialogCount > 0)
        if (needSecure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun showSecurePasswordDialog(builder: AlertDialog.Builder) {
        activeSecureDialogCount++
        updateWindowSecurityFlag()
        val dialog = builder.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener {
            activeSecureDialogCount = (activeSecureDialogCount - 1).coerceAtLeast(0)
            updateWindowSecurityFlag()
        }
        dialog.show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        WebRtcScreenHost.loadPrefs(this)

        googleSignInClient = GoogleSignIn.getClient(this, GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN).requestIdToken(WEB_CLIENT_ID).requestEmail().build())

        adminModeBanner = findViewById(R.id.adminModeBanner)
        hostAccessBanner = findViewById(R.id.hostAccessBanner)
        txtHostAccessBanner = findViewById(R.id.txtHostAccessBanner)
        loginCard = findViewById(R.id.loginCard); mainCard = findViewById(R.id.mainCard)
        panelHost = findViewById(R.id.panelHost); panelControl = findViewById(R.id.panelControl)
        tabHostBtn = findViewById(R.id.tabHostBtn); tabControlBtn = findViewById(R.id.tabControlBtn)
        txtAccount = findViewById(R.id.txtAccount); txtStatus = findViewById(R.id.txtStatus)
        txtRemoteReady = findViewById(R.id.txtRemoteReady); txtLanInfo = findViewById(R.id.txtLanInfo)

        hostActiveViewersCard = findViewById(R.id.hostActiveViewersCard)
        hostActiveViewersContainer = findViewById(R.id.hostActiveViewersContainer)
        txtMyDetailedDevice = findViewById(R.id.txtMyDetailedDevice)
        rowMyNicknameEditor = findViewById(R.id.rowMyNicknameEditor)
        btnEditMyNickname = findViewById(R.id.btnEditMyNickname)
        editDeviceNickname = findViewById(R.id.editDeviceNickname)
        txtLoggedInSessions = findViewById(R.id.txtLoggedInSessions)
        adminSessionsContainer = findViewById(R.id.adminSessionsContainer)
        btnInvPermView = findViewById(R.id.btnInvPermView)
        btnInvPermCtrl = findViewById(R.id.btnInvPermCtrl)
        btnInvModeDuration = findViewById(R.id.btnInvModeDuration)
        btnInvModeUntil = findViewById(R.id.btnInvModeUntil)
        btnInvTimePicker = findViewById(R.id.btnInvTimePicker)
        editInvName = findViewById(R.id.editInvName)
        txtInviteDeleteLockNote = findViewById(R.id.txtInviteDeleteLockNote)
        btnAdminDeleteAllInvites = findViewById(R.id.btnAdminDeleteAllInvites)
        inviteHistoryContainer = findViewById(R.id.inviteHistoryContainer)

        txtAccessHistoryLockNote = findViewById(R.id.txtAccessHistoryLockNote)
        btnAdminClearMyHistory = findViewById(R.id.btnAdminClearMyHistory)
        cardAdminSettings = findViewById(R.id.cardAdminSettings)
        editAdminNotice = findViewById(R.id.editAdminNotice)
        editAdminVer = findViewById(R.id.editAdminVer)
        editAdminNewAccessPass = findViewById(R.id.editAdminNewAccessPass)
        editAdminNewAdminPass = findViewById(R.id.editAdminNewAdminPass)
        adminHistoryDevicesContainer = findViewById(R.id.adminHistoryDevicesContainer)
        btnToggleAdminMode = findViewById(R.id.btnToggleAdminMode)

        txtAccessPassState = findViewById(R.id.txtAccessPassState)
        swAccessPassEnabled = findViewById(R.id.swAccessPassEnabled)
        txtAccessHistory = findViewById(R.id.txtAccessHistory)

        btnToggleLocalPointer = findViewById(R.id.btnToggleLocalPointer)
        swFloatingPointerIcon = findViewById(R.id.swFloatingPointerIcon)
        swHostPrivacy = findViewById(R.id.swHostPrivacy)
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
        cardTargetForeground = findViewById(R.id.cardTargetForeground)
        txtTargetApp = findViewById(R.id.txtTargetApp)
        txtTargetUrl = findViewById(R.id.txtTargetUrl)
        rowTargetUrlActions = findViewById(R.id.rowTargetUrlActions)
        txtTargetInfo = findViewById(R.id.txtTargetInfo)
        txtTargetPerms = findViewById(R.id.txtTargetPerms)
        txtTargetVol = findViewById(R.id.txtTargetVol)
        imgLastSnap = findViewById(R.id.imgLastSnap)
        txtRecentNotifs = findViewById(R.id.txtRecentNotifs)

        // 管理者モード切替・インライン操作
        findViewById<Button>(R.id.btnAdminModeBannerOff).setOnClickListener { setAdminMode(false) }
        findViewById<Button>(R.id.btnAdminTurnOffInline).setOnClickListener { setAdminMode(false) }
        btnToggleAdminMode.setOnClickListener {
            if (AccessSecurityManager.isAdminModeEnabled(this)) setAdminMode(false)
            else promptEnableAdminMode()
        }
        findViewById<Button>(R.id.btnAdminSaveInline).setOnClickListener { saveAdminSettingsInline() }
        btnAdminClearMyHistory.setOnClickListener {
            clearAccessLogsAsAdmin(listOf(DeviceInfoHelper.getDeviceId(this)), "この端末")
        }
        findViewById<Button>(R.id.btnAdminClearAllLogsInline).setOnClickListener {
            val allIds = (deviceList.map { it.id } + DeviceInfoHelper.getDeviceId(this)).distinct()
            clearAccessLogsAsAdmin(allIds, "全端末 (${allIds.size}台)")
        }

        findViewById<Button>(R.id.btnHostKickViewer).setOnClickListener {
            WebRtcScreenHost.kickCurrentViewer("アプリ画面から全切断されました")
            toast("すべての接続を終了しました")
        }

        refreshMyDeviceDetailUi()
        val openNicknameEditor = {
            editDeviceNickname.setText(DeviceInfoHelper.getSavedNickname(this))
            editDeviceNickname.setSelection(editDeviceNickname.text.length)
            rowMyNicknameEditor.visibility = View.VISIBLE
            btnEditMyNickname.visibility = View.GONE
            editDeviceNickname.requestFocus()
            editDeviceNickname.post {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(editDeviceNickname, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        val closeNicknameEditor = {
            editDeviceNickname.clearFocus()
            rowMyNicknameEditor.visibility = View.GONE
            btnEditMyNickname.visibility = View.VISIBLE
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(editDeviceNickname.windowToken, 0)
        }
        val saveMyNicknameAction = {
            val rawNick = editDeviceNickname.text.toString().trim()
            val now = System.currentTimeMillis()
            DeviceInfoHelper.setDeviceNickname(this, rawNick, now)
            refreshMyDeviceDetailUi()
            val uid = auth.currentUser?.uid
            val myId = DeviceInfoHelper.getDeviceId(this)
            val detailed = DeviceInfoHelper.getDetailedDeviceName(this)
            val disp = DeviceInfoHelper.getDisplayName(this)
            if (uid != null) {
                db.collection("users").document(uid).collection("devices").document(myId).set(
                    mapOf(
                        "name" to disp,
                        "nickname" to rawNick,
                        "detailedName" to detailed,
                        "deviceType" to DeviceInfoHelper.getDeviceType(this),
                        "nicknameUpdatedAt" to now
                    ),
                    SetOptions.merge()
                )
            }
            publishMySessionPresence()
            refreshServiceStatus()
            closeNicknameEditor()
            toast(if (rawNick.isNotEmpty()) "🏷️ あだ名を保存しました：$disp" else "🏷️ あだ名を解除しました：$detailed")
        }
        btnEditMyNickname.setOnClickListener { openNicknameEditor() }
        txtMyDetailedDevice.setOnClickListener { openNicknameEditor() }
        findViewById<Button>(R.id.btnSaveNickname).setOnClickListener { saveMyNicknameAction() }
        findViewById<Button>(R.id.btnCancelNickname).setOnClickListener {
            editDeviceNickname.setText(DeviceInfoHelper.getSavedNickname(this))
            closeNicknameEditor()
        }
        editDeviceNickname.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                saveMyNicknameAction()
                true
            } else false
        }

        btnInvPermView.setOnClickListener { invAllowControl = false; refreshInviteBuilderUi() }
        btnInvPermCtrl.setOnClickListener { invAllowControl = true; refreshInviteBuilderUi() }
        btnInvModeDuration.setOnClickListener { invTimeMode = "duration"; refreshInviteBuilderUi() }
        btnInvModeUntil.setOnClickListener {
            invTimeMode = "until"
            val cal = Calendar.getInstance().apply { add(Calendar.MINUTE, 30) }
            invUntilHour = cal.get(Calendar.HOUR_OF_DAY)
            invUntilMin = cal.get(Calendar.MINUTE)
            refreshInviteBuilderUi()
        }
        btnInvTimePicker.setOnClickListener { openInviteClockPicker() }
        findViewById<Button>(R.id.btnCreateInvite).setOnClickListener { createOneTimeInvite() }
        btnAdminDeleteAllInvites.setOnClickListener { deleteAllInvitesAsAdmin() }
        refreshInviteBuilderUi()

        syncAccessPassUi()
        swAccessPassEnabled.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            AccessSecurityManager.setAccessPassEnabled(this, checked)
            syncAccessPassUi()
            refreshServiceStatus()
            toast(if (checked) "🔒 共通アクセスパスワードをONにしました" else "🔓 アクセスパスワードをOFFにしました")
        }

        swHostPrivacy.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            WebRtcScreenHost.setPrivacyMode(checked)
            refreshServiceStatus()
            toast(if (checked) "🙈 プライバシー隠しON（映像＆BGM一時非表示）" else "👁️ プライバシー隠し解除")
        }
        btnToggleLocalPointer.setOnClickListener {
            val svc = LinkerAccessibilityService.instance
            if (svc == null) {
                AlertDialog.Builder(this)
                    .setTitle("ユーザー補助が必要です")
                    .setMessage("自分ポインター（見る専）と音量上下同時押し解除を使うには、「リンカードロイド遠隔操作」のユーザー補助をONにしてください。")
                    .setPositiveButton("設定を開く") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    .setNegativeButton("閉じる", null)
                    .show()
            } else {
                svc.toggleLocalPointerMode("アプリ内")
                syncHostSwitches()
            }
        }
        swFloatingPointerIcon.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            LinkerAccessibilityService.saveFloatingEnabledPref(this, checked)
            val svc = LinkerAccessibilityService.instance
            if (svc != null) {
                svc.setFloatingButtonEnabled(checked)
                toast(if (checked) "🎈 ワンタップ切替ボタンを表示しました" else "🎈 ワンタップ切替ボタンを非表示にしました")
            } else if (checked) {
                toast("設定を保存しました。ユーザー補助をONにすると表示されます")
            }
            syncHostSwitches()
        }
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

        WebRtcScreenHost.onHostUiUpdate = {
            runOnUiThread {
                syncAccessPassUi()
                syncHostSwitches()
                syncActiveViewersUi()
                syncViewerCamPreview()
                refreshUi()
            }
        }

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
            auth.signInWithEmailAndPassword(e, p).addOnSuccessListener { editPassword.setText(""); completeLoginAndStartService() }.addOnFailureListener { toast("失敗: ${it.message}") }
        }
        findViewById<Button>(R.id.btnSignup).setOnClickListener {
            val e = editEmail.text.toString().trim(); val p = editPassword.text.toString()
            if (e.isEmpty() || p.length < 6) return@setOnClickListener toast("メールと6文字以上のパスワードを入力")
            auth.createUserWithEmailAndPassword(e, p).addOnSuccessListener { editPassword.setText(""); toast("登録しました！"); completeLoginAndStartService() }.addOnFailureListener { toast("失敗: ${it.message}") }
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
            AlertDialog.Builder(this).setTitle("遠隔操作・表示中アプリ検知（ユーザー補助）")
                .setMessage("「ダウンロードしたアプリ」→「リンカードロイド遠隔操作」をONにしてください。\n遠隔タッチ・レーザーポインター・表示中アプリ＆URL検知が有効になります。\n※押せない場合は、アプリ情報右上「⋮」→「制限付き設定を許可」を先にONにします。")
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
            db.collection("users").document(user.uid).collection("clipboard").add(mapOf("text" to text, "source" to DeviceInfoHelper.getDeviceNickname(this), "createdAt" to FieldValue.serverTimestamp()))
                .addOnSuccessListener { toast("送信しました！") }
        }
        findViewById<Button>(R.id.btnOpenWeb).setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(WEB_BASE_URL))) }
        findViewById<Button>(R.id.btnCheckUpdate).setOnClickListener { checkAppUpdate() }
        findViewById<Button>(R.id.btnLogout).setOnClickListener { performLogout() }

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

        // アクセスパスワード入力ダイアログも FLAG_SECURE で画面共有から完全遮断
        btnConnectTarget.setOnClickListener {
            val t = currentTarget() ?: return@setOnClickListener toast("接続する機種がありません")
            val uid = auth.currentUser?.uid ?: return@setOnClickListener toast("ログインしてください")
            val viewerLabel = DeviceInfoHelper.getDeviceNickname(this)
            if (t.accessPassEnabled) {
                val expectedHash = sharedAccessPassHash.ifEmpty {
                    t.accessPassHash.ifEmpty { AccessSecurityManager.getEffectiveAccessPassHash(this) }
                }
                val inp = EditText(this).apply {
                    hint = "共通アクセスパスワードを入力"
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                val builder = AlertDialog.Builder(this)
                    .setTitle("🔒 パスワード認証 (${t.name})")
                    .setMessage("この端末はパスワード保護されています。全端末共通パスワードを入力してください。（画面共有には映りません）")
                    .setView(inp)
                    .setPositiveButton("アクセス") { _, _ ->
                        val h = AccessSecurityManager.hashAccessPassword(inp.text.toString().trim())
                        if (h == expectedHash) {
                            unlockedDeviceId = t.id
                            unlockedPassHash = h
                            AccessSecurityManager.logAccessForDevice(uid, t.id, viewerLabel, "🔓 アクセスパスワード認証 成功", status = "auth_success", authType = "access", authSuccess = true)
                            publishMySessionPresence(t.name)
                            updateSelectedTargetText()
                            toast("🔓 認証しました！")
                        } else {
                            AccessSecurityManager.logAccessForDevice(uid, t.id, viewerLabel, "🔒 アクセスパスワード認証 失敗", status = "auth_failed", authType = "access", authSuccess = false)
                            toast("❌ パスワードが違います")
                        }
                    }
                    .setNegativeButton("キャンセル", null)
                showSecurePasswordDialog(builder)
            } else {
                unlockedDeviceId = t.id
                unlockedPassHash = ""
                AccessSecurityManager.logAccessForDevice(uid, t.id, viewerLabel, "🔓 端末へアクセス (パス保護OFF)", status = "start", authType = "none")
                publishMySessionPresence(t.name)
                updateSelectedTargetText()
                toast("🔓 ${t.name} にアクセスしました")
            }
        }

        btnLockTarget.setOnClickListener {
            val uid = auth.currentUser?.uid
            val prevId = unlockedDeviceId
            if (uid != null && !prevId.isNullOrBlank()) {
                AccessSecurityManager.logAccessForDevice(uid, prevId, DeviceInfoHelper.getDeviceNickname(this), "🔒 アクセス終了", "end")
            }
            unlockedDeviceId = null
            unlockedPassHash = ""
            publishMySessionPresence("")
            updateSelectedTargetText()
            toast("🔒 端末操作パネルを閉じました")
        }

        findViewById<Button>(R.id.btnOpenTargetBrowserUrl).setOnClickListener {
            val url = currentTarget()?.currentBrowserUrl ?: ""
            if (url.isNotBlank()) try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Throwable) { toast("URLを開けません") }
        }
        findViewById<Button>(R.id.btnCopyTargetBrowserUrl).setOnClickListener {
            val url = currentTarget()?.currentBrowserUrl ?: ""
            if (url.isNotBlank()) {
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("TargetUrl", url))
                toast("📋 URLをコピーしました")
            }
        }

        findViewById<Button>(R.id.btnStartVoiceCall).setOnClickListener { launchRemote("voice_call") }
        findViewById<Button>(R.id.btnStartVideoCall).setOnClickListener { launchRemote("video_call") }
        findViewById<Button>(R.id.btnOpenRemoteScreen).setOnClickListener { launchRemote("screen") }
        findViewById<Button>(R.id.btnOpenLiveCamera).setOnClickListener { launchRemote("camera_live", "back") }
        findViewById<Button>(R.id.btnPickLaunchApp).setOnClickListener { showRemoteAppLauncherDialog() }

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
        findViewById<Button>(R.id.btnCtrlUrl).setOnClickListener {
            var u = editCtrlText.text.toString().trim()
            if (u.isNotEmpty()) {
                if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
                sendToTarget("open_url", mapOf("url" to u)); editCtrlText.setText("")
            }
        }
        findViewById<Button>(R.id.btnCtrlClip).setOnClickListener { val t = editCtrlText.text.toString().trim(); if (t.isNotEmpty()) { sendToTarget("set_clipboard", mapOf("text" to t)); editCtrlText.setText("") } }

        findViewById<Button>(R.id.btnCtrlCamBack).setOnClickListener { sendToTarget("camera_snap", mapOf("facing" to "back", "flash" to false)); toast("背面カメラ撮影中...") }
        findViewById<Button>(R.id.btnCtrlCamFront).setOnClickListener { sendToTarget("camera_snap", mapOf("facing" to "front", "flash" to false)); toast("前面カメラ撮影中...") }
        findViewById<Button>(R.id.btnCtrlRec5).setOnClickListener { sendToTarget("record_audio", mapOf("seconds" to 5)); toast("5秒録音開始！") }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasPerm(Manifest.permission.POST_NOTIFICATIONS)) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
        syncHostSwitches()
        syncActiveViewersUi()
        refreshUi()
        switchTab(getSharedPreferences("linkerdroid_ui_prefs", MODE_PRIVATE).getBoolean("last_tab_control", false))
        showLastCrashIfAny()
    }

    // ===== 継続式 管理者モード制御 =====
    private fun setAdminMode(enabled: Boolean) {
        AccessSecurityManager.setAdminModeEnabled(this, enabled)
        if (!enabled) {
            editAdminNewAccessPass.setText("")
            editAdminNewAdminPass.setText("")
            toast("🔒 管理者モードをOFFにしました")
        } else {
            editAdminNotice.setText(currentAdminNotice)
            editAdminVer.setText(currentAdminVer.ifEmpty { "1.8.1" })
            toast("🛡️ 管理者モードをONにしました（OFFにするまで継続）")
        }
        applyAdminModeUi()
    }

    private fun applyAdminModeUi() {
        val loggedIn = (auth.currentUser != null)
        val isAdmin = loggedIn && AccessSecurityManager.isAdminModeEnabled(this)

        adminModeBanner.visibility = if (isAdmin) View.VISIBLE else View.GONE
        cardAdminSettings.visibility = if (isAdmin) View.VISIBLE else View.GONE
        btnAdminClearMyHistory.visibility = if (isAdmin) View.VISIBLE else View.GONE
        txtAccessHistoryLockNote.visibility = if (isAdmin) View.GONE else View.VISIBLE
        btnToggleAdminMode.text = if (isAdmin) "🔒 管理者モードをOFFにする" else "🛡️ 管理者モードをONにする（パスワード認証）"
        btnToggleAdminMode.setBackgroundColor(Color.parseColor(if (isAdmin) "#E11D48" else "#4C1D95"))

        txtInviteDeleteLockNote.visibility = if (isAdmin) View.GONE else View.VISIBLE
        btnAdminDeleteAllInvites.visibility = if (isAdmin) View.VISIBLE else View.GONE
        renderLoggedInSessionsUi()
        renderAdminHistoryDevicesUi()
        renderInviteHistoryUi()
        updateWindowSecurityFlag()
    }

    private fun promptEnableAdminMode() {
        val uid = auth.currentUser?.uid ?: return toast("ログインしてください")
        db.collection("users").document(uid).collection("settings").document("security").get()
            .addOnSuccessListener { snap ->
                val savedAdminHash = snap.getString("adminPassHash")?.takeIf { it.isNotBlank() } ?: ""
                if (savedAdminHash.isNotEmpty()) AccessSecurityManager.updateSharedAdminPassHash(this, savedAdminHash)
                currentAdminNotice = snap.getString("notice") ?: ""
                currentAdminVer = snap.getString("latestVersion") ?: "1.8.1"
                val expectedHash = savedAdminHash.ifEmpty { AccessSecurityManager.getEffectiveAdminPassHash(this) }
                showAdminAuthPrompt(expectedHash)
            }
            .addOnFailureListener {
                showAdminAuthPrompt(AccessSecurityManager.getEffectiveAdminPassHash(this))
            }
    }

    private fun showAdminAuthPrompt(expectedHash: String) {
        val inp = EditText(this).apply {
            hint = "管理者パスワードを入力"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("🛡️ 管理者モードへ切替")
            .setMessage("全端末共通の管理者パスワードを入力してください。（画面共有には映りません）")
            .setView(inp)
            .setPositiveButton("ONにする") { _, _ ->
                val uid = auth.currentUser?.uid
                val enteredHash = AccessSecurityManager.hashAdminPassword(inp.text.toString().trim())
                val ok = (enteredHash == expectedHash)
                if (uid != null) {
                    val myId = DeviceInfoHelper.getDeviceId(this)
                    val targetIds = (deviceList.map { it.id } + myId).distinct()
                    targetIds.forEach { devId ->
                        AccessSecurityManager.logAccessForDevice(
                            uid, devId, DeviceInfoHelper.getDeviceNickname(this),
                            if (ok) "🛡️ 管理者モード認証 成功" else "🛡️ 管理者モード認証 失敗",
                            status = if (ok) "auth_success" else "auth_failed",
                            authType = "admin", authSuccess = ok
                        )
                    }
                }
                if (ok) setAdminMode(true)
                else toast("❌ 管理者パスワードが違います")
            }
            .setNegativeButton("キャンセル", null)
        showSecurePasswordDialog(builder)
    }

    private fun saveAdminSettingsInline() {
        val uid = auth.currentUser?.uid ?: return toast("ログインしてください")
        if (!AccessSecurityManager.isAdminModeEnabled(this)) return toast("管理者モードをONにしてください")
        val noticeVal = editAdminNotice.text.toString().trim()
        val verVal = editAdminVer.text.toString().trim().ifEmpty { "1.8.1" }
        val secMap = mutableMapOf<String, Any>(
            "notice" to noticeVal,
            "latestVersion" to verVal,
            "updatedAt" to FieldValue.serverTimestamp()
        )
        val nAdmin = editAdminNewAdminPass.text.toString().trim()
        val newAdminHash = if (nAdmin.isNotEmpty()) AccessSecurityManager.hashAdminPassword(nAdmin) else ""
        if (newAdminHash.isNotEmpty()) secMap["adminPassHash"] = newAdminHash
        val nAccess = editAdminNewAccessPass.text.toString().trim()
        val newAccessHash = if (nAccess.isNotEmpty()) AccessSecurityManager.hashAccessPassword(nAccess) else ""
        if (newAccessHash.isNotEmpty()) secMap["accessPassHash"] = newAccessHash

        db.collection("users").document(uid).collection("settings").document("security")
            .set(secMap, SetOptions.merge())
            .addOnSuccessListener {
                currentAdminNotice = noticeVal
                currentAdminVer = verVal
                editAdminNewAccessPass.setText("")
                editAdminNewAdminPass.setText("")
                if (newAdminHash.isNotEmpty()) AccessSecurityManager.updateSharedAdminPassHash(this, newAdminHash)
                if (newAccessHash.isNotEmpty()) {
                    AccessSecurityManager.updateSharedAccessPassHash(this, newAccessHash)
                    sharedAccessPassHash = newAccessHash
                    refreshServiceStatus()
                }
                toast("✅ 管理者設定を保存しました（全端末反映）")
            }
            .addOnFailureListener { e -> toast("❌ 保存失敗: ${e.message}") }
    }

    private fun refreshMyDeviceDetailUi(forceInputSync: Boolean = true) {
        val devType = DeviceInfoHelper.getDeviceType(this)
        val icon = DeviceInfoHelper.getDeviceTypeIcon(devType, "android")
        val typeLabel = DeviceInfoHelper.getDeviceTypeLabel(devType)
        val detailed = DeviceInfoHelper.getDetailedDeviceName(this)
        val osLabel = DeviceInfoHelper.getDetailedOsLabel()
        val savedNick = DeviceInfoHelper.getSavedNickname(this)
        val nickTag = if (savedNick.isNotEmpty()) " ｜ あだ名：$savedNick" else " ｜ あだ名：未設定"
        txtMyDetailedDevice.text = "$icon $typeLabel：$detailed\nOS：$osLabel$nickTag"
        if (forceInputSync && !editDeviceNickname.hasFocus()) {
            editDeviceNickname.setText(savedNick)
        }
    }

    private fun promptRenameSession(s: LoggedSession) {
        val uid = auth.currentUser?.uid ?: return
        val detailed = s.detailedName.ifBlank { s.model.ifBlank { s.displayName } }
        val input = EditText(this).apply {
            hint = "あだ名を入力（空欄で詳細端末名に戻す）"
            setText(s.nickname)
            setSelection(text.length)
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
            addView(TextView(this@MainActivity).apply {
                text = "詳細端末名：$detailed\nOS：${s.os.ifBlank { "-" }}"
                textSize = 12f
                setTextColor(Color.parseColor("#64748B"))
                setPadding(0, 0, 0, 16)
            })
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("✏️ 端末にあだ名を付ける")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val newNick = input.text.toString().trim()
                val now = System.currentTimeMillis()
                val newDisp = if (newNick.isNotEmpty() && !newNick.equals(detailed, ignoreCase = true)) {
                    "$newNick ($detailed)"
                } else {
                    detailed
                }
                val mySessId = "and_${DeviceInfoHelper.getDeviceId(this)}"
                if (s.id == mySessId) {
                    DeviceInfoHelper.setDeviceNickname(this, newNick, now)
                    refreshMyDeviceDetailUi(forceInputSync = true)
                }
                db.collection("users").document(uid).collection("sessions").document(s.id).set(
                    mapOf(
                        "nickname" to newNick,
                        "displayName" to newDisp,
                        "detailedName" to detailed,
                        "nicknameUpdatedAt" to now
                    ),
                    SetOptions.merge()
                )
                if (s.id.startsWith("and_")) {
                    val devId = s.id.removePrefix("and_")
                    db.collection("users").document(uid).collection("devices").document(devId).set(
                        mapOf(
                            "nickname" to newNick,
                            "name" to newDisp,
                            "detailedName" to detailed,
                            "nicknameUpdatedAt" to now
                        ),
                        SetOptions.merge()
                    )
                }
                toast(if (newNick.isNotEmpty()) "🏷️ あだ名を「$newNick」に設定しました" else "🏷️ あだ名を解除しました")
            }
            .setNeutralButton("あだ名解除") { _, _ ->
                val now = System.currentTimeMillis()
                val mySessId = "and_${DeviceInfoHelper.getDeviceId(this)}"
                if (s.id == mySessId) {
                    DeviceInfoHelper.setDeviceNickname(this, "", now)
                    refreshMyDeviceDetailUi(forceInputSync = true)
                }
                db.collection("users").document(uid).collection("sessions").document(s.id).set(
                    mapOf(
                        "nickname" to "",
                        "displayName" to detailed,
                        "detailedName" to detailed,
                        "nicknameUpdatedAt" to now
                    ),
                    SetOptions.merge()
                )
                if (s.id.startsWith("and_")) {
                    val devId = s.id.removePrefix("and_")
                    db.collection("users").document(uid).collection("devices").document(devId).set(
                        mapOf(
                            "nickname" to "",
                            "name" to detailed,
                            "detailedName" to detailed,
                            "nicknameUpdatedAt" to now
                        ),
                        SetOptions.merge()
                    )
                }
                toast("🏷️ あだ名を解除しました")
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun renderLoggedInSessionsUi() {
        val mySessId = "and_${DeviceInfoHelper.getDeviceId(this)}"
        val isAdmin = AccessSecurityManager.isAdminModeEnabled(this)
        val sFmt = SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN)

        txtLoggedInSessions.visibility = View.GONE
        adminSessionsContainer.visibility = View.VISIBLE
        adminSessionsContainer.removeAllViews()
        if (sessionList.isEmpty()) {
            adminSessionsContainer.addView(TextView(this).apply {
                text = "ログイン中の端末はまだありません"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
            })
            return
        }
        val density = resources.displayMetrics.density
        sessionList.take(15).forEach { s ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (5 * density).toInt(), 0, (5 * density).toInt())
            }
            val icon = if (s.online) "🟢" else "⚪"
            val typeIcon = DeviceInfoHelper.getDeviceTypeIcon(s.deviceType, s.platform)
            val kind = if (s.platform == "android") "${typeIcon}アプリ" else "${typeIcon}Web"
            val me = if (s.id == mySessId) " (自分)" else ""
            val tStr = if (s.lastSeenMs > 0L) sFmt.format(Date(s.lastSeenMs)) else "--"
            val detailed = s.detailedName.ifBlank { s.model }
            val titleLine = if (s.nickname.isNotEmpty()) {
                "$icon $kind ${s.nickname}$me"
            } else {
                "$icon $kind ${s.displayName.ifBlank { detailed }}$me"
            }
            val detailParts = mutableListOf<String>()
            if (detailed.isNotBlank() && (s.nickname.isNotEmpty() || !titleLine.contains(detailed))) {
                detailParts.add(detailed)
            }
            if (s.os.isNotBlank()) detailParts.add(s.os)
            detailParts.add(tStr)
            row.addView(TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = "$titleLine\n${detailParts.joinToString(" ・ ")}"
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 11.5f
            })
            row.addView(Button(this).apply {
                text = "✏️"
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#1E3A5F"))
                minWidth = 0
                minimumWidth = 0
                setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
                setOnClickListener { promptRenameSession(s) }
            })
            if (isAdmin && s.id != mySessId) {
                row.addView(Button(this).apply {
                    text = "🚪"
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#E11D48"))
                    minWidth = 0
                    minimumWidth = 0
                    setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
                    setOnClickListener {
                        val uid = auth.currentUser?.uid ?: return@setOnClickListener
                        db.collection("users").document(uid).collection("sessions").document(s.id)
                            .set(mapOf("forceLogout" to true, "online" to false), SetOptions.merge())
                            .addOnSuccessListener { toast("🚪 ${s.displayName} に強制ログアウト送信") }
                    }
                })
                row.addView(Button(this).apply {
                    text = "🗑️"
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#B91C1C"))
                    minWidth = 0
                    minimumWidth = 0
                    setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
                    setOnClickListener { deleteSessionAsAdmin(s.id, s.displayName.ifBlank { s.model }) }
                })
            }
            adminSessionsContainer.addView(row)
        }
    }

    private fun renderAdminHistoryDevicesUi() {
        adminHistoryDevicesContainer.removeAllViews()
        if (!AccessSecurityManager.isAdminModeEnabled(this)) return
        val myId = DeviceInfoHelper.getDeviceId(this)
        val targets = if (deviceList.isNotEmpty()) deviceList.map { it.id to "${it.name} (${if (it.online) "🟢" else "⚪"} / 🔋${it.battery}%)" }
        else listOf(myId to "この端末 (${Build.MODEL})")
        targets.forEach { (devId, label) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 4, 0, 4)
            }
            row.addView(TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = "・$label"
                setTextColor(Color.parseColor("#E2E8F0"))
                textSize = 12f
            })
            row.addView(Button(this).apply {
                text = "🗑️ 履歴"
                textSize = 10f
                setOnClickListener { clearAccessLogsAsAdmin(listOf(devId), label.substringBefore(" (")) }
            })
            row.addView(Button(this).apply {
                text = "🗑️ 削除"
                textSize = 10f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#E11D48"))
                setOnClickListener { deleteDeviceAsAdmin(devId, label.substringBefore(" (")) }
            })
            adminHistoryDevicesContainer.addView(row)
        }
    }

    private fun clearAccessLogsAsAdmin(deviceIds: List<String>, label: String) {
        val uid = auth.currentUser?.uid ?: return
        if (!AccessSecurityManager.isAdminModeEnabled(this)) return toast("管理者モードをONにしてください")
        if (deviceIds.isEmpty()) return toast("対象端末がありません")
        AlertDialog.Builder(this)
            .setTitle("🗑️ アクセス履歴の消去（管理者モード）")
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

    private fun deleteSessionAsAdmin(sessId: String, label: String) {
        val uid = auth.currentUser?.uid ?: return
        if (!AccessSecurityManager.isAdminModeEnabled(this)) return toast("管理者モードをONにしてください")
        AlertDialog.Builder(this)
            .setTitle("🗑️ セッション削除（管理者モード）")
            .setMessage("「$label」をログイン中一覧から削除しますか？\n※ 稼働中の場合は一度ログアウトしてから削除してください（再ログインすると自動再追加されます）。")
            .setPositiveButton("削除する") { _, _ ->
                db.collection("users").document(uid).collection("sessions").document(sessId).delete()
                    .addOnSuccessListener { toast("🗑️ $label のセッションを削除しました") }
                    .addOnFailureListener { toast("❌ 削除失敗: ${it.message}") }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun deleteDeviceAsAdmin(devId: String, label: String) {
        val uid = auth.currentUser?.uid ?: return
        if (!AccessSecurityManager.isAdminModeEnabled(this)) return toast("管理者モードをONにしてください")
        val myId = DeviceInfoHelper.getDeviceId(this)
        val isSelf = (devId == myId)
        val msg = if (isSelf) {
            "この端末「$label」を端末一覧から削除しますか？\n\n・この端末はログアウトされます。\n・再度ログインすると自動で一覧に追加されます。\n・アクセス履歴などの関連データも削除されます。"
        } else {
            "端末「$label」を削除しますか？\n\n・オンライン中の場合、その端末は自動でログアウトされます。\n・再度ログインすると自動で一覧に追加されます。\n・アクセス履歴などの関連データも削除されます。"
        }
        AlertDialog.Builder(this)
            .setTitle("🗑️ 端末削除（管理者モード）")
            .setMessage(msg)
            .setPositiveButton("削除する") { _, _ ->
                val devRef = db.collection("users").document(uid).collection("devices").document(devId)
                val sessRef = db.collection("users").document(uid).collection("sessions").document("and_$devId")
                val subs = listOf("access_logs", "commands", "meta", "webrtc")

                if (isSelf) {
                    LinkerService.skipPresenceOnDestroy = true
                    stopService(Intent(this, LinkerService::class.java))
                    var remaining = subs.size
                    val finishSelfDelete = {
                        devRef.delete()
                            .addOnCompleteListener { task ->
                                if (task.isSuccessful) {
                                    sessRef.delete().addOnCompleteListener {
                                        toast("🗑️ この端末を削除しログアウトしました")
                                        performLogout(skipPresenceWrite = true)
                                    }
                                } else {
                                    LinkerService.skipPresenceOnDestroy = false
                                    toast("❌ 端末削除失敗: ${task.exception?.message ?: "不明なエラー"}")
                                }
                            }
                    }
                    subs.forEach { sub ->
                        devRef.collection(sub).get().addOnCompleteListener { task ->
                            if (task.isSuccessful) {
                                task.result?.documents?.forEach { it.reference.delete() }
                            }
                            remaining -= 1
                            if (remaining == 0) finishSelfDelete()
                        }
                    }
                } else {
                    sessRef.set(
                        mapOf("forceLogout" to true, "deletedDevice" to true, "online" to false),
                        SetOptions.merge()
                    )
                    window.decorView.postDelayed({
                        subs.forEach { sub ->
                            devRef.collection(sub).get().addOnSuccessListener { snaps ->
                                snaps.documents.forEach { it.reference.delete() }
                            }
                        }
                        devRef.delete()
                            .addOnSuccessListener { toast("🗑️ 端末「$label」を削除しました") }
                            .addOnFailureListener { toast("❌ 端末削除失敗: ${it.message}") }
                    }, 400L)
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun completeLoginAndStartService() {
        LinkerService.skipPresenceOnDestroy = false
        val uid = auth.currentUser?.uid
        val mySessId = "and_${DeviceInfoHelper.getDeviceId(this)}"
        if (uid == null) {
            refreshUi()
            startLinkerService()
            return
        }
        db.collection("users").document(uid).collection("sessions").document(mySessId)
            .set(
                mapOf(
                    "forceLogout" to false,
                    "deletedDevice" to false,
                    "online" to true,
                    "lastSeen" to FieldValue.serverTimestamp()
                ),
                SetOptions.merge()
            )
            .addOnCompleteListener {
                refreshUi()
                startLinkerService()
            }
    }

    private fun performLogout(skipPresenceWrite: Boolean = false) {
        val uid = auth.currentUser?.uid
        val mySessId = "and_${DeviceInfoHelper.getDeviceId(this)}"
        if (uid != null && !skipPresenceWrite) {
            db.collection("users").document(uid).collection("sessions").document(mySessId)
                .set(mapOf("online" to false), SetOptions.merge())
        }
        AccessSecurityManager.setAdminModeEnabled(this, false)
        stopService(Intent(this, LinkerService::class.java))
        clearListeners()
        auth.signOut()
        googleSignInClient.signOut()
        refreshUi()
        toast("ログアウトしました")
    }

    private fun publishMySessionPresence(activeTarget: String? = null) {
        val uid = auth.currentUser?.uid ?: return
        val mySessId = "and_${DeviceInfoHelper.getDeviceId(this)}"
        val detailed = DeviceInfoHelper.getDetailedDeviceName(this)
        val map = mutableMapOf<String, Any>(
            "displayName" to DeviceInfoHelper.getDisplayName(this),
            "nickname" to DeviceInfoHelper.getSavedNickname(this),
            "detailedName" to detailed,
            "model" to detailed,
            "deviceType" to DeviceInfoHelper.getDeviceType(this),
            "platform" to "android",
            "os" to DeviceInfoHelper.getDetailedOsLabel(),
            "nicknameUpdatedAt" to DeviceInfoHelper.getNicknameUpdatedAt(this),
            "online" to true,
            "lastSeen" to FieldValue.serverTimestamp()
        )
        if (activeTarget != null) map["activeTarget"] = activeTarget
        db.collection("users").document(uid).collection("sessions").document(mySessId).set(map, SetOptions.merge())
    }

    private fun refreshInviteBuilderUi() {
        val cyan = Color.parseColor("#38BDF8")
        val green = Color.parseColor("#10B981")
        val dark = Color.parseColor("#1E293B")
        val darkText = Color.parseColor("#06101F")
        val lightText = Color.parseColor("#E2E8F0")

        btnInvPermView.setBackgroundColor(if (!invAllowControl) cyan else dark)
        btnInvPermView.setTextColor(if (!invAllowControl) darkText else lightText)
        btnInvPermCtrl.setBackgroundColor(if (invAllowControl) green else dark)
        btnInvPermCtrl.setTextColor(if (invAllowControl) darkText else lightText)

        btnInvModeDuration.setBackgroundColor(if (invTimeMode == "duration") cyan else dark)
        btnInvModeDuration.setTextColor(if (invTimeMode == "duration") darkText else lightText)
        btnInvModeUntil.setBackgroundColor(if (invTimeMode == "until") cyan else dark)
        btnInvModeUntil.setTextColor(if (invTimeMode == "until") darkText else lightText)

        btnInvTimePicker.text = if (invTimeMode == "duration") {
            String.format(Locale.JAPAN, "⏱️ %02d時間 %02d分間（タップして時計入力）", invDurHour, invDurMin)
        } else {
            String.format(Locale.JAPAN, "🕒 %02d:%02d まで（タップして時計入力）", invUntilHour, invUntilMin)
        }
    }

    private fun openInviteClockPicker() {
        val initH = if (invTimeMode == "duration") invDurHour else invUntilHour
        val initM = if (invTimeMode == "duration") invDurMin else invUntilMin
        val dlg = TimePickerDialog(this, { _, h, m ->
            if (invTimeMode == "duration") {
                if (h == 0 && m == 0) {
                    invDurHour = 0; invDurMin = 1
                    toast("最短1分に設定しました")
                } else {
                    invDurHour = h; invDurMin = m
                }
            } else {
                invUntilHour = h; invUntilMin = m
            }
            refreshInviteBuilderUi()
        }, initH, initM, true)
        dlg.setTitle(if (invTimeMode == "duration") "⏱️ 有効時間（時間：分）を選択" else "🕒 終了時刻を選択")
        dlg.show()
    }

    private fun createOneTimeInvite() {
        val uid = auth.currentUser?.uid ?: return toast("ログインしてください")
        if (!LinkerService.isRunning) startLinkerService()

        val nowMs = System.currentTimeMillis()
        val expiresAtMs: Long
        val durationLabel: String
        if (invTimeMode == "duration") {
            val totalMin = (invDurHour * 60 + invDurMin).coerceAtLeast(1)
            expiresAtMs = nowMs + totalMin * 60_000L
            durationLabel = if (invDurHour > 0) "${invDurHour}時間${invDurMin}分間" else "${invDurMin}分間"
        } else {
            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, invUntilHour)
                set(Calendar.MINUTE, invUntilMin)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= nowMs) add(Calendar.DAY_OF_MONTH, 1)
            }
            expiresAtMs = cal.timeInMillis
            val fmt = SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN)
            durationLabel = "${fmt.format(Date(expiresAtMs))}まで"
        }

        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val code = (1..8).map { chars.random() }.joinToString("")
        val inviteName = editInvName.text.toString().trim().take(40)
        val myId = DeviceInfoHelper.getDeviceId(this)
        val myName = DeviceInfoHelper.getDeviceNickname(this)
        val inviteUrl = "${WEB_BASE_URL}?invite=$code"

        db.collection("invites").document(code).set(
            mapOf(
                "hostUid" to uid,
                "hostDeviceId" to myId,
                "hostDeviceName" to myName,
                "name" to inviteName,
                "allowControl" to invAllowControl,
                "status" to "active",
                "active" to true,
                "timeMode" to invTimeMode,
                "durationLabel" to durationLabel,
                "expiresAtMs" to expiresAtMs,
                "createdAtMs" to nowMs,
                "createdAt" to FieldValue.serverTimestamp()
            )
        ).addOnSuccessListener {
            editInvName.setText("")
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("LinkerDroidInvite", inviteUrl))
            val okMsg = if (inviteName.isNotEmpty()) "🎫「$inviteName」を発行＆コピーしました！（$durationLabel）" else "🎫 招待URLを発行＆コピーしました！（$durationLabel）"
            toast(okMsg)
        }.addOnFailureListener { e ->
            toast("招待発行失敗（Firestoreルール確認）: ${e.message}")
        }
    }

    private fun updateInviteStatus(code: String, newStatus: String) {
        val isActive = (newStatus == "active")
        db.collection("invites").document(code)
            .set(mapOf("status" to newStatus, "active" to isActive, "updatedAt" to FieldValue.serverTimestamp()), SetOptions.merge())
            .addOnSuccessListener {
                if (!isActive) {
                    WebRtcScreenHost.kickGuestsByInvite(
                        code,
                        if (newStatus == "paused") "招待リンクが一時無効にされました" else "招待リンクが無効化されました"
                    )
                }
                val msg = when (newStatus) {
                    "paused" -> "⏸ 一時無効にしました（接続中ゲスト切断）"
                    "active" -> "▶ 招待リンクを再開しました"
                    else -> "⛔ 完全無効にしました（接続中ゲスト切断）"
                }
                toast(msg)
            }
            .addOnFailureListener { e -> toast("変更失敗: ${e.message}") }
    }

    private fun promptRenameInvite(inv: InviteRecord) {
        val inp = EditText(this).apply {
            hint = "リンク名（空欄で名前なし）"
            setText(inv.name)
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT
            maxLines = 1
        }
        AlertDialog.Builder(this)
            .setTitle("✏️ 招待リンクの名前変更")
            .setMessage("コード: ${inv.code}\nわかりやすい名前を付けられます（最大40文字）。")
            .setView(inp)
            .setPositiveButton("保存") { _, _ ->
                val nextName = inp.text.toString().trim().take(40)
                db.collection("invites").document(inv.code)
                    .set(mapOf("name" to nextName, "updatedAt" to FieldValue.serverTimestamp()), SetOptions.merge())
                    .addOnSuccessListener {
                        toast(if (nextName.isNotEmpty()) "🏷️ 名前を「$nextName」に変更しました" else "🏷️ 名前をクリアしました")
                    }
                    .addOnFailureListener { e -> toast("変更失敗: ${e.message}") }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun deleteInviteAsAdmin(inv: InviteRecord) {
        if (!AccessSecurityManager.isAdminModeEnabled(this)) return toast("削除は管理者モードON時のみ可能です")
        val disp = if (inv.name.isNotBlank()) "「${inv.name}」(${inv.code})" else "招待コード ${inv.code}"
        AlertDialog.Builder(this)
            .setTitle("🗑️ 招待リンクを削除（強制無効化）")
            .setMessage("$disp を履歴から削除しますか？\n削除するとリンクは強制無効化され、接続中のゲストも即切断されます。")
            .setPositiveButton("削除する") { _, _ ->
                WebRtcScreenHost.kickGuestsByInvite(inv.code, "管理者により招待リンクが削除されました")
                db.collection("invites").document(inv.code).delete()
                    .addOnSuccessListener { toast("🗑️ $disp を削除・強制無効化しました") }
                    .addOnFailureListener { e -> toast("削除失敗: ${e.message}") }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun deleteAllInvitesAsAdmin() {
        if (!AccessSecurityManager.isAdminModeEnabled(this)) return toast("削除は管理者モードON時のみ可能です")
        if (inviteList.isEmpty()) return toast("削除する招待履歴がありません")
        AlertDialog.Builder(this)
            .setTitle("🗑️ 招待履歴を一括削除（全強制無効化）")
            .setMessage("発行済みの招待リンク（${inviteList.size}件）をすべて削除し、全リンクを強制無効化しますか？")
            .setPositiveButton("一括削除") { _, _ ->
                inviteList.toList().forEach { inv ->
                    WebRtcScreenHost.kickGuestsByInvite(inv.code, "管理者により招待リンクが一括削除されました")
                    db.collection("invites").document(inv.code).delete()
                }
                toast("🗑️ 招待履歴を一括削除・強制無効化しました")
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun renderInviteHistoryUi() {
        inviteHistoryContainer.removeAllViews()
        if (inviteList.isEmpty()) {
            inviteHistoryContainer.addView(TextView(this).apply {
                text = "発行済みの招待リンクはまだありません"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
            })
            return
        }
        val isAdmin = AccessSecurityManager.isAdminModeEnabled(this)
        val now = System.currentTimeMillis()
        val fmt = SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN)

        inviteList.forEach { inv ->
            val expired = inv.expiresAtMs in 1..now
            val statusBadge = when {
                inv.status == "revoked" -> "⛔ 無効"
                expired -> "⌛ 期限切れ"
                inv.status == "paused" -> "⏸ 一時無効"
                else -> "🟢 有効"
            }
            val permBadge = if (inv.allowControl) "🎮操作OK" else "👀見る専"
            val expStr = if (inv.expiresAtMs > 0L) fmt.format(Date(inv.expiresAtMs)) else "--"

            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#1A2540"))
                setPadding(20, 14, 20, 14)
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.setMargins(0, 0, 0, 12)
                layoutParams = lp
            }
            val headRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            if (inv.name.isNotBlank()) {
                titleCol.addView(TextView(this).apply {
                    text = "🏷️ ${inv.name}"
                    setTextColor(Color.parseColor("#F8FAFC"))
                    textSize = 13f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                })
            }
            titleCol.addView(TextView(this).apply {
                text = "$statusBadge ｜ ${inv.code} ($permBadge)"
                setTextColor(Color.parseColor(if (inv.status == "active" && !expired) "#10B981" else if (inv.status == "paused" && !expired) "#F59E0B" else "#94A3B8"))
                textSize = 12f
            })
            headRow.addView(titleCol)
            headRow.addView(Button(this).apply {
                text = "✏️ 名前"
                textSize = 10f
                minWidth = 0
                minimumWidth = 0
                setPadding(22, 6, 22, 6)
                setTextColor(Color.parseColor("#E2E8F0"))
                setBackgroundColor(Color.parseColor("#334155"))
                setOnClickListener { promptRenameInvite(inv) }
            })
            box.addView(headRow)
            box.addView(TextView(this).apply {
                text = "期限: $expStr (${inv.durationLabel.ifBlank { "設定済" }}) ｜ 対象: ${inv.hostDeviceName}"
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 11f
            })

            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 8, 0, 0)
            }
            if (!expired && inv.status == "active") {
                btnRow.addView(Button(this).apply {
                    text = "📋コピー"
                    textSize = 10f
                    setOnClickListener {
                        val url = "${WEB_BASE_URL}?invite=${inv.code}"
                        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                            .setPrimaryClip(ClipData.newPlainText("LinkerDroidInvite", url))
                        toast("📋 URLをコピーしました")
                    }
                })
                btnRow.addView(Button(this).apply {
                    text = "⏸一時無効"
                    textSize = 10f
                    setOnClickListener { updateInviteStatus(inv.code, "paused") }
                })
                btnRow.addView(Button(this).apply {
                    text = "⛔無効"
                    textSize = 10f
                    setOnClickListener { updateInviteStatus(inv.code, "revoked") }
                })
            } else if (!expired && inv.status == "paused") {
                btnRow.addView(Button(this).apply {
                    text = "▶再開"
                    textSize = 10f
                    setOnClickListener { updateInviteStatus(inv.code, "active") }
                })
                btnRow.addView(Button(this).apply {
                    text = "⛔完全無効"
                    textSize = 10f
                    setOnClickListener { updateInviteStatus(inv.code, "revoked") }
                })
            }
            if (isAdmin) {
                btnRow.addView(Button(this).apply {
                    text = "🗑️削除"
                    textSize = 10f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#E11D48"))
                    setOnClickListener { deleteInviteAsAdmin(inv) }
                })
            }
            if (btnRow.childCount > 0) box.addView(btnRow)
            inviteHistoryContainer.addView(box)
        }
    }

    private fun syncActiveViewersUi() {
        val viewers = WebRtcScreenHost.activeViewersSnapshot
        hostActiveViewersContainer.removeAllViews()
        if (viewers.isEmpty()) {
            hostActiveViewersCard.visibility = View.GONE
            return
        }
        hostActiveViewersCard.visibility = View.VISIBLE
        viewers.forEach { v ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 6, 0, 6)
            }
            val effectiveCtl = WebRtcScreenHost.hostAllowRemoteControl && v.canControl && !v.viewOnly
            val info = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = "${v.viewerName}\n${if (effectiveCtl) "🎮 操作OK" else "👀 見る専"}"
                setTextColor(Color.parseColor("#E2E8F0"))
                textSize = 12f
            }
            val btnToggleCtl = Button(this).apply {
                text = if (v.canControl) "👀見る専へ" else "👆操作OK"
                textSize = 10f
                isEnabled = !v.viewOnly
                setOnClickListener {
                    WebRtcScreenHost.setViewerCanControl(v.sessionId, !v.canControl)
                    refreshServiceStatus()
                }
            }
            val btnKick = Button(this).apply {
                text = "⛔切断"
                textSize = 10f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#E11D48"))
                setOnClickListener {
                    WebRtcScreenHost.kickViewerById(v.sessionId, "ホスト側で個別切断されました")
                    refreshServiceStatus()
                }
            }
            row.addView(info); row.addView(btnToggleCtl); row.addView(btnKick)
            hostActiveViewersContainer.addView(row)
        }
    }

    private fun showRemoteAppLauncherDialog() {
        val uid = auth.currentUser?.uid ?: return
        val t = currentTarget() ?: return toast("端末を選択してください")
        if (!isTargetUnlocked(t)) return toast("先に「この機種にアクセス」を押してください")

        db.collection("users").document(uid).collection("devices").document(t.id)
            .collection("meta").document("apps").get()
            .addOnSuccessListener { snap ->
                @Suppress("UNCHECKED_CAST")
                val items: List<Map<String, Any>> = (snap.get("items") as? List<Map<String, Any>>).orEmpty()
                if (items.isEmpty()) {
                    AlertDialog.Builder(this)
                        .setTitle("🚀 アプリ一覧が未取得です")
                        .setMessage("相手スマホからアプリ一覧を取得しますか？数秒後にもう一度開くと一覧が出ます。")
                        .setPositiveButton("取得する") { _, _ -> sendToTarget("sync_apps"); toast("アプリ一覧の取得をリクエストしました") }
                        .setNegativeButton("閉じる", null)
                        .show()
                    return@addOnSuccessListener
                }
                val labels: Array<String> = items.map { entry: Map<String, Any> ->
    val n = (entry["name"] as? String) ?: ((entry["pkg"] as? String) ?: "")
    val p = (entry["pkg"] as? String) ?: ""
    "$n ($p)"
}.toTypedArray()
AlertDialog.Builder(this)
    .setTitle("🚀 相手スマホで起動するアプリを選択")
    .setItems(labels) { _, idx: Int ->
        val pkg = items[idx]["pkg"] as? String ?: return@setItems
        val name = (items[idx]["name"] as? String) ?: pkg
        sendToTarget("launch_app", mapOf("pkg" to pkg))
        toast("🚀 $name を起動送信しました")
    }
    .setNeutralButton("🔄 一覧を更新") { _, _: Int ->
        sendToTarget("sync_apps")
        toast("更新リクエスト送信")
    }
    .setNegativeButton("閉じる", null)
    .show()
            }
            .addOnFailureListener { e -> toast("取得失敗: ${e.message}") }
    }

    private fun syncAccessPassUi() {
        val enabled = AccessSecurityManager.isAccessPassEnabled(this)
        suppressSwitchEvents = true
        swAccessPassEnabled.isChecked = enabled
        suppressSwitchEvents = false
        txtAccessPassState.text = if (enabled) "現在：🔒 ON（全端末共通パスワードを要求します）" else "現在：🔓 OFF（パスワード不要でアクセス可）"
        txtAccessPassState.setTextColor(Color.parseColor(if (enabled) "#10B981" else "#94A3B8"))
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
        swHostPrivacy.isChecked = WebRtcScreenHost.privacyMode
        val localPtrOn = LinkerAccessibilityService.localPointerMode
        val fltOn = if (LinkerAccessibilityService.instance != null) {
            LinkerAccessibilityService.floatingButtonEnabled
        } else {
            LinkerAccessibilityService.isFloatingEnabledPref(this)
        }
        swFloatingPointerIcon.isChecked = fltOn
        if (localPtrOn) {
            btnToggleLocalPointer.text = "🔓 マウスレーザーポインターを解除"
            btnToggleLocalPointer.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#E11D48"))
            btnToggleLocalPointer.setTextColor(Color.WHITE)
        } else {
            btnToggleLocalPointer.text = "🖱️ マウスレーザーポインター ON"
            btnToggleLocalPointer.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#0284C7"))
            btnToggleLocalPointer.setTextColor(Color.WHITE)
        }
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
            WebRtcScreenHost.setHostMic(this, true); syncHostSwitches(); toast("🎤 マイクをONにしました")
        } else if (requestCode == 302) {
            WebRtcScreenHost.setHostCam(this, true); syncHostSwitches(); toast("📷 カメラをONにしました")
        }
    }

    override fun onResume() {
        super.onResume()
        syncAccessPassUi()
        syncHostSwitches()
        LinkerAccessibilityService.onLocalPointerUiSync = {
            runOnUiThread { if (!isFinishing && !isDestroyed) syncHostSwitches() }
        }
        syncActiveViewersUi()
        syncViewerCamPreview()
        refreshUi()
        publishMySessionPresence()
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
        applyAdminModeUi()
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

        val privStr = if (WebRtcScreenHost.privacyMode) " ／ 🙈隠し中" else ""
        txtAccount.text = "ログイン中：${user.email ?: user.uid}"
        txtStatus.text = "常駐：${if (LinkerService.isRunning) "🟢 稼働中" else "⚪ 停止中"} ／ 画面：${if (WebRtcScreenHost.isCapturing) "🖥️ 共有ON" else "共有OFF"}$privStr"
        txtRemoteReady.text = "ユーザー補助：${if (LinkerAccessibilityService.instance != null) "🟢 遠隔操作・アプリ検知ON" else "⚪ 未許可"}"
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
        sessionsListener?.remove(); sessionsListener = null
        myInviteListener?.remove(); myInviteListener = null
    }

    private fun subscribeControllerData(uid: String) {
        val myId = DeviceInfoHelper.getDeviceId(this)
        val mySessId = "and_$myId"

        devicesListener = db.collection("users").document(uid).collection("devices").addSnapshotListener { snaps, _ ->
            val list = snaps?.documents?.map { d ->
                val ts = (d.get("lastSeen") as? Timestamp)?.toDate()?.time ?: 0L
                RemoteDevice(
                    id = d.id, name = d.getString("name") ?: d.getString("model") ?: d.id,
                    battery = (d.getLong("battery") ?: 0L).toInt(), temp = d.getDouble("batteryTemp") ?: 0.0,
                    localIp = d.getString("localIp") ?: "", serverPort = (d.getLong("serverPort") ?: 8080L).toInt(),
                    serverToken = d.getString("serverToken") ?: "", online = (d.getBoolean("online") == true) && (System.currentTimeMillis() - ts < 95_000L),
                    screenSharing = d.getBoolean("screenSharing") == true,
                    privacyMode = d.getBoolean("privacyMode") == true,
                    remoteControlReady = d.getBoolean("remoteControlReady") == true,
                    currentAppPkg = d.getString("currentAppPkg") ?: "",
                    currentAppName = d.getString("currentAppName") ?: "",
                    currentBrowserUrl = d.getString("currentBrowserUrl") ?: "",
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
                    activeViewerCount = (d.getLong("activeViewerCount") ?: 0L).toInt(),
                    activeViewerName = d.getString("activeViewerName") ?: "",
                    activeSessionMode = d.getString("activeSessionMode") ?: "",
                    appVersion = d.getString("appVersion") ?: "1.8.1",
                    nickname = d.getString("nickname") ?: "",
                    detailedName = d.getString("detailedName") ?: d.getString("model") ?: "",
                    deviceType = d.getString("deviceType") ?: "phone",
                    androidVersion = d.getString("androidVersion") ?: ""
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
            renderAdminHistoryDevicesUi()
        }

        sessionsListener = db.collection("users").document(uid).collection("sessions")
            .addSnapshotListener { snaps, _ ->
                val now = System.currentTimeMillis()
                val items = mutableListOf<LoggedSession>()
                snaps?.documents?.forEach { doc ->
                    if (doc.id == mySessId && doc.getBoolean("forceLogout") == true) {
                        val deletedByAdmin = (doc.getBoolean("deletedDevice") == true)
                        if (deletedByAdmin) {
                            LinkerService.skipPresenceOnDestroy = true
                            stopService(Intent(this, LinkerService::class.java))
                            db.collection("users").document(uid).collection("devices").document(myId).delete()
                            doc.reference.set(mapOf("forceLogout" to false, "deletedDevice" to false, "online" to false), SetOptions.merge())
                                .addOnCompleteListener { doc.reference.delete() }
                        } else {
                            doc.reference.set(mapOf("forceLogout" to false, "online" to false), SetOptions.merge())
                        }
                        toast(if (deletedByAdmin) "🗑️ 管理者によりこの端末は削除・ログアウトされました" else "🛡️ 管理者からログアウトされました")
                        performLogout(skipPresenceWrite = deletedByAdmin)
                        return@addSnapshotListener
                    }
                    if (doc.id == mySessId) {
                        val rTs = doc.getLong("nicknameUpdatedAt") ?: 0L
                        val rNick = doc.getString("nickname") ?: ""
                        if (DeviceInfoHelper.applyRemoteNicknameIfNewer(this, rNick, rTs)) {
                            refreshMyDeviceDetailUi(forceInputSync = true)
                        }
                    }
                    val ts = (doc.get("lastSeen") as? Timestamp)?.toDate()?.time ?: 0L
                    val on = (doc.getBoolean("online") == true) && (now - ts < 120_000L)
                    items.add(
                        LoggedSession(
                            id = doc.id,
                            displayName = doc.getString("displayName") ?: doc.getString("model") ?: doc.id,
                            model = doc.getString("model") ?: "",
                            platform = doc.getString("platform") ?: "web",
                            os = doc.getString("os") ?: "",
                            online = on,
                            lastSeenMs = ts,
                            nickname = doc.getString("nickname") ?: "",
                            detailedName = doc.getString("detailedName") ?: doc.getString("model") ?: "",
                            deviceType = doc.getString("deviceType") ?: ""
                        )
                    )
                }
                items.sortByDescending { (if (it.online) 1_000_000_000_000L else 0L) + it.lastSeenMs }
                sessionList.clear(); sessionList.addAll(items)
                renderLoggedInSessionsUi()
            }

        myInviteListener = db.collection("invites").whereEqualTo("hostUid", uid)
            .addSnapshotListener { snaps, _ ->
                val items = snaps?.documents?.map { d ->
                    val status = d.getString("status") ?: if (d.getBoolean("active") == true) "active" else "revoked"
                    val createdTs = (d.get("createdAt") as? Timestamp)?.toDate()?.time ?: (d.getLong("createdAtMs") ?: 0L)
                    InviteRecord(
                        code = d.id,
                        name = d.getString("name") ?: "",
                        hostDeviceId = d.getString("hostDeviceId") ?: "",
                        hostDeviceName = d.getString("hostDeviceName") ?: "Android",
                        allowControl = d.getBoolean("allowControl") == true,
                        status = status,
                        timeMode = d.getString("timeMode") ?: "duration",
                        durationLabel = d.getString("durationLabel") ?: "",
                        expiresAtMs = d.getLong("expiresAtMs") ?: 0L,
                        createdAtMs = createdTs
                    )
                }?.sortedByDescending { inv: InviteRecord -> inv.createdAtMs } ?: emptyList()
                inviteList.clear()
                inviteList.addAll(items)
                renderInviteHistoryUi()
            }

        securityListener = db.collection("users").document(uid).collection("settings").document("security")
            .addSnapshotListener { snap, _ ->
                val h = snap?.getString("accessPassHash") ?: ""
                val ah = snap?.getString("adminPassHash") ?: ""
                currentAdminNotice = snap?.getString("notice") ?: ""
                currentAdminVer = snap?.getString("latestVersion") ?: "1.8.1"
                sharedAccessPassHash = h
                AccessSecurityManager.updateSharedAccessPassHash(this, h)
                AccessSecurityManager.updateSharedAdminPassHash(this, ah)
                if (AccessSecurityManager.isAdminModeEnabled(this)) {
                    if (!editAdminNotice.hasFocus()) editAdminNotice.setText(currentAdminNotice)
                    if (!editAdminVer.hasFocus()) editAdminVer.setText(currentAdminVer)
                }
                updateSelectedTargetText()
            }

        val fmt = SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN)
        accessLogsListener = db.collection("users").document(uid).collection("devices").document(myId)
            .collection("access_logs").orderBy("createdAt", Query.Direction.DESCENDING).limit(30)
            .addSnapshotListener { snaps, _ ->
                val lines = snaps?.documents?.map { doc ->
                    val tStr = (doc.get("createdAt") as? Timestamp)?.toDate()?.let { fmt.format(it) } ?: "たった今"
                    val v = doc.getString("viewerName") ?: "別端末"
                    val a = doc.getString("action") ?: "アクセス"
                    val badge = when (doc.getBoolean("authSuccess")) {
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

        val appDisp = if (t.currentAppName.isNotBlank()) "📱 ${t.currentAppName} (${t.currentAppPkg})" else "📱 アプリ情報未取得（相手側でユーザー補助ONが必要）"
        txtTargetApp.text = appDisp
        if (t.currentBrowserUrl.isNotBlank()) {
            txtTargetUrl.text = "🌐 ${t.currentBrowserUrl}"
            txtTargetUrl.visibility = View.VISIBLE
            rowTargetUrlActions.visibility = View.VISIBLE
        } else {
            txtTargetUrl.visibility = View.GONE
            rowTargetUrlActions.visibility = View.GONE
        }

        val activeLine = if (t.isBeingViewed) "\n🔴 現在アクセス中: ${t.activeViewerName} (${t.activeSessionMode})" else ""
        val privLine = if (t.privacyMode) "\n🙈 相手はプライバシー隠しON中" else ""
        val volErr = if (t.lastVolumeError.isNotBlank()) "\n⚠️ ${t.lastVolumeError}" else ""
        txtTargetVol.text = "🔊 メディア: ${t.volMedia}/${t.volMediaMax} ｜ 🔔 着信: ${t.volRing}/${t.volRingMax}$volErr"
        val devIcon = DeviceInfoHelper.getDeviceTypeIcon(t.deviceType, "android")
        val detailLine = if (t.detailedName.isNotBlank()) "$devIcon ${t.detailedName}${if (t.androidVersion.isNotBlank()) " / Android ${t.androidVersion}" else ""}\n" else ""
        txtTargetInfo.text = "$detailLine${if (t.online) "🟢 オンライン" else "⚪ オフライン"} | 🔋${t.battery}% (${t.temp}°C)\nIP: ${t.localIp.ifEmpty { "未取得" }} (v${t.appVersion})$activeLine$privLine"

        txtTargetPerms.text = buildString {
            append("🔐 パスワード保護：${if (t.accessPassEnabled) "🔒 ON" else "🔓 OFF"}\n")
            append("🖥️ 画面共有：${if (t.screenSharing) "🟢 共有ON" else "⚪ OFF"} / 🙈隠し:${if (t.privacyMode) "ON" else "OFF"}\n")
            append("👆 遠隔タッチ・アプリ検知：${okMark(t.remoteControlReady)} / 相手許可SW:${if (t.hostAllowRemote) "ON" else "OFF"}\n")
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
        fullPayload["viewerName"] = DeviceInfoHelper.getDeviceNickname(this)
        db.collection("users").document(user.uid).collection("devices").document(t.id).collection("commands")
            .add(mapOf("type" to type, "payload" to fullPayload, "status" to "pending", "createdAt" to FieldValue.serverTimestamp()))
            .addOnSuccessListener { toast("送信しました！") }
    }

    private fun checkAppUpdate() {
        toast("確認中...")
        CoroutineScope(Dispatchers.Main).launch {
            val rel = UpdateChecker.fetchLatest() ?: return@launch toast("取得失敗")
            val cur = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "1.8.1" } catch (_: Exception) { "1.8.1" }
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
