package com.astetris.linkerdroid

import android.annotation.SuppressLint
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Bundle
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.hypot

class RemoteControlActivity : AppCompatActivity() {

    private val auth by lazy { FirebaseAuth.getInstance() }
    private val db by lazy { FirebaseFirestore.getInstance() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var imgScreen: ImageView
    private lateinit var txtStatus: TextView
    private lateinit var txtHint: TextView

    private var targetId = ""
    private var localIp = ""
    private var serverPort = 8080
    private var serverToken = ""

    @Volatile private var useLanMode = true
    private var lanPollJob: Job? = null
    private var keepAliveJob: Job? = null
    private var cloudListener: ListenerRegistration? = null

    private var downX = 0f; private var downY = 0f
    private var downRx = 0f; private var downRy = 0f
    private var downTime = 0L

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_remote_control)

        targetId = intent.getStringExtra("deviceId") ?: ""
        val targetName = intent.getStringExtra("deviceName") ?: "Android"
        localIp = intent.getStringExtra("localIp") ?: ""
        serverPort = intent.getIntExtra("serverPort", 8080)
        serverToken = intent.getStringExtra("serverToken") ?: ""
        useLanMode = localIp.isNotBlank()

        imgScreen = findViewById(R.id.imgRemoteScreen)
        txtStatus = findViewById(R.id.txtRcStatus)
        txtHint = findViewById(R.id.txtRcHint)
        findViewById<TextView>(R.id.txtRcTitle).text = "🖥️ $targetName"

