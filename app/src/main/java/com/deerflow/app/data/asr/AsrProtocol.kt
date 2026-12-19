package com.deerflow.app.data.asr

import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okio.ByteString

/** Only fixed, locally authored messages may reach the UI. */
class VoiceException(message: String) : Exception(message)

internal enum class ServerEvent { READY, UPDATE, FINISHED, IGNORE }

internal class TranscriptAccumulator(numbered: Boolean) {
    private data class Segment(val text: String, val final: Boolean)
    // Message uses sentence numbers. Realtime item IDs are opaque and ordered by first appearance.
    private val segments: MutableMap<String, Segment> =
        if (numbered) sortedMapOf(compareBy { it.toInt() }) else linkedMapOf()

    fun update(id: String, text: String, final: Boolean, delta: Boolean = false) {
        val old = segments[id]
        if (old?.final == true) return
        // An empty completion must not silently promote an unstable hypothesis.
        if (text.isBlank() && final && !old?.text.isNullOrBlank()) return
        segments[id] = Segment(if (delta) old?.text.orEmpty() + text else text, final)
    }

    val incomplete get() = segments.values.any { !it.final && it.text.isNotBlank() }
    val text: String get() = buildString {
        for (part in segments.values) {
            val next = part.text.trim()
            if (next.isEmpty()) continue
            if (isNotEmpty() && last().isAsciiLetter() && next.first().isAsciiLetter()) append(' ')
            append(next)
        }
    }
    private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'
}

/** Each WebSocket owns one protocol instance. All events are consumed serially. */
internal class AsrProtocol(private val settings: AsrSettings, val taskId: String = UUID.randomUUID().toString()) {
    val message = settings.model == AsrModel.MESSAGE
    val transcript = TranscriptAccumulator(numbered = message)
    private var anonymousIndex = 0

    private fun task(action: String) = buildJsonObject {
        putJsonObject("header") {
            put("action", action)
            put("task_id", taskId)
            put("streaming", "duplex")
        }
        putJsonObject("payload") {
            putJsonObject("input") {}
            if (action == "run-task") {
                put("task_group", "audio")
                put("task", "asr")
                put("function", "recognition")
                put("model", settings.model.id)
                putJsonObject("parameters") {
                    put("format", "pcm")
                    put("sample_rate", SAMPLE_RATE)
                    put("intermediate_result_enabled", true)
                    put("disfluency_removal_enabled", settings.nativePolish)
                    put("vad_model", "near_meeting_16k")
                    put("max_sentence_silence", 800)
                    val words = VoiceVocabulary(settings.vocabulary).hotwords
                    if (words.isNotEmpty()) putJsonObject("vocabulary") { words.forEach { put(it, 4) } }
                }
            }
        }
    }.toString()

    private fun realtime(type: String, block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) =
        buildJsonObject {
            put("type", type)
            put("event_id", "evt_" + UUID.randomUUID())
            block()
        }.toString()

    fun start(): String = if (message) task("run-task") else realtime("session.update") {
        putJsonObject("session") {
            put("input_audio_format", "pcm")
            put("sample_rate", SAMPLE_RATE)
            putJsonObject("turn_detection") {
                put("type", "server_vad")
                put("threshold", 0.2)
                put("silence_duration_ms", 800)
            }
        }
    }

    fun audio(pcm: ByteString) = realtime("input_audio_buffer.append") { put("audio", pcm.base64()) }
    fun finish() = if (message) task("finish-task") else realtime("session.finish")

    fun accept(text: String): ServerEvent {
        val data = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: malformed()
        return if (message) acceptMessage(data) else acceptRealtime(data)
    }

    private fun acceptMessage(data: JsonObject): ServerEvent {
        val header = data.obj("header")
        if (header.string("task_id") != taskId) return ServerEvent.IGNORE
        return when (header.string("event")) {
            "task-started" -> ServerEvent.READY
            "task-finished" -> ServerEvent.FINISHED
            "task-failed" -> fail(header.value("error_code")?.contentOrNull)
            "result-generated" -> {
                val sentence = data.obj("payload").obj("output").obj("sentence")
                if (sentence.value("heartbeat")?.booleanOrNull == true) return ServerEvent.IGNORE
                val id = sentence.value("sentence_id")?.intOrNull ?: malformed()
                val final = sentence.value("sentence_end")?.booleanOrNull ?: malformed()
                transcript.update(id.toString(), sentence.string("text"), final)
                ServerEvent.UPDATE
            }
            else -> ServerEvent.IGNORE
        }
    }

    private fun acceptRealtime(data: JsonObject): ServerEvent {
        val id = data.value("item_id")?.contentOrNull ?: "anonymous-$anonymousIndex"
        when (data.string("type")) {
            "session.updated" -> return ServerEvent.READY
            "session.finished" -> return ServerEvent.FINISHED
            "error", "${TRANSCRIPTION}failed" -> fail((data["error"] as? JsonObject)?.value("code")?.contentOrNull)
            "${TRANSCRIPTION}text" -> transcript.update(id, data.string("text") + data.value("stash")?.contentOrNull.orEmpty(), false)
            "${TRANSCRIPTION}delta" -> transcript.update(id, data.string("delta"), false, delta = true)
            "${TRANSCRIPTION}completed" -> {
                transcript.update(id, data.string("transcript"), true)
                anonymousIndex++
            }
            else -> return ServerEvent.IGNORE
        }
        return ServerEvent.UPDATE
    }

    private fun JsonObject.obj(key: String) = this[key] as? JsonObject ?: malformed()
    private fun JsonObject.value(key: String) = this[key] as? JsonPrimitive
    private fun JsonObject.string(key: String) = value(key)?.takeIf { it.isString }?.content ?: malformed()
    private fun malformed(): Nothing = throw VoiceException("语音服务返回了无法识别的数据")
    private fun fail(code: String?): Nothing = throw VoiceException(
        when {
            code?.contains("auth", true) == true || code?.contains("apikey", true) == true -> "语音认证失败，请检查百炼 API Key 和地域"
            code?.contains("throttl", true) == true || code?.contains("quota", true) == true -> "语音服务限流或额度不足"
            code?.contains("parameter", true) == true -> "识别参数无效，请检查所选模型和热词"
            code?.contains("model", true) == true -> "语音模型不可用，请检查开通状态或切换模型"
            else -> "语音识别失败，请检查模型权限、余额和配置"
        },
    )

    private companion object { const val TRANSCRIPTION = "conversation.item.input_audio_transcription." }
}

internal const val SAMPLE_RATE = 16_000
internal const val FRAME_BYTES = SAMPLE_RATE * 2 / 10
