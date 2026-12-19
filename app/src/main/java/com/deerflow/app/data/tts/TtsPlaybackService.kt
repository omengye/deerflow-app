package com.deerflow.app.data.tts

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.deerflow.app.data.ConversationRepository
import com.deerflow.app.data.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** A started service outlives the Activity, but never recreates a read after process death. */
class TtsPlaybackService : Service() {
    private val repo by lazy { ConversationRepository.get(applicationContext) }
    private val controller = TtsPlaybackController
    private var owner: TtsRequest? = null
    private var scope: CoroutineScope? = null
    private var manager: TtsPlaybackManager? = null
    private var media: TtsMediaSession? = null
    private var leased = false
    private var promoted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == START) {
            if (owner == null) begin(controller.request)
        } else {
            val active = owner
            if (active == null) stopSelfResult(startId)
            else if (intent?.identifier == active.id) {
                TtsCommand.entries.firstOrNull { it.name == intent.action }?.let { command(active, it) }
            }
        }
        return START_NOT_STICKY
    }

    private fun begin(request: TtsRequest?) {
        owner = request
        try {
            // Promote immediately, even if Stop overtook the start intent or synthesis is slow.
            media = TtsMediaSession(this, request?.id.orEmpty()) { if (request != null) command(request, it) }
            showNotification(request?.initial ?: TtsPlaybackState(phase = TtsPhase.LOADING))
            if (request == null) {
                end()
                return
            }
            val work = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            scope = work
            val player = TtsPlaybackManager(this, work,
                TtsClient(TtsAudioCache(TtsPlaybackManager.defaultCacheDir(this))), repo.networkStatus)
            manager = player
            val tracker = TtsStreamTracker(request.block, request.automatic)
            val first = tracker.start(request.follow)
            if (tracker.open) {
                repo.followSpeech(true)
                leased = true
            }
            player.start(request.initial, request.settings, first, tracker.open)
            controller.attach(request) { command(request, it) }

            fun append(chunks: List<TtsSegment>) {
                player.enqueue(chunks, tracker.open)
                if (!tracker.open) releaseSubscription()
            }

            work.launch {
                player.state.collect { state ->
                    if (owner !== request) return@collect
                    if (!state.isActive || state.phase == TtsPhase.ERROR) {
                        end(state.errorMessage)
                        return@collect
                    }
                    controller.publish(request, state)
                    try {
                        showNotification(state)
                    } catch (_: RuntimeException) {
                        end("系统无法显示媒体播放通知")
                        return@collect
                    }
                }
            }
            // Progress updates while paused must not continually extend the inactivity timeout.
            work.launch {
                player.state.map { state ->
                    when {
                        state.phase == TtsPhase.PAUSED -> PAUSE_LIMIT_MS
                        state.waitingForText -> TEXT_LIMIT_MS
                        else -> null
                    }
                }.distinctUntilChanged().collectLatest { timeout ->
                    if (timeout == null) return@collectLatest
                    delay(timeout)
                    val state = player.state.value
                    if (timeout == PAUSE_LIMIT_MS && state.phase == TtsPhase.PAUSED) end()
                    if (timeout == TEXT_LIMIT_MS && state.waitingForText && tracker.open) append(tracker.finish())
                }
            }
            work.launch {
                SettingsStore(applicationContext).ttsFlow.collect {
                    if (it.normalized() != request.settings) end()
                }
            }
            work.launch {
                combine(repo.profileKey, repo.state, repo.backgroundConnection) { profile, conversation, connection ->
                    Triple(profile, conversation, connection)
                }.collect { (profile, conversation, connection) ->
                    when {
                        profile != request.profile || conversation.threadId != request.thread -> end()
                        !connection.visible && !request.settings.backgroundPlayback -> end()
                        !tracker.open -> Unit
                        connection.pauseReason != null && !connection.visible -> append(tracker.finish())
                        else -> append(tracker.update(conversation))
                    }
                }
            }
        } catch (_: RuntimeException) {
            end("系统未允许启动朗读服务，请返回应用重试")
        }
    }

    // Media-session notifications are exempt from the POST_NOTIFICATIONS runtime permission.
    @SuppressLint("MissingPermission")
    private fun showNotification(state: TtsPlaybackState) {
        val notification = checkNotNull(media).render(state)
        if (promoted) {
            getSystemService(NotificationManager::class.java).notify(TtsMediaSession.NOTIFICATION, notification)
        } else {
            ServiceCompat.startForeground(this, TtsMediaSession.NOTIFICATION, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            promoted = true
        }
    }

    private fun command(request: TtsRequest, command: TtsCommand) {
        if (owner !== request) return
        when (command) {
            TtsCommand.PAUSE -> manager?.pause()
            TtsCommand.RESUME -> manager?.resume()
            TtsCommand.STOP -> end()
        }
    }

    private fun releaseSubscription() {
        if (leased) repo.followSpeech(false)
        leased = false
    }

    private fun end(error: String? = null) {
        release(error)
        stopSelf()
    }

    private fun release(error: String? = null) {
        val previous = owner
        owner = null
        scope?.cancel()
        scope = null
        manager?.release()
        manager = null
        releaseSubscription()
        media?.release()
        media = null
        if (promoted) stopForeground(STOP_FOREGROUND_REMOVE)
        promoted = false
        if (previous != null) controller.finish(previous, error)
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }

    internal companion object {
        const val START = "com.deerflow.app.START_TTS"
        const val TEXT_LIMIT_MS = 120_000L
        const val PAUSE_LIMIT_MS = 600_000L
    }
}
