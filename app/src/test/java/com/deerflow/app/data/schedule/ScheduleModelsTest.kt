package com.deerflow.app.data.schedule

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleModelsTest {
    @Test
    fun `timing validation matches backend constraints`() {
        val interval = ScheduleValidation.buildTimingJson("interval", " 60 ", "Asia/Shanghai").getOrThrow()
        assertEquals("interval", interval["kind"]?.jsonPrimitive?.content)
        assertEquals("60", interval["every_seconds"]?.jsonPrimitive?.content)
        assertEquals("Asia/Shanghai", interval["timezone"]?.jsonPrimitive?.content)

        assertTrue(ScheduleValidation.buildTimingJson("interval", "59", "UTC").isFailure)
        assertTrue(ScheduleValidation.buildTimingJson("interval", "31536001", "UTC").isFailure)
        assertTrue(ScheduleValidation.buildTimingJson("interval", "31536000", "UTC").isSuccess)

        assertTrue(ScheduleValidation.buildTimingJson("once", "2026-12-01T09:00:00", "Asia/Shanghai").isFailure)
        assertTrue(ScheduleValidation.buildTimingJson("once", "2026-12-01T09:00:00+08:00", "Asia/Shanghai").isSuccess)

        assertTrue(ScheduleValidation.buildTimingJson("cron", "0 9 * * 1-5", "UTC").isSuccess)
        assertTrue(ScheduleValidation.buildTimingJson("cron", "TZ=UTC 0 9 * * *", "UTC").isFailure)
        assertTrue(ScheduleValidation.buildTimingJson("cron", "* * * * * *", "UTC").isFailure)
        assertTrue(ScheduleValidation.buildTimingJson("cron", "0 9 * * *", "Invalid/Zone").isFailure)
    }

    @Test
    fun `create spec validation checks required fields and absolute workspace`() {
        assertTrue(
            ScheduleValidation.buildCreateSpecJson(
                name = "",
                workspace = "/workspaces",
                prompt = "check",
                kind = "cron",
                value = "0 9 * * *",
                timezone = "Asia/Shanghai",
            ).isFailure,
        )
        assertTrue(
            ScheduleValidation.buildCreateSpecJson(
                name = "Daily",
                workspace = "relative/path",
                prompt = "check",
                kind = "cron",
                value = "0 9 * * *",
                timezone = "Asia/Shanghai",
            ).isFailure,
        )
        val spec = ScheduleValidation.buildCreateSpecJson(
            name = " Daily summary ",
            workspace = " /workspaces/project ",
            prompt = " Summarize today's tasks ",
            kind = "cron",
            value = "0 9 * * 1-5",
            timezone = "Asia/Shanghai",
            approval = "allow_always",
        ).getOrThrow()
        assertEquals("Daily summary", spec["name"]?.jsonPrimitive?.content)
        assertEquals("/workspaces/project", spec["workspace"]?.jsonPrimitive?.content)
        assertEquals("allow_always", spec["approval"]?.jsonPrimitive?.content)
        assertEquals("0 9 * * 1-5", spec["cron"]?.jsonPrimitive?.content)
    }

    @Test
    fun `guard rejects modified deleted or restarted items`() {
        val item = ScheduleItem(spec = ScheduleSpec(id = "task-1"), revision = 2L)
        val guard = ScheduleGuard.from(item, "daemon-a")

        assertTrue(guard.matches(listOf(item), "daemon-a"))
        assertFalse(guard.matches(listOf(item), "daemon-b"))
        assertFalse(guard.matches(emptyList(), "daemon-a"))
        assertFalse(guard.matches(listOf(item.copy(revision = 3L)), "daemon-a"))
    }

    @Test
    fun `wire deserialization handles snapshot with null history and history array`() {
        val snapshotJson = """
            {
              "items": [
                {
                  "spec": {
                    "id": "sch-1",
                    "name": "Morning Brief",
                    "workspace": "/workspaces",
                    "prompt": "Check news",
                    "kind": "cron",
                    "cron": "0 9 * * *",
                    "timezone": "Asia/Shanghai",
                    "approval": "allow_always"
                  },
                  "paused": false,
                  "next": "2026-12-11T01:00:00Z",
                  "revision": 4,
                  "pause_reason": "",
                  "next_local": "2026-12-11T09:00:00+08:00",
                  "active": false,
                  "last": {
                    "id": "occ-9",
                    "schedule_id": "sch-1",
                    "due": "2026-12-10T01:00:00Z",
                    "outcome": {
                      "session_id": "sess-9",
                      "status": "completed",
                      "text": "Done"
                    },
                    "read": false,
                    "notification": "delivered"
                  }
                }
              ],
              "status": {
                "running": true,
                "error": "",
                "reschedule_version": 1
              },
              "history": null
            }
        """.trimIndent()

        val element = ScheduleJson.parseToJsonElement(snapshotJson)
        val items = ScheduleJson.decodeFromJsonElement(
            ListSerializer(ScheduleItem.serializer()),
            element.let { (it as kotlinx.serialization.json.JsonObject)["items"]!! },
        )
        assertEquals(1, items.size)
        assertEquals("sch-1", items[0].spec.id)
        assertEquals("sess-9", items[0].last?.outcome?.sessionId)
        assertEquals("delivered", items[0].last?.notification)
        assertEquals(JsonNull, (element as kotlinx.serialization.json.JsonObject)["history"])

        val historyArray = ScheduleJson.decodeFromString(
            ListSerializer(ScheduleOccurrence.serializer()),
            """[{"id":"occ-9","schedule_id":"sch-1","due":"2026-12-10T01:00:00Z","outcome":{"session_id":"sess-9","status":"completed","text":"Done"},"read":false}]""",
        )
        assertEquals(1, historyArray.size)
        assertEquals("occ-9", historyArray[0].id)
    }

    @Test
    fun `labels separate plan state execution outcome and delivery status`() {
        val pausedItem = ScheduleItem(
            spec = ScheduleSpec(kind = "interval", everySeconds = 3600),
            paused = true,
            pauseReason = "manual",
            active = true,
        )
        assertEquals("已暂停", pausedItem.planLabel)
        assertFalse(pausedItem.isEndedOnce)

        val endedOnce = ScheduleItem(
            spec = ScheduleSpec(kind = "once", at = "2026-12-01T09:00:00+08:00"),
            paused = true,
            pauseReason = "exhausted",
            nextLocal = "",
            active = true,
        )
        assertTrue(endedOnce.isEndedOnce)
        assertEquals("单次已触发，不再重复", endedOnce.planLabel)

        assertEquals("执行中", outcomeLabel("running"))
        assertEquals("已完成", outcomeLabel("completed"))
        assertEquals("Full Access", permissionLabel("allow_always"))
        assertEquals("只读", permissionLabel(""))
        assertEquals("已送达", notificationLabel("delivered"))
        assertEquals("送达结果未知，不自动重发", notificationLabel("unknown"))
        assertNotEquals("无渠道通知记录", notificationLabel("permission_denied"))
    }
}
