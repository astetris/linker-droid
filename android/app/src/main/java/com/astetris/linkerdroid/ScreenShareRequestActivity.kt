package com.astetris.linkerdroid

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.firebase.auth.FirebaseAuth

class ScreenShareRequestActivity : Activity() {

    companion object {
        private const val REQ_SCREEN_SHARE = 4101
        private const val STATE_LAUNCHED = "launched"
    }

    private var launched = false

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launched = savedInstanceState?.getBoolean(STATE_LAUNCHED, false) ?: false

        if (FirebaseAuth.getInstance().currentUser == null) {
            Toast.makeText(this, "先にリンカードロイドにログインしてください", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (WebRtcScreenHost.isCapturing) {
            finish()
            return
        }
        if (!launched) {
            launched = true
            try {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ_SCREEN_SHARE)
            } catch (_: Throwable) {
                Toast.makeText(this, "画面共有ダイアログを開けませんでした", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_LAUNCHED, launched)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SCREEN_SHARE) {
            if (resultCode == RESULT_OK && data != null) {
                val i = Intent(this, LinkerService::class.java).apply {
                    action = LinkerService.ACTION_START_SCREEN
                    putExtra(LinkerService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(LinkerService.EXTRA_RESULT_DATA, data)
                }
                ContextCompat.startForegroundService(this, i)
                Toast.makeText(this, "🖥️ 画面共有を開始しました", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "画面共有がキャンセルされました", Toast.LENGTH_SHORT).show()
            }
            finish()
        }
    }
}
