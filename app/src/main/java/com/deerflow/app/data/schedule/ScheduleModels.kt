package com.deerflow.app.data.schedule

import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val ScheduleJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    encodeDefaults = false
}

@Serializable
data class ScheduleNotificationTarget(
    val channel: String = "",
    val account: String = "",
    val conversation: String = "",
    val sender: String = "",
    @SerialName("reply_to") val replyTo: String = "",
)

/** The delivery address is the native provider session ID, independent of the Waku thread UUID. */
data class ScheduleChatTarget(val profileKey: String, val nativeSessionId: String, val title: String)

@Serializable
data class ScheduleSource(
    val kind: String = "",
    val account: String = "",
    val sender: String = "",
    val workspace: String = "",
    val conversation: String = "",
    @SerialName("message_id") val messageId: String = "",
    @SerialName("session_id") val sessionId: String = "",
    val grant: String = "",
)

@Serializable
data class ScheduleSpec(
    val id: String = "",
    val name: String = "",
    val workspace: String = "",
    val prompt: String = "",
    val kind: String = "",
    val at: String = "",
    @SerialName("every_seconds") val everySeconds: Long = 0L,
    val cron: String = "",
    val timezone: String = "Asia/Shanghai",
    val approval: String = "read_only",
    @SerialName("notify_wechat") val notifyWeChat: String = "",
    val notify: ScheduleNotificationTarget? = null,
    val source: ScheduleSource? = null,
)

@Serializable
data class ScheduleOutcome(
    @SerialName("session_id") val sessionId: String = "",
    val status: String = "",
    val text: String = "",
    val attention: String = "",
)

@Serializable
data class ScheduleOccurrence(
    val id: String = "",
    @SerialName("schedule_id") val scheduleId: String = "",
    val due: String = "",
    val outcome: ScheduleOutcome = ScheduleOutcome(),
    val read: Boolean = false,
    val notification: String = "",
    val trigger: String = "",
)

@Serializable
data class ScheduleItem(
    val spec: ScheduleSpec = ScheduleSpec(),
    val paused: Boolean = false,
    val next: String = "",
    val revision: Long = 0L,
    @SerialName("pause_reason") val pauseReason: String = "",
    @SerialName("next_local") val nextLocal: String = "",
    val active: Boolean = false,
    val last: ScheduleOccurrence? = null,
) {
    val isEndedOnce: Boolean
        get() = spec.kind == "once" && nextLocal.isBlank()

    val needsAttention: Boolean
        get() = paused && (pauseReason == "needs_attention" || pauseReason == "interrupted")

    val planLabel: String
        get() = when {
            !paused -> "已启用"
            pauseReason == "exhausted" && active -> "单次已触发，不再重复"
            pauseReason == "exhausted" -> "单次已结束"
            pauseReason == "interrupted" -> "执行中断，需检查会话"
            pauseReason == "needs_attention" -> "已暂停，需处理执行问题"
            else -> "已暂停"
        }

    val ruleLabel: String
        get() = when (spec.kind) {
            "once" -> "单次 · ${formatScheduleTime(spec.at)}"
            "interval" -> "每 ${formatIntervalSummary(spec.everySeconds)}"
            "cron" -> "Cron · ${spec.cron}"
            else -> "未知定时规则"
        }
}

@Serializable
data class SchedulerStatus(
    val error: String = "",
    val running: Boolean = false,
    @SerialName("reschedule_version") val rescheduleVersion: Int = 0,
    @SerialName("desktop_notify_version") val desktopNotifyVersion: Int = 0,
    val notifications: String = "",
)

@Serializable
data class ScheduleSnapshot(
    val items: List<ScheduleItem> = emptyList(),
    val status: SchedulerStatus = SchedulerStatus(),
    val history: List<ScheduleOccurrence> = emptyList(),
    val instanceId: String = "",
)

@Serializable
data class SchedulePreview(
    val next: String = "",
    @SerialName("next_local") val nextLocal: String = "",
)

data class ScheduleGuard(
    val id: String,
    val revision: Long,
    val instanceId: String,
) {
    fun matches(items: List<ScheduleItem>, currentInstanceId: String): Boolean =
        instanceId.isNotBlank() &&
            instanceId == currentInstanceId &&
            items.any { it.spec.id == id && it.revision == revision }

    companion object {
        fun from(item: ScheduleItem, instanceId: String): ScheduleGuard =
            ScheduleGuard(id = item.spec.id, revision = item.revision, instanceId = instanceId)
    }
}

object ScheduleValidation {
    private val windowsAbsPathRegex = Regex("^[A-Za-z]:[\\\\/].*")
    private val allowedApprovals = setOf("allow_always", "ask", "read_only")

    fun buildTimingJson(kind: String, value: String, timezone: String): Result<JsonObject> = runCatching {
        val trimmedValue = value.trim()
        val trimmedZone = timezone.trim()
        require(trimmedZone.isNotBlank()) { "请填写 IANA 时区，例如 Asia/Shanghai" }
        try {
            ZoneId.of(trimmedZone)
        } catch (_: Exception) {
            throw IllegalArgumentException("时区无效，请使用如 Asia/Shanghai 的 IANA 时区")
        }

        buildJsonObject {
            put("kind", kind)
            put("timezone", trimmedZone)
            when (kind) {
                "once" -> {
                    require(trimmedValue.isNotBlank()) {
                        "单次时间须含时区偏移，例如 2026-12-01T09:00:00+08:00"
                    }
                    try {
                        OffsetDateTime.parse(trimmedValue)
                    } catch (_: Exception) {
                        throw IllegalArgumentException(
                            "单次时间须含时区偏移，例如 2026-12-01T09:00:00+08:00",
                        )
                    }
                    put("at", trimmedValue)
                }

                "interval" -> {
                    val seconds = trimmedValue.toLongOrNull()
                    require(seconds != null && seconds in 60L..31_536_000L) {
                        "间隔须为 60 到 31536000 之间的整数秒"
                    }
                    put("every_seconds", seconds)
                }

                "cron" -> {
                    require(
                        trimmedValue.isNotBlank() &&
                            trimmedValue.length <= 128 &&
                            !trimmedValue.contains("TZ=") &&
                            trimmedValue.split(Regex("\\s+")).size == 5,
                    ) {
                        "Cron 须为五段表达式（分 时 日 月 周），时区请单独填写"
                    }
                    put("cron", trimmedValue)
                }

                else -> throw IllegalArgumentException("无法识别的定时类型")
            }
        }
    }

