package com.astetris.linkerdroid

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.os.Build
import androidx.core.content.ContextCompat
import org.webrtc.DataChannel
import java.nio.ByteBuffer

object BgmAudioConstants {
    const val SAMPLE_RATE = 32000
    const val CHUNK_BYTES = 1280
}

class SystemAudioSender {
    @Volatile private var running = false
    private var worker: Thread? = null
    private var recorder: AudioRecord? = null

    @SuppressLint("MissingPermission")
    fun start(
        context: Context,
        projection: MediaProjection,
        channelsProvider: () -> List<DataChannel>,
        shouldSend: () -> Boolean
    ) {
        stop()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return

        try {
            val capConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(BgmAudioConstants.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                BgmAudioConstants.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(BgmAudioConstants.CHUNK_BYTES * 2)

            val rec = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(capConfig)
                .build()

            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return
            }

            recorder = rec
            running = true
            rec.startRecording()

            worker = Thread({
                val buf = ByteArray(BgmAudioConstants.CHUNK_BYTES)
                while (running) {
                    try {
                        val read = rec.read(buf, 0, buf.size)
                        if (read <= 0 || !shouldSend()) continue
                        val channels = channelsProvider()
                        if (channels.isEmpty()) continue

                        var hasSound = false
                        var i = 0
                        while (i < read - 1) {
                            if (buf[i].toInt() != 0 || buf[i + 1].toInt() != 0) {
                                hasSound = true
                                break
                            }
                            i += 8
                        }
                        if (!hasSound) continue

                        val payload = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                        for (dc in channels) {
                            try {
                                if (dc.state() == DataChannel.State.OPEN && dc.bufferedAmount() <= 32768L) {
                                    dc.send(DataChannel.Buffer(ByteBuffer.wrap(payload), true))
                                }
                            } catch (_: Throwable) {}
                        }
                    } catch (_: Throwable) {}
                }
            }, "LinkerBgmCap").apply { start() }
        } catch (_: Throwable) {
            stop()
        }
    }

    fun stop() {
        running = false
        try { recorder?.stop() } catch (_: Throwable) {}
        try { recorder?.release() } catch (_: Throwable) {}
        recorder = null
        try { worker?.join(300) } catch (_: Throwable) {}
        worker = null
    }
}

class BgmAudioPlayer {
    private var track: AudioTrack? = null
    @Volatile var muted: Boolean = false

    @Synchronized
    fun start() {
        if (track != null) return
        try {
            val minBuf = AudioTrack.getMinBufferSize(
                BgmAudioConstants.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(BgmAudioConstants.CHUNK_BYTES * 3)

            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(BgmAudioConstants.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()

            t.play()
            track = t
        } catch (_: Throwable) {
            stop()
        }
    }

    fun feed(pcmBytes: ByteArray) {
        if (muted || pcmBytes.isEmpty()) return
        val t = track ?: return
        try {
            t.write(pcmBytes, 0, pcmBytes.size, AudioTrack.WRITE_NON_BLOCKING)
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun stop() {
        try { track?.stop() } catch (_: Throwable) {}
        try { track?.release() } catch (_: Throwable) {}
        track = null
    }
}
