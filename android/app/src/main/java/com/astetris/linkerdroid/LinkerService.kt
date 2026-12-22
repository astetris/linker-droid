package com.astetris.linkerdroid

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.KeyEvent
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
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
import java.util.UUID

class LinkerService : Service() {

    companion object {
        const val CHANNEL_ID = "linkerdroid_service"
        const val NOTIF_ID = 1001
        const val PORT = 8080
        const val ACTION_STOP_ALARM = "com.astetris.linkerdroid.STOP_ALARM"

        @Volatile var isRunning = false
        @Volatile var currentToken: String = ""
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val db = FirebaseFirestore.getInstance()
    private val auth = FirebaseAuth.getInstance()

    private var fileServer: LocalFileServer? = null
    private var cmdListener: ListenerRegistration? = null
    private var alarmPlayer: MediaPlayer? = null
    private var flashJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_ALARM) {
            stopFindAlarm()
            return START_STICKY
        }

        val user = auth.currentUser
        if (user == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val prefs = getSharedPreferences("linkerdroid", MODE_PRIVATE)
        val token = prefs.getString("server_token", null) ?: UUID.randomUUID().toString().take(12).also {
            prefs.edit().putString("server_token", it).apply()
        }
        currentToken = token

        val notif = buildNotification("起動中... (ポート $PORT)")
        ServiceCompat.startForeground(this, NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        if (!isRunning) {
            isRunning = true
            fileServer = LocalFileServer(PORT, token).also { it.start() }
            startHeartbeat(user.uid, token)
            startCommandListener(user.uid)
        }
        return START_STICKY
    }

    private fun startHeartbeat(uid: String, token: String) {
        val deviceId = DeviceInfoHelper.getDeviceId(this)
        scope.launch {
            while (isActive && isRunning) {
                try {
                    val data = DeviceInfoHelper.collectStatus(this@LinkerService, PORT, token).toMutableMap()
                    data["lastSeen"] = FieldValue.serverTimestamp()
                    db.collection("users").document(uid)
                        .collection("devices").document(deviceId)
                        .set(data, SetOptions.merge())

                    val ip = data["localIp"] as? String ?: ""
                    val text = if (ip.isNotEmpty()) "LAN接続可: http://$ip:$PORT" else "オンライン待機中"
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIF_ID, buildNotification(text))
                } catch (_: Exception) {}
                delay(20_000)
            }
        }
    }

    private fun startCommandListener(uid: String) {
        val deviceId = DeviceInfoHelper.getDeviceId(this)
        cmdListener?.remove()
        cmdListener = db.collection("users").document(uid)
            .collection("devices").document(deviceId)
            .collection("commands")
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
            "open_url" -> {
                val url = payload["url"] as? String ?: return
                mainHandler.post {
                    try {
                        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(i)
                    } catch (_: Exception) {}
                }
            }
            "set_clipboard" -> {
                val text = payload["text"] as? String ?: return
                mainHandler.post {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("LinkerDroid", text))
                    Toast.makeText(this, "クリップボードを受信しました", Toast.LENGTH_SHORT).show()
                }
            }
            "toast_vibrate" -> {
                val text = payload["text"] as? String ?: "LinkerDroid"
                vibrateShort()
                mainHandler.post { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
            }
            "set_volume" -> {
                val streamName = payload["stream"] as? String ?: "media"
                val level = (payload["level"] as? Number)?.toInt() ?: return
                val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val stream = if (streamName == "ring") AudioManager.STREAM_RING else AudioManager.STREAM_MUSIC
                try { audio.setStreamVolume(stream, level, 0) } catch (_: Exception) {}
                pushNow(uid)
            }
            "media_control" -> {
                val action = payload["action"] as? String ?: return
                val key = when (action) {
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
        }
    }

    private fun pushNow(uid: String) {
        val deviceId = DeviceInfoHelper.getDeviceId(this)
        val data = DeviceInfoHelper.collectStatus(this, PORT, currentToken).toMutableMap()
        data["lastSeen"] = FieldValue.serverTimestamp()
        db.collection("users").document(uid).collection("devices").document(deviceId)
            .set(data, SetOptions.merge())
    }

    private fun vibrateShort() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(450, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}
    }

    private fun startFindAlarm() {
        stopFindAlarm()
        try {
            val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxAlarm = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            audio.setStreamVolume(AudioManager.STREAM_ALARM, maxAlarm, 0)

            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            alarmPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@LinkerService, uri)
                isLooping = true
                prepare()
                start()
            }
        } catch (_: Exception) {}

        flashJob = scope.launch {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = try {
                cm.cameraIdList.firstOrNull { id ->
                    cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }
            } catch (_: Exception) { null }
            var on = false
            while (isActive && camId != null) {
                on = !on
                try { cm.setTorchMode(camId, on) } catch (_: Exception) {}
                delay(350)
            }
            if (camId != null) {
                try { cm.setTorchMode(camId, false) } catch (_: Exception) {}
            }
        }
    }

    private fun stopFindAlarm() {
        try {
            alarmPlayer?.stop()
            alarmPlayer?.release()
        } catch (_: Exception) {}
        alarmPlayer = null
        flashJob?.cancel()
        flashJob = null
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            cm.cameraIdList.forEach { id ->
                if (cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                    cm.setTorchMode(id, false)
                }
            }
        } catch (_: Exception) {}
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "リンカードロイド常駐", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
    }

    private fun buildNotification(text: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("リンカードロイド 稼働中")
        .setContentText(text)
        .setSmallIcon(R.drawable.ic_launcher_ld)
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        )
        .build()

    override fun onDestroy() {
        isRunning = false
        stopFindAlarm()
        cmdListener?.remove()
        fileServer?.stop()
        auth.currentUser?.uid?.let { uid ->
            val deviceId = DeviceInfoHelper.getDeviceId(this)
            db.collection("users").document(uid).collection("devices").document(deviceId)
                .set(mapOf("online" to false), SetOptions.merge())
        }
        scope.cancel()
        super.onDestroy()
    }
}
