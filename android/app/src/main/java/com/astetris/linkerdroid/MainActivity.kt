package com.astetris.linkerdroid

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val auth by lazy { FirebaseAuth.getInstance() }
    private val db by lazy { FirebaseFirestore.getInstance() }

    private lateinit var loginCard: LinearLayout
    private lateinit var mainCard: LinearLayout
    private lateinit var txtAccount: TextView
    private lateinit var txtStatus: TextView
    private lateinit var txtLanInfo: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        loginCard = findViewById(R.id.loginCard)
        mainCard = findViewById(R.id.mainCard)
        txtAccount = findViewById(R.id.txtAccount)
        txtStatus = findViewById(R.id.txtStatus)
        txtLanInfo = findViewById(R.id.txtLanInfo)

        val editEmail = findViewById<EditText>(R.id.editEmail)
        val editPassword = findViewById<EditText>(R.id.editPassword)

        findViewById<Button>(R.id.btnLogin).setOnClickListener {
            val email = editEmail.text.toString().trim()
            val pass = editPassword.text.toString()
            if (email.isEmpty() || pass.length < 6) {
                toast("メールと6文字以上のパスワードを入力してください")
                return@setOnClickListener
            }
            auth.signInWithEmailAndPassword(email, pass)
                .addOnSuccessListener { refreshUi(); startLinkerService() }
                .addOnFailureListener { toast("ログイン失敗: ${it.message}") }
        }

        findViewById<Button>(R.id.btnSignup).setOnClickListener {
            val email = editEmail.text.toString().trim()
            val pass = editPassword.text.toString()
            if (email.isEmpty() || pass.length < 6) {
                toast("メールと6文字以上のパスワードを入力してください")
                return@setOnClickListener
            }
            auth.createUserWithEmailAndPassword(email, pass)
                .addOnSuccessListener { toast("登録しました！"); refreshUi(); startLinkerService() }
                .addOnFailureListener { toast("登録失敗: ${it.message}") }
        }

        findViewById<Button>(R.id.btnStartService).setOnClickListener { startLinkerService() }
        findViewById<Button>(R.id.btnStopService).setOnClickListener {
            stopService(Intent(this, LinkerService::class.java))
            txtStatus.text = "常駐サービス：停止中"
            toast("停止しました")
        }

        findViewById<Button>(R.id.btnStopAlarm).setOnClickListener {
            val i = Intent(this, LinkerService::class.java).apply { action = LinkerService.ACTION_STOP_ALARM }
            startService(i)
            toast("アラームとライトを停止しました")
        }

        findViewById<Button>(R.id.btnPushClipboard).setOnClickListener {
            val user = auth.currentUser ?: return@setOnClickListener
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            if (text.isNullOrBlank()) {
                toast("クリップボードが空です")
                return@setOnClickListener
            }
            db.collection("users").document(user.uid).collection("clipboard").add(
                mapOf("text" to text, "source" to Build.MODEL, "createdAt" to FieldValue.serverTimestamp())
            ).addOnSuccessListener { toast("クリップボードをWebへ送信しました！") }
        }

        findViewById<Button>(R.id.btnStoragePerm).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (!Environment.isExternalStorageManager()) {
                    val i = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(i)
                } else {
                    toast("すでに全ファイルアクセスが許可されています！")
                }
            } else {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 200)
            }
        }

        findViewById<Button>(R.id.btnOpenWeb).setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://astetris.github.io/linker-droid/")))
        }

        findViewById<Button>(R.id.btnCheckUpdate).setOnClickListener { checkAppUpdate() }

        findViewById<Button>(R.id.btnLogout).setOnClickListener {
            stopService(Intent(this, LinkerService::class.java))
            auth.signOut()
            refreshUi()
            toast("ログアウトしました")
        }

        requestNotificationPermission()
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            }
        }
    }

    private fun startLinkerService() {
        val intent = Intent(this, LinkerService::class.java)
        ContextCompat.startForegroundService(this, intent)
        txtStatus.postDelayed({ refreshUi() }, 600)
    }

    private fun refreshUi() {
        val user = auth.currentUser
        if (user == null) {
            loginCard.visibility = View.VISIBLE
            mainCard.visibility = View.GONE
            return
        }
        loginCard.visibility = View.GONE
        mainCard.visibility = View.VISIBLE
        txtAccount.text = "ログイン中：${user.email ?: user.uid}"
        val running = LinkerService.isRunning
        txtStatus.text = if (running) "常駐サービス：🟢 稼働中" else "常駐サービス：⚪ 停止中"
        val ip = DeviceInfoHelper.getLocalIpAddress()
        val tok = LinkerService.currentToken
        txtLanInfo.text = if (ip.isNotEmpty() && tok.isNotEmpty()) {
            "LANファイルサーバー：http://$ip:${LinkerService.PORT}/?token=$tok"
        } else {
            "LANファイルサーバー：常駐ON後に表示されます"
        }
    }

    private fun checkAppUpdate() {
        toast("最新バージョンを確認中...")
        CoroutineScope(Dispatchers.Main).launch {
            val rel = UpdateChecker.fetchLatest()
            if (rel == null) {
                toast("リリース情報を取得できませんでした")
                return@launch
            }
            val curVer = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0" } catch (_: Exception) { "1.0.0" }
            if (rel.tag == "v$curVer" || rel.tag == curVer) {
                toast("最新バージョン (v$curVer) です！")
            } else {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("アップデートあり (${rel.tag})")
                    .setMessage("最新のAPKをダウンロードしてインストールしますか？")
                    .setPositiveButton("更新する") { _, _ ->
                        toast("ダウンロード中...")
                        CoroutineScope(Dispatchers.Main).launch {
                            val ok = UpdateChecker.downloadAndInstall(this@MainActivity, rel.apkUrl)
                            if (!ok) toast("ダウンロードに失敗しました")
                        }
                    }
                    .setNegativeButton("あとで", null)
                    .show()
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
