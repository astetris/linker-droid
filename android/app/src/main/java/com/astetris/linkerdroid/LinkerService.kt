package com.astetris.linkerdroid

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.view.KeyEvent
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.UUID

class LinkerService : Service() {

    companion object {
        const val CHANNEL_ID = "linkerdroid_service"
        const val CHANNEL_ACCESS_ID = "linkerdroid_access_alert"
        const val NOTIF_ID = 1001
        const val PORT = 8080
        const val ACTION_STOP_ALARM = "com.astetris.linkerdroid.STOP_ALARM"
        const val ACTION_START_SCREEN = "com.astetris.linkerdroid.START_SCREEN"
        const val ACTION_STOP_SCREEN = "com.astetris.linkerdroid.STOP_SCREEN"
        const val ACTION_REFRESH_FGS = "com.astetris.linkerdroid.REFRESH_FGS"
        const val ACTION_DISCONNECT_VIEWER = "com.astetris.linkerdroid.DISCONNECT_VIEWER"
        const val ACTION_TOGGLE_REMOTE = "com.astetris.linkerdroid.TOGGLE_REMOTE"
        const val ACTION_TOGGLE_BGM = "com.astetris.linkerdroid.TOGGLE_BGM"
        const val ACTION_TOGGLE_PASS = "com.astetris.linkerdroid.TOGGLE_PASS"
        const val ACTION_TOGGLE_PRIVACY = "com.astetris.linkerdroid.TOGGLE_PRIVACY"
        const val ACTION_TOGGLE_LOCAL_POINTER = "com.astetris.linkerdroid.TOGGLE_LOCAL_POINTER"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        @Volatile var isRunning = false
        @Volatile var currentToken: String = ""
        @Volatile var skipPresenceOnDestroy: Boolean = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val db = FirebaseFirestore.getInstance()
    private val auth = FirebaseAuth.getInstance()

    private var fileServer: LocalFileServer? = null
    private var cmdListener: ListenerRegistration? = null
    private var alertListener: ListenerRegistration? = null
    private var securityListener: ListenerRegistration? = null
    private var sessionsListener: ListenerRegistration? = null
    private var invitesListener: ListenerRegistration? = null
    private val inviteCmdListeners = mutableMapOf<String, ListenerRegistration>()
    private val inviteExpiryMap = mutableMapOf<String, Long>()
    private val knownOnlineSessions = mutableSetOf<String>()
    private var sessionsInitialized = false

    private var alarmPlayer: MediaPlayer? = null
    private var flashJob: Job? = null
    private var fgSyncJob: Job? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var batLowThreshold = 20
    private var batHighThreshold = 80
    private var lowAlertSent = false
    private var highAlertSent = false

    @Volatile private var disconnectBannerTitle: String? = null
    @Volatile private var disconnectBannerBody: String? = null
    private var clearDisconnectRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        WebRtcScreenHost.loadPrefs(this)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(1003)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "リンカードロイド常駐", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ACCESS_ID, "アクセス検知・状態切替通知", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "接続・切断時に常駐通知をポップアップ表示へ切り替えます"
                enableVibration(true)
            }
        )
        tts = TextToSpeech(this) { s -> if (s == TextToSpeech.SUCCESS) { tts?.language = Locale.JAPANESE; ttsReady = true } }

        // フォアグラウンドアプリ＆ブラウザURL変化時にデバウンス即時同期
        LinkerAccessibilityService.onForegroundChanged = {
            fgSyncJob?.cancel()
            fgSyncJob = scope.launch {
                delay(1100L)
                auth.currentUser?.uid?.let { pushNow(it) }
            }
        }

        LinkerAccessibilityService.onLocalPointerStateChanged = { _, _ ->
            updateSingleNotification(false)
        }

        WebRtcScreenHost.onAccessStateChanged = { active, viewerName, mode, viewOnly ->
            if (active) {
                clearDisconnectBanner()
                vibrateShort(220L)
                val lbl = WebRtcScreenHost.modeLabelForLog(mode, viewOnly)
                mainHandler.post { Toast.makeText(this, "🔴 $viewerName が接続しました ($lbl)", Toast.LENGTH_LONG).show() }
                updateSingleNotification(alertMode = true)
            } else {
                updateSingleNotification(alertMode = false)
            }
            auth.currentUser?.uid?.let { pushNow(it) }
        }

        WebRtcScreenHost.onViewerDisconnected = { viewerName, mode, byHost, remaining ->
            vibrateShort(180L)
            val lbl = WebRtcScreenHost.modeLabelForLog(mode, false)
            val title = if (byHost) "⛔ 接続を終了しました" else "👋 操作側から切断されました"
            val remText = if (remaining > 0) " ｜ 残り${remaining}人接続中" else ""
            val body = "${viewerName.ifBlank { "別端末" }} ($lbl)$remText"

            disconnectBannerTitle = title
            disconnectBannerBody = body
            mainHandler.post { Toast.makeText(this, "$title：$body", Toast.LENGTH_LONG).show() }
            updateSingleNotification(alertMode = true)

            clearDisconnectRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                disconnectBannerTitle = null
                disconnectBannerBody = null
                updateSingleNotification(alertMode = false)
            }
            clearDisconnectRunnable = r
            mainHandler.postDelayed(r, 4500L)
            auth.currentUser?.uid?.let { pushNow(it) }
        }
    }

    private fun clearDisconnectBanner() {
        clearDisconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        clearDisconnectRunnable = null
        disconnectBannerTitle = null
        disconnectBannerBody = null
    }

    private fun serviceActionIntent(reqCode: Int, actionName: String): PendingIntent =
        PendingIntent.getService(
            this,
            reqCode,
            Intent(this, LinkerService::class.java).apply { action = actionName },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun buildSingleNotification(alertMode: Boolean = false): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val remoteAllowed = WebRtcScreenHost.hostAllowRemoteControl
        val bgmOn = WebRtcScreenHost.hostBgmEnabled
        val privOn = WebRtcScreenHost.privacyMode
        val capturing = WebRtcScreenHost.isCapturing
        val localPtrOn = LinkerAccessibilityService.localPointerMode

        val remoteBtnLabel = if (remoteAllowed) "👀 見る専へ" else "👆 操作許可"
        val remotePi = serviceActionIntent(31, ACTION_TOGGLE_REMOTE)
        val privBtnLabel = if (privOn) "👁️ 画面表示" else "🙈 画面隠す"
        val privPi = serviceActionIntent(34, ACTION_TOGGLE_PRIVACY)
        val startScreenPi = PendingIntent.getActivity(
            this,
            23,
            Intent(this, ScreenShareRequestActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopScreenPi = serviceActionIntent(22, ACTION_STOP_SCREEN)

        val localPtrTag = if (localPtrOn) "🖱️マウスレーザー | " else ""
        val privTag = if (privOn) "🙈隠し中 | " else ""
        val stateLine = "$localPtrTag$privTag${if (remoteAllowed) "操作:許可" else "👀見る専"} | 共有:${if (capturing) "ON" else "OFF"} | BGM:${if (bgmOn) "ON" else "OFF"}"

        fun applyActions(b: NotificationCompat.Builder): NotificationCompat.Builder {
            b.addAction(0, remoteBtnLabel, remotePi)
            b.addAction(0, privBtnLabel, privPi)
            if (capturing) {
                b.addAction(0, "⏹ 共有OFF", stopScreenPi)
            } else {
                b.addAction(0, "🖥️ 共有ON", startScreenPi)
            }
            return b
        }

        val discTitle = disconnectBannerTitle
        val discBody = disconnectBannerBody
        if (discTitle != null && discBody != null) {
            val b = NotificationCompat.Builder(this, if (alertMode) CHANNEL_ACCESS_ID else CHANNEL_ID)
                .setContentTitle(discTitle)
                .setContentText(discBody)
                .setSmallIcon(R.drawable.ic_launcher_ld)
                .setOngoing(true)
                .setOnlyAlertOnce(!alertMode)
                .setPriority(if (alertMode) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(openIntent)
            return applyActions(b).build()
        }

        if (WebRtcScreenHost.isSessionActive) {
            val viewer = WebRtcScreenHost.activeViewerName.ifBlank { "別端末" }
            val lbl = WebRtcScreenHost.modeLabelForLog(WebRtcScreenHost.activeSessionMode, WebRtcScreenHost.activeViewOnly)
            val b = NotificationCompat.Builder(this, if (alertMode) CHANNEL_ACCESS_ID else CHANNEL_ID)
                .setContentTitle("🔴 アクセス中：$viewer")
                .setContentText("$lbl ｜ $stateLine")
                .setSmallIcon(R.drawable.ic_launcher_ld)
                .setOngoing(true)
                .setUsesChronometer(true)
                .setOnlyAlertOnce(!alertMode)
                .setPriority(if (alertMode) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(openIntent)
            return applyActions(b).build()
        }

        val ip = DeviceInfoHelper.getLocalIpAddress()
        val title = if (capturing) {
            if (privOn) "🙈 プライバシー隠し中（画面共有）" else "🖥️ リンカードロイド 画面共有中"
        } else "リンカードロイド 稼働中"
        val lanStr = if (ip.isNotEmpty()) "LAN: $ip:$PORT" else "オンライン待機中"
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText("$stateLine ｜ $lanStr")
            .setSmallIcon(R.drawable.ic_launcher_ld)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
        return applyActions(b).build()
    }

    private fun updateSingleNotification(alertMode: Boolean = false) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildSingleNotification(alertMode))
        } catch (_: Throwable) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val user = auth.currentUser ?: run { stopSelf(); return START_NOT_STICKY }

        val prefs = getSharedPreferences("linkerdroid", MODE_PRIVATE)
        val token = prefs.getString("server_token", null) ?: UUID.randomUUID().toString().take(12).also {
            prefs.edit().putString("server_token", it).apply()
        }
        currentToken = token

        when (intent?.action) {
            ACTION_STOP_ALARM -> { stopFindAlarm(); return START_STICKY }
            ACTION_DISCONNECT_VIEWER -> {
                WebRtcScreenHost.kickCurrentViewer("通知から切断されました")
                return START_STICKY
            }
            ACTION_TOGGLE_REMOTE -> {
                val next = !WebRtcScreenHost.hostAllowRemoteControl
                WebRtcScreenHost.setHostAllowRemote(next, this)
                updateSingleNotification(false)
                pushNow(user.uid)
                mainHandler.post { Toast.makeText(this, if (next) "👆 遠隔操作を許可しました" else "👀 見る専モードに切り替えました", Toast.LENGTH_SHORT).show() }
                return START_STICKY
            }
            ACTION_TOGGLE_BGM -> {
                val next = !WebRtcScreenHost.hostBgmEnabled
                WebRtcScreenHost.setHostBgm(next, this)
                updateSingleNotification(false)
                pushNow(user.uid)
                mainHandler.post { Toast.makeText(this, if (next) "🔊 BGM送信をONにしました" else "🔇 BGM送信をOFFにしました", Toast.LENGTH_SHORT).show() }
                return START_STICKY
            }
            ACTION_TOGGLE_PASS -> {
                val next = !AccessSecurityManager.isAccessPassEnabled(this)
                AccessSecurityManager.setAccessPassEnabled(this, next)
                WebRtcScreenHost.onHostUiUpdate?.invoke()
                updateSingleNotification(false)
                pushNow(user.uid)
                mainHandler.post { Toast.makeText(this, if (next) "🔒 共通パスワード保護をONにしました" else "🔓 パスワード保護をOFFにしました", Toast.LENGTH_SHORT).show() }
                return START_STICKY
            }
            ACTION_TOGGLE_PRIVACY -> {
                val next = !WebRtcScreenHost.privacyMode
                WebRtcScreenHost.setPrivacyMode(next)
                updateSingleNotification(false)
                pushNow(user.uid)
                mainHandler.post { Toast.makeText(this, if (next) "🙈 プライバシー隠しをONにしました（画面・BGM一時非表示）" else "👁️ プライバシー隠しを解除しました", Toast.LENGTH_SHORT).show() }
                return START_STICKY
            }
            ACTION_TOGGLE_LOCAL_POINTER -> {
                val svc = LinkerAccessibilityService.instance
                if (svc == null) {
                    mainHandler.post { Toast.makeText(this, "先にユーザー補助（リンカードロイド遠隔操作）をONにしてください", Toast.LENGTH_LONG).show() }
                } else {
                    svc.toggleLocalPointerMode("通知バー")
                }
                updateSingleNotification(false)
                return START_STICKY
            }
            ACTION_REFRESH_FGS -> {
                startFgs(WebRtcScreenHost.isCapturing)
                updateSingleNotification(false)
                pushNow(user.uid)
                return START_STICKY
            }
            ACTION_STOP_SCREEN -> {
                WebRtcScreenHost.stopCapture()
                startFgs(false)
                pushNow(user.uid)
                return START_STICKY
            }
            ACTION_START_SCREEN -> {
                ensureCoreStarted(user.uid, token)
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (code == Activity.RESULT_OK && data != null) {
                    startFgs(true)
                    WebRtcScreenHost.startCapture(this, data) {
                        updateSingleNotification(false)
                        pushNow(user.uid)
                    }
                    pushNow(user.uid)
                    mainHandler.post { Toast.makeText(this, "画面共有を開始しました！", Toast.LENGTH_SHORT).show() }
                }
                return START_STICKY
            }
        }

        startFgs(WebRtcScreenHost.isCapturing)
        ensureCoreStarted(user.uid, token)
        return START_STICKY
    }

    private fun startFgs(includeProjection: Boolean) {
        var type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (includeProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else 0

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val extCall = CallStateGuard.isExternalCallActive(this, WebRtcScreenHost.ownVoiceActive)
            if (!extCall && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (!extCall && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildSingleNotification(false), type)
        } catch (_: SecurityException) {
            val safeType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (includeProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else 0
            ServiceCompat.startForeground(this, NOTIF_ID, buildSingleNotification(false), safeType)
        }
    }

    private fun ensureCoreStarted(uid: String, token: String) {
        if (!isRunning) {
            isRunning = true
            fileServer = LocalFileServer(this, PORT, token).also { it.start() }
            startAlertSettingsListener(uid)
            startSecurityListener(uid)
            startSessionsListener(uid)
            startInviteListener(uid)
            startHeartbeat(uid, token)
            startCallGuardLoop()
            startCommandListener(uid)
        }
    }

    private fun startSecurityListener(uid: String) {
        securityListener?.remove()
        securityListener = db.collection("users").document(uid).collection("settings").document("security")
            .addSnapshotListener { snap, _ ->
                val h = snap?.getString("accessPassHash") ?: ""
                val ah = snap?.getString("adminPassHash") ?: ""
                AccessSecurityManager.updateSharedAccessPassHash(this, h)
                AccessSecurityManager.updateSharedAdminPassHash(this, ah)
                pushNow(uid)
            }
    }

    // ログイン中端末の監視（新規ログイン検知 ＋ 管理者からの強制ログアウト）
    private fun startSessionsListener(uid: String) {
        sessionsListener?.remove()
        val mySessId = "and_${DeviceInfoHelper.getDeviceId(this)}"
        sessionsInitialized = false
        knownOnlineSessions.clear()

        sessionsListener = db.collection("users").document(uid).collection("sessions")
            .addSnapshotListener { snaps, _ ->
                if (snaps == null) return@addSnapshotListener
                val now = System.currentTimeMillis()
                val activeNow = mutableSetOf<String>()
                for (doc in snaps.documents) {
                    if (doc.id == mySessId) {
                        val rTs = doc.getLong("nicknameUpdatedAt") ?: 0L
                        val rNick = doc.getString("nickname") ?: ""
                        DeviceInfoHelper.applyRemoteNicknameIfNewer(this, rNick, rTs)
                    }
                    if (doc.id == mySessId && doc.getBoolean("forceLogout") == true) {
                        val deletedByAdmin = (doc.getBoolean("deletedDevice") == true)
                        if (deletedByAdmin) {
                            skipPresenceOnDestroy = true
                            isRunning = false
                            val myId = DeviceInfoHelper.getDeviceId(this)
                            db.collection("users").document(uid).collection("devices").document(myId).delete()
                            doc.reference.set(mapOf("forceLogout" to false, "deletedDevice" to false, "online" to false), SetOptions.merge())
                                .addOnCompleteListener { doc.reference.delete() }
                        } else {
                            doc.reference.set(mapOf("forceLogout" to false, "online" to false), SetOptions.merge())
                        }
                        mainHandler.post {
                            Toast.makeText(
                                this,
                                if (deletedByAdmin) "🗑️ 管理者によりこの端末は削除・ログアウトされました" else "🛡️ 管理者からログアウトされました",
                                Toast.LENGTH_LONG
                            ).show()
                            auth.signOut()
                            stopSelf()
                        }
                        return@addSnapshotListener
                    }
                    val ts = (doc.get("lastSeen") as? Timestamp)?.toDate()?.time ?: 0L
                    val isOnline = (doc.getBoolean("online") == true) && (now - ts < 120_000L)
                    if (isOnline && doc.id != mySessId) {
                        activeNow.add(doc.id)
                        if (sessionsInitialized && !knownOnlineSessions.contains(doc.id)) {
                            val label = doc.getString("displayName") ?: doc.getString("model") ?: "別端末"
                            mainHandler.post {
                                Toast.makeText(this, "🔔 ログイン検知：$label", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
                knownOnlineSessions.clear()
                knownOnlineSessions.addAll(activeNow)
                sessionsInitialized = true
            }
    }

    // ワンタイム招待リンク（ゲスト視聴）の状態監視＆無効化・一時無効・削除時の即時切断
    private fun startInviteListener(uid: String) {
        invitesListener?.remove()
        val myId = DeviceInfoHelper.getDeviceId(this)
        invitesListener = db.collection("invites").whereEqualTo("hostUid", uid)
            .addSnapshotListener { snaps, _ ->
                val activeCodes = mutableSetOf<String>()
                val reasonMap = mutableMapOf<String, String>()
                val now = System.currentTimeMillis()
                snaps?.documents?.forEach { doc ->
                    val code = doc.id
                    val devId = doc.getString("hostDeviceId") ?: ""
                    if (devId != myId) return@forEach
                    val status = doc.getString("status") ?: if (doc.getBoolean("active") == true) "active" else "revoked"
                    val exp = doc.getLong("expiresAtMs") ?: 0L
                    val allowCtl = doc.getBoolean("allowControl") == true
                    val isValid = (status == "active") && (exp == 0L || exp > now)

                    if (isValid) {
                        activeCodes.add(code)
                        inviteExpiryMap[code] = exp
                        if (!inviteCmdListeners.containsKey(code)) {
                            inviteCmdListeners[code] = doc.reference.collection("commands")
                                .whereEqualTo("status", "pending")
                                .addSnapshotListener { cmdSnaps, _ ->
                                    cmdSnaps?.documents?.forEach { cdoc ->
                                        val ctype = cdoc.getString("type") ?: return@forEach
                                        @Suppress("UNCHECKED_CAST")
                                        val pl = cdoc.get("payload") as? Map<String, Any> ?: emptyMap()
                                        cdoc.reference.update("status", "done")
                                        when (ctype) {
                                            "guest_join" -> {
                                                val sid = pl["sessionId"] as? String ?: return@forEach
                                                val vname = pl["viewerName"] as? String ?: "ゲスト"
                                                val bgm = (pl["wantBgm"] as? Boolean) ?: true
                                                val curExp = inviteExpiryMap[code] ?: 0L
                                                if (curExp > 0L && System.currentTimeMillis() > curExp) {
                                                    doc.reference.collection("sessions").document(sid)
                                                        .set(mapOf("status" to "ended_by_host", "error" to "招待リンクの有効期限が切れました"), SetOptions.merge())
                                                } else {
                                                    WebRtcScreenHost.handleGuestJoin(this, uid, code, sid, vname, allowCtl, bgm)
                                                }
                                            }
                                            "guest_leave" -> {
                                                WebRtcScreenHost.handleViewerLeave(pl["sessionId"] as? String ?: "")
                                            }
                                        }
                                    }
                                }
                        }
                    } else {
                        reasonMap[code] = when {
                            status == "paused" -> "招待リンクが一時無効にされました"
                            exp in 1..now -> "招待リンクの有効期限が切れました"
                            else -> "招待リンクが無効化されました"
                        }
                    }
                }
                val toRemove = inviteCmdListeners.keys - activeCodes
                toRemove.forEach { code ->
                    inviteCmdListeners.remove(code)?.remove()
                    inviteExpiryMap.remove(code)
                    WebRtcScreenHost.kickGuestsByInvite(code, reasonMap[code] ?: "招待リンクが削除または無効化されました")
                }
            }
    }

    private fun startCallGuardLoop() {
        scope.launch {
            while (isActive && isRunning) {
                WebRtcScreenHost.enforceExternalCallGuard(this@LinkerService)
                delay(1500)
            }
        }
    }

    private fun startAlertSettingsListener(uid: String) {
        alertListener?.remove()
        alertListener = db.collection("users").document(uid).collection("settings").document("alerts")
            .addSnapshotListener { snap, _ ->
                if (snap != null && snap.exists()) {
                    batLowThreshold = (snap.getLong("batLow") ?: 20L).toInt()
                    batHighThreshold = (snap.getLong("batHigh") ?: 80L).toInt()
                }
            }
    }

    private fun startHeartbeat(uid: String, token: String) {
        val deviceId = DeviceInfoHelper.getDeviceId(this)
        val sessId = "and_$deviceId"
        scope.launch {
            while (isActive && isRunning) {
                if (skipPresenceOnDestroy) break
                try {
                    val data = DeviceInfoHelper.collectStatus(this@LinkerService, PORT, token).toMutableMap()
                    data["lastSeen"] = FieldValue.serverTimestamp()
                    db.collection("users").document(uid).collection("devices").document(deviceId).set(data, SetOptions.merge())

                    val savedNick = DeviceInfoHelper.getSavedNickname(this@LinkerService)
                    val detailed = DeviceInfoHelper.getDetailedDeviceName(this@LinkerService)
                    val dispName = DeviceInfoHelper.getDisplayName(this@LinkerService)
                    db.collection("users").document(uid).collection("sessions").document(sessId).set(
                        mapOf(
                            "displayName" to dispName,
                            "nickname" to savedNick,
                            "detailedName" to detailed,
                            "model" to detailed,
                            "deviceType" to DeviceInfoHelper.getDeviceType(this@LinkerService),
                            "platform" to "android",
                            "os" to DeviceInfoHelper.getDetailedOsLabel(),
                            "nicknameUpdatedAt" to DeviceInfoHelper.getNicknameUpdatedAt(this@LinkerService),
                            "online" to true,
                            "activeTarget" to "",
                            "lastSeen" to FieldValue.serverTimestamp()
                        ),
                        SetOptions.merge()
                    )

                    val nowMs = System.currentTimeMillis()
                    inviteExpiryMap.entries.filter { it.value in 1..nowMs }.map { it.key }.forEach { expCode ->
                        inviteCmdListeners.remove(expCode)?.remove()
                        inviteExpiryMap.remove(expCode)
                        WebRtcScreenHost.kickGuestsByInvite(expCode, "招待リンクの有効期限が切れました")
                    }
                    checkBatteryAlerts(uid, (data["battery"] as? Int) ?: 50, (data["isCharging"] as? Boolean) ?: false)
                    updateSingleNotification(alertMode = false)
                } catch (_: Exception) {}
                delay(15_000)
            }
        }
    }

    private fun checkBatteryAlerts(uid: String, bat: Int, charging: Boolean) {
        if (!charging && bat <= batLowThreshold && !lowAlertSent) {
            lowAlertSent = true
            pushSystemAlert(uid, "バッテリー低下 (${bat}%)", "残量が ${batLowThreshold}% 以下になりました。")
        } else if (bat > batLowThreshold + 5) lowAlertSent = false
        if (charging && bat >= batHighThreshold && !highAlertSent) {
            highAlertSent = true
            pushSystemAlert(uid, "充電到達 (${bat}%)", "バッテリーが ${batHighThreshold}% に達しました。")
        } else if (bat < batHighThreshold - 5) highAlertSent = false
    }

    private fun pushSystemAlert(uid: String, title: String, text: String) {
        db.collection("users").document(uid).collection("notifications").add(
            mapOf("packageName" to "com.astetris.linkerdroid.battery", "appName" to "⚡ バッテリー監視", "title" to title, "text" to text, "deviceName" to Build.MODEL, "createdAt" to FieldValue.serverTimestamp())
        )
    }

    private fun startCommandListener(uid: String) {
        val deviceId = DeviceInfoHelper.getDeviceId(this)
        cmdListener?.remove()
        cmdListener = db.collection("users").document(uid).collection("devices").document(deviceId).collection("commands")
            .whereEqualTo("status", "pending")
            .addSnapshotListener { snaps, _ ->
                snaps?.documents?.forEach { doc ->
                    val type = doc.getString("type") ?: return@forEach
                    @Suppress("UNCHECKED_CAST")
                    val payload = doc.get("payload") as? Map<String, Any> ?: emptyMap()
                    doc.reference.update("status", "done")
                    executeCommand(uid, type, payload)
                }
            }
    }

    private fun executeCommand(uid: String, type: String, payload: Map<String, Any>) {
        val passHash = payload["passHash"] as? String
        val viewerName = payload["viewerName"] as? String ?: "別端末"

        val skipGuard = (type == "webrtc_join" || type == "webrtc_leave" || type == "refresh_status")
        if (!skipGuard && !AccessSecurityManager.verifyAccessHash(this, passHash)) {
            AccessSecurityManager.logAccess(this, uid, viewerName, "🔒 パスワード不一致 ($type)", "auth_failed", authType = "access", authSuccess = false)
            return
        }

        when (type) {
            "webrtc_join" -> {
                val sid = payload["sessionId"] as? String ?: return
                val preset = payload["preset"] as? String
                val defaultShort = when (preset) { "max120" -> 1440; "ultra" -> 1080; "eco" -> 540; else -> 720 }
                val defaultFps = when (preset) { "max120" -> 120; "eco" -> 30; else -> 60 }
                val shortSide = (payload["shortSide"] as? Number)?.toInt() ?: defaultShort
                val fps = (payload["fps"] as? Number)?.toInt() ?: defaultFps
                val priority = payload["priority"] as? String ?: "smooth"
                val bitrateKbps = (payload["bitrateKbps"] as? Number)?.toInt() ?: 0
                val wantBgm = (payload["wantBgm"] as? Boolean) ?: true
                val wantVoice = (payload["wantVoice"] as? Boolean) ?: false
                val sessionMode = payload["sessionMode"] as? String ?: "screen"
                val viewOnly = (payload["viewOnly"] as? Boolean) ?: false
                val camFacing = payload["camFacing"] as? String ?: "back"
                WebRtcScreenHost.handleViewerJoin(
                    this, uid, DeviceInfoHelper.getDeviceId(this), sid,
                    shortSide, fps, priority, bitrateKbps, wantBgm, wantVoice,
                    sessionMode, viewerName, viewOnly, passHash, camFacing
                )
            }
            "webrtc_leave" -> WebRtcScreenHost.handleViewerLeave(payload["sessionId"] as? String ?: "")
            "set_viewer_control" -> {
                val sid = payload["sessionId"] as? String ?: return
                val allowed = payload["allowed"] as? Boolean ?: true
                WebRtcScreenHost.setViewerCanControl(sid, allowed)
                pushNow(uid)
            }
            "kick_viewer" -> {
                val sid = payload["sessionId"] as? String ?: return
                val reason = payload["reason"] as? String ?: "管理者・ホストにより切断されました"
                WebRtcScreenHost.kickViewerById(sid, reason)
                pushNow(uid)
            }
            "set_privacy" -> {
                val enabled = payload["enabled"] as? Boolean ?: false
                WebRtcScreenHost.setPrivacyMode(enabled)
                updateSingleNotification(false)
                pushNow(uid)
            }
            "remote_pointer" -> {
                val x = (payload["x"] as? Number)?.toFloat() ?: return
                val y = (payload["y"] as? Number)?.toFloat() ?: return
                val lbl = (payload["label"] as? String)?.ifBlank { viewerName } ?: viewerName
                LinkerAccessibilityService.instance?.showLaserPointer(x, y, lbl)
            }
            "launch_app" -> {
                val pkg = payload["pkg"] as? String ?: return
                AccessSecurityManager.logAccess(this, uid, viewerName, "▶ アプリ起動 ($pkg)", "exec")
                mainHandler.post {
                    try {
                        val launch = packageManager.getLaunchIntentForPackage(pkg)
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(launch)
                        } else {
                            Toast.makeText(this, "アプリを起動できません: $pkg", Toast.LENGTH_SHORT).show()
                        }
                    } catch (_: Throwable) {}
                }
            }
            "wake_screen" -> WebRtcScreenHost.wakeScreen(this)
            "remote_tap" -> if (WebRtcScreenHost.hostAllowRemoteControl) {
                val x = (payload["x"] as? Number)?.toFloat() ?: return
                val y = (payload["y"] as? Number)?.toFloat() ?: return
                LinkerAccessibilityService.instance?.performTap(x, y)
            }
            "remote_swipe" -> if (WebRtcScreenHost.hostAllowRemoteControl) {
                val x1 = (payload["x1"] as? Number)?.toFloat() ?: return
                val y1 = (payload["y1"] as? Number)?.toFloat() ?: return
                val x2 = (payload["x2"] as? Number)?.toFloat() ?: return
                val y2 = (payload["y2"] as? Number)?.toFloat() ?: return
                val dur = (payload["duration"] as? Number)?.toLong() ?: 260L
                LinkerAccessibilityService.instance?.performSwipe(x1, y1, x2, y2, dur)
            }
            "remote_nav" -> if (WebRtcScreenHost.hostAllowRemoteControl) {
                LinkerAccessibilityService.instance?.performNav(payload["action"] as? String ?: "")
            }
            "remote_text" -> if (WebRtcScreenHost.hostAllowRemoteControl) {
                LinkerAccessibilityService.instance?.inputText(payload["text"] as? String ?: "")
            }
            "open_url" -> {
                val url = payload["url"] as? String ?: return
                AccessSecurityManager.logAccess(this, uid, viewerName, "🌐 URLを開く", "exec")
                mainHandler.post { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {} }
            }
            "set_clipboard" -> {
                val text = payload["text"] as? String ?: return
                mainHandler.post {
                    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("LinkerDroid", text))
                    Toast.makeText(this, "クリップボードを受信しました", Toast.LENGTH_SHORT).show()
                }
            }
            "toast_vibrate" -> {
                val text = payload["text"] as? String ?: "LinkerDroid"
                vibrateShort(450L)
                mainHandler.post { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
            }
            "set_volume" -> {
                val stream = payload["stream"] as? String ?: "media"
                val level = (payload["level"] as? Number)?.toInt() ?: return
                RemoteVolumeHelper.setVolume(this, stream, level) { pushNow(uid) }
            }
            "adjust_volume" -> {
                val stream = payload["stream"] as? String ?: "media"
                val dir = payload["dir"] as? String ?: "up"
                RemoteVolumeHelper.adjustVolume(this, stream, dir) { pushNow(uid) }
            }
            "media_control" -> {
                val key = when (payload["action"]) {
                    "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                    else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                }
                val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
            }
            "find_device_start" -> {
                AccessSecurityManager.logAccess(this, uid, viewerName, "🚨 端末を探す（鳴動）", "exec")
                startFindAlarm()
            }
            "find_device_stop" -> stopFindAlarm()
            "refresh_status" -> pushNow(uid)
            "speak_text" -> { val t = payload["text"] as? String ?: return; if (ttsReady) tts?.speak(t, TextToSpeech.QUEUE_FLUSH, null, "ld_tts") }
            "camera_snap" -> {
                if (CallStateGuard.isExternalCallActive(this, WebRtcScreenHost.ownVoiceActive)) return
                AccessSecurityManager.logAccess(this, uid, viewerName, "📸 遠隔シャッター撮影", "exec")
                val useFront = payload["facing"] == "front"; val flash = payload["flash"] == true
                scope.launch {
                    val jpg = RemoteCameraHelper.captureJpeg(this@LinkerService, useFront, flash, 640) ?: return@launch
                    val dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(jpg, Base64.NO_WRAP)
                    db.collection("users").document(uid).collection("camera_snaps").add(
                        mapOf("facing" to if (useFront) "front" else "back", "deviceName" to Build.MODEL, "imageData" to dataUrl, "createdAt" to FieldValue.serverTimestamp())
                    )
                }
            }
            "record_audio" -> {
                if (CallStateGuard.isExternalCallActive(this, WebRtcScreenHost.ownVoiceActive)) return
                AccessSecurityManager.logAccess(this, uid, viewerName, "🎙️ 周囲録音", "exec")
                val sec = ((payload["seconds"] as? Number)?.toInt() ?: 5).coerceIn(3, 20)
                scope.launch { recordAndUploadAudio(uid, sec) }
            }
            "sync_apps" -> scope.launch { syncInstalledApps(uid) }
        }
    }

    private suspend fun recordAndUploadAudio(uid: String, seconds: Int) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val file = File(cacheDir, "remote_rec.m4a")
        var recorder: MediaRecorder? = null
        try {
            recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC); setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC); setAudioEncodingBitRate(32000); setAudioSamplingRate(22050)
                setOutputFile(file.absolutePath); prepare(); start()
            }
            delay(seconds * 1000L)
            recorder.stop(); recorder.release(); recorder = null
            if (file.exists() && file.length() < 480_000) {
                val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                db.collection("users").document(uid).collection("timeline").add(
                    mapOf("text" to "🎙️ リモート録音 (${seconds}秒 / ${Build.MODEL})", "fileName" to "rec_${System.currentTimeMillis()}.m4a", "fileType" to "audio/mp4", "fileData" to "data:audio/mp4;base64,$b64", "sender" to Build.MODEL, "createdAt" to FieldValue.serverTimestamp())
                )
            }
        } catch (_: Exception) { try { recorder?.release() } catch (_: Exception) {} }
    }

    private fun syncInstalledApps(uid: String) {
        val deviceId = DeviceInfoHelper.getDeviceId(this)
        val pm = packageManager
        val list = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
            .mapNotNull { ai ->
                try {
                    val pi = pm.getPackageInfo(ai.packageName, 0)
                    val mb = File(ai.sourceDir).length() / (1024.0 * 1024.0)
                    mapOf("name" to pm.getApplicationLabel(ai).toString(), "pkg" to ai.packageName, "ver" to (pi.versionName ?: ""), "sizeMb" to String.format(Locale.US, "%.1f", mb))
                } catch (_: Exception) { null }
            }.sortedBy { ((it["name"] as? String) ?: "").lowercase() }.take(150)
        db.collection("users").document(uid).collection("devices").document(deviceId).collection("meta").document("apps")
            .set(mapOf("items" to list, "updatedAt" to FieldValue.serverTimestamp()))
    }

    private fun pushNow(uid: String) {
        if (skipPresenceOnDestroy) return
        val deviceId = DeviceInfoHelper.getDeviceId(this)
        val data = DeviceInfoHelper.collectStatus(this, PORT, currentToken).toMutableMap()
        data["lastSeen"] = FieldValue.serverTimestamp()
        db.collection("users").document(uid).collection("devices").document(deviceId).set(data, SetOptions.merge())
    }

    private fun vibrateShort(ms: Long = 350L) {
        try {
            val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            else @Suppress("DEPRECATION") (getSystemService(Context.VIBRATOR_SERVICE) as Vibrator)
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}
    }

    private fun startFindAlarm() {
        stopFindAlarm()
        try {
            val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            alarmPlayer = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                setDataSource(this@LinkerService, uri); isLooping = true; prepare(); start()
            }
        } catch (_: Exception) {}
        flashJob = scope.launch {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = try { cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } } catch (_: Exception) { null }
            var on = false
            while (isActive && camId != null) { on = !on; try { cm.setTorchMode(camId, on) } catch (_: Exception) {}; delay(350) }
            if (camId != null) try { cm.setTorchMode(camId, false) } catch (_: Exception) {}
        }
    }

    private fun stopFindAlarm() {
        try { alarmPlayer?.stop(); alarmPlayer?.release() } catch (_: Exception) {}
        alarmPlayer = null; flashJob?.cancel(); flashJob = null
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            cm.cameraIdList.forEach { id -> if (cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) cm.setTorchMode(id, false) }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        isRunning = false
        clearDisconnectBanner()
        fgSyncJob?.cancel()
        LinkerAccessibilityService.onForegroundChanged = null
        LinkerAccessibilityService.onLocalPointerStateChanged = null
        WebRtcScreenHost.onAccessStateChanged = null
        WebRtcScreenHost.onViewerDisconnected = null
        WebRtcScreenHost.stopCapture()
        stopFindAlarm()
        cmdListener?.remove(); alertListener?.remove(); securityListener?.remove()
        sessionsListener?.remove(); invitesListener?.remove()
        inviteCmdListeners.values.forEach { it.remove() }; inviteCmdListeners.clear()
        fileServer?.stop(); tts?.stop(); tts?.shutdown()
        if (!skipPresenceOnDestroy) {
            auth.currentUser?.uid?.let { uid ->
                val myId = DeviceInfoHelper.getDeviceId(this)
                db.collection("users").document(uid).collection("devices").document(myId)
                    .set(mapOf("online" to false, "screenSharing" to false, "privacyMode" to false, "isBeingViewed" to false, "activeViewerCount" to 0, "activeViewers" to emptyList<Any>()), SetOptions.merge())
                db.collection("users").document(uid).collection("sessions").document("and_$myId")
                    .set(mapOf("online" to false), SetOptions.merge())
            }
        }
        scope.cancel(); super.onDestroy()
    }
}
