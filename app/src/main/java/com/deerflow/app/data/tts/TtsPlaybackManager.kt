package com.deerflow.app.data.tts

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import androidx.core.content.ContextCompat
import com.deerflow.app.data.NetworkStatus
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

enum class TtsPhase { IDLE, LOADING, PLAYING, PAUSED, ERROR }

data class TtsPlaybackState(
    val phase: TtsPhase = TtsPhase.IDLE,
    val threadId: String? = null,
    val blockKey: String? = null,
    val currentSentenceIndex: Int = 0,
    val totalQueuedSentences: Int = 0,
    val currentSnippet: String = "",
    val isFollowingStream: Boolean = false,
    val errorMessage: String? = null,
    val provider: TtsProvider? = null,
) {
    val isActive get() = phase != TtsPhase.IDLE
    val waitingForText get() = isFollowingStream && phase == TtsPhase.LOADING && currentSentenceIndex == totalQueuedSentences
}

/**
 * One owner on the main looper. MediaPlayer.prepareAsync and TtsClient do the expensive work
 * off the main thread. The service owns chat playback, the settings page owns its short preview.
 */
class TtsPlaybackManager(
    context: Context,
    private val scope: CoroutineScope,
    private val client: TtsClient,
    private val network: StateFlow<NetworkStatus>? = null,
) {
    private val app = context.applicationContext
    private val audioManager = app.getSystemService(AudioManager::class.java)
    private val mutableState = MutableStateFlow(TtsPlaybackState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null
    private var input: Channel<TtsSegment>? = null
    private val players = mutableSetOf<MediaPlayer>()
    private var activePlayer: MediaPlayer? = null
    private val paused = MutableStateFlow(false)
    private var noisyRegistered = false
    private var focus: AudioFocusRequest? = null
    private var resumeOnGain = false
    private val speech = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
        }
    }

    internal fun start(
        initial: TtsPlaybackState,
        settings: TtsSettings,
        segments: List<TtsSegment>,
        following: Boolean,
        preview: Boolean = false,
    ) {
        stop()
        val channel = Channel<TtsSegment>(Channel.UNLIMITED)
        input = channel
        mutableState.value = initial
        enqueue(segments, following)
        val pipeline = scope.launch(start = CoroutineStart.LAZY) {
            var failure: String? = null
            try {
                ContextCompat.registerReceiver(app, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    ContextCompat.RECEIVER_NOT_EXPORTED)
                noisyRegistered = true
                playQueue(channel, settings, preview)
                if (state.value.currentSentenceIndex == 0) failure = "当前回复没有可朗读的正文内容"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = (e as? TtsException)?.message ?: "语音朗读失败"
            } finally {
                if (input === channel) {
                    releaseResources()
                    mutableState.value = if (failure == null) TtsPlaybackState()
                        else initial.copy(phase = TtsPhase.ERROR, errorMessage = failure, isFollowingStream = false)
                }
            }
        }
        job = pipeline
        pipeline.start()
    }

    internal fun enqueue(segments: List<TtsSegment>, following: Boolean) {
        val channel = input ?: return
        mutableState.update { it.copy(
            totalQueuedSentences = it.totalQueuedSentences + segments.size,
            isFollowingStream = following,
        ) }
        segments.forEach { channel.trySend(it) }
        if (!following) channel.close()
    }

    suspend fun playTestSample(settings: TtsSettings): Result<Unit> {
        val normalized = settings.normalized()
        normalized.connectionValidationError?.let { return Result.failure(TtsException(it)) }
        val sample = TtsSegment("preview", "你好，语音朗读配置正常。")
        start(TtsPlaybackState(phase = TtsPhase.LOADING), normalized, listOf(sample), following = false, preview = true)
        val preview = job
        try {
            preview?.join()
        } catch (cancelled: CancellationException) {
            if (job === preview) stop()
            throw cancelled
        }
        val error = state.value.errorMessage
        return if (error == null) Result.success(Unit) else Result.failure(TtsException(error))
    }

    private class Prepared(val segment: TtsSegment, val index: Int, val player: MediaPlayer)

    private suspend fun playQueue(
        text: Channel<TtsSegment>,
        settings: TtsSettings,
        preview: Boolean,
    ) = coroutineScope {
        // At most two requests in flight. One preloaded player, one buffered file and one producer.
        val permits = Semaphore(2)
        val files = Channel<Deferred<Result<Pair<TtsSegment, File>>>>(1)
        launch {
            for (segment in text) {
                paused.first { !it }
                val pending = async {
                    permits.withPermit {
                        paused.first { !it }
                        runCatching {
                            val file = if (preview || network == null) {
                                client.synthesizeToFile(settings, segment.text, useCache = !preview)
                            } else synthesizeWithRecovery(network) {
                                client.synthesizeToFile(settings, segment.text)
                            }
                            segment to file
                        }
                    }
                }
                files.send(pending)
            }
            files.close()
        }

        suspend fun prepare(index: Int): Prepared? {
            val next = files.receiveCatching().getOrNull() ?: return null
            val (segment, file) = next.await().getOrThrow()
            val player = MediaPlayer()
            players.add(player)
            val ready = CompletableDeferred<Unit>()
            player.setAudioAttributes(speech)
            player.setOnPreparedListener { ready.complete(Unit) }
            player.setOnErrorListener { _, _, _ ->
                ready.completeExceptionally(TtsException("无法解码音频文件"))
                true
            }
            player.setDataSource(file.absolutePath)
            player.prepareAsync()
            withTimeoutOrNull(15_000L) { ready.await() } ?: throw TtsException("准备音频超时")
            return Prepared(segment, index, player)
        }

        var next = prepare(1)
        while (next != null) {
            val sentence = next
            val player = sentence.player
            paused.first { !it }
            requestFocus(preview)
            val completed = CompletableDeferred<Unit>()
            player.setOnCompletionListener { completed.complete(Unit) }
            player.setOnErrorListener { _, _, _ ->
                completed.completeExceptionally(TtsException("音频播放失败"))
                true
            }
            activePlayer = player
            player.start()
            mutableState.update { it.copy(
                phase = TtsPhase.PLAYING, blockKey = sentence.segment.blockKey,
                currentSentenceIndex = sentence.index, currentSnippet = sentence.segment.text,
            ) }
            // Delay a synthesis/decode failure until the current sentence has actually ended.
            val preload = async { runCatching { prepare(sentence.index + 1) } }
            completed.await()
            activePlayer = null
            releasePlayer(player)
            if (!preload.isCompleted && !paused.value) {
                mutableState.update { it.copy(phase = TtsPhase.LOADING) }
                if (state.value.waitingForText) abandonFocus()
            }
            next = preload.await().getOrThrow()
        }
    }

    fun pause() = pause(transient = false)

    private fun pause(transient: Boolean) {
        if (job == null) return
        if (!paused.value) {
            resumeOnGain = transient
            paused.value = true
            runCatching { activePlayer?.pause() }
            mutableState.update { it.copy(phase = TtsPhase.PAUSED) }
        }
        if (!transient) abandonFocus()
    }

    fun resume() {
        if (job == null || !paused.value || resumeOnGain) return
        resumeOnGain = false
        val player = activePlayer
        try {
            if (player != null) {
                requestFocus()
                player.start()
            }
            mutableState.update { it.copy(phase = if (player == null) TtsPhase.LOADING else TtsPhase.PLAYING) }
            paused.value = false
        } catch (_: Exception) {
            val error = state.value.copy(phase = TtsPhase.ERROR, errorMessage = "无法恢复音频播放", isFollowingStream = false)
            stop()
            mutableState.value = error
        }
    }

    private fun requestFocus(preview: Boolean = false) {
        if (focus != null) return
        lateinit var request: AudioFocusRequest
        val gain = if (preview) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT else AudioManager.AUDIOFOCUS_GAIN
        request = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(speech)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { change ->
                if (focus === request) when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> pause()
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> pause(transient = true)
                    AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnGain) {
                        resumeOnGain = false
                        resume()
                    }
                }
            }.build()
        if (audioManager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            throw TtsException("无法获取音频播放焦点")
        }
        focus = request
    }

    private fun abandonFocus() {
        resumeOnGain = false
        val previous = focus ?: return
        focus = null
        audioManager.abandonAudioFocusRequest(previous)
    }

    private fun releasePlayer(player: MediaPlayer) {
        if (!players.remove(player)) return
        player.setOnCompletionListener(null)
        player.setOnErrorListener(null)
        player.setOnPreparedListener(null)
        player.release()
    }

    private fun releaseResources() {
        val channel = input
        input = null
        channel?.cancel()
        job = null
        activePlayer = null
        players.toList().forEach(::releasePlayer)
        paused.value = false
        if (noisyRegistered) {
            app.unregisterReceiver(noisyReceiver)
            noisyRegistered = false
        }
        abandonFocus()
    }

    fun stop() {
        val old = job
        // Invalidate before cancelling. A late coroutine must never tear down a newer session.
        releaseResources()
        old?.cancel()
        mutableState.value = TtsPlaybackState()
    }

    fun release() = stop()

    companion object {
        fun defaultCacheDir(context: Context): File = File(context.cacheDir, "tts")
    }
}
