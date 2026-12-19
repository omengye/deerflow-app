package com.deerflow.app.data.asr

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal fun interface AudioCapture {
    suspend fun record(stop: Deferred<*>, onFrame: (ByteArray) -> Unit)
}

internal class Microphone : AudioCapture {
    // Called on Dispatchers.IO after the UI has checked the runtime permission.
    @SuppressLint("MissingPermission")
    override suspend fun record(stop: Deferred<*>, onFrame: (ByteArray) -> Unit) {
        val channels = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, channels, encoding)
        if (minimum <= 0) throw VoiceException("此设备不支持 16 kHz 单声道录音")
        val size = maxOf(minimum * 2, FRAME_BYTES * 4)
        val recorder = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, channels, encoding, size)
        } catch (_: SecurityException) {
            throw VoiceException("未获得麦克风权限")
        }
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw VoiceException("无法初始化麦克风")
            currentCoroutineContext().ensureActive()
            if (stop.isCompleted) return
            recorder.startRecording()
            val buffer = ByteArray(FRAME_BYTES)
            var used = 0
            var lastRead = SystemClock.elapsedRealtime()
            // Drain only already buffered tail samples after stop. Never block cancellation in read().
            var tailBudget = size
            while (true) {
                currentCoroutineContext().ensureActive()
                val draining = stop.isCompleted
                if (draining && tailBudget <= 0) break
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw VoiceException("麦克风采集中断")
                val bytes = recorder.read(buffer, used, buffer.size - used, AudioRecord.READ_NON_BLOCKING)
                if (bytes < 0) throw VoiceException("麦克风不可用或采集中断")
                if (bytes == 0) {
                    if (draining) break
                    if (SystemClock.elapsedRealtime() - lastRead > 2_000) throw VoiceException("未收到麦克风数据")
                    delay(12)
                    continue
                }
                if (draining) tailBudget -= bytes
                lastRead = SystemClock.elapsedRealtime()
                used += bytes
                if (used == buffer.size) {
                    if (recorder.activeRecordingConfiguration?.isClientSilenced == true) {
                        throw VoiceException("麦克风已静音或被其他应用占用")
                    }
                    onFrame(buffer.copyOf())
                    used = 0
                }
            }
            if (used > 0) onFrame(buffer.copyOf(used))
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            throw VoiceException("无法录音，请确认麦克风未被占用")
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
    }
}

internal fun audioLevel(pcm: ByteArray): Float {
    var sum = 0.0
    for (i in 0 until pcm.lastIndex step 2) {
        val sample = ((pcm[i].toInt() and 255) or (pcm[i + 1].toInt() shl 8)) / 32768.0
        sum += sample * sample
    }
    val rms = sqrt(sum / maxOf(1, pcm.size / 2))
    return (sqrt(rms) * 2).toFloat().coerceIn(0f, 1f)
}
