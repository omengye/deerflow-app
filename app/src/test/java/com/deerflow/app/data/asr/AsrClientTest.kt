package com.deerflow.app.data.asr

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test

class AsrClientTest {
    private val settings = AsrSettings(enabled = true, apiKey = "unit-credential")
    private val sample = byteArrayOf(4, 7, 2, 1)

    private class Connection(
        val ack: Boolean = true,
        val terminal: Boolean = true,
        val reject: Boolean = false,
    ) : WebSocket.Factory, WebSocket {
        lateinit var http: Request
        lateinit var receiver: WebSocketListener
        val sent = mutableListOf<String>()
        val pcm = mutableListOf<ByteString>()
        var closed = false
        var cancelled = false
        var ready = false
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            http = request
            receiver = listener
            listener.onOpen(this, Response.Builder().request(request).code(101).message("upgrade")
                .protocol(Protocol.HTTP_1_1).build())
            return this
        }
        override fun request() = http
        override fun queueSize() = 0L
        override fun send(bytes: ByteString): Boolean {
            check(ready)
            pcm += bytes
            return !reject
        }
        override fun send(text: String): Boolean {
            val event = Json.parseToJsonElement(text).jsonObject
            fun respond(payload: String) = receiver.onMessage(this, payload)
            if ("header" in event) {
                val header = event.getValue("header").jsonObject
                val id = header.getValue("task_id")
                val action = header.getValue("action").jsonPrimitive.content
                sent += action
                if (ack && action == "run-task") respond("""{"header":{"task_id":$id,"event":"task-started"}}""")
                if (action == "finish-task" && terminal) {
                    respond("""{"header":{"task_id":$id,"event":"result-generated"},"payload":{"output":{"sentence":{"text":"尾音","sentence_id":1,"sentence_end":true}}}}""")
                    respond("""{"header":{"task_id":$id,"event":"task-finished"}}""")
                }
            } else {
                val type = event.getValue("type").jsonPrimitive.content
                sent += type
                when (type) {
                    "session.update" -> if (ack) respond("""{"type":"session.updated"}""")
                    "input_audio_buffer.append" -> {
                        check(ready)
                        pcm += ByteString.of(*java.util.Base64.getDecoder().decode(event.getValue("audio").jsonPrimitive.content))
                    }
                    "session.finish" -> if (terminal) {
                        respond("""{"type":"conversation.item.input_audio_transcription.text","text":"尾","stash":"因"}""")
                        respond("""{"type":"conversation.item.input_audio_transcription.completed","transcript":"尾音"}""")
                        respond("""{"type":"session.finished"}""")
                    }
                }
            }
            return true
        }
        override fun close(code: Int, reason: String?): Boolean { closed = true; return true }
        override fun cancel() { cancelled = true }
    }

    private suspend fun transcribe(connection: Connection, model: AsrModel, updates: MutableList<String>) =
        withTimeout(5_000) {
            val frames = Channel<ByteArray>(1)
            frames.send(sample)
            frames.close()
            AsrClient(connection, handshakeMs = 300, finishMs = 300).recognize(
                settings.copy(model = model), frames, { connection.ready = true }, { updates += it },
            )
        }

    @Test fun binaryMessageWaitsForTaskAndLastSentence() = runBlocking {
        val c = Connection()
        assertEquals("尾音", transcribe(c, AsrModel.MESSAGE, mutableListOf()))
        assertEquals("Bearer unit-credential", c.http.header("Authorization"))
        assertNull(c.http.header("OpenAI-Beta"))
        assertEquals("/api-ws/v1/inference", c.http.url.encodedPath)
        assertEquals(listOf("run-task", "finish-task"), c.sent)
        assertArrayEquals(sample, c.pcm.single().toByteArray())
        assertTrue(c.closed && !c.cancelled)
    }

    @Test fun realtimeUsesBase64AndFlushesTailBeforeFinish() = runBlocking {
        val c = Connection()
        val updates = mutableListOf<String>()
        assertEquals("尾音", transcribe(c, AsrModel.REALTIME, updates))
        assertEquals("realtime=v1", c.http.header("OpenAI-Beta"))
        assertEquals(AsrModel.REALTIME.id, c.http.url.queryParameter("model"))
        assertEquals(listOf("尾因", "尾音"), updates)
        assertEquals(listOf("session.update", "input_audio_buffer.append", "input_audio_buffer.append", "session.finish"), c.sent)
        assertArrayEquals(sample, c.pcm.first().toByteArray())
        assertArrayEquals(ByteArray(10240), c.pcm.last().toByteArray())
        assertTrue(c.closed && !c.cancelled)
    }

    @Test fun timeoutsAndQueueFailuresCancelConnection() = runBlocking {
        for (c in listOf(Connection(ack = false), Connection(terminal = false), Connection(reject = true))) {
            val error = runCatching { transcribe(c, AsrModel.MESSAGE, mutableListOf()) }.exceptionOrNull()
            assertTrue(error is VoiceException)
            assertTrue(c.cancelled && !c.closed)
            if (!c.ack) assertTrue(c.pcm.isEmpty())
        }
    }
}