    fun buildCreateSpecJson(
        name: String,
        workspace: String,
        prompt: String,
        kind: String,
        value: String,
        timezone: String,
        approval: String = "allow_always",
        notifySessionId: String? = null,
    ): Result<JsonObject> = runCatching {
        val trimmedName = name.trim()
        val trimmedWorkspace = workspace.trim()
        val trimmedPrompt = prompt.trim()
        require(trimmedName.isNotEmpty() && trimmedName.length <= 200) {
            "请填写任务名称（1–200 字符）"
        }
        require(trimmedWorkspace.isNotEmpty() && isAbsolutePath(trimmedWorkspace)) {
            "请填写服务器上的绝对工作目录路径，例如 /workspaces"
        }
        require(trimmedPrompt.isNotEmpty() && trimmedPrompt.length <= 16_384) {
            "请填写任务 Prompt（1–16384 字符）"
        }
        require(approval in allowedApprovals) { "不支持的权限模式" }

        val timing = buildTimingJson(kind, value, timezone).getOrThrow()
        buildJsonObject {
            put("name", trimmedName)
            put("workspace", trimmedWorkspace)
            put("prompt", trimmedPrompt)
            put("approval", approval)
            if (notifySessionId != null) {
                require(notifySessionId.isNotBlank() && notifySessionId != "desktop") { "原会话不可用，请重新选择会话" }
                put("notify", buildJsonObject {
                    put("channel", "desktop")
                    put("account", "local")
                    put("conversation", notifySessionId)
                    put("sender", "desktop")
                })
            }
            timing.forEach { (k, v) -> put(k, v) }
        }
    }

    private fun isAbsolutePath(path: String): Boolean =
        path.startsWith("/") || windowsAbsPathRegex.matches(path)
}

internal val KNOWN_SCHEDULE_REJECTION_CODES = setOf(
    "conflict",
    "busy",
    "not_found",
    "invalid_request",
    "instance_mismatch",
)

fun isKnownScheduleRejection(code: String?): Boolean = code in KNOWN_SCHEDULE_REJECTION_CODES

fun scheduleErrorMessage(code: String?, rawError: String?): String {
    val hint = when (code) {
        "conflict" -> "任务已被修改或触发，请核对刷新后的状态再重试。"
        "busy" -> "任务正在执行，不能修改时间或删除；可暂停后续触发并等待本次结束。"
        "not_found" -> "任务已不存在，请刷新列表。"
        "instance_mismatch" -> "后台服务已更换，请刷新后重新操作；本次修改未提交。"
        "invalid_request" -> "参数无效，请检查任务名称、目录、Prompt 或定时规则。"
        else -> "请求未成功，请检查服务状态。"
    }
    val detail = rawError?.trim().orEmpty()
    return if (detail.isEmpty()) hint else "$hint $detail"
}

fun permissionLabel(approval: String): String = when (approval) {
    "allow_always" -> "Full Access"
    "ask" -> "询问（无人值守时可能暂停等待处理）"
    "read_only", "" -> "只读"
    else -> "未知权限"
}

fun outcomeLabel(status: String): String = when (status) {
    "running" -> "执行中"
    "completed" -> "已完成"
    "needs_attention" -> "需处理"
    "failed" -> "执行失败"
    "skipped" -> "已跳过"
    "unknown" -> "结果未知，请检查会话"
    else -> "暂无执行结果"
}

fun notificationLabel(status: String): String = when (status) {
    "suppressed" -> "按通知设置跳过"
    "enqueue_failed" -> "通知入队失败，请查看执行历史"
    "ready" -> "等待发送"
    "sending" -> "发送中"
    "sent", "delivered" -> "已送达"
    "blocked", "ignored" -> "授权或渠道状态变化，未发送"
    "unknown" -> "送达结果未知，不自动重发"
    "reviewed" -> "已人工核对"
    "permission_denied" -> "渠道权限受限，未发送"
    "reply_unavailable" -> "回复目标不可用，未发送"
    "rate_limited" -> "触发渠道限流，未发送"
    "invalid_credentials" -> "渠道凭据无效，未发送"
    "send_rejected" -> "渠道拒收，未发送"
    "" -> "无渠道通知记录"
    else -> "通知状态：$status"
}

private val scheduleTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX")

fun formatScheduleTime(iso: String): String {
    val trimmed = iso.trim()
    if (trimmed.isEmpty()) return ""
    return runCatching {
        OffsetDateTime.parse(trimmed).format(scheduleTimeFormatter)
    }.getOrElse { trimmed }
}

private fun formatIntervalSummary(seconds: Long): String = when {
    seconds <= 0L -> "0 秒"
    seconds % 86_400L == 0L -> "${seconds / 86_400L} 天（${seconds} 秒）"
    seconds % 3_600L == 0L -> "${seconds / 3_600L} 小时（${seconds} 秒）"
    seconds % 60L == 0L -> "${seconds / 60L} 分钟（${seconds} 秒）"
    else -> "$seconds 秒"
}
