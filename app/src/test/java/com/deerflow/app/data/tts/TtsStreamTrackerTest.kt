package com.deerflow.app.data.tts

import com.deerflow.app.data.waku.WakuProjection
import com.deerflow.app.domain.BlockKind
import com.deerflow.app.domain.ConversationState
import com.deerflow.app.domain.DisplayBlock
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class TtsStreamTrackerTest {
    private fun assistant(key: String, value: String, turn: String? = "turn", streaming: Boolean = true) =
        DisplayBlock(key, BlockKind.ASSISTANT, "", value, turnId = turn, streaming = streaming)
    private fun state(vararg blocks: DisplayBlock) =
        ConversationState("thread", running = true, blocks = blocks.toList(), activeTurnId = "turn")

    @Test fun automaticReadCrossesToolAndReasoningWithoutReadingTheirContents() {
        var snapshot = WakuProjection.fromSession(WakuProjection.createSession("id", "project"))
        var sequence = 0
        fun event(kind: String, payload: JsonElement = JsonNull): ConversationState {
            snapshot = WakuProjection.reduce(snapshot, buildJsonObject {
                put("sessionId", "id")
                put("runtimeId", "runtime")
                put("epoch", "epoch")
                put("sequence", ++sequence)
                putJsonObject("event") { put("kind", kind); put("payload", payload) }
            })
            return WakuProjection.display(snapshot)
        }
        event("turnStarted")
        val first = event("textDelta", JsonPrimitive("先检查。"))
        val current = first.blocks.last()
        assertNotNull(current.turnId)
        assertEquals(first.activeTurnId, current.turnId)
        assertTrue(current.streaming == true)
        val tracker = TtsStreamTracker(current, auto = true)
        val read = tracker.start(true).toMutableList()
        val tool = event("activity", buildJsonObject { put("kind", "tool"); put("title", "敏感结果") })
        read += tracker.update(tool)
        assertTrue(tracker.open)
        assertTrue(tracker.update(tool).isEmpty())
        read += tracker.update(event("reasoningDelta", JsonPrimitive("内部推理")))
        read += tracker.update(event("textDelta", JsonPrimitive("检查完成。")))
        val done = event("turnFinished", buildJsonObject { put("success", true) })
        read += tracker.update(done)
        assertFalse(tracker.open)
        assertEquals(listOf("先检查。", "检查完成。"), read.map { it.text })
        assertEquals(done.blocks.last().key, read.last().blockKey)
        assertTrue(tracker.update(done).isEmpty())
        assertTrue(tracker.finish().isEmpty())
    }

    @Test fun manualReadFinishesAtTargetEvenIfSeveralUpdatesArriveTogether() {
        val first = assistant("1", "正在")
        val tracker = TtsStreamTracker(first, auto = false)
        assertTrue(tracker.start(true).isEmpty())
        val result = tracker.update(state(first.copy(content = "正在处理。", streaming = false), assistant("2", "另一个消息。")))
        assertEquals("正在处理。", result.single().text)
        assertFalse(tracker.open)
    }

    @Test fun replayedPrefixesAndTemporarilyMissingHistoryNeverRepeatSpokenSegments() {
        val lead = "这是一句已经实际朗读完成的比较长的测试文本。"
        val first = assistant("1", lead)
        val tracker = TtsStreamTracker(first, auto = true)
        assertEquals(lead, tracker.start(true).single().text)
        assertTrue(tracker.update(state()).isEmpty())
        assertTrue(tracker.update(ConversationState("thread")).isEmpty())
        assertTrue(tracker.open)
        assertTrue(tracker.update(state(first.copy(content = "这是"))).isEmpty())
        assertTrue(tracker.update(state(first)).isEmpty())
        val output = tracker.update(state(first.copy(content = lead + "最后一句。", streaming = false)).copy(running = false))
        assertEquals("最后一句。", output.single().text)
        assertFalse(tracker.open)
    }

    @Test fun otherTurnsNewUserAndApprovalNeverExtendThisRead() {
        val first = assistant("1", "只读这一句。")
        for (state in listOf(
            state(first, assistant("other", "另一轮", turn = "other")).copy(activeTurnId = "other"),
            state(first).copy(waitingForInput = true),
            state(first, first.copy(kind = BlockKind.USER, key = "u"), assistant("reply", "不可朗读")).copy(running = false),
        )) {
            val tracker = TtsStreamTracker(first, auto = true)
            val spoken = tracker.start(true) + tracker.update(state)
            assertFalse(tracker.open)
            assertEquals("只读这一句。", spoken.single().text)
        }
    }

    @Test fun missingTurnIdFallsBackToOneMessageAndFlushIsIdempotent() {
        val first = assistant("old", "短句。", turn = null)
        val tracker = TtsStreamTracker(first, auto = true)
        tracker.start(true)
        assertEquals("短句。", tracker.finish().single().text)
        assertTrue(tracker.finish().isEmpty())
        assertTrue(tracker.update(state(first, assistant("new", "下一段", turn = null))).isEmpty())
    }

    @Test fun fullyGeneratedTextDoesNotWaitForConnectionOrReadCode() {
        val block = assistant("1", "朗读正文。\n```\nsecret\n```", streaming = false)
        val tracker = TtsStreamTracker(block, auto = false)
        assertEquals("朗读正文。", tracker.start(false).single().text)
        assertFalse(tracker.open)
    }
}
