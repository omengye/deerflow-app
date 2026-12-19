package com.deerflow.app.data.asr

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class AsrProtocolTest {
    private val settings = AsrSettings(enabled = true, apiKey = "test-only-key")

    @Test fun settingsAreIndependentAndCustomPolisherRequiresItsOwnCredential() {
        assertEquals(AsrModel.MESSAGE, settings.model)
        assertFalse(AsrSettings().isReady)
        assertTrue(settings.isReady)
        assertFalse(settings.copy(apiKey = "x\ny").isReady)
        assertFalse(settings.copy(workspaceId = "example.com/").isReady)
        assertEquals("wss://ws-test.cn-beijing.maas.aliyuncs.com/api-ws/v1/inference", settings.copy(workspaceId = "ws-test").socketUrl)
        val custom = settings.copy(llmEnabled = true, llmBaseUrl = "https://example.org/v1")
        assertEquals("", custom.polishKey)
        assertFalse(custom.isReady)
        assertTrue(custom.copy(llmKey = "separate").isReady)
        assertFalse(custom.copy(llmKey = "separate", llmBaseUrl = "http://example.org").isReady)
        assertFalse(custom.copy(llmKey = "separate", llmBaseUrl = "https://u@host").isReady)
        assertEquals(settings.apiKey, settings.copy(llmEnabled = true).polishKey)
        assertFalse(settings.toString().contains(settings.apiKey))
        val persisted = Json.encodeToString(AsrSettings.serializer(), custom)
        assertEquals(custom, Json.decodeFromString(AsrSettings.serializer(), persisted))
    }

    @Test fun glossaryDeduplicatesOnlySendsTargetsAndReplacesOnce() {
        val words = VoiceVocabulary("# a\n// b\nDeerFlow\ndeerflow\n扣得克斯 -> Codex\nfoo => bar\nbar → baz\n坏词 -> \n")
        assertEquals(listOf("DeerFlow", "Codex", "bar", "baz"), words.hotwords)
        assertEquals("检查Codex和bar，baz foobar", words.correct("检查扣得克斯和FOO，bar foobar"))
        assertEquals("拒绝", VoiceVocabulary("接受 -> 拒绝").correct("接受"))
    }

    @Test fun hotwordFilteringDoesNotDisableLocalMappings() {
        val valid = "Human immunodeficiency virus type 1"
        val long = "a b c d e f g h"
        val words = VoiceVocabulary("$valid\n短 -> $long\n" + "中".repeat(16))
        assertEquals(listOf(valid), words.hotwords)
        assertEquals(long, words.correct("短"))
        assertEquals(200, VoiceVocabulary((1..210).joinToString("\n")).hotwords.size)
    }

    @Test fun messageOrdersLateSentencesByNumberWhileRealtimeKeepsArrivalOrder() {
        for (numbered in listOf(true, false)) {
            val transcript = TranscriptAccumulator(numbered)
            transcript.update("10", "后句", final = true)
            transcript.update("2", "前句", final = true)
            assertEquals(if (numbered) "前句后句" else "后句前句", transcript.text)
        }
    }

    @Test fun messageUsesNearFieldTurnsCorrectOptionsAndOnlyAllowsOwnTask() {
        val protocol = AsrProtocol(settings.copy(nativePolish = true, vocabulary = "词语->DeerFlow"), "abc")
        val start = Json.parseToJsonElement(protocol.start()).jsonObject
        assertEquals("run-task", start["header"]!!.jsonObject["action"]!!.jsonPrimitive.content)
        val params = start["payload"]!!.jsonObject["parameters"]!!.jsonObject
        assertEquals("near_meeting_16k", params["vad_model"]!!.jsonPrimitive.content)
        assertEquals("true", params["intermediate_result_enabled"]!!.toString())
        assertEquals("true", params["disfluency_removal_enabled"]!!.toString())
        assertEquals("""{"DeerFlow":4}""", params["vocabulary"].toString())
        assertFalse(protocol.start().contains("词语"))
        assertTrue(protocol.finish().contains("finish-task"))
        assertEquals(ServerEvent.IGNORE, protocol.accept("""{"header":{"task_id":"other","event":"task-finished"}}"""))
        fun sentence(body: String) = protocol.accept(
            """{"header":{"task_id":"abc","event":"result-generated"},"payload":{"output":{"sentence":{$body}}}}""",
        )
        assertEquals(ServerEvent.IGNORE, sentence(""""heartbeat":true"""))
        sentence(""""sentence_id":1,"text":"试试","sentence_end":false""")
        sentence(""""sentence_id":1,"text":"检查","sentence_end":false""")
        sentence(""""sentence_id":2,"text":"代码","sentence_end":true""")
        assertTrue(protocol.transcript.incomplete)
        sentence(""""sentence_id":1,"text":"不要修改","sentence_end":true""")
        sentence(""""sentence_id":1,"text":"迟到","sentence_end":false""")
        assertEquals("不要修改代码", protocol.transcript.text)
        assertFalse(protocol.transcript.incomplete)
    }

    @Test fun realtimePreviewReplacesHypothesesAndKeepsEnglishBoundaries() {
        val protocol = AsrProtocol(settings.copy(model = AsrModel.REALTIME))
        assertTrue(protocol.start().contains("server_vad"))
        assertFalse(protocol.start().contains("corpus"))
        val type = "conversation.item.input_audio_transcription."
        protocol.accept("""{"type":"${type}text","item_id":"1","text":"检查","stash":"删"}""")
        assertEquals("检查删", protocol.transcript.text)
        protocol.accept("""{"type":"${type}completed","item_id":"1","transcript":"检查 DeerFlow"}""")
        protocol.accept("""{"type":"${type}completed","item_id":"1","transcript":"检查 DeerFlow"}""")
        protocol.accept("""{"type":"${type}delta","item_id":"2","delta":"Android"}""")
        assertTrue(protocol.transcript.incomplete)
        assertEquals("检查 DeerFlow Android", protocol.transcript.text)
        protocol.accept("""{"type":"${type}completed","item_id":"2","transcript":"Android。"}""")
        assertEquals("检查 DeerFlow Android。", protocol.transcript.text)
        assertFalse(protocol.transcript.incomplete)
    }

    @Test fun serverErrorsAreRedactedAndBadResponsesFailClosed() {
        val protocol = AsrProtocol(settings.copy(model = AsrModel.REALTIME))
        listOf("{}", "{", """{"type":"error","error":{"message":"${settings.apiKey}"}}""").forEach {
            val error = assertThrows(VoiceException::class.java) { protocol.accept(it) }
            assertFalse(error.message.orEmpty().contains(settings.apiKey))
        }
    }

    @Test fun voiceEditRequiresSameProfileThreadRevisionAndReplacesOnlySelection() {
        val target = VoiceDraft("p|a", 5, "前旧词后", 3, 1)
        assertTrue(target.matches("p|a", 5, "前旧词后"))
        assertFalse(target.matches("p|b", 5, "前旧词后"))
        assertFalse(target.matches("p|a", 6, "前旧词后"))
        assertFalse(target.matches("p|a", 5, "前新词后"))
        assertEquals("前Android后", target.replace("Android"))
        assertEquals(8, target.cursor("Android"))
        val restore = VoiceDraft("p|a", 6, target.replace("Android"), 1, target.cursor("Android"))
        assertEquals("前安卓后", restore.replace("安卓"))
        assertEquals("前文后", VoiceDraft("p|a", 1, "前后", 1, 1).replace("文"))
    }
}
