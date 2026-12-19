package com.deerflow.app.data.tts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import com.deerflow.app.R
import com.deerflow.app.ui.MainActivity

/** The lock screen, Bluetooth and system controllers only see generic status, never the chat. */
internal class TtsMediaSession(
    private val context: Context,
    private val token: String,
    control: (TtsCommand) -> Unit,
) {
    private val open = PendingIntent.getActivity(context, 4201,
        Intent(context, MainActivity::class.java).setAction(SHOW_PLAYER)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE)
    private val session = MediaSession(context, "DeerFlow TTS").apply {
        setSessionActivity(open)
        setCallback(object : MediaSession.Callback() {
            override fun onPause() = control(TtsCommand.PAUSE)
            override fun onPlay() = control(TtsCommand.RESUME)
            override fun onStop() = control(TtsCommand.STOP)
            override fun onCustomAction(action: String, extras: Bundle?) {
                if (action == STOP) onStop()
            }
        })
        isActive = true
    }

    init {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "语音朗读", NotificationManager.IMPORTANCE_LOW).apply {
                description = "控制当前回复的朗读"
                setSound(null, null)
                enableVibration(false)
            },
        )
    }

    private fun action(icon: Int, label: String, command: TtsCommand): Notification.Action {
        val intent = Intent(context, TtsPlaybackService::class.java).setAction(command.name).setIdentifier(token)
        val button = PendingIntent.getService(context, 4202, intent, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, icon), label, button).build()
    }

    fun render(state: TtsPlaybackState): Notification {
        val paused = state.phase == TtsPhase.PAUSED
        val status = when {
            paused -> "朗读已暂停"
            state.waitingForText -> "等待后续回复"
            state.phase == TtsPhase.LOADING -> "正在准备语音"
            state.isFollowingStream -> "第 ${state.currentSentenceIndex} 段 · 回复生成中"
            else -> "第 ${state.currentSentenceIndex} 段，共 ${state.totalQueuedSentences} 段"
        }
        val playback = when (state.phase) {
            TtsPhase.PLAYING -> PlaybackState.STATE_PLAYING
            TtsPhase.PAUSED -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_BUFFERING
        }
        val title = "DeerFlow 语音朗读"
        session.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, status)
            .build())
        session.setPlaybackState(PlaybackState.Builder()
            .setState(playback, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (paused) 0f else 1f)
            .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                (if (paused) PlaybackState.ACTION_PLAY else PlaybackState.ACTION_PAUSE))
            .addCustomAction(STOP, "停止朗读", R.drawable.ic_tts_stop)
            .build())
        val toggle = if (paused) action(android.R.drawable.ic_media_play, "继续", TtsCommand.RESUME)
            else action(android.R.drawable.ic_media_pause, "暂停", TtsCommand.PAUSE)
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_task_notification)
            .setContentTitle(title).setContentText(status).setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .addAction(toggle)
            .addAction(action(R.drawable.ic_tts_stop, "停止", TtsCommand.STOP))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1))
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()
    }

    fun release() {
        session.isActive = false
        session.setCallback(null)
        session.release()
    }

    companion object {
        const val SHOW_PLAYER = "com.deerflow.app.SHOW_TTS"
        const val NOTIFICATION = 4201
        private const val CHANNEL = "deerflow_playback"
        private const val STOP = "com.deerflow.app.STOP_TTS"
    }
}
