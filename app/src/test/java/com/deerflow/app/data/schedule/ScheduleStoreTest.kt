package com.deerflow.app.data.schedule

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleStoreTest {
    private class FakeScheduleService : ScheduleService {
        override val profileKey = "profile"
        var snapshot = ScheduleSnapshot(
            items = listOf(
                ScheduleItem(
                    spec = ScheduleSpec(
                        id = "sch-1",
                        name = "Daily Brief",
                        workspace = "/workspaces",
                        prompt = "Check updates",
                        kind = "cron",
                        cron = "0 9 * * *",
                        timezone = "Asia/Shanghai",
                        approval = "allow_always",
                    ),
                    paused = false,
                    revision = 1L,
                    nextLocal = "2026-12-11T09:00:00+08:00",
                ),
            ),
            status = SchedulerStatus(running = true, rescheduleVersion = 1),
            history = listOf(
                ScheduleOccurrence(
                    id = "occ-1",
                    scheduleId = "sch-1",
                    due = "2026-12-10T01:00:00Z",
                    outcome = ScheduleOutcome(
                        sessionId = "sess-1",
                        status = "completed",
                        text = "Summary done",
                    ),
                    read = false,
                ),
            ),
            instanceId = "inst-1",
        )

        var pollGate: CompletableDeferred<Unit>? = null
        var mutationFailure: Throwable? = null
        var createdCount = 0
        var createdSpec: JsonObject? = null
        var ackedIds = mutableListOf<String>()

        override suspend fun loadPage(historyScheduleId: String): ScheduleSnapshot {
            pollGate?.await()
            val filteredHistory = if (historyScheduleId.isBlank()) {
                snapshot.history
            } else {
                snapshot.history.filter { it.scheduleId == historyScheduleId }
            }
            return snapshot.copy(history = filteredHistory)
        }

        override suspend fun preview(timing: JsonObject, expectedInstanceId: String?): SchedulePreview =
            SchedulePreview(next = "2026-12-11T01:00:00Z", nextLocal = "2026-12-11T09:00:00+08:00")

        override suspend fun create(spec: JsonObject, expectedInstanceId: String?): ScheduleItem {
            mutationFailure?.let { throw it }
            createdCount++
            createdSpec = spec
            val item = ScheduleItem(
                spec = ScheduleSpec(
                    id = "sch-2",
                    name = "New Task",
                    workspace = "/workspaces",
                    prompt = "Run report",
                    kind = "interval",
                    everySeconds = 3600,
                    timezone = "Asia/Shanghai",
                    approval = "allow_always",
                ),
                revision = 1L,
                nextLocal = "2026-12-10T12:00:00+08:00",
            )
            snapshot = snapshot.copy(items = snapshot.items + item)
            return item
        }

        override suspend fun reschedule(guard: ScheduleGuard, timing: JsonObject, rearm: Boolean): ScheduleItem {
            mutationFailure?.let { throw it }
            val updated = snapshot.items.first { it.spec.id == guard.id }.copy(revision = guard.revision + 1)
            snapshot = snapshot.copy(items = snapshot.items.map { if (it.spec.id == guard.id) updated else it })
            return updated
        }

        override suspend fun setPaused(guard: ScheduleGuard, paused: Boolean) {
            mutationFailure?.let { throw it }
            snapshot = snapshot.copy(
                items = snapshot.items.map {
                    if (it.spec.id == guard.id) it.copy(paused = paused, revision = it.revision + 1) else it
                },
            )
        }

        override suspend fun delete(guard: ScheduleGuard) {
            mutationFailure?.let { throw it }
            snapshot = snapshot.copy(items = snapshot.items.filterNot { it.spec.id == guard.id })
        }

        override suspend fun acknowledge(occurrenceId: String) {
            ackedIds += occurrenceId
            snapshot = snapshot.copy(
                history = snapshot.history.map {
                    if (it.id == occurrenceId) it.copy(read = true) else it
                },
            )
        }
    }

    private fun TestScope.newStore(service: FakeScheduleService): ScheduleStore =
        ScheduleStore(
            scope = this,
            serviceFactory = { service },
            defaultWorkspaceProvider = { "/workspaces" },
        )

    @Test
    fun createOnlyBindsNotificationsToSupportedProfileAndNativeSession() = runTest {
        val service = FakeScheduleService()
        val store = newStore(service)
        val target = ScheduleChatTarget("profile", "native-source", "Original")
        fun create(chat: ScheduleChatTarget?) {
            store.createSchedule("Job", "/workspaces", "Run", "interval", "60", "Asia/Shanghai", "read_only", chat)
            advanceUntilIdle()
        }
        store.refresh()
        advanceUntilIdle()
        create(target)
        assertEquals(0, service.createdCount)
        service.snapshot = service.snapshot.copy(status = service.snapshot.status.copy(desktopNotifyVersion = 1))
        store.refresh()
        advanceUntilIdle()
        create(target.copy(profileKey = "previous-server"))
        assertEquals(0, service.createdCount)
        create(target)
        assertEquals(1, service.createdCount)
        assertEquals(ScheduleJson.parseToJsonElement(
            """{"channel":"desktop","account":"local","conversation":"native-source","sender":"desktop"}"""
        ), service.createdSpec?.get("notify"))
        assertFalse(service.createdSpec!!.containsKey("source"))
        assertFalse(service.createdSpec!!.containsKey("reuse_session"))
        create(null)
        assertEquals(2, service.createdCount)
        assertNull(service.createdSpec?.get("notify"))
    }

    @Test
    fun `initial load populates ready state and unread count`() = runTest(StandardTestDispatcher()) {
        val service = FakeScheduleService()
        val store = newStore(service)

        store.refresh()
        advanceUntilIdle()

        val state = store.state.value
        assertTrue(state.loaded)
        assertTrue(state.ready)
        assertEquals(1, state.items.size)
        assertEquals(1, state.unreadHistoryCount)
        assertEquals("inst-1", state.instanceId)
        assertNull(state.error)
    }

    @Test
    fun `explicit action supersedes slow background poll`() = runTest(StandardTestDispatcher()) {
        val service = FakeScheduleService()
        val gate = CompletableDeferred<Unit>()
        service.pollGate = gate
        val store = newStore(service)

        store.refresh(silent = true)
        testScheduler.runCurrent()

        service.pollGate = null
        var successCalled = false
        store.createSchedule(
            name = "New Task",
            workspace = "/workspaces",
            prompt = "Run report",
            kind = "interval",
            value = "3600",
            timezone = "Asia/Shanghai",
            approval = "allow_always",
        ) {
            successCalled = true
        }
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(successCalled)
        assertEquals(1, service.createdCount)
        assertEquals(2, store.state.value.items.size)
        assertFalse(store.state.value.needsReview)
    }

    @Test
    fun `known rejection shows actionable message without locking review`() = runTest(StandardTestDispatcher()) {
        val service = FakeScheduleService()
        val store = newStore(service)
        store.refresh()
        advanceUntilIdle()

        service.mutationFailure = ScheduleApiException("conflict", "revision mismatch")
        store.togglePause(store.state.value.items.first())
        advanceUntilIdle()

        val state = store.state.value
        assertFalse(state.needsReview)
        assertNotNull(state.error)
        assertTrue(state.error!!.contains("任务已被修改"))
    }

    @Test
    fun `unknown transport failure triggers needsReview lock without retrying`() = runTest(StandardTestDispatcher()) {
        val service = FakeScheduleService()
        val store = newStore(service)
        store.refresh()
        advanceUntilIdle()

        service.mutationFailure = IOException("socket closed")
        store.togglePause(store.state.value.items.first())
        advanceUntilIdle()

        val lockedState = store.state.value
        assertTrue(lockedState.needsReview)
        assertFalse(lockedState.ready)
        assertNotNull(lockedState.error)

        // Further creation is blocked until user reviews latest state.
        store.createSchedule(
            name = "Blocked",
            workspace = "/workspaces",
            prompt = "Check",
            kind = "cron",
            value = "0 9 * * *",
            timezone = "Asia/Shanghai",
            approval = "allow_always",
        )
        advanceUntilIdle()
        assertEquals(0, service.createdCount)

        service.mutationFailure = null
        store.acknowledgeReview()
        advanceUntilIdle()
        assertFalse(store.state.value.needsReview)
        assertTrue(store.state.value.ready)
    }

    @Test
    fun `acknowledge marks history item read and refreshes state`() = runTest(StandardTestDispatcher()) {
        val service = FakeScheduleService()
        val store = newStore(service)
        store.refresh()
        advanceUntilIdle()

        store.acknowledge(store.state.value.history.first())
        advanceUntilIdle()

        assertEquals(listOf("occ-1"), service.ackedIds)
        assertEquals(0, store.state.value.unreadHistoryCount)
    }
}
