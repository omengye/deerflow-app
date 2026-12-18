package com.deerflow.app.data.schedule

import com.deerflow.app.data.waku.array
import com.deerflow.app.data.waku.string
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class ScheduleDelivery(
    val id: String,
    @SerialName("source_session_id") val sourceSessionId: String = "",
    @SerialName("run_session_id") val runSessionId: String = "",
    @SerialName("schedule_name") val scheduleName: String = "",
    val status: String = "",
    val text: String = "",
    val trigger: String = "",
    val due: String = "",
    @SerialName("created_ms") val createdMs: Long = 0,
) {
    // Match desktop-app/src/app/schedules.rs, including its SHA-256 namespace and UUID bits.
    val messageId: String by lazy {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest("deerflow-schedule-delivery:v1:$id".toByteArray(Charsets.UTF_8))
        bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x50).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
        ByteBuffer.wrap(bytes).run { UUID(long, long).toString() }
    }

    fun message(): JsonObject {
        val date = runCatching { OffsetDateTime.parse(due.trim()) }.getOrNull()
        val timestamp = if (createdMs > 0) createdMs / 1000 else date?.toEpochSecond() ?: (System.currentTimeMillis() / 1000)
        val prefix = if (trigger == "manual") "定时任务（手动运行）" else "定时任务"
        val label = when (status) {
            "completed" -> "已完成"
            "needs_attention" -> "需要处理"
            "failed" -> "执行失败"
            "skipped" -> "已跳过"
            "unknown" -> "结果未知"
            else -> "已执行"
        }
        val name = scheduleName.trim().takeIf { it.isNotEmpty() }?.let { "「$it」" }.orEmpty()
        val header = "$prefix「$scheduleName」$label"
        val body = text.trim().let {
            if (it == header || it.startsWith("$header\n") || it.startsWith("$header\r")) it.drop(header.length).trim() else it
        }
        val content = buildString {
            append("**$prefix$name$label**")
            date?.let { append(" · ").append(it.atZoneSameInstant(ZoneId.systemDefault()).format(localTime)) }
            if (body.isNotEmpty()) append("\n\n").append(body)
            else if (status == "completed") append("\n\n（本次执行没有文字结果）")
        }
        return buildJsonObject {
            put("id", messageId)
            put("role", "assistant")
            put("turn_id", JsonNull)
            put("content", content)
            put("created_at", timestamp.coerceAtLeast(0))
            put("attachments", JsonArray(emptyList()))
            put("streaming", false)
        }
    }

    companion object {
        private val localTime: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    }
}

internal object ScheduleMessages {
    fun nativeId(session: JsonObject?): String? {
        if (session?.string("provider") != "deerFlow") return null
        val cursor = session["provider_cursor"] as? JsonObject ?: return null
        return cursor.string("sessionId")?.takeIf { cursor.string("provider") == "deerFlow" && it.isNotBlank() }
    }

    fun busy(session: JsonObject): Boolean =
        session.string("status") in setOf("connecting", "working", "waiting", "background") ||
            (session.array("turns").lastOrNull() as? JsonObject)?.string("status") == "running" ||
            session.array("queued_messages").isNotEmpty()

    private fun ids(session: JsonObject) = session.array("messages").mapNotNullTo(mutableSetOf()) {
        (it as? JsonObject)?.string("id")
    }

    // Only the display projection sees these messages. A save to Waku would silence the
    // desktop's notification even without an ACK, since it checks the same message UUID.
    fun extras(session: JsonObject, deliveries: List<ScheduleDelivery>): List<JsonObject> {
        val source = nativeId(session) ?: return emptyList()
        if (deliveries.isEmpty() || session["messages"] !is JsonArray ||
            session["detail_loaded"] == JsonPrimitive(false)) return emptyList()
        val seen = ids(session)
        return deliveries.filter { it.sourceSessionId == source && seen.add(it.messageId) }.map { it.message() }
    }
}

internal typealias ScheduleReader = suspend (JsonObject) -> Pair<JsonElement, String>

