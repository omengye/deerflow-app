package com.deerflow.app.data.schedule

import com.deerflow.app.data.waku.*
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScheduleInboxTest {
    private val delivery = ScheduleDelivery(
        id = "occ-123", sourceSessionId = "source", runSessionId = "run",
        scheduleName = "巡检", status = "completed", createdMs = 2_000_000,
        text = "定时任务「巡检」已完成\n\n没有异常",
    )

    private fun thread(id: String = "thread", native: String = "source"): JsonObject =
        WakuProjection.createSession(id, "project", nowMillis = 100_000).updated(
            "provider_cursor" to buildJsonObject { put("provider", "deerFlow"); put("sessionId", native) },
            "messages" to buildJsonArray { add(buildJsonObject {
                put("id", "user-1"); put("role", "user"); put("content", "原问题")
            }) },
            "history_revision" to JsonPrimitive(4),
            "other" to JsonPrimitive("untouched"),
        )

    @Test
    fun phoneOverlayCannotSilenceDesktopAndMergesOnceDesktopSaves() {
        assertEquals("9ce01c0c-f3f9-5056-9084-30d603e008d3", delivery.messageId)
        val original = thread()
        val snapshot = WakuProjection.fromSession(original)
        val extras = ScheduleMessages.extras(snapshot.session, listOf(delivery, delivery))
        val display = WakuProjection.display(snapshot, extras)
        assertEquals(2, display.blocks.size)
        assertEquals("**定时任务「巡检」已完成**\n\n没有异常", display.blocks.last().content)
        assertEquals(delivery.messageId, display.blocks.last().messageId)
        assertEquals(1, snapshot.session.array("messages").size)
        assertEquals(4L, snapshot.session.long("history_revision"))
        assertEquals("untouched", snapshot.session.string("other"))
        val synced = original.updated("messages" to JsonArray(original.array("messages") + extras))
        assertTrue(ScheduleMessages.extras(synced, listOf(delivery)).isEmpty())
        assertEquals(2, WakuProjection.display(WakuProjection.fromSession(synced)).blocks.size)
    }

    @Test
    fun noDeliveryToExecutionSessionOrIncompleteThread() {
        val base = thread()
        for (invalid in listOf(
            thread(native = "run"),
            base.updated("provider_cursor" to JsonNull),
            base.updated("provider" to JsonPrimitive("other")),
            base.updated("detail_loaded" to JsonPrimitive(false)),
        )) assertTrue(ScheduleMessages.extras(invalid, listOf(delivery)).isEmpty())
        assertTrue(ScheduleMessages.busy(base.updated("status" to JsonPrimitive("waiting"))))
        assertTrue(ScheduleMessages.busy(base.updated("queued_messages" to buildJsonArray { add("queued") })))
    }

    @Test
    fun earlierAlertStaysBeforeNewerUserMessages() {
        val base = thread()
        val next = buildJsonObject {
            put("id", "next"); put("created_at", 2100L); put("role", "user"); put("content", "后续追问")
        }
        val updated = base.updated("messages" to JsonArray(base.array("messages") + next))
        val extra = ScheduleMessages.extras(updated, listOf(delivery))
        val state = WakuProjection.display(WakuProjection.fromSession(updated), extra)
        assertEquals(listOf("user-1", delivery.messageId, "next"), state.blocks.map { it.messageId })
        assertEquals(listOf("user-1", delivery.messageId, "next"), state.history.map { it.id })
    }

    @Test
    fun boundedLookupNeverConfusesUnknownCatalogRowsWithMissingSessions() = runTest {
        val index = ScheduleSessionIndex()
        val catalog = (1..10).associate { "chat-$it" to WakuProjection.createSession("chat-$it", "project") }
        var reads = 0
        suspend fun lookup(source: String) = index.find(source, catalog, emptyMap()) { id ->
            reads++
            thread(id, "native-$id")
        }
        assertEquals(ScheduleLookup.Incomplete, lookup("native-chat-10"))
        assertEquals(8, reads)
        assertEquals(ScheduleLookup.Found("chat-10"), lookup("native-chat-10"))
        assertEquals(ScheduleLookup.Missing, lookup("removed"))
        assertEquals(10, reads)
        assertEquals(ScheduleLookup.Found("chat-2"), index.find("source", catalog, mapOf("chat-2" to "source")) { error("No read") })
        assertEquals(ScheduleLookup.Missing, index.find("source", emptyMap(), mapOf("chat-2" to "source")) { error("Deleted") })
    }

    private val task = ScheduleItem(spec = ScheduleSpec(
        id = "sched", name = "早报", notify = ScheduleNotificationTarget(channel = "desktop", conversation = "source"),
    ))
    private fun row(id: String, status: String = "completed", deliveryState: String = "ready") =
        ScheduleOccurrence(id = id, scheduleId = "sched", outcome = ScheduleOutcome("run", status, "任务结果"),
            notification = deliveryState)

    private fun page(vararg rows: ScheduleOccurrence) =
        ScheduleSnapshot(items = listOf(task.copy(last = rows.firstOrNull())), history = rows.toList())

    @Test
    fun initialSyncDoesNotReplayAlertsButFinishingActiveJobsStillAlert() {
        val first = ScheduleJournal.update(null, page(row("active", "running"), row("old")), 1000)
        assertTrue(first.alerts.isEmpty())
        assertEquals(listOf("old"), first.journal.seen)
        val next = ScheduleJournal.update(first.journal, page(row("active"), row("old")), 2000)
        assertEquals(listOf("active"), next.alerts.map { it.id })
        assertEquals("source", next.alerts.single().sourceSessionId)
    }

    @Test
    fun desktopAlreadyReadDoesNotSuppressPhoneAndLateDesktopAckCannotRepeatAlert() {
        val history = page(row("desk", deliveryState = "sent").copy(read = true),
            row("phone"), row("phone"), row("skip", deliveryState = "suppressed"))
        val update = ScheduleJournal.update(ScheduleJournal(), history, 1000)
        assertEquals(listOf("phone", "desk"), update.alerts.map { it.id })
        val changed = page(row("desk"), row("phone", deliveryState = "sent").copy(read = true))
        val repeat = ScheduleJournal.update(update.journal, changed, 2000)
        assertTrue(repeat.alerts.isEmpty())
        assertEquals(update.journal.local, repeat.journal.local)
    }

    @Test
    fun historyOnlyAndOtherChannelsStaySilentAndFallbackDoesNotCreateAChat() {
        val page = page(row("done"))
        for (target in listOf(null, ScheduleNotificationTarget(channel = "wechat"))) {
            val other = page.copy(items = listOf(task.copy(spec = task.spec.copy(notify = target))))
            assertTrue(ScheduleJournal.update(ScheduleJournal(), other, 1000).alerts.isEmpty())
        }
        val general = page.copy(items = listOf(task.copy(spec = task.spec.copy(
            notify = ScheduleNotificationTarget(channel = "desktop", conversation = "desktop")))))
        val update = ScheduleJournal.update(ScheduleJournal(), general, 1000)
        assertEquals("", update.alerts.single().sourceSessionId)
        assertTrue(update.journal.local.isEmpty())
    }

    @Test
    fun removingAChatAlsoRemovesItsLocalContentWithoutReplayingAlerts() {
        val page = page(row("new"))
        val before = ScheduleJournal.update(ScheduleJournal(), page, 2000).journal
        assertEquals(1, before.bySource["source"]?.size)
        val after = before.withoutSource("source")
        assertTrue(after.local.isEmpty())
        val next = ScheduleJournal.update(after, page, 3000)
        assertTrue(next.alerts.isEmpty())
        assertTrue(next.journal.local.isEmpty())
    }

    @Test
    fun persistedDedupeSurvivesWorkerRestartAndIsIsolatedByProfile() {
        val root = Files.createTempDirectory("phone-check").toFile()
        try {
            val phone = ScheduleJournalFile(root, "key-a")
            assertNull(phone.read())
            val checked = ScheduleJournal.update(ScheduleJournal(), page(row("first")), 2000)
            phone.write(checked.journal)
            assertNull(ScheduleJournalFile(root, "key-b").read())
            val reopened = ScheduleJournalFile(root, "key-a").read()
            assertEquals(checked.journal, reopened)
            val update = ScheduleJournal.update(reopened, page(row("second", "needs_attention"), row("first")), 3000)
            assertEquals("second", update.alerts.single().id)
            phone.write(update.journal)
            assertTrue(ScheduleJournal.update(phone.read(), page(row("second"), row("first")), 4000).alerts.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun liveConnectionReadsHistoryOnlyOnChangeAndNeverAcknowledgesDesktop() = runTest {
        val operations = mutableListOf<String>()
        var item = row("new", "running")
        val applied = mutableListOf<ScheduleSnapshot>()
        val inbox = ScheduleInbox(read = { request ->
            val operation = request.string("operation")!!
            operations += operation
            val data = when (operation) {
                "schedule.snapshot" -> ScheduleJson.encodeToJsonElement(page(item))
                "schedule.history" -> ScheduleJson.encodeToJsonElement(listOf(item))
                else -> error("Phone must not write state")
            }
            data to "instance"
        }) { applied += it }
        assertEquals(3000L, inbox.poll())
        inbox.poll()
        item = row("new", deliveryState = "sent").copy(read = true)
        inbox.poll()
        assertEquals(listOf("schedule.snapshot", "schedule.history", "schedule.snapshot",
            "schedule.snapshot", "schedule.history"), operations)
        assertEquals("completed", applied.last().history.single().outcome.status)
    }

    @Test
    fun failedAndMismatchedReadsDoNotAdvanceCheckpoint() = runTest {
        var instance = "wrong"
        var applied = 0
        val inbox = ScheduleInbox(read = { request ->
            if (request.string("operation") == "schedule.snapshot")
                ScheduleJson.encodeToJsonElement(page(row("one"))) to "good"
            else ScheduleJson.encodeToJsonElement(listOf(row("one"))) to instance
        }) { applied++ }
        assertTrue(runCatching { inbox.poll() }.isFailure)
        assertEquals(0, applied)
        instance = "good"
        inbox.poll()
        assertEquals(1, applied)
    }

    @Test
    fun cancelledConnectionCannotApplyAnIncompleteSnapshot() = runTest {
        val inbox = ScheduleInbox(read = {
            if (it.string("operation") == "schedule.history") throw CancellationException("disconnected")
            ScheduleJson.encodeToJsonElement(page(row("one"))) to "instance"
        }) { fail("Must not alert") }
        assertTrue(runCatching { inbox.poll() }.exceptionOrNull() is CancellationException)
    }
}
