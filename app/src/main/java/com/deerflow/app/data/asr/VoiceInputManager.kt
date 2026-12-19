package com.deerflow.app.data.asr

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class VoicePhase { IDLE, CONNECTING, RECORDING, FINALIZING, POLISHING }

data class VoiceResult(
    val raw: String,
    val text: String,
    val finishMs: Long,
    val polishMs: Long = 0,
    val notice: String? = null,
    val inserted: Boolean = false,
    val incomplete: Boolean = false,
) {
    override fun toString() = "VoiceResult(finishMs=$finishMs, polishMs=$polishMs, inserted=$inserted)"
}

data class VoiceInputState(
    val id: Long = 0,
    val phase: VoicePhase = VoicePhase.IDLE,
    internal val transcript: String = "",
    internal val showPreview: Boolean = true,
    internal val finishMs: Long = 0,
    val levels: List<Float> = emptyList(),
    val elapsedMs: Long = 0,
    val result: VoiceResult? = null,
) {
    val active get() = phase != VoicePhase.IDLE
    val preview get() = if (showPreview) transcript else ""
    val recording get() = phase == VoicePhase.CONNECTING || phase == VoicePhase.RECORDING
    override fun toString() = "VoiceInputState(id=$id, phase=$phase)"
}

/** Main-thread controls, with a bounded capture queue and a separate transport per session. */
internal class VoiceInputManager(
    private val scope: CoroutineScope,
    private val microphone: AudioCapture = Microphone(),
    private val recognizer: SpeechRecognizer = AsrClient(),
    private val polisher: TextPolisher = VoiceTextPolisher(),
) {
    private val mutable = MutableStateFlow(VoiceInputState())
    val state = mutable.asStateFlow()
    private var job: Job? = null
    private var stop = CompletableDeferred<Long>()
    private var nextId = 0L

    fun start(settings: AsrSettings, insert: (VoiceResult) -> Boolean = { false }) {
        if (state.value.active || !settings.isReady) return
        val id = ++nextId
        val previous = job
        val signal = CompletableDeferred<Long>()
        stop = signal
        mutable.value = VoiceInputState(id, VoicePhase.CONNECTING, showPreview = settings.showPreview)
        job = scope.launch {
            previous?.join() // cancelled recorder still owns the microphone until release()
            val result = try {
                val raw = captureAndRecognize(id, settings, signal)
                currentCoroutineContext().ensureActive()
                val latency = (System.nanoTime() - signal.await()) / 1_000_000
                val polishStart = System.nanoTime()
                val process = settings.llmEnabled && raw.length >= 4
                if (process) change(id) { it.copy(phase = VoicePhase.POLISHING, transcript = raw, finishMs = latency) }
                val processed = try {
                    withContext(Dispatchers.Default) {
                        val corrected = VoiceVocabulary(settings.vocabulary).correct(raw)
                        if (process) withTimeoutOrNull(60_000) { polisher.polish(settings, corrected) }
                        else corrected
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                val fallback = processed.isNullOrBlank()
                VoiceResult(
                    raw = raw, text = if (fallback) raw else processed, finishMs = latency,
                    polishMs = if (process) (System.nanoTime() - polishStart) / 1_000_000 else 0,
                    notice = if (fallback) "整理未完成，已保留识别原文" else null,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val lastText = state.value.transcript
                val detail = (error as? VoiceException)?.message ?: "语音输入失败，请检查麦克风与网络"
                val warning = if (lastText.isBlank()) detail else "$detail，以下文字可能不完整"
                VoiceResult(lastText, lastText, 0, notice = warning, incomplete = true)
            }
            currentCoroutineContext().ensureActive()
            if (mutable.value.id != id) return@launch
            // Unconfirmed fragments must be reviewed, never inserted automatically.
            val inserted = !result.incomplete && result.text.isNotBlank() && insert(result)
            mutable.value = VoiceInputState(id = id, result = result.copy(inserted = inserted))
        }
    }

    private suspend fun captureAndRecognize(
        id: Long,
        settings: AsrSettings,
        signal: CompletableDeferred<Long>,
    ): String = withContext(Dispatchers.IO) {
        val frames = Channel<ByteArray>(100)
        val producer = launch {
            var bytes = 0L
            microphone.record(signal) { frame ->
                if (frames.trySend(frame).isFailure) throw VoiceException("发送积压，已停止录音")
                bytes += frame.size
                change(id) { it.copy(levels = it.levels.takeLast(27) + audioLevel(frame), elapsedMs = bytes * 1000 / (SAMPLE_RATE * 2)) }
            }
            if (!signal.isCompleted) throw VoiceException("麦克风采集中断")
            frames.close()
        }
        try {
            recognizer.recognize(
                settings, frames,
                onReady = {
                    change(id) { if (it.recording) it.copy(phase = VoicePhase.RECORDING) else it }
                },
                onPreview = { text -> change(id) { it.copy(transcript = text) } },
            ).also { if (!signal.isCompleted) throw VoiceException("识别提前结束") }
        } finally {
            producer.cancel()
        }
    }

    private inline fun change(id: Long, transform: (VoiceInputState) -> VoiceInputState) {
        mutable.update { if (it.id == id && it.active) transform(it) else it }
    }

    fun finish() {
        if (!state.value.recording) return
        mutable.update { it.copy(phase = VoicePhase.FINALIZING) }
        stop.complete(System.nanoTime())
    }

    fun cancel() {
        mutable.value = VoiceInputState()
        job?.cancel()
    }

    fun interrupt() {
        val current = state.value
        if (!current.active) return
        cancel()
        val polishing = current.phase == VoicePhase.POLISHING
        val result = VoiceResult(
            current.transcript, current.transcript, current.finishMs,
            notice = when {
                polishing -> "整理已停止，已保留识别原文"
                current.transcript.isBlank() -> "录音已中断，请重新录音"
                else -> "录音已中断，请核对已识别的内容"
            },
            incomplete = !polishing,
        )
        mutable.value = VoiceInputState(id = current.id, result = result)
    }

    fun markInserted() {
        mutable.update { it.copy(result = it.result?.copy(inserted = true)) }
    }
}