/** Only reads scheduler state. No mobile path consumes the desktop outbox or its read flag. */
internal class ScheduleInbox(
    private val read: ScheduleReader,
    private val apply: suspend (ScheduleSnapshot) -> Unit,
) {
    private var previous: Map<String, Pair<String, String>>? = null
    private var instance = ""

    suspend fun run() {
        var backoff = 3_000L
        while (currentCoroutineContext().isActive) {
            val sleep = try {
                val interval = poll()
                backoff = 3_000L
                interval
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                backoff = (backoff * 2).coerceAtMost(120_000L)
                backoff
            }
            delay(sleep)
        }
    }

    suspend fun poll(now: Long = System.currentTimeMillis()): Long {
        val page = ScheduleApi.snapshot(read)
        val current = page.items.associate { it.spec.id to (it.last?.id.orEmpty() to it.last?.outcome?.status.orEmpty()) }
        // Last-result summaries are bounded. Only fetch full history on change or reconnect.
        if (current != previous || instance != page.instanceId) {
            apply(ScheduleApi.withHistory(page, read))
            previous = current
            instance = page.instanceId
        }
        return page.items.fold(15_000L) { wait, item ->
            if (item.active || item.last?.outcome?.status == "running") 3_000L
            else if (item.paused || item.next.isBlank()) wait
            else {
                val due = runCatching { OffsetDateTime.parse(item.next).toInstant().toEpochMilli() }.getOrNull()
                if (due == null) wait else minOf(wait, (due - now).coerceAtLeast(3_000L))
            }
        }
    }
}

internal data class ScheduleUpdate(val journal: ScheduleJournal, val alerts: List<ScheduleDelivery>)

/** A null previous journal means first sync. Seed old completed IDs silently, never running IDs. */
@Serializable
internal data class ScheduleJournal(
    val seen: List<String> = emptyList(),
    val local: List<ScheduleDelivery> = emptyList(),
) {
    val bySource by lazy { local.groupBy { it.sourceSessionId } }

    // A deleted or rewound chat must never re-acquire a discarded result on the next check.
    fun withoutSource(source: String): ScheduleJournal =
        if (source in bySource) copy(local = local.filterNot { it.sourceSessionId == source }) else this

    companion object {
        fun update(previous: ScheduleJournal?, page: ScheduleSnapshot, now: Long): ScheduleUpdate {
            val specs = page.items.associate { it.spec.id to it.spec }
            val known = previous?.seen.orEmpty().toHashSet()
            val fresh = mutableListOf<ScheduleDelivery>()
            val seen = linkedSetOf<String>()
            // History contains full text. Include task summaries outside the global 100-row window.
            val rows = (page.history + page.items.mapNotNull { it.last }).distinctBy { it.id }
            for (row in rows) {
                if (row.id.isBlank() || row.id.length > 256 || row.outcome.status in setOf("", "running")) continue
                seen += row.id
                val spec = specs[row.scheduleId] ?: continue
                if (row.id in known || spec.notify?.channel != "desktop" ||
                    row.notification in setOf("suppressed", "ignored", "blocked", "permission_denied")) continue
                // Preserve previously queued chat results on upgrades without replaying old alerts.
                if (previous == null && row.notification != "ready") continue
                val body = row.outcome.text
                fresh += ScheduleDelivery(
                    id = row.id,
                    sourceSessionId = spec.notify.conversation.takeUnless { it == "desktop" }.orEmpty(),
                    runSessionId = row.outcome.sessionId,
                    scheduleName = spec.name,
                    status = row.outcome.status,
                    text = if (body.length <= 16_384) body else body.take(16_384) + "\n…完整结果请查看执行历史",
                    due = row.due,
                    trigger = row.trigger,
                    createdMs = now,
                )
            }
            seen += previous?.seen.orEmpty()
            val ordered = fresh.asReversed()
            val local = (previous?.local.orEmpty() + ordered.filter { it.sourceSessionId.isNotBlank() }).takeLast(100)
            return ScheduleUpdate(ScheduleJournal(seen.take(1024), local), if (previous == null) emptyList() else ordered)
        }
    }
}

/** One file per endpoint and credential, written under the repository lock by both delivery paths. */
internal class ScheduleJournalFile(root: File, profile: String) {
    private val file = File(root, "schedules/$profile.json")

    fun read(): ScheduleJournal? {
        if (!file.exists()) return null
        return try {
            ScheduleJson.decodeFromString(ScheduleJournal.serializer(), file.readText())
        } catch (_: kotlinx.serialization.SerializationException) {
            null // A damaged journal should re-baseline, not flood the notification drawer.
        }
    }

    fun write(journal: ScheduleJournal) {
        val directory = file.parentFile!!
        directory.mkdirs()
        val temporary = File.createTempFile("schedule", ".tmp", directory)
        try {
            FileOutputStream(temporary).use {
                it.write(ScheduleJson.encodeToString(ScheduleJournal.serializer(), journal).toByteArray())
                it.fd.sync()
            }
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }
}
