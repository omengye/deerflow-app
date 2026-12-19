package com.deerflow.app

import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.session.MediaController
import android.media.session.MediaSession
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.lifecycle.ViewModelProvider
import com.deerflow.app.data.ConversationRepository
import com.deerflow.app.data.settings.AppSettings
import com.deerflow.app.data.settings.SettingsStore
import com.deerflow.app.data.tts.TtsMediaSession
import com.deerflow.app.data.tts.TtsPhase
import com.deerflow.app.data.tts.TtsPlaybackController
import com.deerflow.app.data.tts.TtsSettings
import com.deerflow.app.data.waku.WakuProjection
import com.deerflow.app.data.waku.WakuSessionStore
import com.deerflow.app.ui.MainActivity
import com.deerflow.app.ui.chat.ChatViewModel
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

/** Opt-in test for the disposable Deerflow_TTS_QA AVD. No external connection or real credential. */
internal fun runTtsPlaybackSmoke(test: Instrumentation, stage: (String) -> Unit) = runBlocking {
    fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand(command))
        .bufferedReader().use { it.readText().trim() }
    check(shell("getprop ro.boot.qemu.avd_name") == "Deerflow_TTS_QA")
    val context = test.targetContext
    val settings = SettingsStore(context)
    val profile = AppSettings(endpoint = "ws://127.0.0.1:49275/v1", token = "tts-fixture")
    check(settings.current().let { it.token.isEmpty() || it == profile })
    val old = settings.currentTts()
    check(old.apiKey.isEmpty() || old.apiKey == "fake-tts")
    stage("seed")
    val sessionId = "50000000-0000-0000-0000-000000000005"
    val text = (1..6).joinToString("\n\n") { "第${it}段。这里是用于验证锁屏连续播放的本地测试内容，请勿显示在通知中。" }
    val messages = buildJsonArray {
        addJsonObject { put("id", "msg"); put("role", "assistant"); put("content", text); put("streaming", false) }
    }
    val session = JsonObject(WakuProjection.createSession(sessionId, "qa") + ("messages" to messages))
    WakuSessionStore(File(context.filesDir, "waku-sessions"), profile.endpoint, profile.token)
        .save(WakuProjection.fromSession(session))
    settings.save(profile)
    val server = startAudioFixture()
    val config = TtsSettings(enabled = true, endpoint = "http://127.0.0.1:${server.localPort}/tts", apiKey = "fake-tts")
    val repo = ConversationRepository.get(context)
    val power = context.getSystemService(PowerManager::class.java)
    val notifications = context.getSystemService(NotificationManager::class.java)
    fun notification() = notifications.activeNotifications.firstOrNull { it.id == TtsMediaSession.NOTIFICATION }?.notification
    fun open(): MainActivity = test.startActivitySync(Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
    val controller = TtsPlaybackController
    suspend fun awaitPhase(phase: TtsPhase) = withTimeout(22_000L) {
        val actual = controller.state.first { it.phase == phase || it.phase == TtsPhase.ERROR }
        check(actual.phase == phase)
        actual
    }
    suspend fun awaitCondition(condition: () -> Boolean) = withTimeout(12_000L) {
        while (!condition()) delay(80)
    }
    lateinit var vm: ChatViewModel
    suspend fun attach(activity: MainActivity) {
        test.runOnMainSync { vm = ViewModelProvider(activity)[ChatViewModel::class.java] }
        awaitCondition { repo.backgroundConnection.value.visible && vm.profileKey.value.isNotEmpty() }
        repo.selectThread(sessionId).join()
        awaitCondition { vm.state.value.blocks.any { it.key == "waku:message:msg" } && vm.ttsSettings.value == config }
    }
    fun read() = test.runOnMainSync { vm.toggleReadBlock("waku:message:msg", false) }
    try {
        settings.saveTts(config)
        stage("open")
        val first = open()
        attach(first)
        stage("sleep_during_synthesis")
        read()
        shell("input keyevent KEYCODE_SLEEP")
        awaitCondition { !power.isInteractive && !repo.backgroundConnection.value.visible }
        val running = awaitPhase(TtsPhase.PLAYING)
        check(running.totalQueuedSentences >= 4)
        stage("media_controls")
        awaitCondition { notification() != null }
        val extras = checkNotNull(notification()).extras
        check(!extras.getString(Notification.EXTRA_TEXT).orEmpty().contains("测试内容"))
        @Suppress("DEPRECATION")
        val token = checkNotNull(extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION))
        val remote = MediaController(context, token)
        remote.transportControls.pause()
        val position = awaitPhase(TtsPhase.PAUSED).currentSentenceIndex
        delay(2_000)
        check(controller.state.value.currentSentenceIndex == position)
        remote.transportControls.play()
        awaitPhase(TtsPhase.PLAYING)
        stage("sleep_drain")
        awaitCondition { controller.state.value.currentSentenceIndex > position }
        check(!power.isInteractive)
        awaitPhase(TtsPhase.IDLE)
        awaitCondition { notification() == null }
        check(!power.isInteractive)
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        awaitCondition { repo.backgroundConnection.value.visible }
        stage("home_and_recreate")
        read()
        awaitPhase(TtsPhase.PLAYING)
        shell("input keyevent KEYCODE_HOME")
        awaitCondition { !repo.backgroundConnection.value.visible }
        test.runOnMainSync { first.finish() }
        awaitCondition { first.isDestroyed }
        awaitCondition { controller.state.value.currentSentenceIndex >= 2 }
        val second = open()
        attach(second)
        check(vm.ttsPlayback.value.currentSentenceIndex >= 2)
        shell("cmd media_session dispatch pause")
        awaitPhase(TtsPhase.PAUSED)
        shell("cmd media_session dispatch play")
        awaitPhase(TtsPhase.PLAYING)
        shell("cmd media_session dispatch stop")
        awaitPhase(TtsPhase.IDLE)
        awaitCondition { notification() == null }
        stage("rapid_stop")
        test.runOnMainSync {
            vm.toggleReadBlock("waku:message:msg", false)
            vm.stopTts()
        }
        delay(600)
        check(controller.state.value.phase == TtsPhase.IDLE && notification() == null)
        stage("disabled")
        settings.saveTts(config.copy(backgroundPlayback = false))
        awaitCondition { !vm.ttsSettings.value.backgroundPlayback }
        read()
        awaitPhase(TtsPhase.PLAYING)
        shell("input keyevent KEYCODE_HOME")
        awaitCondition { !repo.backgroundConnection.value.visible }
        awaitPhase(TtsPhase.IDLE)
        awaitCondition { notification() == null }
        test.runOnMainSync { second.finish() }
        stage("passed")
    } finally {
        test.runOnMainSync { controller.stop() }
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        server.close()
        settings.saveTts(old)
    }
}

/** Generate 1.6 s of mono PCM in a WAV container. MediaPlayer sniffs the file type. */
private fun startAudioFixture(): ServerSocket {
    val bytes = 16_000 * 2 * 16 / 10
    val wav = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray()).putInt(16)
        .putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
        .put("data".toByteArray()).putInt(bytes).array()
    val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    thread(isDaemon = true, name = "local-tts-fixture") {
        var initial = true
        while (!socket.isClosed) {
            val connection = runCatching { socket.accept() }.getOrNull() ?: break
            runCatching {
                connection.use {
                    it.soTimeout = 4000
                    val reader = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val headers = generateSequence { reader.readLine() }.takeWhile(String::isNotEmpty).toList()
                    val length = headers.first { h -> h.startsWith("Content-Length:", true) }.substringAfter(':').trim().toLong()
                    reader.skip(length)
                    if (initial) {
                        initial = false
                        Thread.sleep(1500)
                    }
                    it.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: ${wav.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(wav)
                        flush()
                    }
                }
            }
        }
    }
    return socket
}
