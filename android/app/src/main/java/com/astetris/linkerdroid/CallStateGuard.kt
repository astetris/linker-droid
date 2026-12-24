package com.astetris.linkerdroid

import android.content.Context
import android.media.AudioManager
import android.os.Build

object CallStateGuard {
    @Volatile private var lastOwnVoiceEndedAt: Long = 0L

    fun markOwnVoiceEnded() {
        lastOwnVoiceEndedAt = System.currentTimeMillis()
    }

    fun isExternalCallActive(context: Context, isOwnVoiceCallActive: Boolean): Boolean {
        return try {
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val mode = am.mode
            when {
                mode == AudioManager.MODE_IN_CALL -> true
                mode == AudioManager.MODE_RINGTONE -> true
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mode == AudioManager.MODE_CALL_SCREENING -> true
                !isOwnVoiceCallActive &&
                    mode == AudioManager.MODE_IN_COMMUNICATION &&
                    (System.currentTimeMillis() - lastOwnVoiceEndedAt > 6000L) -> true
                else -> false
            }
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("DEPRECATION")
    fun applySpeakerIfVoiceCall(context: Context, voiceActive: Boolean, externalCallActive: Boolean) {
        if (externalCallActive) return
        try {
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (voiceActive) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                val usingHeadset = am.isWiredHeadsetOn || am.isBluetoothA2dpOn || am.isBluetoothScoOn
                if (!usingHeadset) am.isSpeakerphoneOn = true
            } else {
                markOwnVoiceEnded()
                if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                    am.mode = AudioManager.MODE_NORMAL
                }
                am.isSpeakerphoneOn = false
            }
        } catch (_: Throwable) {}
    }
}
