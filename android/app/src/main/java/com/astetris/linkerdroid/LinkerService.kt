package com.astetris.linkerdroid

import android.Manifest
import android.app.Activity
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
        const val NOTIF_ACCESS_ONGOING_ID = 1003
        const val PORT = 8080
        const val ACTION_STOP_ALARM = "com.astetris.linkerdroid.STOP_ALARM"
        const val ACTION_START_SCREEN = "com.astetris.linkerdroid.START_SCREEN"
        const val ACTION_STOP_SCREEN = "com.astetris.linkerdroid.STOP_SCREEN"
        const val ACTION_REFRESH_FGS = "com.astetris.linkerdroid.REFRESH_FGS"
        const val ACTION_DISCONNECT_VIEWER = "com.astetris.linkerdroid.DISCONNECT_VIEWER"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        @Volatile var isRunning = false
        @Volatile var currentToken: String = ""
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val db = FirebaseFirestore.getInstance()
    private val auth = FirebaseAuth.getInstance()

    private var fileServer: LocalFileServer? = null
    private var cmdListener: ListenerRegistration? = null
    private var alertListener: ListenerRegistration? = null
    private var alarmPlayer: MediaPlayer? = null
    private var flashJob: Job? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var batLowThreshold = 20
    private var batHighThreshold = 80
    private var lowAlertSent = false
    private var highAlertSent = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "リンカードロイド常駐", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ACCESS_ID, "アクセス検知・閲覧中アラート", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "他の端末から画面共有・遠隔操作・通話でアクセスされた際に通知します"
                enableVibration(true)
            }
        )
        tts = TextToSpeech(this) { s -> if (s == TextToSpeech.SUCCESS) { tts?.language = Locale.JAPANESE; ttsReady = true } }

        WebRtcScreenHost.onAccessStateChanged = { active, viewerName, mode, viewOnly ->
            handleAccessNotification(active, viewerName, mode, viewOnly)
            auth.currentUser?.uid?.let { pushNow(it) }
        }
    }

    private fun modeText(mode: String, viewOnly: Boolean): String = when (mode) {
        "voice_call" -> "📞 音声通話中"
        "video_call" -> "📹 ビデオ通話中"
        else -> if (viewOnly || !WebRtcScreenHost.hostAllowRemoteControl) "👀 画面を閲覧中" else "🎮 画面閲覧・遠隔操作中"
    }

    private fun handleAccessNotification(active: Boolean, viewerName: String, mode: String, viewOnly: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (active) {
            val label = modeText(mode, viewOnly)
            vibrateShort(220L)
            mainHandler.post {
                Toast.makeText(this, "🔴 $viewerName が接続しました ($label)", Toast.LENGTH_LONG).show()
            }
            val openIntent = PendingIntent.getActivity(
                this, 20, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val kickIntent = PendingIntent.getService(
                this, 21, Intent(this, LinkerService::class.java).apply { action = ACTION_DISCONNECT_VIEWER },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notif = NotificationCompat.Builder(this, CHANNEL_ACCESS_ID)
                .setContentTitle("🔴 アクセス中：$viewerName")
                .setContentText("$label（タップで画面を開く）")
                .setSmallIcon(R.drawable.ic_launcher_ld)
                .setOngoing(true)
                .setUsesChronometer(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(if (mode.endsWith("call")) NotificationCompat.CATEGORY_CALL else NotificationCompat.CATEGORY_STATUS)
                .setContentIntent(openIntent)
                .addAction(0, "⛔ 今すぐ切断", kickIntent)
                .build()
            nm.notify(NOTIF_ACCESS_ONGOING_ID, notif)
        } else {
            nm.cancel(NOTIF_ACCESS_ONGOING_ID)
            if (viewerName.isNotBlank()) {
                mainHandler.post {
                    Toast.makeText(this, "✅ $viewerName との接続が終了しました", Toast.LENGTH_SHORT).show()
                }
            }
        }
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
            ACTION_REFRESH_FGS -> {
                startFgs(WebRtcScreenHost.isCapturing, if (WebRtcScreenHost.isCapturing) "🖥️ 画面共有・通話待機中" else "オンライン待機中")
                pushNow(user.uid)
                return START_STICKY
            }
            ACTION_STOP_SCREEN -> {
                WebRtcScreenHost.stopCapture()
                startFgs(false, "画面共有を停止しました")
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
                    startFgs(true, "🖥️ 画面共有中...")
                    WebRtcScreenHost.startCapture(this, data) { pushNow(user.uid) }
                    pushNow(user.uid)
                    mainHandler.post { Toast.makeText(this, "画面共有を開始しました！", Toast.LENGTH_SHORT).show() }
                }
                return START_STICKY
            }
        }

        startFgs(WebRtcScreenHost.isCapturing, "起動中...")
        ensureCoreStarted(user.uid, token)
        return START_STICKY
    }

    private fun startFgs(includeProjection: Boolean, text: String) {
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
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(text), type)
        } catch (_: SecurityException) {
            val safeType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (includeProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else 0
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(text), safeType)
        }
    }

    private fun ensureCoreStarted(uid: String, token: String) {
        if (!isRunning) {
            isRunning = true
            fileServer = LocalFileServer(this, PORT, token).also { it.start() }
            startAlertSettingsListener(uid)
            startHeartbeat(uid, token)
            startCallGuardLoop()
            startCommandListener(uid)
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
        scope.launch {
            while (isActive && isRunning) {
                try {
                    val data = DeviceInfoHelper.collectStatus(this@LinkerService, PORT, token).toMutableMap()
                    data["lastSeen"] = FieldValue.serverTimestamp()
                    db.collection("users").document(uid).collection("devices").document(deviceId).set(data, SetOptions.merge())
                    checkBatteryAlerts(uid, (data["battery"] as? Int) ?: 50, (data["isCharging"] as? Boolean) ?: false)
                    val ip = data["localIp"] as? String ?: ""
                    val prefix = when {
                        WebRtcScreenHost.isSessionActive -> "🔴アクセス中 | "
                        WebRtcScreenHost.isCapturing -> "🖥️共有中 | "
                        else -> ""
                    }
                    val text = prefix + if (ip.isNotEmpty()) "LAN: http://$ip:$PORT" else "オンライン待機中"
                    (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotification(text))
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
                val viewerName = payload["viewerName"] as? String ?: "別端末"
                val viewOnly = (payload["viewOnly"] as? Boolean) ?: false
                WebRtcScreenHost.handleViewerJoin(
                    this, uid, DeviceInfoHelper.getDeviceId(this), sid,
                    shortSide, fps, priority, bitrateKbps, wantBgm, wantVoice,
                    sessionMode, viewerName, viewOnly
                )
            }
            "webrtc_leave" -> {
                WebRtcScreenHost.handleViewerLeave(payload["sessionId"] as? String ?: "")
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
            "find_device_start" -> startFindAlarm()
            "find_device_stop" -> stopFindAlarm()
            "refresh_status" -> pushNow(uid)
            "speak_text" -> { val t = payload["text"] as? String ?: return; if (ttsReady) tts?.speak(t, TextToSpeech.QUEUE_FLUSH, null, "ld_tts") }
            "camera_snap" -> {
                if (CallStateGuard.isExternalCallActive(this, WebRtcScreenHost.ownVoiceActive)) return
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
            }.sortedBy { (it["name"] as String).lowercase() }.take(150)
        db.collection("users").document(uid).collection("devices").document(deviceId).collection("meta").document("apps")
            .set(mapOf("items" to list, "updatedAt" to FieldValue.serverTimestamp()))
    }

    private fun pushNow(uid: String) {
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

    private fun buildNotification(text: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("リンカードロイド 稼働中").setContentText(text).setSmallIcon(R.drawable.ic_launcher_ld).setOngoing(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        .build()

    override fun onDestroy() {
        isRunning = false
        WebRtcScreenHost.onAccessStateChanged = null
        WebRtcScreenHost.stopCapture()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIF_ACCESS_ONGOING_ID)
        stopFindAlarm()
        cmdListener?.remove(); alertListener?.remove(); fileServer?.stop(); tts?.stop(); tts?.shutdown()
        auth.currentUser?.uid?.let { uid ->
            db.collection("users").document(uid).collection("devices").document(DeviceInfoHelper.getDeviceId(this))
                .set(mapOf("online" to false, "screenSharing" to false, "isBeingViewed" to false), SetOptions.merge())
        }
        scope.cancel(); super.onDestroy()
    }
}
