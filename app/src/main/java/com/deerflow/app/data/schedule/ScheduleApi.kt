package com.deerflow.app.data.schedule

import com.deerflow.app.data.settings.AppSettings
import com.deerflow.app.data.waku.WakuClient
import com.deerflow.app.data.waku.WakuSessionStore
import com.deerflow.app.data.waku.wakuCommand
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put

class ScheduleApiException(val code: String, message: String) : IOException(message)

internal interface ScheduleService {
    val profileKey: String
    suspend fun loadPage(historyScheduleId: String = ""): ScheduleSnapshot
    suspend fun preview(timing: JsonObject, expectedInstanceId: String? = null): SchedulePreview
    suspend fun create(spec: JsonObject, expectedInstanceId: String? = null): ScheduleItem
    suspend fun reschedule(guard: ScheduleGuard, timing: JsonObject, rearm: Boolean): ScheduleItem
    suspend fun setPaused(guard: ScheduleGuard, paused: Boolean)
    suspend fun delete(guard: ScheduleGuard)
    suspend fun acknowledge(occurrenceId: String)
}

internal class ScheduleApi(private val settings: AppSettings) : ScheduleService {
    override val profileKey = WakuSessionStore.profileNamespace(settings.endpoint, settings.token)
    override suspend fun loadPage(historyScheduleId: String): ScheduleSnapshot = withClient { client ->
        val read: ScheduleReader = { manage(client, it) }
        withHistory(snapshot(read), read, historyScheduleId)
    }

    override suspend fun preview(timing: JsonObject, expectedInstanceId: String?): SchedulePreview =
        withClient { client ->
            val (data, _) = manage(
                client,
                buildJsonObject {
                    put("operation", "schedule.preview")
                    put("timing", timing)
                    expectedInstanceId?.takeIf(String::isNotBlank)?.let {
                        put("expected_instance_id", it)
                    }
                },
            )
            ScheduleJson.decodeFromJsonElement(SchedulePreview.serializer(), data)
        }

    override suspend fun create(spec: JsonObject, expectedInstanceId: String?): ScheduleItem =
        withClient { client ->
            val (data, _) = manage(
                client,
                buildJsonObject {
                    put("operation", "schedule.create")
                    put("spec", spec)
                    expectedInstanceId?.takeIf(String::isNotBlank)?.let {
                        put("expected_instance_id", it)
                    }
                },
            )
            ScheduleJson.decodeFromJsonElement(ScheduleItem.serializer(), data)
        }

    override suspend fun reschedule(
        guard: ScheduleGuard,
        timing: JsonObject,
        rearm: Boolean,
    ): ScheduleItem = withClient { client ->
        val (data, _) = manage(
            client,
            buildJsonObject {
                put("operation", "schedule.reschedule")
                put("id", guard.id)
                put("expected_revision", guard.revision)
                put("timing", timing)
                put("rearm", rearm)
                if (guard.instanceId.isNotBlank()) {
                    put("expected_instance_id", guard.instanceId)
                }
            },
        )
        ScheduleJson.decodeFromJsonElement(ScheduleItem.serializer(), data)
    }

    override suspend fun setPaused(guard: ScheduleGuard, paused: Boolean) {
        withClient { client ->
            manage(
                client,
                buildJsonObject {
                    put("operation", "schedule.pause")
                    put("id", guard.id)
                    put("paused", paused)
                    put("expected_revision", guard.revision)
                    if (guard.instanceId.isNotBlank()) {
                        put("expected_instance_id", guard.instanceId)
                    }
                },
            )
        }
    }

    override suspend fun delete(guard: ScheduleGuard) {
        withClient { client ->
            manage(
                client,
                buildJsonObject {
                    put("operation", "schedule.delete")
                    put("id", guard.id)
                    put("expected_revision", guard.revision)
                    if (guard.instanceId.isNotBlank()) {
                        put("expected_instance_id", guard.instanceId)
                    }
                },
            )
        }
    }

    override suspend fun acknowledge(occurrenceId: String) {
        withClient { client ->
            manage(
                client,
                buildJsonObject {
                    put("operation", "schedule.ack")
                    put("id", occurrenceId)
                },
            )
        }
    }

