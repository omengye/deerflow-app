package com.deerflow.app.data.tts

import java.net.InetAddress
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TtsClientTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `sends expected headers and payload and caches mp3 response`() = runTest {
        val mp3Bytes = byteArrayOf(0x49, 0x44, 0x33, 0x03, 0x00, 0x01, 0x02, 0x03)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/mpeg")
                .setBody(okio.Buffer().write(mp3Bytes)),
        )

        val cache = TtsAudioCache(tempFolder.newFolder("tts-cache"))
        val client = TtsClient(cache)
        val settings = TtsSettings(
            enabled = true,
            endpoint = "http://127.0.0.1:${server.port}/v1/tts",
            apiKey = "dummy-fish-key",
            model = "s2.1-pro-free",
            referenceId = "voice-ref-42",
        )

        val file1 = client.synthesizeToFile(settings, "你好，测试语音合成。")
        assertArrayEquals(mp3Bytes, file1.readBytes())
        assertEquals(1, server.requestCount)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("Bearer dummy-fish-key", recorded.getHeader("Authorization"))
        assertEquals("s2.1-pro-free", recorded.getHeader("model"))
        val bodyJson = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals("你好，测试语音合成。", bodyJson["text"]!!.jsonPrimitive.content)
        assertEquals("mp3", bodyJson["format"]!!.jsonPrimitive.content)
        assertEquals("voice-ref-42", bodyJson["reference_id"]!!.jsonPrimitive.content)

        // Second identical request should hit disk cache without calling server
        val file2 = client.synthesizeToFile(settings, "你好，测试语音合成。")
        assertEquals(file1.absolutePath, file2.absolutePath)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `omits reference_id when blank and maps http errors`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(MockResponse().setResponseCode(429))

        val cache = TtsAudioCache(tempFolder.newFolder("tts-cache-err"))
        val client = TtsClient(cache, rateLimitRetryDelayMillis = 0L)
        val settings = TtsSettings(
            enabled = true,
            endpoint = "http://127.0.0.1:${server.port}/v1/tts",
            apiKey = "dummy-fish-key",
            model = "s2.1-pro-free",
            referenceId = "",
        )

        val err401 = runCatching { client.synthesizeToFile(settings, "第一句测试。") }.exceptionOrNull()
        assertTrue(err401 is TtsException)
        assertTrue(err401!!.message!!.contains("API Key"))

        val recorded = server.takeRequest()
        val bodyJson = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertFalse(bodyJson.containsKey("reference_id"))

        val err429 = runCatching { client.synthesizeToFile(settings, "第二句测试。") }.exceptionOrNull()
        assertTrue(err429 is TtsException)
        assertTrue(err429!!.message!!.contains("频繁"))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `retries once on 429 and succeeds when second attempt returns audio`() = runTest {
        val mp3Bytes = byteArrayOf(0x49, 0x44, 0x33, 0x04, 0x05)
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/mpeg")
                .setBody(okio.Buffer().write(mp3Bytes)),
        )

        val cache = TtsAudioCache(tempFolder.newFolder("tts-cache-retry"))
        val client = TtsClient(cache, rateLimitRetryDelayMillis = 0L)
        val settings = TtsSettings(
            enabled = true,
            endpoint = "http://127.0.0.1:${server.port}/v1/tts",
            apiKey = "dummy-fish-key",
            model = "s2.1-pro-free",
        )

        val file = client.synthesizeToFile(settings, "限流重试测试。")
        assertArrayEquals(mp3Bytes, file.readBytes())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `MiniMax posts nested settings and caches decoded audio separately from Fish`() = runTest {
        val voiceId = "Chinese (Mandarin)_Warm_Girl"
        val draft = miniMaxSettings().copy(referenceId = voiceId).normalized()
        assertNull(draft.validationError)
        val serialized = Json.encodeToString(TtsSettings.serializer(), draft)
        val settings = Json.decodeFromString(TtsSettings.serializer(), serialized)
        assertEquals(voiceId, settings.referenceId)
        val text = "现在开始朗读。"
        val cache = TtsAudioCache(tempFolder.newFolder())
        val client = TtsClient(cache)
        val fishKey = cache.cacheKey(settings.copy(provider = TtsProvider.FISH_AUDIO), text)
        cache.put(fishKey, byteArrayOf(1, 2, 3))
        server.enqueue(miniMaxJson("""{"base_resp":{"status_code":0},"data":{"audio":"494433aB","status":2},"extra_info":{}}"""))

        val file = client.synthesizeToFile(settings, text)
        val expected = byteArrayOf(0x49, 0x44, 0x33, 0xab.toByte())
        assertArrayEquals(expected, file.readBytes())
        assertEquals(file, client.synthesizeToFile(settings, text))
        assertEquals(1, server.requestCount)
        val recorded = server.takeRequest()
        assertEquals("/v1/t2a_v2", recorded.path)
        assertEquals("POST", recorded.method)
        assertEquals("Bearer minimax-test-key", recorded.getHeader("Authorization"))
        assertNull(recorded.getHeader("model"))
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals(text, body["text"]!!.jsonPrimitive.content)
        assertEquals(settings.model, body["model"]!!.jsonPrimitive.content)
        assertEquals("false", body["stream"].toString())
        assertEquals("hex", body["output_format"]!!.jsonPrimitive.content)
        assertEquals(voiceId, body["voice_setting"]!!.jsonObject["voice_id"]!!.jsonPrimitive.content)
        assertEquals("mp3", body["audio_setting"]!!.jsonObject["format"]!!.jsonPrimitive.content)
        assertFalse(body.containsKey("reference_id"))
    }

    @Test
    fun `MiniMax retries a business rate limit and writes preview audio`() = runTest {
        val cache = TtsAudioCache(tempFolder.newFolder())
        val client = TtsClient(cache, rateLimitRetryDelayMillis = 0L)
        server.enqueue(miniMaxJson("""{"base_resp":{"status_code":1002,"status_msg":"rate limit"},"data":null}"""))
        server.enqueue(miniMaxJson("""{"base_resp":{"status_code":0},"data":{"audio":"494433"}}"""))
        val file = client.synthesizeToFile(miniMaxSettings(), "试听。", useCache = false)
        assertArrayEquals(byteArrayOf(0x49, 0x44, 0x33), file.readBytes())
        assertEquals(2, server.requestCount)
        assertEquals(0L, cache.totalSizeBytes())
    }

    @Test
    fun `MiniMax rejects business errors and incomplete or malformed data without caching`() = runTest {
        val cache = TtsAudioCache(tempFolder.newFolder())
        val client = TtsClient(cache)
        val cases = listOf(
            """{"base_resp":{"status_code":1004},"data":{"audio":"4944"}}""" to "API Key",
            """{"base_resp":{"status_code":0},"data":null}""" to "音频数据",
            """{"base_resp":{"status_code":0},"data":{"audio":"4944","status":1}}""" to "完整音频",
            """{"base_resp":{"status_code":0},"data":{"audio":"4a3"}}""" to "音频编码",
            """{"base_resp":{"status_code":0},"data":{"audio":"zz"}}""" to "音频编码",
            """{"data":{"audio":"4944"}}""" to "响应格式",
            "invalid JSON" to "响应格式",
        )
        for ((body, expectedMessage) in cases) {
            server.enqueue(miniMaxJson(body))
            val error = runCatching { client.synthesizeToFile(miniMaxSettings(), "测试失败。") }.exceptionOrNull()
            assertTrue(error is TtsException)
            assertTrue(error!!.message.orEmpty(), error.message.orEmpty().contains(expectedMessage))
        }
        assertEquals(cases.size, server.requestCount)
        assertEquals(0L, cache.totalSizeBytes())
    }

    private fun miniMaxSettings() = TtsSettings(
        enabled = true,
        provider = TtsProvider.MINIMAX,
        endpoint = "http://127.0.0.1:${server.port}/v1/t2a_v2",
        apiKey = "minimax-test-key",
        model = "speech-2.8-turbo",
        referenceId = "male-qn-qingse",
    )

    private fun miniMaxJson(body: String): MockResponse = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    @Test
    fun `cache trims oldest files beyond maxBytes`() {
        val dir = tempFolder.newFolder("tts-lru")
        val cache = TtsAudioCache(dir, maxBytes = 10L)
        val f1 = cache.put("k1", ByteArray(6) { 1 })
        f1.setLastModified(1_000L)
        val f2 = cache.put("k2", ByteArray(6) { 2 })
        f2.setLastModified(2_000L)

        assertFalse(f1.exists())
        assertTrue(f2.exists())
        assertEquals(6L, cache.totalSizeBytes())
    }
}
