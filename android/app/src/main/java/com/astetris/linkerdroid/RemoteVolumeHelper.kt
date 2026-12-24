package com.astetris.linkerdroid

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast

object RemoteVolumeHelper {
    @Volatile var lastError: String = ""
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun resolveStream(name: String?): Int = when (name) {
        "ring" -> AudioManager.STREAM_RING
        "alarm" -> AudioManager.STREAM_ALARM
        "call" -> AudioManager.STREAM_VOICE_CALL
        else -> AudioManager.STREAM_MUSIC
    }

    fun setVolume(context: Context, streamName: String?, level: Int, onDone: () -> Unit = {}) {
        val ctx = context.applicationContext
        mainHandler.post {
            try {
                val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val stream = resolveStream(streamName)
                val minV = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) audio.getStreamMinVolume(stream) else 0
                val maxV = audio.getStreamMaxVolume(stream).coerceAtLeast(1)
                val target = level.coerceIn(minV, maxV)

                if (stream == AudioManager.STREAM_RING) {
                    if (target == 0 && !nm.isNotificationPolicyAccessGranted) {
                        lastError = "着信音を0(マナー)にするには相手スマホで「音量/マナー制御権限」を許可してください"
                        Toast.makeText(ctx, lastError, Toast.LENGTH_LONG).show()
                        onDone()
                        return@post
                    }
                    if (target > 0 && audio.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                        if (nm.isNotificationPolicyAccessGranted) {
                            audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
                        } else {
                            lastError = "マナーモード解除には相手スマホで「音量/マナー制御権限」を許可してください"
                            Toast.makeText(ctx, lastError, Toast.LENGTH_LONG).show()
                            onDone()
                            return@post
                        }
                    }
                }

                audio.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
                // 反映されない場合のフォールバック（adjustStreamVolume）
                val after = audio.getStreamVolume(stream)
                if (after != target) {
                    val dir = if (target > after) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                    audio.adjustStreamVolume(stream, dir, AudioManager.FLAG_SHOW_UI)
                }
                lastError = ""
            } catch (_: SecurityException) {
                lastError = "権限不足：相手スマホで「🔕 音量・マナー制御権限を許可」をONにしてください"
                Toast.makeText(ctx, lastError, Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                lastError = "音量変更エラー: ${t.message ?: t.javaClass.simpleName}"
                Toast.makeText(ctx, lastError, Toast.LENGTH_SHORT).show()
            }
            onDone()
        }
    }

    fun adjustVolume(context: Context, streamName: String?, dir: String?, onDone: () -> Unit = {}) {
        val ctx = context.applicationContext
        mainHandler.post {
            try {
                val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val stream = resolveStream(streamName)
                val cur = audio.getStreamVolume(stream)
                val minV = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) audio.getStreamMinVolume(stream) else 0
                val maxV = audio.getStreamMaxVolume(stream).coerceAtLeast(1)
                val next = when (dir) {
                    "up" -> (cur + 1).coerceAtMost(maxV)
                    "down" -> (cur - 1).coerceAtLeast(minV)
                    "mute" -> minV
                    else -> cur
                }
                setVolume(ctx, streamName, next, onDone)
            } catch (t: Throwable) {
                lastError = "音量調整エラー: ${t.message ?: t.javaClass.simpleName}"
                Toast.makeText(ctx, lastError, Toast.LENGTH_SHORT).show()
                onDone()
            }
        }
    }
}
