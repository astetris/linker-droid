package com.astetris.linkerdroid

import android.content.Context
import android.media.AudioManager
import android.os.Build

object CallStateGuard {
    fun isExternalCallActive(context: Context, isOwnVoiceCallActive: Boolean): Boolean {
        return try {
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val mode = am.mode
            when {
                mode == AudioManager.MODE_IN_CALL -> true
                mode == AudioManager.MODE_RINGTONE -> true
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mode == AudioManager.MODE_CALL_SCREENING -> true
                // リンカードロイド自身が音声通話していないのに通信モードなら、LINE/Discord等の通話中
                !isOwnVoiceCallActive && mode == AudioManager.MODE_IN_COMMUNICATION -> true
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    fun applySpeakerIfVoiceCall(context: Context, voiceActive: Boolean, externalCallActive: Boolean) {
        if (externalCallActive) return
        try {
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (voiceActive) {
                val usingHeadset = am.isWiredHeadsetOn || am.isBluetoothA2dpOn || am.isBluetoothScoOn
                if (!usingHeadset) am.isSpeakerphoneOn = true
            } else {
                if (am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                    am.mode = AudioManager.MODE_NORMAL
                }
                am.isSpeakerphoneOn = false
            }
        } catch (_: Exception) {}
    }
}
