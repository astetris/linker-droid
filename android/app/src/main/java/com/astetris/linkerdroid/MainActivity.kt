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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        private const val WEB_CLIENT_ID = "447858658087-3274q74748at83l6bbqja6sf0ihvt2m1.apps.googleusercontent.com"
    }

    private val auth by lazy { FirebaseAuth.getInstance() }
    private val db by lazy { FirebaseFirestore.getInstance() }
    private lateinit var googleSignInClient: GoogleSignInClient

    private lateinit var loginCard: LinearLayout
    private lateinit var mainCard: LinearLayout
    private lateinit var txtAccount: TextView
    private lateinit var txtStatus: TextView
    private lateinit var txtLanInfo: TextView

    private val googleLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        try {
            val account = task.getResult(ApiException::class.java)
            val idToken = account.idToken
            if (idToken.isNullOrEmpty()) {
                toast("Googleトークン取得失敗（FirebaseのSHA-1登録を確認してください）")
                return@registerForActivityResult
            }
            val cred = GoogleAuthProvider.getCredential(idToken, null)
            auth.signInWithCredential(cred)
                .addOnSuccessListener { toast("Googleログイン成功！"); refreshUi(); startLinkerService() }
                .addOnFailureListener { toast("Firebase認証失敗: ${it.message}") }
        } catch (e: ApiException) {
            toast("Googleログイン失敗 (code=${e.statusCode})：FirebaseにSHA-1を登録したか確認してください")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken(WEB_CLIENT_ID)
            .requestEmail()
            .build()
        googleSignInClient = GoogleSignIn.getClient(this, gso)

        loginCard = findViewById(R.id.loginCard)
        mainCard = findViewById(R.id.mainCard)
        txtAccount = findViewById(R.id.txtAccount)
        txtStatus = findViewById(R.id.txtStatus)
        txtLanInfo = findViewById(R.id.txtLanInfo)

        val editEmail = findViewById<EditText>(R.id.editEmail)
        val editPassword = findViewById<EditText>(R.id.editPassword)

        findViewById<Button>(R.id.btnGoogleLogin).setOnClickListener {
            googleSignInClient.signOut().addOnCompleteListener {
                googleLauncher.launch(googleSignInClient.signInIntent)
            }
        }

        findViewById<Button>(R.id.btnLogin).setOnClickListener {
            val e = editEmail.text.toString().trim(); val p = editPassword.text.toString()
            if (e.isEmpty() || p.length < 6) { toast("メールと6文字以上のパスワードを入力してください"); return@setOnClickListener }
            auth.signInWithEmailAndPassword(e, p)
                .addOnSuccessListener { refreshUi(); startLinkerService() }
                .addOnFailureListener { toast("ログイン失敗: ${it.message}") }
        }

        findViewById<Button>(R.id.btnSignup).setOnClickListener {
            val e = editEmail.text.toString().trim(); val p = editPassword.text.toString()
            if (e.isEmpty() || p.length < 6) { toast("メールと6文字以上のパスワードを入力してください"); return@setOnClickListener }
            auth.createUserWithEmailAndPassword(e, p)
                .addOnSuccessListener { toast("登録しました！"); refreshUi(); startLinkerService() }
                .addOnFailureListener { toast("登録失敗: ${it.message}") }
        }

        findViewById<Button>(R.id.btnStartService).setOnClickListener { startLinkerService() }
        findViewById<Button>(R.id.btnStopService).setOnClickListener {
            stopService(Intent(this, LinkerService::class.java))
            txtStatus.text = "常駐サービス：停止中"
        }
        findViewById<Button>(R.id.btnStopAlarm).setOnClickListener {
            startService(Intent(this, LinkerService::class.java).apply { action = LinkerService.ACTION_STOP_ALARM })
            toast("停止しました")
        }

        findViewById<Button>(R.id.btnPushClipboard).setOnClickListener {
            val user = auth.currentUser ?: return@setOnClickListener
            val text = (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            if (text.isNullOrBlank()) { toast("クリップボードが空です"); return@setOnClickListener }
            db.collection("users").document(user.uid).collection("clipboard").add(
                mapOf("text" to text, "source" to Build.MODEL, "createdAt" to FieldValue.serverTimestamp())
            ).addOnSuccessListener { toast("送信しました！") }
        }

        findViewById<Button>(R.id.btnCamMicPerm).setOnClickListener {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 300)
        }

        findViewById<Button>(R.id.btnNotifAccess).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("通知アクセス権限の許可")
                .setMessage("次の画面で「リンカードロイド通知連携」をONにしてください。\n\n※スイッチがグレーで押せない場合は、スマホの設定 → アプリ → リンカードロイド → 右上メニュー「⋮」→「制限付き設定を許可」を先にONにしてください。")
                .setPositiveButton("設定を開く") { _, _ -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                .setNegativeButton("キャンセル", null)
                .show()
        }

        findViewById<Button>(R.id.btnStoragePerm).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (!Environment.isExternalStorageManager()) {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply { data = Uri.parse("package:$packageName") })
                } else toast("すでに許可されています！")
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
            googleSignInClient.signOut()
            refreshUi()
            toast("ログアウトしました")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
        refreshUi()
    }

    override fun onResume() { super.onResume(); refreshUi() }

    private fun startLinkerService() {
        ContextCompat.startForegroundService(this, Intent(this, LinkerService::class.java))
        txtStatus.postDelayed({ refreshUi() }, 600)
    }

    private fun refreshUi() {
        val user = auth.currentUser
        loginCard.visibility = if (user == null) View.VISIBLE else View.GONE
        mainCard.visibility = if (user == null) View.GONE else View.VISIBLE
        user ?: return
        txtAccount.text = "ログイン中：${user.email ?: user.uid}"
        txtStatus.text = if (LinkerService.isRunning) "常駐サービス：🟢 稼働中" else "常駐サービス：⚪ 停止中"
        val ip = DeviceInfoHelper.getLocalIpAddress(); val tok = LinkerService.currentToken
        txtLanInfo.text = if (ip.isNotEmpty() && tok.isNotEmpty()) "LAN: http://$ip:${LinkerService.PORT}/?token=$tok" else "LAN: 常駐ON後に表示されます"
    }

    private fun checkAppUpdate() {
        toast("確認中...")
        CoroutineScope(Dispatchers.Main).launch {
            val rel = UpdateChecker.fetchLatest() ?: return@launch toast("取得失敗")
            val cur = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "1.1.0" } catch (_: Exception) { "1.1.0" }
            if (rel.tag == "v$cur" || rel.tag == cur) toast("最新バージョン (v$cur) です！")
            else AlertDialog.Builder(this@MainActivity)
                .setTitle("アップデートあり (${rel.tag})")
                .setMessage("最新APKをダウンロードしますか？")
                .setPositiveButton("更新") { _, _ -> CoroutineScope(Dispatchers.Main).launch { UpdateChecker.downloadAndInstall(this@MainActivity, rel.apkUrl) } }
                .setNegativeButton("あとで", null).show()
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
