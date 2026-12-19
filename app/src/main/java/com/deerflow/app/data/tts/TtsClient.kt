package com.deerflow.app.data.tts

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

class TtsException(
    message: String,
    cause: Throwable? = null,
    internal val isRateLimited: Boolean = false,
    internal val isNetworkFailure: Boolean = false,
) : Exception(message, cause)

@Serializable
private data class MiniMaxResponse(
    @SerialName("base_resp") val status: Status,
    val data: AudioData? = null,
) {
    @Serializable
    data class Status(
        @SerialName("status_code") val code: Int,
        @SerialName("status_msg") val message: String? = null,
    )

    @Serializable
    data class AudioData(val audio: String? = null, val status: Int? = null)
}

/**
 * Synthesizes one segment using the selected speech provider.
 * Uses its own [OkHttpClient] instance and never attaches Waku gateway credentials.
 */
class TtsClient(
    private val cache: TtsAudioCache,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val rateLimitRetryDelayMillis: Long = DEFAULT_RATE_LIMIT_RETRY_DELAY_MS,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun synthesizeToFile(
        settings: TtsSettings,
        text: String,
        useCache: Boolean = true,
    ): File = withContext(Dispatchers.IO) {
        val normalized = settings.normalized()
        normalized.connectionValidationError?.let { throw TtsException(it) }
        val cleanText = text.trim()
        if (cleanText.isEmpty()) throw TtsException("朗读内容为空")

        val key = cache.cacheKey(normalized, cleanText)
        if (useCache) {
            cache.get(key)?.let { return@withContext it }
        }

        val request = buildRequest(normalized, cleanText)
        val bytes = try {
            executeRequest(request, normalized.provider)
        } catch (error: TtsException) {
            if (!error.isRateLimited) throw error
            if (rateLimitRetryDelayMillis > 0L) delay(rateLimitRetryDelayMillis)
            executeRequest(request, normalized.provider)
        }
        if (useCache) {
            cache.put(key, bytes)
        } else {
            cache.writePreviewTemp(bytes)
        }
    }

    private fun buildRequest(settings: TtsSettings, text: String): Request {
        val request = Request.Builder()
            .url(settings.endpoint)
            .header("Authorization", "Bearer ${settings.apiKey}")
        val payload = buildJsonObject {
            put("text", text)
            when (settings.provider) {
                TtsProvider.FISH_AUDIO -> {
                    request.header("model", settings.model)
                    put("format", "mp3")
                    if (settings.referenceId.isNotEmpty()) put("reference_id", settings.referenceId)
                }
                TtsProvider.MINIMAX -> {
                    put("model", settings.model)
                    put("stream", false)
                    put("output_format", "hex")
                    putJsonObject("voice_setting") { put("voice_id", settings.referenceId) }
                    putJsonObject("audio_setting") { put("format", "mp3") }
                }
            }
        }
        return request.post(payload.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
    }

    private suspend fun executeRequest(
        request: Request,
        provider: TtsProvider,
    ): ByteArray = suspendCancellableCoroutine { continuation ->
        val call = httpClient.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isActive) return
                val message = if (call.isCanceled()) "语音合成已取消" else "语音服务连接失败：${e.message ?: "网络异常"}"
                continuation.resumeWithException(TtsException(message, e, isNetworkFailure = !call.isCanceled() && e !is javax.net.ssl.SSLException))
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { res ->
                    if (!continuation.isActive) return
                    try {
                        if (!res.isSuccessful) {
                            throw TtsException(mapHttpError(res.code), isRateLimited = res.code == 429)
                        }
                        val audio = when (provider) {
                            TtsProvider.FISH_AUDIO -> readFishAudio(res)
                            TtsProvider.MINIMAX -> readMiniMaxAudio(res)
                        }
                        continuation.resume(audio)
                    } catch (error: TtsException) {
                        continuation.resumeWithException(error)
                    } catch (error: IOException) {
                        continuation.resumeWithException(TtsException("读取语音服务响应失败", error, isNetworkFailure = true))
                    }
                }
            }
        })
    }

    private fun readFishAudio(response: Response): ByteArray {
        if (response.header("Content-Type").orEmpty().startsWith("application/json", ignoreCase = true)) {
            throw TtsException("语音服务返回异常响应（非音频格式）")
        }
        val audio = response.body?.bytes()
        if (audio == null || audio.isEmpty()) throw TtsException("语音服务未返回音频数据")
        return audio
    }

    private fun readMiniMaxAudio(response: Response): ByteArray {
        val result = try {
            json.decodeFromString<MiniMaxResponse>(response.body?.string().orEmpty())
        } catch (error: SerializationException) {
            throw TtsException("MiniMax 返回的语音响应格式无效", error)
        }
        val code = result.status.code
        if (code != 0) {
            val message = when (code) {
                1002, 1039 -> "语音合成请求过于频繁，请稍后再试"
                1004 -> "API Key 无效或无权访问，请检查语音设置"
                1008 -> "MiniMax 账户余额不足"
                else -> result.status.message?.takeIf { it.isNotBlank() } ?: "语音合成失败"
            }
            throw TtsException("MiniMax（$code）：$message", isRateLimited = code == 1002 || code == 1039)
        }
        val data = result.data
        val hex = data?.audio
        if (hex.isNullOrEmpty()) throw TtsException("MiniMax 未返回音频数据")
        if (data?.status != null && data.status != 2) throw TtsException("MiniMax 未返回完整音频")
        return try {
            hex.hexToByteArray()
        } catch (error: IllegalArgumentException) {
            throw TtsException("MiniMax 返回的音频编码无效", error)
        }
    }

    private fun mapHttpError(code: Int): String = when (code) {
        401, 403 -> "API Key 无效或无权访问，请检查语音设置"
        402 -> "语音服务账户余额或免费额度不足"
        429 -> "语音合成请求过于频繁，请稍后再试"
        400, 422 -> "语音参数无效（请检查模型或音色 ID）"
        in 500..599 -> "语音服务暂时不可用（HTTP $code）"
        else -> "语音合成失败（HTTP $code）"
    }

    companion object {
        private const val DEFAULT_RATE_LIMIT_RETRY_DELAY_MS = 800L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
