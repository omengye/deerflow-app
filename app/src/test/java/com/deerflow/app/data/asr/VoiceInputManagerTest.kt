package com.deerflow.app.data.asr

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class VoiceInputManagerTest {
    private val settings = AsrSettings(enabled = true, apiKey = "test", llmEnabled = true)
    private val capture = AudioCapture { stop, frame ->
        frame(ByteArray(FRAME_BYTES) { 12 })
        stop.await()
        frame(ByteArray(2))
    }
    private val recognize = SpeechRecognizer { _, frames, ready, preview ->
        ready()
        check(frames.receive().size == FRAME_BYTES)
        preview("不要修改")
        check(frames.receive().size == 2)
        check(frames.receiveCatching().isClosed)
        "不要修改那个代码。"
    }

    @Test fun finishWaitsForTailInsertsOnceAndKeepsOriginal() = runBlocking {
        val manager = VoiceInputManager(this, capture, recognize) { _, raw -> raw.replace("那个", "") }
        val results = mutableListOf<VoiceResult>()
        manager.start(settings, results::add)
        manager.start(settings, results::add)
        val live = withTimeout(3000) { manager.state.first { it.preview.isNotEmpty() } }
        assertEquals(100L, live.elapsedMs)
        assertEquals(VoicePhase.RECORDING, live.phase)
        assertTrue(live.levels.single() > 0)
        assertTrue(results.isEmpty())
        manager.finish()
        manager.finish()
        val result = withTimeout(3000) { manager.state.first { it.result != null }.result!! }
        assertEquals("不要修改代码。", results.single().text)
        assertEquals("不要修改那个代码。", result.raw)
        assertTrue(result.inserted)
        assertNull(result.notice)
    }

    @Test fun failedPolishFallsBackAsOneWholeAndDoesNotLogInput() = runBlocking {
        val manager = VoiceInputManager(this, capture, recognize) { _, _ -> error("private diagnostics") }
        manager.start(settings) { true }
        withTimeout(3000) { manager.state.first { it.preview.isNotEmpty() } }
        manager.finish()
        val result = withTimeout(3000) { manager.state.first { it.result != null }.result!! }
        assertEquals(result.raw, result.text)
        assertTrue(result.inserted)
        assertTrue(result.notice!!.contains("原文"))
        assertFalse(result.notice.contains("private"))
        assertFalse(result.toString().contains("代码"))
    }

    @Test fun noLlmDoesNotBypassLocalCorrectionAndConflictNeedsManualInsert() = runBlocking {
        val manager = VoiceInputManager(this, capture, recognize) { _, _ -> error("no LLM expected") }
        manager.start(settings.copy(llmEnabled = false, vocabulary = "那个代码 -> Kotlin 代码")) { false }
        withTimeout(3000) { manager.state.first { it.preview.isNotEmpty() } }
        manager.finish()
        val result = withTimeout(3000) { manager.state.first { it.result != null }.result!! }
        assertEquals("不要修改Kotlin 代码。", result.text)
        assertFalse(result.inserted)
        manager.markInserted()
        assertTrue(manager.state.value.result!!.inserted)
    }

    @Test fun connectionLossOnlyOffersUnconfirmedTextAndReleasesRecorder() = runBlocking {
        val released = CompletableDeferred<Unit>()
        val mic = AudioCapture { _, frame ->
            try { frame(ByteArray(4)); awaitCancellation() }
            finally { released.complete(Unit) }
        }
        val service = SpeechRecognizer { _, frames, _, preview ->
            frames.receive()
            preview("部分")
            throw VoiceException("已断开")
        }
        val manager = VoiceInputManager(this, mic, service)
        manager.start(settings) { error("must not insert") }
        val result = withTimeout(3000) { manager.state.first { it.result != null }.result!! }
        assertTrue(released.isCompleted)
        assertEquals("部分", result.raw)
        assertTrue(result.incomplete && !result.inserted)
    }

    @Test fun cancellationAndRestartInvalidateLateCallbacks() = runBlocking {
        val generation = AtomicInteger()
        val service = SpeechRecognizer { _, frames, ready, preview ->
            ready()
            val count = generation.incrementAndGet()
            frames.receive()
            preview("录音$count")
            try { awaitCancellation() }
            finally { preview("旧回调$count") }
        }
        val manager = VoiceInputManager(this, capture, service)
        manager.start(settings) { error("must not insert") }
        withTimeout(3000) { manager.state.first { it.preview == "录音1" } }
        manager.cancel()
        manager.start(settings) { error("must not insert") }
        withTimeout(3000) { manager.state.first { it.preview == "录音2" } }
        manager.interrupt()
        assertEquals("录音2", manager.state.value.result?.raw)
        assertFalse(manager.state.value.active)
    }

    @Test fun hidingPreviewStillAllowsReviewAfterInterruption() = runBlocking {
        val manager = VoiceInputManager(this, capture, recognize)
        manager.start(settings.copy(showPreview = false)) { error("must not insert") }
        val live = withTimeout(3000) { manager.state.first { it.transcript.isNotEmpty() } }
        assertEquals("", live.preview)
        manager.interrupt()
        val result = manager.state.value.result!!
        assertEquals("不要修改", result.text)
        assertTrue(result.incomplete && !result.inserted)
    }

    @Test fun stoppingPolishOffersCompleteRawForManualInsertion() = runBlocking {
        val manager = VoiceInputManager(this, capture, recognize) { _, _ -> awaitCancellation() }
        manager.start(settings.copy(showPreview = false)) { error("must not insert") }
        withTimeout(3000) { manager.state.first { it.transcript.isNotEmpty() } }
        manager.finish()
        withTimeout(3000) { manager.state.first { it.phase == VoicePhase.POLISHING } }
        manager.interrupt()
        val result = manager.state.value.result!!
        assertEquals("不要修改那个代码。", result.raw)
        assertEquals(result.raw, result.text)
        assertFalse(result.incomplete || result.inserted)
    }

    @Test fun cancellationWhilePolishingDoesNotInsert() = runBlocking {
        val cancelled = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val manager = VoiceInputManager(this, capture, recognize) { _, _ ->
            try { started.complete(Unit); awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        manager.start(settings) { error("must not insert") }
        withTimeout(3000) { manager.state.first { it.preview.isNotEmpty() } }
        manager.finish()
        withTimeout(3000) { started.await() }
        manager.cancel()
        withTimeout(3000) { cancelled.await() }
        assertEquals(VoiceInputState(), manager.state.value)
    }

    @Test fun captureErrorStopsBlockedRecognitionAndHidesExceptionDetails() = runBlocking {
        val manager = VoiceInputManager(this,
            AudioCapture { _, _ -> throw IllegalStateException("sensitive detail") },
            SpeechRecognizer { _, _, _, _ -> awaitCancellation() },
        )
        manager.start(settings)
        val result = withTimeout(3000) { manager.state.first { it.result != null }.result!! }
        assertFalse(result.notice.orEmpty().contains("sensitive"))
        assertTrue(result.incomplete)
    }
}
