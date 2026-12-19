package com.deerflow.app.data.tts

import java.net.URI
import kotlinx.serialization.Serializable

@Serializable
enum class TtsProvider(
    val displayName: String,
    val defaultEndpoint: String,
    val defaultModel: String,
    val defaultVoiceId: String,
) {
    FISH_AUDIO("Fish Audio", TtsSettings.DEFAULT_ENDPOINT, TtsSettings.DEFAULT_MODEL, ""),
    MINIMAX("MiniMax Audio", "https://api.minimax.cn/v1/t2a_v2", "speech-2.8-turbo", "male-qn-qingse"),
}

@Serializable
data class TtsProviderProfile(
    val endpoint: String,
    val apiKey: String,
    val model: String,
    val referenceId: String,
) {
    override fun toString(): String = "TtsProviderProfile(hasKey=${apiKey.isNotBlank()})"
}

/** Flat fields describe the active provider. Older settings contain only these fields and use Fish Audio. */
@Serializable
data class TtsSettings(
    val enabled: Boolean = false,
    val provider: TtsProvider = TtsProvider.FISH_AUDIO,
    val endpoint: String = provider.defaultEndpoint,
    val apiKey: String = "",
    val model: String = provider.defaultModel,
    val referenceId: String = provider.defaultVoiceId,
    private val savedProfiles: Map<TtsProvider, TtsProviderProfile> = emptyMap(),
    val backgroundPlayback: Boolean = true,
) {
    private val activeProfile get() = TtsProviderProfile(endpoint, apiKey, model, referenceId)

    fun withProvider(provider: TtsProvider): TtsSettings {
        if (provider == this.provider) return this
        val next = savedProfiles[provider] ?: provider.defaultProfile()
        val profiles = (savedProfiles - provider).toMutableMap()
        val previous = normalized().activeProfile
        if (previous != this.provider.defaultProfile()) profiles[this.provider] = previous
        return copy(
            provider = provider,
            endpoint = next.endpoint,
            apiKey = next.apiKey,
            model = next.model,
            referenceId = next.referenceId,
            savedProfiles = profiles,
        )
    }

    /** Include inactive profiles in exports even if the current provider is unconfigured. */
    val hasSavedConfiguration: Boolean
        get() = enabled || !backgroundPlayback || provider != TtsProvider.FISH_AUDIO ||
            savedProfiles.isNotEmpty() || activeProfile != provider.defaultProfile()

    fun normalized(): TtsSettings = copy(
        endpoint = endpoint.trim(),
        apiKey = apiKey.trim(),
        model = model.trim(),
        referenceId = referenceId.trim(),
    )

    /** Validation error required before calling the selected TTS endpoint. */
    val connectionValidationError: String?
        get() {
            endpointValidationError(endpoint, provider)?.let { return it }
            val trimmedKey = apiKey.trim()
            if (trimmedKey.isEmpty()) return "请输入 ${provider.displayName} API Key"
            if (!isAsciiToken(trimmedKey)) return "API Key 包含无效字符或空白"

            val trimmedModel = model.trim()
            if (trimmedModel.isEmpty()) return "请输入语音模型名称"
            if (!isAsciiToken(trimmedModel)) return "模型名称包含无效字符或空白"

            val trimmedRef = referenceId.trim()
            when (provider) {
                TtsProvider.MINIMAX -> {
                    if (trimmedRef.isEmpty()) return "请输入 MiniMax 音色 ID"
                    if (trimmedRef.any { it.isISOControl() || (it.isWhitespace() && it != ' ') }) {
                        return "MiniMax 音色 ID 包含无效空白或控制字符"
                    }
                }
                TtsProvider.FISH_AUDIO -> {
                    if (trimmedRef.isNotEmpty() && !isAsciiToken(trimmedRef)) {
                        return "音色 ID 包含无效字符或空白"
                    }
                }
            }
            return null
        }

    /** Validation error required before persisting settings. */
    val validationError: String?
        get() = if (enabled) {
            connectionValidationError
        } else {
            val trimmedEndpoint = endpoint.trim()
            if (trimmedEndpoint.isNotEmpty()) endpointValidationError(trimmedEndpoint, provider) else null
        }

    val isConfigured: Boolean get() = connectionValidationError == null

    val isReady: Boolean get() = enabled && isConfigured

    fun summaryLabel(): String = when {
        !isConfigured -> "未配置"
        !enabled -> "已关闭"
        else -> "已开启"
    }

    override fun toString(): String =
        "TtsSettings(enabled=$enabled, provider=$provider, configured=$isConfigured)"

    companion object {
        const val DEFAULT_ENDPOINT = "https://api.fish.audio/v1/tts"
        const val DEFAULT_MODEL = "s2.1-pro-free"
        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "10.0.2.2")

        private fun isAsciiToken(value: String): Boolean =
            value.isNotEmpty() && value.all { it.code in 33..126 }

        private fun TtsProvider.defaultProfile() = TtsProviderProfile(defaultEndpoint, "", defaultModel, defaultVoiceId)

        private fun endpointValidationError(rawEndpoint: String, provider: TtsProvider): String? {
            val trimmed = rawEndpoint.trim()
            if (trimmed.isEmpty()) return "请输入 TTS 服务地址"
            val uri = runCatching { URI(trimmed) }.getOrNull()
                ?: return "请输入有效的 TTS 服务地址，例如 ${provider.defaultEndpoint}"
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            if (host.isNullOrBlank() || uri.userInfo != null || uri.fragment != null) {
                return "请输入有效的 TTS 服务地址，例如 ${provider.defaultEndpoint}"
            }
            val validScheme = scheme == "https" || (scheme == "http" && host in LOOPBACK_HOSTS)
            if (!validScheme) {
                return "TTS 服务地址必须使用 HTTPS（仅本机调试支持 HTTP）"
            }
            return null
        }
    }
}
