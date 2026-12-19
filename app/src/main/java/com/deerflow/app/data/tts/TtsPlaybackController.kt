package com.deerflow.app.data.tts

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.deerflow.app.domain.DisplayBlock
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Process-local handoff. Neither reply text nor provider credentials enter an Intent or a notification. */
internal class TtsRequest(
    val profile: String,
    val thread: String,
    val block: DisplayBlock,
    val settings: TtsSettings,
    val automatic: Boolean,
    val follow: Boolean,
) {
    val id = UUID.randomUUID().toString()
    val initial = TtsPlaybackState(
        phase = TtsPhase.LOADING, threadId = thread, blockKey = block.key,
        isFollowingStream = follow, provider = settings.provider,
    )
}

internal enum class TtsCommand { PAUSE, RESUME, STOP }

/** Single main-thread command surface shared by activities and the started playback service. */
internal object TtsPlaybackController {
    private val mutable = MutableStateFlow(TtsPlaybackState())
    val state = mutable.asStateFlow()
    var request: TtsRequest? = null
        private set
    private var control: ((TtsCommand) -> Unit)? = null
    private var pauseBeforeStart = false
    private var lastTurn: Triple<String, String, String>? = null

    fun handledTurn(profile: String, thread: String, turn: String?) =
        turn != null && lastTurn == Triple(profile, thread, turn)

    fun start(context: Context, next: TtsRequest) {
        stop()
        next.block.turnId?.let { lastTurn = Triple(next.profile, next.thread, it) }
        request = next
        mutable.value = next.initial
        try {
            ContextCompat.startForegroundService(context,
                Intent(context, TtsPlaybackService::class.java).setAction(TtsPlaybackService.START))
        } catch (_: RuntimeException) {
            finish(next, "系统未允许启动朗读服务，请返回应用重试")
        }
    }

    fun attach(owner: TtsRequest, handler: (TtsCommand) -> Unit) {
        if (request !== owner) return
        control = handler
        if (pauseBeforeStart) handler(TtsCommand.PAUSE)
    }

    fun publish(owner: TtsRequest, state: TtsPlaybackState) {
        if (request === owner) mutable.value = state
    }

    fun finish(owner: TtsRequest, error: String? = null) {
        if (request !== owner) return
        request = null
        control = null
        pauseBeforeStart = false
        mutable.value = if (error == null) TtsPlaybackState()
            else owner.initial.copy(phase = TtsPhase.ERROR, errorMessage = error, isFollowingStream = false)
    }

    fun stop() {
        val previous = request
        control?.invoke(TtsCommand.STOP)
        if (previous != null) finish(previous) else mutable.value = TtsPlaybackState()
    }

    fun togglePause() {
        val current = request ?: return
        val resume = state.value.phase == TtsPhase.PAUSED
        val handler = control
        if (handler == null) {
            pauseBeforeStart = !resume
            mutable.value = current.initial.copy(phase = if (resume) TtsPhase.LOADING else TtsPhase.PAUSED)
        } else handler(if (resume) TtsCommand.RESUME else TtsCommand.PAUSE)
    }

    fun onHidden() {
        if (request?.settings?.backgroundPlayback == false) stop()
    }
}
