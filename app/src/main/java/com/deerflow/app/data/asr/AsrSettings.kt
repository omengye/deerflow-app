package com.deerflow.app.data.asr

import java.util.Locale
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
enum class AsrModel(val id: String, val label: String) {
    MESSAGE("qwen-audio-3.1-asr-flash-message", "Qwen Audio 3.1 · Message"),
    REALTIME("qwen3-asr-flash-realtime", "Qwen3 ASR · Realtime"),
}

@Serializable
data class AsrSettings(
    val enabled: Boolean = false,
    val model: AsrModel = AsrModel.MESSAGE,
    val apiKey: String = "",
    val workspaceId: String = "",
    val showPreview: Boolean = true,
    val nativePolish: Boolean = false,
    val vocabulary: String = "",
    val llmEnabled: Boolean = false,
    val llmBaseUrl: String = BAILIAN_BASE,
    val llmModel: String = "qwen-flash",
    val llmKey: String = "",
) {
    fun normalized() = copy(
        apiKey = apiKey.trim(), workspaceId = workspaceId.trim(), vocabulary = vocabulary.trim(),
        llmBaseUrl = llmBaseUrl.trim().trimEnd('/'), llmModel = llmModel.trim(), llmKey = llmKey.trim(),
    )

    val socketUrl: String get() {
        val host = if (workspaceId.isEmpty()) "dashscope.aliyuncs.com" else "$workspaceId.cn-beijing.maas.aliyuncs.com"
        val path = if (model == AsrModel.MESSAGE) "inference" else "realtime?model=${model.id}"
        return "wss://$host/api-ws/v1/$path"
    }

    // A custom provider must never inherit the speech credential.
    val polishKey: String get() = llmKey.ifEmpty { if (llmBaseUrl == BAILIAN_BASE) apiKey else "" }

    val validationError: String? get() {
        if (workspaceId.isNotEmpty() && !workspaceId.matches(Regex("[a-zA-Z0-9-]{1,63}"))) return "请检查北京地域业务空间 ID"
        if (apiKey.isNotEmpty() && !validToken(apiKey)) return "百炼 API Key 格式无效"
        if (enabled && apiKey.isBlank()) return "请输入百炼 API Key"
        if (vocabulary.length > 8_000) return "词表最多支持 8000 个字符"
        if (llmEnabled && enabled) {
            val url = llmBaseUrl.toHttpUrlOrNull()
            if (url == null || !url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.query != null || url.fragment != null
            ) return "请填写 HTTPS 兼容接口根地址，不含账号、查询参数或片段"
            if (!validToken(llmModel)) return "请填写整理模型名称"
            if (!validToken(polishKey)) return "请填写此整理服务的独立 API Key"
        }
        return null
    }

    val isReady get() = enabled && validationError == null
    override fun toString() = "AsrSettings(enabled=$enabled, model=$model)"

    companion object {
        const val BAILIAN_BASE = "https://dashscope.aliyuncs.com/compatible-mode/v1"
        private fun validToken(text: String) = text.isNotEmpty() && text.all { it.code in 33..126 }
    }
}

/** A mapping only sends its target as a hotword. Corrections are applied once, never cascaded. */
class VoiceVocabulary(source: String) {
    private val mappings = linkedMapOf<String, String>()
    val terms: List<String> = source.lineSequence().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith('#') && !it.startsWith("//") }
        .mapNotNull { line ->
            val pair = line.split("->", "=>", "→", limit = 2).map { it.trim() }
            if (pair.any { it.isBlank() }) return@mapNotNull null
            if (pair.size == 2) mappings[pair.first().lowercase(Locale.ROOT)] = pair.last()
            pair.last()
        }.distinctBy { it.lowercase(Locale.ROOT) }.toList()

    val hotwords get() = terms.asSequence().filter { word ->
        val validLength = if (word.all { it.code < 128 }) word.count { it == ' ' } < 7 else word.length <= 15
        validLength && word.all { it.isLetterOrDigit() || it in " -." }
    }.take(200).toList()

    fun correct(raw: String): String {
        if (mappings.isEmpty()) return raw
        fun Char.isWord() = code < 128 && (isLetterOrDigit() || this == '_')
        val pattern = mappings.keys.sortedByDescending { it.length }.joinToString("|") {
            val left = if (it.first().isWord()) "(?<![a-zA-Z0-9_])" else ""
            val right = if (it.last().isWord()) "(?![a-zA-Z0-9_])" else ""
            left + Regex.escape(it) + right
        }
        return Regex(pattern, RegexOption.IGNORE_CASE).replace(raw) {
            mappings[it.value.lowercase(Locale.ROOT)] ?: it.value
        }
    }
}
