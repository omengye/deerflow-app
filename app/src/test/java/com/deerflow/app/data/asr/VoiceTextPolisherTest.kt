package com.deerflow.app.data.asr

import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class VoiceTextPolisherTest {
    private val server = MockWebServer()
    private val settings = AsrSettings(
        enabled = true, apiKey = "asr-only", llmEnabled = true,
        llmBaseUrl = "https://example.org/v1", llmModel = "example", llmKey = "llm-only",
    )
    private val polisher = VoiceTextPolisher(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
    }.build())

    @Before fun setup() = server.start(InetAddress.getByName("127.0.0.1"), 0)
    @After fun shutdown() = server.shutdown()

    @Test fun sendsOnlySpeechTextAndVocabularyUnderIsolatedCredential() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"choices":[{"finish_reason":"stop","message":{"content":"不要删除代码。"}}]}"""))
        val output = polisher.polish(settings.copy(vocabulary = "DeerFlow"), "那个不要删除代码。")
        assertEquals("不要删除代码。", output)
        val sent = server.takeRequest()
        assertEquals("Bearer llm-only", sent.getHeader("Authorization"))
        assertEquals("/v1/chat/completions", sent.path)
        val body = sent.body.readUtf8()
        assertFalse(body.contains("asr-only"))
        val user = Json.parseToJsonElement(body).jsonObject.getValue("messages").jsonArray.last().jsonObject
        val payload = Json.parseToJsonElement(user.getValue("content").jsonPrimitive.content).jsonObject
        assertEquals(setOf("transcript", "vocabulary"), payload.keys)
    }

    @Test fun refusesTruncatedEmptyOrPartialPolish() = runBlocking {
        for (body in listOf(
            """{"choices":[{"finish_reason":"length","message":{"content":"删除"}}]}""",
            """{"choices":[{"finish_reason":"stop","message":{"content":" "}}]}""",
            """{"error":{"message":"confidential"}}""",
        )) {
            server.enqueue(MockResponse().setBody(body))
            val e = runCatching { polisher.polish(settings, "不要删除") }.exceptionOrNull()
            assertTrue(e is VoiceException)
            assertFalse(e!!.message.orEmpty().contains("confidential"))
        }
    }

    @Test fun longInputRetainsAllCharactersAndSplitsAtSentences() {
        val long = "不要修改代码。".repeat(420)
        val segments = VoiceTextPolisher.split(long)
        assertTrue(segments.size >= 3)
        assertTrue(segments.all { it.endsWith("。") })
        assertEquals(long, segments.joinToString(""))
        val surrogate = "1" + "🙂".repeat(1100)
        val split = VoiceTextPolisher.split(surrogate)
        assertFalse(split.any { it.last().isHighSurrogate() || it.first().isLowSurrogate() })
        assertEquals(surrogate, split.joinToString(""))
    }
}
