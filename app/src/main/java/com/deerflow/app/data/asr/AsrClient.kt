package com.deerflow.app.data.asr

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

internal fun interface SpeechRecognizer {
    suspend fun recognize(
        settings: AsrSettings,
        audio: ReceiveChannel<ByteArray>,
        onReady: () -> Unit,
        onPreview: (String) -> Unit,
    ): String
}

/** One fresh connection per utterance. Never replay uncertain audio on another socket. */
internal class AsrClient(
    private val sockets: WebSocket.Factory = defaultClient,
    private val handshakeMs: Long = 12_000,
    private val finishMs: Long = 8_000,
) : SpeechRecognizer {
    override suspend fun recognize(
        settings: AsrSettings,
        audio: ReceiveChannel<ByteArray>,
        onReady: () -> Unit,
        onPreview: (String) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        require(settings.isReady)
        val protocol = AsrProtocol(settings)
        val request = Request.Builder().url(settings.socketUrl)
            .header("Authorization", "Bearer ${settings.apiKey}")
            .apply { if (!protocol.message) header("OpenAI-Beta", "realtime=v1") }
            .build()
        val events = Channel<String>(128)
        fun disconnected() = VoiceException("语音连接已中断，请检查网络后重试")
        fun requireSent(ok: Boolean) {
            if (!ok) throw disconnected()
        }

        val start = protocol.start()
        val socket = sockets.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!webSocket.send(start)) events.close(disconnected())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (events.trySend(text).isFailure) events.close(VoiceException("识别响应积压，请缩短录音后重试"))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                events.close(disconnected())
                webSocket.close(1000, null)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                events.close(disconnected())
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val error = when (response?.code) {
                    401, 403 -> VoiceException("认证失败，请检查百炼 API Key、地域和模型权限")
                    429 -> VoiceException("语音服务繁忙，请稍后再试")
                    else -> disconnected()
                }
                events.close(error)
            }
        })

        fun send(bytes: ByteArray) {
            if (socket.queueSize() > 10L * SAMPLE_RATE * 2 * 4 / 3) throw VoiceException("网络过慢，已停止录音")
            val chunk = bytes.toByteString()
            requireSent(if (protocol.message) socket.send(chunk) else socket.send(protocol.audio(chunk)))
        }
        fun handle(text: String): ServerEvent = protocol.accept(text).also {
            if (it == ServerEvent.UPDATE) onPreview(protocol.transcript.text)
        }

        var complete = false
        try {
            withTimeoutOrNull(handshakeMs) {
                while (true) {
                    val event = handle(events.receive())
                    if (event == ServerEvent.READY) break
                    if (event == ServerEvent.FINISHED) throw disconnected()
                }
                true
            } ?: throw VoiceException("语音服务连接超时，请检查网络")
            onReady()
            var streaming = true
            while (streaming) {
                select<Unit> {
                    events.onReceive {
                        if (handle(it) == ServerEvent.FINISHED) throw disconnected()
                    }
                    audio.onReceiveCatching { frame ->
                        frame.exceptionOrNull()?.let { throw it }
                        if (frame.isClosed) streaming = false else send(frame.getOrThrow())
                    }
                }
            }

            if (!protocol.message) send(ByteArray(SAMPLE_RATE * 2 * 320 / 1000))
            requireSent(socket.send(protocol.finish()))
            withTimeoutOrNull(finishMs) {
                while (handle(events.receive()) != ServerEvent.FINISHED) { /* drain final sentences */ }
                true
            } ?: throw VoiceException("等待最终识别结果超时")
            complete = true
            if (protocol.transcript.incomplete) throw VoiceException("服务未确认最后一句")
            protocol.transcript.text.ifBlank { throw VoiceException("未检测到语音，请靠近麦克风后重试") }
        } finally {
            events.cancel()
            if (!complete || !socket.close(1000, null)) socket.cancel()
        }
    }

    private companion object {
        val defaultClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .build()
    }
}
