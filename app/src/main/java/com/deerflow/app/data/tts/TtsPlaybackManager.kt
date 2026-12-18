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
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

enum class TtsPhase {
    IDLE,
    LOADING,
    PLAYING,
    PAUSED,
    ERROR,
}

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
    val isActive: Boolean get() = phase != TtsPhase.IDLE
}

/**
 * Foreground TTS coordinator backed by [TtsClient] and native Android [MediaPlayer].
 * Pre-synthesizes at most 1-2 sentences ahead (serial concurrency = 1) and pre-prepares
 * the next [MediaPlayer] while the current sentence plays to minimize gaps without
 * relying on OEM `setNextMediaPlayer` quirks.
 */
class TtsPlaybackManager(
    context: Context,
    private val scope: CoroutineScope,
    private val client: TtsClient,
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val mutableState = MutableStateFlow(TtsPlaybackState())
    val state: StateFlow<TtsPlaybackState> = mutableState.asStateFlow()

    private val sessionCounter = AtomicLong(0L)
    private val playerLock = Any()
    private var activeJob: Job? = null
    private var activeSessionId: Long = 0L
    private var activePlayer: MediaPlayer? = null
    private var preloadedPlayer: MediaPlayer? = null
    private val pausedFlow = MutableStateFlow(false)

    private var activeThreadId: String? = null
    private var activeBlockKey: String? = null
    private var activeFollowingStream: Boolean = false
    private var activeChunker: IncrementalTtsChunker? = null
    private var activeTextChannel: Channel<String>? = null
    private var queuedSentenceCount: Int = 0

    private val noisyReceiverRegistered = AtomicBoolean(false)
    private var activeFocusRequest: AudioFocusRequest? = null

    private val speechAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                pause()
            }
        }
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> pause()
        }
    }

    private data class PreparedSentence(
        val index: Int,
        val text: String,
        val file: File,
    )

    fun readBlock(
        threadId: String,
        blockKey: String,
        markdown: String,
        isStreaming: Boolean,
        settings: TtsSettings,
        isAuto: Boolean = false,
    ) {
        val normalized = settings.normalized()
        if (normalized.connectionValidationError != null) {
            if (!isAuto) {
                stop()
                mutableState.value = TtsPlaybackState(
                    phase = TtsPhase.ERROR,
                    threadId = threadId,
                    blockKey = blockKey,
                    errorMessage = normalized.connectionValidationError,
                    provider = normalized.provider,
                )
            }
            return
        }

        stopInternal(resetToIdle = false)

        val sessionId = sessionCounter.incrementAndGet()
        val chunker = IncrementalTtsChunker()
        val textChannel = Channel<String>(Channel.UNLIMITED)

        val initialSegments = chunker.append(markdown).toMutableList()
        if (!isStreaming) {
            initialSegments += chunker.finish()
        }

        if (!isStreaming && initialSegments.isEmpty()) {
            if (isAuto) {
                mutableState.value = TtsPlaybackState()
            } else {
                mutableState.value = TtsPlaybackState(
                    phase = TtsPhase.ERROR,
                    threadId = threadId,
                    blockKey = blockKey,
                    errorMessage = "当前回复没有可朗读的正文内容",
                    provider = normalized.provider,
                )
            }
            return
        }

        initialSegments.forEach { textChannel.trySend(it) }
        if (!isStreaming) {
            textChannel.close()
        }

        synchronized(playerLock) {
            activeSessionId = sessionId
            activeThreadId = threadId
            activeBlockKey = blockKey
            activeFollowingStream = isStreaming
            activeChunker = chunker
            activeTextChannel = textChannel
            queuedSentenceCount = initialSegments.size
            pausedFlow.value = false
        }

        mutableState.value = TtsPlaybackState(
            phase = TtsPhase.LOADING,
            threadId = threadId,
            blockKey = blockKey,
            currentSentenceIndex = 0,
            totalQueuedSentences = initialSegments.size,
            currentSnippet = initialSegments.firstOrNull().orEmpty(),
            isFollowingStream = isStreaming,
            provider = normalized.provider,
        )

        launchPlaybackPipeline(
            sessionId = sessionId,
            threadId = threadId,
            blockKey = blockKey,
            settings = normalized,
            textChannel = textChannel,
            useCache = true,
        )
    }

    fun onBlockUpdated(
        threadId: String,
        blockKey: String,
        markdown: String,
        isStreaming: Boolean,
    ) {
        val (sessionId, totalAfter) = synchronized(playerLock) {
            if (activeThreadId != threadId || activeBlockKey != blockKey || !activeFollowingStream) {
                return
            }
            val currentChunker = activeChunker ?: return
            val channel = activeTextChannel ?: return
            val emitted = currentChunker.append(markdown).toMutableList()
            if (!isStreaming) {
                emitted += currentChunker.finish(markdown)
                activeFollowingStream = false
            }
            emitted.forEach { channel.trySend(it) }
            if (!isStreaming) {
                channel.close()
            }
            queuedSentenceCount += emitted.size
            activeSessionId to queuedSentenceCount
        }

        if (mutableState.value.phase != TtsPhase.IDLE && activeSessionId == sessionId) {
            mutableState.value = mutableState.value.copy(
                totalQueuedSentences = totalAfter,
                isFollowingStream = isStreaming,
            )
        }
    }

    suspend fun playTestSample(settings: TtsSettings): Result<Unit> {
        val normalized = settings.normalized()
        normalized.connectionValidationError?.let {
            return Result.failure(TtsException(it))
        }

        stopInternal(resetToIdle = false)
        val sessionId = sessionCounter.incrementAndGet()
        val textChannel = Channel<String>(Channel.UNLIMITED)
        val sampleText = "你好，语音朗读配置正常。"
        textChannel.trySend(sampleText)
        textChannel.close()

        synchronized(playerLock) {
            activeSessionId = sessionId
            activeThreadId = TEST_THREAD_ID
            activeBlockKey = TEST_BLOCK_KEY
            activeFollowingStream = false
            activeChunker = null
            activeTextChannel = textChannel
            queuedSentenceCount = 1
            pausedFlow.value = false
        }

        mutableState.value = TtsPlaybackState(
            phase = TtsPhase.LOADING,
            threadId = TEST_THREAD_ID,
            blockKey = TEST_BLOCK_KEY,
            totalQueuedSentences = 1,
            currentSnippet = sampleText,
            provider = normalized.provider,
        )

        val completion = CompletableDeferred<Result<Unit>>()
        launchPlaybackPipeline(
            sessionId = sessionId,
            threadId = TEST_THREAD_ID,
            blockKey = TEST_BLOCK_KEY,
            settings = normalized,
            textChannel = textChannel,
            useCache = false,
            onFinished = { result -> completion.complete(result) },
        )
        return try {
            completion.await()
        } catch (cancelled: CancellationException) {
            if (activeSessionId == sessionId) stop()
            throw cancelled
        }
    }

    fun pause() {
        val sessionId: Long
        synchronized(playerLock) {
            if (activeJob == null || pausedFlow.value) return
            sessionId = activeSessionId
            pausedFlow.value = true
            runCatching {
                if (activePlayer?.isPlaying == true) {
                    activePlayer?.pause()
                }
            }
        }
        val current = mutableState.value
        if (activeSessionId == sessionId && current.phase == TtsPhase.PLAYING) {
            mutableState.value = current.copy(phase = TtsPhase.PAUSED)
        }
    }

    fun resume() {
        val sessionId: Long
        val hasPlayer: Boolean
        synchronized(playerLock) {
            if (activeJob == null || !pausedFlow.value) return
            sessionId = activeSessionId
            hasPlayer = activePlayer != null
        }
        if (!requestAudioFocus()) {
            val current = mutableState.value
            mutableState.value = current.copy(
                phase = TtsPhase.ERROR,
                errorMessage = "无法获取音频播放焦点",
            )
            return
        }
        synchronized(playerLock) {
            if (activeSessionId != sessionId) return
            pausedFlow.value = false
            runCatching { activePlayer?.start() }
        }
        val current = mutableState.value
        if (activeSessionId == sessionId && current.phase == TtsPhase.PAUSED) {
            mutableState.value = current.copy(
                phase = if (hasPlayer) TtsPhase.PLAYING else TtsPhase.LOADING,
            )
        }
    }

    fun togglePauseResume() {
        when (mutableState.value.phase) {
            TtsPhase.PLAYING -> pause()
            TtsPhase.PAUSED -> resume()
            else -> Unit
        }
    }

    fun stop() {
        stopInternal(resetToIdle = true)
    }

    fun release() {
        stopInternal(resetToIdle = true)
    }

    private fun stopInternal(resetToIdle: Boolean) {
        val jobToCancel: Job?
        val channelToClose: Channel<String>?
        val player1: MediaPlayer?
        val player2: MediaPlayer?
        synchronized(playerLock) {
            sessionCounter.incrementAndGet()
            activeSessionId = sessionCounter.get()
            jobToCancel = activeJob
            activeJob = null
            channelToClose = activeTextChannel
            activeTextChannel = null
            activeChunker = null
            activeThreadId = null
            activeBlockKey = null
            activeFollowingStream = false
            queuedSentenceCount = 0
            pausedFlow.value = false
            player1 = activePlayer
            activePlayer = null
            player2 = preloadedPlayer
            preloadedPlayer = null
        }
        channelToClose?.close()
        jobToCancel?.cancel()
        releasePlayerSafely(player1)
        releasePlayerSafely(player2)
        unregisterNoisyReceiver()
        abandonAudioFocus()
        if (resetToIdle) {
            mutableState.value = TtsPlaybackState()
        }
    }

    private fun launchPlaybackPipeline(
        sessionId: Long,
        threadId: String,
        blockKey: String,
        settings: TtsSettings,
        textChannel: Channel<String>,
        useCache: Boolean,
        onFinished: ((Result<Unit>) -> Unit)? = null,
    ) {
        val preparedChannel = Channel<Deferred<Result<PreparedSentence>>>(capacity = PREFETCH_BUFFER_CAPACITY)
        val job = scope.launch(Dispatchers.Main.immediate) {
            var outcome: Result<Unit> = Result.success(Unit)
            try {
                coroutineScope {
                    val synthesisSemaphore = Semaphore(MAX_SYNTHESIS_CONCURRENCY)
                    val producer = launch(Dispatchers.IO) {
                        var index = 0
                        try {
                            for (sentence in textChannel) {
                                val sentenceIndex = ++index
                                val deferred = this@coroutineScope.async(Dispatchers.IO) {
                                    synthesisSemaphore.withPermit {
                                        try {
                                            val file = client.synthesizeToFile(settings, sentence, useCache = useCache)
                                            Result.success(PreparedSentence(sentenceIndex, sentence, file))
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (error: Throwable) {
                                            Result.failure(error)
                                        }
                                    }
                                }
                                preparedChannel.send(deferred)
                            }
                            preparedChannel.close()
                        } catch (cancelled: CancellationException) {
                            preparedChannel.close(cancelled)
                            throw cancelled
                        } catch (error: Throwable) {
                            preparedChannel.close(error)
                            throw error
                        }
                    }

                    val consumer = launch(Dispatchers.Main.immediate) {
                        playPreparedStream(
                            sessionId = sessionId,
                            preparedChannel = preparedChannel,
                        )
                    }

                    producer.join()
                    consumer.join()
                }
                if (activeSessionId == sessionId) {
                    mutableState.value = TtsPlaybackState()
                }
            } catch (cancelled: CancellationException) {
                outcome = Result.failure(cancelled)
            } catch (error: Throwable) {
                val message = error.message?.takeIf { it.isNotBlank() } ?: "语音朗读失败"
                outcome = Result.failure(error)
                if (activeSessionId == sessionId) {
                    mutableState.value = TtsPlaybackState(
                        phase = TtsPhase.ERROR,
                        threadId = threadId,
                        blockKey = blockKey,
                        errorMessage = message,
                        provider = settings.provider,
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    preparedChannel.close()
                    textChannel.close()
                    val p1: MediaPlayer?
                    val p2: MediaPlayer?
                    synchronized(playerLock) {
                        if (activeSessionId == sessionId) {
                            activeJob = null
                            activeTextChannel = null
                            activeChunker = null
                            activeFollowingStream = false
                            p1 = activePlayer
                            activePlayer = null
                            p2 = preloadedPlayer
                            preloadedPlayer = null
                        } else {
                            p1 = null
                            p2 = null
                        }
                    }
                    releasePlayerSafely(p1)
                    releasePlayerSafely(p2)
                    if (activeSessionId == sessionId) {
                        unregisterNoisyReceiver()
                        abandonAudioFocus()
                    }
                    onFinished?.invoke(outcome)
                }
            }
        }
        synchronized(playerLock) {
            if (activeSessionId == sessionId) {
                activeJob = job
            } else {
                job.cancel()
            }
        }
    }

    private suspend fun playPreparedStream(
        sessionId: Long,
        preparedChannel: Channel<Deferred<Result<PreparedSentence>>>,
    ) = coroutineScope {
        val firstResult = preparedChannel.receiveCatching()
        if (firstResult.isClosed) {
            firstResult.exceptionOrNull()?.let { throw it }
            return@coroutineScope
        }

        var currentSentence: PreparedSentence? = firstResult.getOrNull()?.await()?.getOrThrow()
        var currentPreparedPlayer: MediaPlayer? = null

        registerNoisyReceiver()

        while (currentSentence != null && activeSessionId == sessionId) {
            val sentence = currentSentence
            pausedFlow.first { !it }
            if (activeSessionId != sessionId) break

            if (!requestAudioFocus()) {
                throw TtsException("无法获取音频播放焦点")
            }

            val player = currentPreparedPlayer ?: prepareMediaPlayer(sentence.file)
            currentPreparedPlayer = null

            val completed = CompletableDeferred<Unit>()
            player.setOnCompletionListener { completed.complete(Unit) }
            player.setOnErrorListener { _, what, extra ->
                completed.completeExceptionally(TtsException("音频播放失败（$what/$extra）"))
                true
            }

            var shouldPauseImmediately = false
            synchronized(playerLock) {
                if (activeSessionId != sessionId) {
                    releasePlayerSafely(player)
                    return@coroutineScope
                }
                activePlayer = player
                if (pausedFlow.value) {
                    shouldPauseImmediately = true
                } else {
                    player.start()
                }
            }

            val total = synchronized(playerLock) { queuedSentenceCount.coerceAtLeast(sentence.index) }
            mutableState.value = mutableState.value.copy(
                phase = if (shouldPauseImmediately) TtsPhase.PAUSED else TtsPhase.PLAYING,
                currentSentenceIndex = sentence.index,
                totalQueuedSentences = total,
                currentSnippet = sentence.text,
                isFollowingStream = synchronized(playerLock) { activeFollowingStream },
            )

            // Fetch, await synthesis, and pre-prepare the next sentence while current sentence is playing.
            val nextPreloadJob = async(Dispatchers.IO) {
                runCatching {
                    val nextResult = preparedChannel.receiveCatching()
                    if (nextResult.isClosed) {
                        nextResult.exceptionOrNull()?.let { throw it }
                        return@runCatching null
                    }
                    val nextDeferred = nextResult.getOrThrow()
                    val nextSentence = nextDeferred.await().getOrThrow()
                    val nextPlayer = prepareMediaPlayer(nextSentence.file)
                    synchronized(playerLock) {
                        if (activeSessionId == sessionId) {
                            preloadedPlayer = nextPlayer
                        } else {
                            releasePlayerSafely(nextPlayer)
                        }
                    }
                    nextSentence to nextPlayer
                }
            }

            try {
                completed.await()
            } finally {
                synchronized(playerLock) {
                    if (activePlayer === player) {
                        activePlayer = null
                    }
                }
                releasePlayerSafely(player)
            }

            if (activeSessionId != sessionId) {
                nextPreloadJob.cancel()
                break
            }

            if (!nextPreloadJob.isCompleted) {
                mutableState.value = mutableState.value.copy(
                    phase = TtsPhase.LOADING,
                    isFollowingStream = synchronized(playerLock) { activeFollowingStream },
                )
            }

            val nextOutcome = nextPreloadJob.await()
            val nextPair = nextOutcome.getOrElse { error ->
                if (error is CancellationException) throw error
                throw error
            }
            if (nextPair != null) {
                currentSentence = nextPair.first
                currentPreparedPlayer = nextPair.second
                synchronized(playerLock) {
                    if (preloadedPlayer === currentPreparedPlayer) {
                        preloadedPlayer = null
                    }
                }
            } else {
                currentSentence = null
                currentPreparedPlayer = null
            }
        }
    }

    private suspend fun prepareMediaPlayer(file: File): MediaPlayer = withContext(Dispatchers.IO) {
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(speechAttributes)
            player.setDataSource(file.absolutePath)
            player.prepare()
            player
        } catch (error: Throwable) {
            releasePlayerSafely(player)
            throw TtsException("无法解码音频文件", error)
        }
    }

    private fun releasePlayerSafely(player: MediaPlayer?) {
        if (player == null) return
        runCatching {
            if (player.isPlaying) {
                player.stop()
            }
        }
        runCatching { player.reset() }
        runCatching { player.release() }
    }

    private fun requestAudioFocus(): Boolean {
        val existing = activeFocusRequest
        if (existing != null) return true
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(speechAttributes)
            .setOnAudioFocusChangeListener(audioFocusListener)
            .build()
        val granted = audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) {
            activeFocusRequest = request
        }
        return granted
    }

    private fun abandonAudioFocus() {
        val request = activeFocusRequest ?: return
        activeFocusRequest = null
        runCatching { audioManager.abandonAudioFocusRequest(request) }
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered.compareAndSet(false, true)) {
            runCatching {
                ContextCompat.registerReceiver(
                    appContext,
                    noisyReceiver,
                    IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
            }.onFailure {
                noisyReceiverRegistered.set(false)
            }
        }
    }

    private fun unregisterNoisyReceiver() {
        if (noisyReceiverRegistered.compareAndSet(true, false)) {
            runCatching { appContext.unregisterReceiver(noisyReceiver) }
        }
    }

    companion object {
        private const val PREFETCH_BUFFER_CAPACITY = 2
        private const val MAX_SYNTHESIS_CONCURRENCY = 2
        private const val TEST_THREAD_ID = "__tts_test__"
        private const val TEST_BLOCK_KEY = "__tts_test_sample__"

        fun defaultCacheDir(context: Context): File = File(context.cacheDir, "tts")
    }
}