        findViewById<Button>(R.id.btnRcClose).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnRcMode).setOnClickListener {
            useLanMode = !useLanMode
            if (useLanMode && localIp.isBlank()) {
                useLanMode = false
                Toast.makeText(this, "ローカルIPがないためクラウドモードを使用します", Toast.LENGTH_SHORT).show()
            }
            restartStreaming()
        }

        findViewById<Button>(R.id.btnNavBack).setOnClickListener { sendNav("back") }
        findViewById<Button>(R.id.btnNavHome).setOnClickListener { sendNav("home") }
        findViewById<Button>(R.id.btnNavRecents).setOnClickListener { sendNav("recents") }
        findViewById<Button>(R.id.btnNavNotif).setOnClickListener { sendNav("notifications") }

        val editInput = findViewById<EditText>(R.id.editRcInput)
        findViewById<Button>(R.id.btnRcSendText).setOnClickListener {
            val txt = editInput.text.toString()
            if (txt.isNotEmpty()) { sendText(txt); editInput.setText("") }
        }

        imgScreen.setOnTouchListener { _, event ->
            val ratio = mapTouchToRatio(event.x, event.y) ?: return@setOnTouchListener true
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x; downY = event.y
                    downRx = ratio.first; downRy = ratio.second
                    downTime = System.currentTimeMillis()
                }
                MotionEvent.ACTION_UP -> {
                    val dist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                    if (dist < 22.0) sendTap(ratio.first, ratio.second)
                    else sendSwipe(downRx, downRy, ratio.first, ratio.second, (System.currentTimeMillis() - downTime).coerceIn(100L, 900L))
                }
            }
            true
        }

        restartStreaming()
        keepAliveJob = scope.launch {
            while (isActive) {
                if (!useLanMode) sendFirestoreCommand("screen_keepalive", emptyMap())
                delay(18_000)
            }
        }
    }

    private fun mapTouchToRatio(vx: Float, vy: Float): Pair<Float, Float>? {
        val d = imgScreen.drawable ?: return null
        if (d.intrinsicWidth <= 0 || d.intrinsicHeight <= 0) return null
        val inv = Matrix()
        if (!imgScreen.imageMatrix.invert(inv)) return null
        val pts = floatArrayOf(vx, vy)
        inv.mapPoints(pts)
        return (pts[0] / d.intrinsicWidth.toFloat()).coerceIn(0f, 1f) to (pts[1] / d.intrinsicHeight.toFloat()).coerceIn(0f, 1f)
    }

    private fun restartStreaming() {
        lanPollJob?.cancel(); cloudListener?.remove(); cloudListener = null
        if (useLanMode) {
            txtStatus.text = "🚀 LAN高速モード接続中 ($localIp)"
            lanPollJob = scope.launch {
                var fails = 0
                while (isActive && useLanMode) {
                    try {
                        val conn = (URL("http://$localIp:$serverPort/api/screen/frame?token=$serverToken&t=${System.currentTimeMillis()}").openConnection() as HttpURLConnection).apply {
                            connectTimeout = 1800; readTimeout = 2000
                        }
                        if (conn.responseCode == 200) {
                            val bytes = conn.inputStream.readBytes()
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null) {
                                fails = 0
                                withContext(Dispatchers.Main) {
                                    txtHint.visibility = View.GONE
                                    txtStatus.text = "🚀 LAN高速配信中（タップ・スワイプ可）"
                                    imgScreen.setImageBitmap(bmp)
                                }
                            }
                        } else fails++
                        conn.disconnect()
                    } catch (_: Exception) { fails++ }
                    if (fails >= 4) {
                        useLanMode = false
                        withContext(Dispatchers.Main) { restartStreaming() }
                        break
                    }
                    delay(260)
                }
            }
        } else {
            txtStatus.text = "☁️ クラウド中継モード（外出先対応）"
            val uid = auth.currentUser?.uid ?: return
            sendFirestoreCommand("screen_keepalive", emptyMap())
            cloudListener = db.collection("users").document(uid).collection("devices").document(targetId)
                .collection("meta").document("screen").addSnapshotListener { snap, _ ->
                    val b64 = snap?.getString("imageData")?.substringAfter("base64,", "") ?: ""
                    if (b64.isNotEmpty()) {
                        try {
                            val bytes = Base64.decode(b64, Base64.DEFAULT)
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null) {
                                txtHint.visibility = View.GONE
                                txtStatus.text = "☁️ クラウド中継中（タップ・スワイプ可）"
                                imgScreen.setImageBitmap(bmp)
                            }
                        } catch (_: Exception) {}
                    }
                }
        }
    }

    private fun sendTap(x: Float, y: Float) = dispatchControl(
        JSONObject().put("type", "tap").put("x", x.toDouble()).put("y", y.toDouble()),
        "remote_tap", mapOf("x" to x, "y" to y)
    )
    private fun sendSwipe(x1: Float, y1: Float, x2: Float, y2: Float, dur: Long) = dispatchControl(
        JSONObject().put("type", "swipe").put("x1", x1.toDouble()).put("y1", y1.toDouble()).put("x2", x2.toDouble()).put("y2", y2.toDouble()).put("duration", dur),
        "remote_swipe", mapOf("x1" to x1, "y1" to y1, "x2" to x2, "y2" to y2, "duration" to dur)
    )
    private fun sendNav(action: String) = dispatchControl(JSONObject().put("type", "nav").put("action", action), "remote_nav", mapOf("action" to action))
    private fun sendText(text: String) = dispatchControl(JSONObject().put("type", "text").put("text", text), "remote_text", mapOf("text" to text))

    private fun dispatchControl(lanJson: JSONObject, fsType: String, fsPayload: Map<String, Any>) {
        if (useLanMode && localIp.isNotBlank()) {
            scope.launch {
                val ok = try {
                    val conn = (URL("http://$localIp:$serverPort/api/control?token=$serverToken").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"; doOutput = true; connectTimeout = 1200; readTimeout = 1500
                        setRequestProperty("Content-Type", "application/json")
                    }
                    conn.outputStream.use { it.write(lanJson.toString().toByteArray()) }
                    val c = conn.responseCode; conn.disconnect(); c == 200
                } catch (_: Exception) { false }
                if (!ok) sendFirestoreCommand(fsType, fsPayload)
            }
        } else sendFirestoreCommand(fsType, fsPayload)
    }

    private fun sendFirestoreCommand(type: String, payload: Map<String, Any>) {
        val uid = auth.currentUser?.uid ?: return
        db.collection("users").document(uid).collection("devices").document(targetId).collection("commands")
            .add(mapOf("type" to type, "payload" to payload, "status" to "pending", "createdAt" to FieldValue.serverTimestamp()))
    }

    override fun onDestroy() { lanPollJob?.cancel(); keepAliveJob?.cancel(); cloudListener?.remove(); scope.cancel(); super.onDestroy() }
}