    companion object {
        internal suspend fun snapshot(read: ScheduleReader): ScheduleSnapshot {
            val (data, instanceId) = read(buildJsonObject {
                put("operation", "schedule.snapshot")
                put("id", "")
            })
            val obj = data as? JsonObject ?: error("无效的定时任务快照响应")
            val items = obj["items"]?.let {
                ScheduleJson.decodeFromJsonElement(ListSerializer(ScheduleItem.serializer()), it)
            } ?: error("服务返回的任务列表无效，请升级服务后刷新")
            val status = obj["status"]?.takeUnless { it is JsonNull }?.let {
                ScheduleJson.decodeFromJsonElement(SchedulerStatus.serializer(), it)
            } ?: SchedulerStatus()
            return ScheduleSnapshot(items = items, status = status, instanceId = instanceId)
        }

        internal suspend fun withHistory(page: ScheduleSnapshot, read: ScheduleReader, id: String = ""): ScheduleSnapshot {
            val (data, instanceId) = read(buildJsonObject {
                put("operation", "schedule.history")
                put("id", id)
            })
            check(instanceId.isBlank() || page.instanceId.isBlank() || instanceId == page.instanceId) {
                "服务已切换，请重新同步执行历史"
            }
            val history = when (data) {
                is JsonNull -> emptyList()
                is JsonArray -> ScheduleJson.decodeFromJsonElement(ListSerializer(ScheduleOccurrence.serializer()), data)
                else -> error("无效的执行历史响应")
            }
            return page.copy(history = history, instanceId = instanceId.ifBlank { page.instanceId })
        }

        internal suspend fun manage(client: WakuClient, input: JsonObject): Pair<JsonElement, String> {
            val response = client.request(
                wakuCommand("deerFlow") {
                    put("operation", "manage-envelope")
                    put("input", input)
                },
                timeoutMs = 15_000L,
            )
            val envelope = response["data"] as? JsonObject ?: error("无效的定时任务管理响应")
            val instanceId = ((envelope["runtime"] as? JsonObject)?.get("instance_id") as? JsonPrimitive)
                ?.contentOrNull
                .orEmpty()
            if ((envelope["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
                val code = (envelope["code"] as? JsonPrimitive)?.contentOrNull ?: "management_error"
                val message = (envelope["error"] as? JsonPrimitive)?.contentOrNull ?: "定时任务操作未完成"
                throw ScheduleApiException(code, message)
            }
            return (envelope["data"] ?: JsonNull) to instanceId
        }
    }

    private suspend fun <T> withClient(block: suspend (WakuClient) -> T): T {
        require(settings.isConfigured) { "请先在设置中配置 Waku 服务连接" }
        val client = WakuClient(settings.endpoint, settings.token, UUID.randomUUID().toString())
        return coroutineScope {
            val drain = launch {
                for (ignored in client.incoming) {
                    // Management calls do not project chat events.
                }
            }
            try {
                client.connect()
                block(client)
            } finally {
                client.close()
                drain.cancel()
            }
        }
    }
}

enum class ScheduleTab { LIST, HISTORY }

data class ScheduleUiState(
    val selectedTab: ScheduleTab = ScheduleTab.LIST,
    val items: List<ScheduleItem> = emptyList(),
    val history: List<ScheduleOccurrence> = emptyList(),
    val status: SchedulerStatus = SchedulerStatus(),
    val instanceId: String = "",
    val defaultWorkspace: String = "/workspaces",
    val historyFilterId: String = "",
    val loaded: Boolean = false,
    val connected: Boolean = false,
    val loading: Boolean = false,
    val actionInFlight: Boolean = false,
    val previewBusy: Boolean = false,
    val openingSession: Boolean = false,
    val needsReview: Boolean = false,
    val previewNextLocal: String? = null,
    val error: String? = null,
    val notice: String? = null,
) {
    val busy: Boolean get() = loading || actionInFlight || openingSession

    val ready: Boolean
        get() = connected &&
            !needsReview &&
            status.running &&
            status.rescheduleVersion == 1 &&
            instanceId.isNotBlank()

    val unreadHistoryCount: Int
        get() = history.count { !it.read }

    val attentionCount: Int
        get() = items.count { it.needsAttention } + history.count { !it.read && it.outcome.status != "running" }
}

internal class ScheduleStore(
    private val scope: CoroutineScope,
    private val serviceFactory: suspend () -> ScheduleService,
    private val defaultWorkspaceProvider: suspend () -> String,
) {
    private val mutableState = MutableStateFlow(ScheduleUiState())
    val state = mutableState.asStateFlow()

    private var generation = 0L
    private var activePollGeneration: Long? = null
    private var activeActionGeneration: Long? = null
    private var activeJob: Job? = null

    fun selectTab(tab: ScheduleTab) {
        mutableState.update { it.copy(selectedTab = tab) }
    }

    fun selectHistoryFilter(scheduleId: String, switchToHistoryTab: Boolean = false) {
        mutableState.update {
            it.copy(
                historyFilterId = scheduleId,
                selectedTab = if (switchToHistoryTab) ScheduleTab.HISTORY else it.selectedTab,
            )
        }
        refresh(silent = false)
    }

    fun clearPreview() {
        mutableState.update { it.copy(previewNextLocal = null) }
    }

    fun clearMessage() {
        mutableState.update { it.copy(error = null, notice = null) }
    }

    fun setOpeningSession(opening: Boolean) {
        mutableState.update { it.copy(openingSession = opening) }
    }

    fun reportError(message: String) {
        mutableState.update { it.copy(error = message) }
    }

    fun acknowledgeReview() {
        mutableState.update { it.copy(needsReview = false, error = null) }
        refresh(silent = false)
    }

    fun refresh(silent: Boolean = false) {
        val current = mutableState.value
        if (activeActionGeneration != null || current.openingSession) return
        if (silent && activePollGeneration != null) return
        if (!silent) {
            activePollGeneration = null
            activeJob?.cancel()
        }
        val gen = ++generation
        if (silent) {
            activePollGeneration = gen
        } else {
            activeActionGeneration = gen
            mutableState.update { it.copy(loading = true, error = null, notice = null) }
        }
        val filterId = mutableState.value.historyFilterId
        val job = scope.launch {
            val defaultWorkspace = runCatching { defaultWorkspaceProvider() }.getOrDefault("/workspaces")
            val result = runCatching { serviceFactory().loadPage(filterId) }
            if (!isCurrent(gen, isPoll = silent)) return@launch
            finishGeneration(gen, isPoll = silent)
            result.onSuccess { snapshot ->
                mutableState.update { prev ->
                    val shouldClearPollError = silent &&
                        prev.error?.startsWith("连接不可用") == true
                    val validFilter = prev.historyFilterId.takeIf { id ->
                        id.isBlank() || snapshot.items.any { it.spec.id == id }
                    }.orEmpty()
                    prev.copy(
                        items = snapshot.items,
                        history = snapshot.history,
                        status = snapshot.status,
                        instanceId = snapshot.instanceId,
                        defaultWorkspace = defaultWorkspace.ifBlank { prev.defaultWorkspace },
                        historyFilterId = validFilter,
                        loaded = true,
                        connected = true,
                        loading = false,
                        error = if (shouldClearPollError) null else prev.error,
                    )
                }
            }.onFailure { failure ->
                if (failure is CancellationException) throw failure
                mutableState.update { prev ->
                    val msg = if (failure is ScheduleApiException) {
                        "无法读取定时任务，请确认后台服务已启动且支持定时任务：${failure.message}"
                    } else {
                        "连接不可用，保留上次读取的数据：${failure.message ?: "请检查网络与连接配置"}"
                    }
                    prev.copy(
                        defaultWorkspace = defaultWorkspace.ifBlank { prev.defaultWorkspace },
                        connected = false,
                        loading = false,
                        error = if (silent && prev.loaded) prev.error ?: msg else msg,
                    )
                }
            }
        }
        activeJob = job
    }

    fun previewTiming(kind: String, value: String, timezone: String) {
        val timing = ScheduleValidation.buildTimingJson(kind, value, timezone).getOrElse { error ->
            mutableState.update { it.copy(error = error.message ?: "定时规则无效", previewNextLocal = null) }
            return
        }
        val current = mutableState.value
        if (current.previewBusy || activeActionGeneration != null) return
        mutableState.update { it.copy(previewBusy = true, error = null, previewNextLocal = null) }
        val expectedInstance = current.instanceId.takeIf { it.isNotBlank() }
        scope.launch {
            val result = runCatching { serviceFactory().preview(timing, expectedInstance) }
            result.onSuccess { preview ->
                mutableState.update {
                    it.copy(
                        previewBusy = false,
                        previewNextLocal = formatScheduleTime(preview.nextLocal),
                    )
                }
            }.onFailure { failure ->
                if (failure is CancellationException) throw failure
                val msg = if (failure is ScheduleApiException) {
                    scheduleErrorMessage(failure.code, failure.message)
                } else {
                    "无法预览执行时间：${failure.message ?: "请检查连接"}"
                }
                mutableState.update { it.copy(previewBusy = false, error = msg) }
            }
        }
    }

    fun createSchedule(
        name: String,
        workspace: String,
        prompt: String,
        kind: String,
        value: String,
        timezone: String,
        approval: String,
        notifyTarget: ScheduleChatTarget? = null,
        onSuccess: () -> Unit = {},
    ) {
        val spec = ScheduleValidation.buildCreateSpecJson(
            name = name,
            workspace = workspace,
            prompt = prompt,
            kind = kind,
            value = value,
            timezone = timezone,
            approval = approval,
            notifySessionId = notifyTarget?.nativeSessionId,
        ).getOrElse { error ->
            mutableState.update { it.copy(error = error.message ?: "请检查任务参数") }
            return
        }
        val current = mutableState.value
        if (notifyTarget != null && (!current.ready || current.status.desktopNotifyVersion < 1)) {
            mutableState.update { it.copy(error = "无法确认后台支持原会话通知，请刷新任务列表。") }
            return
        }
        if (current.needsReview) {
            mutableState.update { it.copy(error = "请先刷新并核对上次未确认的修改结果") }
            return
        }
        runMutation(
            successNotice = "定时任务已创建并立即生效。",
            onSuccess = onSuccess,
        ) { service, instanceId ->
            if (notifyTarget != null && service.profileKey != notifyTarget.profileKey) {
                throw ScheduleApiException("instance_mismatch", "连接已切换，请重新选择会话。")
            }
            service.create(spec, instanceId.takeIf { it.isNotBlank() })
        }
    }

    fun reschedule(
        item: ScheduleItem,
        kind: String,
        value: String,
        timezone: String,
        rearm: Boolean,
        onSuccess: () -> Unit = {},
    ) {
        val current = mutableState.value
        val guard = ScheduleGuard.from(item, current.instanceId)
        if (!current.ready || !guard.matches(current.items, current.instanceId)) {
            mutableState.update { it.copy(error = "任务状态或服务实例已变化，请刷新后再修改。") }
            return
        }
        if (item.active) {
            mutableState.update { it.copy(error = "任务正在执行中，请等待本次结束后再修改时间。") }
            return
        }
        val timing = ScheduleValidation.buildTimingJson(kind, value, timezone).getOrElse { error ->
            mutableState.update { it.copy(error = error.message ?: "定时规则无效") }
            return
        }
        runMutation(
            successNotice = if (rearm) "已重新安排单次任务并启用。" else "定时时间已更新并立即生效。",
            onSuccess = onSuccess,
        ) { service, _ ->
            service.reschedule(guard, timing, rearm)
        }
    }

    fun togglePause(item: ScheduleItem) {
        val current = mutableState.value
        val guard = ScheduleGuard.from(item, current.instanceId)
        if (!current.ready || !guard.matches(current.items, current.instanceId)) {
            mutableState.update { it.copy(error = "任务状态已变化，请刷新后再操作。") }
            return
        }
        val targetPaused = !item.paused
        runMutation(
            successNotice = if (targetPaused) "已暂停后续触发。" else "已恢复后续触发。",
        ) { service, _ ->
            service.setPaused(guard, targetPaused)
        }
    }

    fun deleteSchedule(item: ScheduleItem, onSuccess: () -> Unit = {}) {
        val current = mutableState.value
        val guard = ScheduleGuard.from(item, current.instanceId)
        if (!current.ready || !guard.matches(current.items, current.instanceId)) {
            mutableState.update { it.copy(error = "任务状态已变化，请刷新后再删除。") }
            return
        }
        if (item.active) {
            mutableState.update { it.copy(error = "任务正在执行中，暂不可删除。") }
            return
        }
        runMutation(
            successNotice = "任务已删除，执行历史和关联会话保留。",
            onSuccess = onSuccess,
        ) { service, _ ->
            service.delete(guard)
        }
    }

    fun acknowledge(occurrence: ScheduleOccurrence) {
        if (occurrence.read || activeActionGeneration != null) return
        val current = mutableState.value
        if (!current.connected) {
            mutableState.update { it.copy(error = "请连接服务后再标记已读。") }
            return
        }
        activePollGeneration = null
        activeJob?.cancel()
        val gen = ++generation
        activeActionGeneration = gen
        mutableState.update { it.copy(actionInFlight = true, error = null) }
        activeJob = scope.launch {
            val result = runCatching { serviceFactory().acknowledge(occurrence.id) }
            if (!isCurrent(gen, isPoll = false)) return@launch
            finishGeneration(gen, isPoll = false)
            result.onSuccess {
                mutableState.update {
                    it.copy(actionInFlight = false, notice = "已标记为已读。")
                }
                refresh(silent = false)
            }.onFailure { failure ->
                if (failure is CancellationException) throw failure
                mutableState.update {
                    it.copy(
                        actionInFlight = false,
                        error = "标记已读失败：${failure.message ?: "请稍后重试"}",
                    )
                }
            }
        }
    }

    private fun runMutation(
        successNotice: String,
        onSuccess: () -> Unit = {},
        block: suspend (ScheduleService, String) -> Unit,
    ) {
        if (activeActionGeneration != null || mutableState.value.openingSession) return
        activePollGeneration = null
        activeJob?.cancel()
        val gen = ++generation
        activeActionGeneration = gen
        val instanceAtStart = mutableState.value.instanceId
        mutableState.update {
            it.copy(actionInFlight = true, error = null, notice = null, previewNextLocal = null)
        }
        activeJob = scope.launch {
            val result = runCatching { block(serviceFactory(), instanceAtStart) }
            if (!isCurrent(gen, isPoll = false)) return@launch
            finishGeneration(gen, isPoll = false)
            result.onSuccess {
                mutableState.update {
                    it.copy(
                        actionInFlight = false,
                        connected = false,
                        notice = successNotice,
                    )
                }
                onSuccess()
                // Read-after-write only: refresh latest server state.
                refresh(silent = false)
            }.onFailure { failure ->
                if (failure is CancellationException) throw failure
                if (failure is ScheduleApiException && isKnownScheduleRejection(failure.code)) {
                    mutableState.update {
                        it.copy(
                            actionInFlight = false,
                            error = scheduleErrorMessage(failure.code, failure.message),
                        )
                    }
                    refresh(silent = true)
                } else {
                    // Never auto-retry mutations whose server outcome is uncertain.
                    mutableState.update {
                        it.copy(
                            actionInFlight = false,
                            connected = false,
                            needsReview = true,
                            error = "操作未收到可靠确认，已停止自动重试。请刷新并核对最新状态后再操作。${failure.message.orEmpty()}",
                        )
                    }
                    refresh(silent = true)
                }
            }
        }
    }

    private fun isCurrent(gen: Long, isPoll: Boolean): Boolean {
        val activeSlot = if (isPoll) activePollGeneration else activeActionGeneration
        return activeSlot == gen && gen == generation
    }

    private fun finishGeneration(gen: Long, isPoll: Boolean) {
        if (isPoll && activePollGeneration == gen) {
            activePollGeneration = null
        } else if (!isPoll && activeActionGeneration == gen) {
            activeActionGeneration = null
        }
    }
}
