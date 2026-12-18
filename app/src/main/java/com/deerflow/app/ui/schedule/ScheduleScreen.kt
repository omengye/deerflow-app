package com.deerflow.app.ui.schedule

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.deerflow.app.data.schedule.ScheduleChatTarget
import com.deerflow.app.data.schedule.ScheduleGuard
import com.deerflow.app.data.schedule.ScheduleItem
import com.deerflow.app.data.schedule.ScheduleOccurrence
import com.deerflow.app.data.schedule.ScheduleTab
import com.deerflow.app.data.schedule.ScheduleUiState
import com.deerflow.app.data.schedule.formatScheduleTime
import com.deerflow.app.data.schedule.notificationLabel
import com.deerflow.app.data.schedule.outcomeLabel
import com.deerflow.app.data.schedule.permissionLabel
import com.deerflow.app.ui.theme.deerflowColors
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduleScreen(
    vm: ScheduleViewModel,
    notifyTarget: ScheduleChatTarget?,
    onBack: () -> Unit,
    onOpenSession: suspend (
        nativeSessionId: String,
        scheduleName: String,
        workspace: String,
        approval: String,
        dueIso: String,
    ) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = MaterialTheme.deerflowColors
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var creating by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Pair<ScheduleItem, Boolean>?>(null) }
    var deleting by remember { mutableStateOf<ScheduleItem?>(null) }

    BackHandler(onBack = onBack)

    val dialogOpen = creating || editing != null || deleting != null
    LaunchedEffect(vm, lifecycleOwner, dialogOpen) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            vm.refresh(silent = false)
            while (!dialogOpen) {
                delay(10_000)
                vm.refresh(silent = true)
            }
        }
    }

    LaunchedEffect(state.notice) {
        val notice = state.notice ?: return@LaunchedEffect
        snackbar.showSnackbar(notice)
        vm.clearMessage()
    }

    val scheduleNames = remember(state.items) {
        state.items.associate { it.spec.id to it.spec.name }
    }
    val scheduleById = remember(state.items) {
        state.items.associateBy { it.spec.id }
    }

    fun launchOpenSession(item: ScheduleItem?, occurrence: ScheduleOccurrence) {
        val sessionId = occurrence.outcome.sessionId.trim()
        if (sessionId.isEmpty() || occurrence.outcome.status == "running" || state.openingSession) return
        scope.launch {
            vm.setOpeningSession(true)
            try {
                onOpenSession(
                    sessionId,
                    item?.spec?.name.orEmpty(),
                    item?.spec?.workspace ?: state.defaultWorkspace,
                    item?.spec?.approval ?: "read_only",
                    occurrence.due,
                )
            } catch (error: Exception) {
                vm.reportError(
                    "无法打开执行会话（可能仍被占用或已被清理），不会重新执行任务。${error.message.orEmpty()}",
                )
            } finally {
                vm.setOpeningSession(false)
            }
        }
    }

    Scaffold(
        containerColor = scheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("定时任务") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = scheme.background,
                    titleContentColor = scheme.onBackground,
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            vm.clearPreview()
                            creating = true
                        },
                        enabled = !state.busy && !state.needsReview,
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "新建定时任务")
                    }
                    IconButton(
                        onClick = { vm.refresh(silent = false) },
                        enabled = !state.busy,
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新定时任务")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding()),
        ) {
            PrimaryTabRow(
                selectedTabIndex = state.selectedTab.ordinal,
                containerColor = scheme.background,
                contentColor = scheme.primary,
            ) {
                Tab(
                    selected = state.selectedTab == ScheduleTab.LIST,
                    onClick = { vm.selectTab(ScheduleTab.LIST) },
                    text = {
                        val suffix = if (state.loaded) " (${state.items.size})" else ""
                        Text("任务列表$suffix")
                    },
                )
                Tab(
                    selected = state.selectedTab == ScheduleTab.HISTORY,
                    onClick = { vm.selectTab(ScheduleTab.HISTORY) },
                    text = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("执行历史")
                            if (state.unreadHistoryCount > 0) {
                                Badge(
                                    containerColor = scheme.primary,
                                    contentColor = scheme.onPrimary,
                                ) {
                                    Text(state.unreadHistoryCount.toString())
                                }
                            }
                        }
                    },
                )
            }

            if (state.busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 12.dp,
                    bottom = 24.dp + padding.calculateBottomPadding(),
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(key = "status_banners") {
                    ScheduleStatusBanners(
                        state = state,
                        onAcknowledgeReview = vm::acknowledgeReview,
                        onDismissError = vm::clearMessage,
                    )
                }

                when (state.selectedTab) {
                    ScheduleTab.LIST -> {
                        if (!state.loaded && state.busy) {
                            item(key = "loading_list") {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = scheme.surfaceContainerLow,
                                    border = BorderStroke(1.dp, scheme.outlineVariant),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(18.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                        Text("正在读取服务端定时任务…", style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
                        } else if (state.items.isEmpty() && state.loaded) {
                            item(key = "empty_list") {
                                EmptyScheduleState(
                                    icon = Icons.Default.Schedule,
                                    title = "暂无定时任务",
                                    body = "定时任务由服务器调度执行，手机离线或关闭后仍会按计划运行。点击右上角或下方按钮新建任务。",
                                    actionLabel = if (!state.needsReview) "新建定时任务" else null,
                                    onAction = {
                                        vm.clearPreview()
                                        creating = true
                                    },
                                )
                            }
                        } else {
                            items(state.items, key = { "schedule:${it.spec.id}" }) { item ->
                                ScheduleItemCard(
                                    item = item,
                                    locked = state.busy || !state.ready,
                                    openingSession = state.openingSession,
                                    onTogglePause = { vm.togglePause(item) },
                                    onEditTiming = { rearm ->
                                        vm.clearPreview()
                                        editing = item to rearm
                                    },
                                    onDelete = { deleting = item },
                                    onViewHistory = { vm.selectHistoryFilter(item.spec.id, switchToHistoryTab = true) },
                                    onOpenLastSession = { last -> launchOpenSession(item, last) },
                                )
                            }
                        }
                    }

                    ScheduleTab.HISTORY -> {
                        item(key = "history_filter") {
                            HistoryFilterRow(
                                items = state.items,
                                selectedId = state.historyFilterId,
                                enabled = !state.busy,
                                onSelect = { id -> vm.selectHistoryFilter(id, switchToHistoryTab = false) },
                            )
                        }
                        if (state.history.isEmpty() && state.loaded && !state.busy) {
                            item(key = "empty_history") {
                                EmptyScheduleState(
                                    icon = Icons.Default.History,
                                    title = "暂无执行记录",
                                    body = if (state.historyFilterId.isBlank()) {
                                        "当定时任务触发后，每次执行的摘要、通知状态和关联会话都会记录在这里。"
                                    } else {
                                        "该任务暂时还没有执行记录。"
                                    },
                                    actionLabel = if (state.historyFilterId.isNotBlank()) "查看全部任务历史" else null,
                                    onAction = { vm.selectHistoryFilter("") },
                                )
                            }
                        } else {
                            items(state.history, key = { "occ:${it.id}" }) { occ ->
                                val parent = scheduleById[occ.scheduleId]
                                OccurrenceCard(
                                    occurrence = occ,
                                    scheduleName = scheduleNames[occ.scheduleId] ?: occ.scheduleId,
                                    busy = state.busy,
                                    onOpenSession = { launchOpenSession(parent, occ) },
                                    onAcknowledge = { vm.acknowledge(occ) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (creating) {
        CreateScheduleDialog(
            state = state,
            notifyTarget = notifyTarget,
            onDismiss = {
                vm.clearPreview()
                creating = false
            },
            onPreview = { kind, value, tz -> vm.previewTiming(kind, value, tz) },
            onCreate = { name, workspace, prompt, kind, value, tz, approval, target ->
                vm.createSchedule(
                    name = name,
                    workspace = workspace,
                    prompt = prompt,
                    kind = kind,
                    value = value,
                    timezone = tz,
                    approval = approval,
                    notifyTarget = target,
                    onSuccess = { creating = false },
                )
            },
        )
    }

    editing?.let { (item, rearm) ->
        RescheduleDialog(
            item = item,
            rearm = rearm,
            state = state,
            onDismiss = {
                vm.clearPreview()
                editing = null
            },
            onPreview = { kind, value, tz -> vm.previewTiming(kind, value, tz) },
            onSave = { kind, value, tz ->
                vm.reschedule(
                    item = item,
                    kind = kind,
                    value = value,
                    timezone = tz,
                    rearm = rearm,
                    onSuccess = { editing = null },
                )
            },
        )
    }

    deleting?.let { item ->
        val valid = ScheduleGuard.from(item, state.instanceId).matches(state.items, state.instanceId) &&
            !item.active
        AlertDialog(
            onDismissRequest = { if (!state.busy) deleting = null },
            title = { Text("删除定时任务") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("确定删除「${item.spec.name}」吗？此操作取消未来触发，保留已有执行历史和关联会话。")
                    if (!valid) {
                        Text(
                            text = "任务状态已变化或正在执行，请取消并刷新后重试。",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { vm.deleteSchedule(item) { deleting = null } },
                    enabled = !state.busy && state.ready && valid,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = scheme.error,
                        contentColor = scheme.onError,
                    ),
                ) {
                    Text("删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }, enabled = !state.busy) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun ScheduleStatusBanners(
    state: ScheduleUiState,
    onAcknowledgeReview: () -> Unit,
    onDismissError: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = MaterialTheme.deerflowColors

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = scheme.surfaceContainerLow,
            border = BorderStroke(1.dp, scheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "由服务器后台调度执行；手机离线不影响触发。新建任务默认 Full Access（普通工具自动执行，专门的安全审核依然生效）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                if (state.loaded && !state.connected) {
                    Text(
                        text = "当前连接不可用，以下为上次读取的数据，暂不可修改。",
                        style = MaterialTheme.typography.labelMedium,
                        color = semantic.warning,
                    )
                } else if (state.loaded && state.status.rescheduleVersion != 1) {
                    Text(
                        text = "服务端版本暂不支持完整定时管理（reschedule_version=${state.status.rescheduleVersion}），请升级并重启服务端。",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.error,
                    )
                } else if (state.loaded && !state.status.running) {
                    Text(
                        text = "服务端调度器未运行，暂不可修改。${state.status.error}",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.error,
                    )
                }
            }
        }

        if (state.needsReview) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = semantic.warningContainer,
                border = BorderStroke(1.dp, semantic.warning.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = semantic.warning,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "上次修改未收到可靠回执，已停止自动重试。请刷新并核对下方最新状态后再继续操作。",
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.onWarningContainer,
                        )
                    }
                    OutlinedButton(
                        onClick = onAcknowledgeReview,
                        enabled = !state.busy,
                    ) {
                        Text("已核对最新状态，解除锁定")
                    }
                }
            }
        }

        state.error?.let { err ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = scheme.errorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onErrorContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismissError) {
                        Text("关闭", color = scheme.onErrorContainer)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleItemCard(
    item: ScheduleItem,
    locked: Boolean,
    openingSession: Boolean,
    onTogglePause: () -> Unit,
    onEditTiming: (rearm: Boolean) -> Unit,
    onDelete: () -> Unit,
    onViewHistory: () -> Unit,
    onOpenLastSession: (ScheduleOccurrence) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = MaterialTheme.deerflowColors
    var expandedPrompt by remember(item.spec.id) { mutableStateOf(false) }
    val ended = item.isEndedOnce

    val (badgeBg, badgeFg) = when {
        item.active -> scheme.primaryContainer to scheme.onPrimaryContainer
        item.needsAttention -> semantic.warningContainer to semantic.onWarningContainer
        !item.paused -> semantic.successContainer to semantic.onSuccessContainer
        else -> scheme.surfaceContainerHigh to scheme.onSurfaceVariant
    }
    val statusText = if (item.active) "${item.planLabel} · 执行中" else item.planLabel

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = scheme.surfaceContainerLow,
        border = BorderStroke(1.dp, scheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = item.spec.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                StatusPill(text = statusText, containerColor = badgeBg, contentColor = badgeFg)
            }

            Text(
                text = "${item.ruleLabel} · 时区 ${item.spec.timezone}",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurface,
            )

            val nextDisplay = formatScheduleTime(item.nextLocal).ifBlank { "无" }
            val pausedHint = if (item.paused && !ended) "（已暂停，不会触发）" else ""
            Text(
                text = "下次计划执行：$nextDisplay$pausedHint",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )

            val sourceKind = item.spec.source?.kind?.takeIf(String::isNotBlank) ?: "本机"
            val notifyLabel = when {
                item.spec.notify?.channel == "desktop" ->
                    if (item.spec.notify.conversation !in setOf("", "desktop")) "原会话" else "定时任务页"
                item.spec.notify != null -> item.spec.notify.channel
                item.spec.notifyWeChat.isNotBlank() -> "wechat"
                else -> "仅保留执行记录"
            }
            Text(
                text = "权限：${permissionLabel(item.spec.approval)} · 来源：$sourceKind · 通知：$notifyLabel",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )

            Text(
                text = "工作目录：${item.spec.workspace}",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            if (item.spec.prompt.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = scheme.surfaceContainer,
                    onClick = { expandedPrompt = !expandedPrompt },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = item.spec.prompt,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurface,
                        maxLines = if (expandedPrompt) 12 else 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            item.last?.let { last ->
                HorizontalDivider(color = scheme.outlineVariant)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "最近执行：${formatScheduleTime(last.due)} · ${outcomeLabel(last.outcome.status)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurface,
                    )
                    if (last.notification.isNotBlank()) {
                        Text(
                            text = "服务端投递：${notificationLabel(last.notification)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    if (last.outcome.text.isNotBlank()) {
                        Text(
                            text = last.outcome.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (last.outcome.sessionId.isNotBlank()) {
                        OutlinedButton(
                            onClick = { onOpenLastSession(last) },
                            enabled = !openingSession && last.outcome.status != "running",
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (last.outcome.status == "running") "执行中（后台持有会话）"
                                else "打开最近执行会话",
                            )
                        }
                    }
                }
            }

            if (item.active) {
                Text(
                    text = "当前正在执行中，暂不可改时间或删除；可暂停后续触发。",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.primary,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onTogglePause,
                    enabled = !locked && !(item.paused && (item.active || ended)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        if (item.paused) Icons.Default.PlayArrow else Icons.Default.Pause,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (item.paused) "恢复" else "暂停")
                }

                OutlinedButton(
                    onClick = { onEditTiming(ended) },
                    enabled = !locked && !item.active,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (ended) "重新安排" else "改时间")
                }

                OutlinedButton(
                    onClick = onViewHistory,
                    enabled = !openingSession,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        Icons.Default.History,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("历史")
                }

                OutlinedButton(
                    onClick = onDelete,
                    enabled = !locked && !item.active,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        Icons.Default.DeleteOutline,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("删除")
                }
            }
        }
    }
}

@Composable
private fun HistoryFilterRow(
    items: List<ScheduleItem>,
    selectedId: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterChip(
            selected = selectedId.isBlank(),
            onClick = { onSelect("") },
            enabled = enabled,
            label = { Text("全部任务") },
        )
        items.forEach { item ->
            FilterChip(
                selected = selectedId == item.spec.id,
                onClick = { onSelect(item.spec.id) },
                enabled = enabled,
                label = {
                    Text(
                        text = item.spec.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OccurrenceCard(
    occurrence: ScheduleOccurrence,
    scheduleName: String,
    busy: Boolean,
    onOpenSession: () -> Unit,
    onAcknowledge: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = MaterialTheme.deerflowColors
    var expanded by remember(occurrence.id) { mutableStateOf(false) }

    val (badgeBg, badgeFg) = when (occurrence.outcome.status) {
        "running" -> scheme.primaryContainer to scheme.onPrimaryContainer
        "completed" -> semantic.successContainer to semantic.onSuccessContainer
        "needs_attention", "unknown" -> semantic.warningContainer to semantic.onWarningContainer
        else -> scheme.surfaceContainerHigh to scheme.onSurfaceVariant
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = scheme.surfaceContainerLow,
        border = BorderStroke(1.dp, scheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                ) {
                    if (!occurrence.read) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(scheme.primary),
                        )
                    }
                    Text(
                        text = scheduleName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                StatusPill(
                    text = outcomeLabel(occurrence.outcome.status),
                    containerColor = badgeBg,
                    contentColor = badgeFg,
                )
            }

            Text(
                text = "触发时间：${formatScheduleTime(occurrence.due)}",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )

            if (occurrence.notification.isNotBlank()) {
                Text(
                    text = "服务端投递：${notificationLabel(occurrence.notification)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }

            if (occurrence.outcome.text.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = scheme.surfaceContainer,
                    onClick = { expanded = !expanded },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = occurrence.outcome.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurface,
                        maxLines = if (expanded) 16 else 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (occurrence.outcome.sessionId.isNotBlank()) {
                    OutlinedButton(
                        onClick = onOpenSession,
                        enabled = !busy && occurrence.outcome.status != "running",
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (occurrence.outcome.status == "running") "执行中" else "查看执行会话")
                    }
                }
                if (!occurrence.read) {
                    OutlinedButton(
                        onClick = onAcknowledge,
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Icon(
                            Icons.Default.Check,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("标为已读")
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun EmptyScheduleState(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    body: String,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = scheme.surfaceContainerLow,
        border = BorderStroke(1.dp, scheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(scheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = scheme.primary)
            }
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (actionLabel != null) {
                Spacer(Modifier.height(4.dp))
                Button(onClick = onAction) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CreateScheduleDialog(
    state: ScheduleUiState,
    notifyTarget: ScheduleChatTarget?,
    onDismiss: () -> Unit,
    onPreview: (kind: String, value: String, timezone: String) -> Unit,
    onCreate: (
        name: String,
        workspace: String,
        prompt: String,
        kind: String,
        value: String,
        timezone: String,
        approval: String,
        target: ScheduleChatTarget?,
    ) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var workspace by remember { mutableStateOf(state.defaultWorkspace) }
    var kind by remember { mutableStateOf("cron") }
    var value by remember { mutableStateOf("0 9 * * *") }
    var timezone by remember { mutableStateOf("Asia/Shanghai") }
    var approval by remember { mutableStateOf("allow_always") }
    val supportsNotify = state.status.desktopNotifyVersion >= 1
    var chosenTarget by remember { mutableStateOf(notifyTarget?.takeIf { supportsNotify }) }
    val bindingValid = chosenTarget == null || (supportsNotify && state.ready && notifyTarget != null &&
        chosenTarget?.profileKey == notifyTarget.profileKey && chosenTarget?.nativeSessionId == notifyTarget.nativeSessionId)

    AlertDialog(
        onDismissRequest = { if (!state.busy) onDismiss() },
        title = { Text("新建定时任务") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("任务名称") },
                    placeholder = { Text("例如：每日新闻摘要") },
                    singleLine = true,
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text("执行 Prompt") },
                    placeholder = { Text("每次触发时发送给 Agent 的完整指令") },
                    minLines = 3,
                    maxLines = 5,
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("结果通知", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = chosenTarget != null,
                        onClick = { chosenTarget = notifyTarget },
                        enabled = !state.busy && supportsNotify && notifyTarget != null,
                        label = { Text("发回当前会话") },
                    )
                    FilterChip(
                        selected = chosenTarget == null,
                        onClick = { chosenTarget = null },
                        enabled = !state.busy,
                        label = { Text("仅保留执行记录") },
                    )
                }
                Text(
                    text = when {
                        !bindingValid -> "会话或连接已变化，请重新选择通知方式。"
                        !supportsNotify -> "当前服务未提供原会话通知。"
                        notifyTarget == null -> "请先打开已同步的聊天，再创建任务以接收会话通知。"
                        chosenTarget != null -> "结果将发回「${notifyTarget.title}」。手机提醒可在设置的「定时任务通知」中调整。"
                        else -> "请在执行历史中查看结果。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (bindingValid) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
                TimingEditorFields(
                    kind = kind,
                    value = value,
                    timezone = timezone,
                    rearm = false,
                    enabled = !state.busy,
                    previewBusy = state.previewBusy,
                    previewNextLocal = state.previewNextLocal,
                    onKindChange = { nextKind ->
                        kind = nextKind
                        value = defaultTimingValue(nextKind, timezone)
                    },
                    onValueChange = { value = it },
                    onTimezoneChange = { timezone = it },
                    onPreview = { onPreview(kind, value, timezone) },
                )
                OutlinedTextField(
                    value = workspace,
                    onValueChange = { workspace = it },
                    label = { Text("服务器工作目录（绝对路径）") },
                    singleLine = true,
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("工具权限", style = MaterialTheme.typography.labelMedium)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf(
                        "allow_always" to "Full Access",
                        "read_only" to "只读",
                        "ask" to "询问",
                    ).forEach { (code, label) ->
                        FilterChip(
                            selected = approval == code,
                            onClick = { approval = code },
                            enabled = !state.busy,
                            label = { Text(label) },
                        )
                    }
                }
                state.error?.let { err ->
                    Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onCreate(name, workspace, prompt, kind, value, timezone, approval, chosenTarget) },
                enabled = !state.busy && !state.needsReview && bindingValid,
            ) {
                Text("创建任务")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !state.busy) {
                Text("取消")
            }
        },
    )
}

@Composable
private fun RescheduleDialog(
    item: ScheduleItem,
    rearm: Boolean,
    state: ScheduleUiState,
    onDismiss: () -> Unit,
    onPreview: (kind: String, value: String, timezone: String) -> Unit,
    onSave: (kind: String, value: String, timezone: String) -> Unit,
) {
    val guard = remember(item.spec.id, item.revision, state.instanceId) {
        ScheduleGuard.from(item, state.instanceId)
    }
    var kind by remember(item.spec.id, rearm) {
        mutableStateOf(if (rearm) "once" else item.spec.kind.ifBlank { "cron" })
    }
    var timezone by remember(item.spec.id) {
        mutableStateOf(item.spec.timezone.ifBlank { "Asia/Shanghai" })
    }
    var value by remember(item.spec.id, rearm) {
        mutableStateOf(
            when {
                rearm -> defaultTimingValue("once", item.spec.timezone.ifBlank { "Asia/Shanghai" })
                item.spec.kind == "once" -> item.spec.at
                item.spec.kind == "cron" -> item.spec.cron
                item.spec.kind == "interval" -> item.spec.everySeconds.toString()
                else -> "0 9 * * *"
            },
        )
    }
    val stale = !guard.matches(state.items, state.instanceId) || item.active

    AlertDialog(
        onDismissRequest = { if (!state.busy) onDismiss() },
        title = {
            Text(if (rearm) "重新安排单次任务" else "修改定时时间")
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = item.spec.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                if (stale) {
                    Text(
                        text = "任务状态已变化或服务已重启，请取消并刷新后重新编辑。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                TimingEditorFields(
                    kind = kind,
                    value = value,
                    timezone = timezone,
                    rearm = rearm,
                    enabled = !state.busy && !stale,
                    previewBusy = state.previewBusy,
                    previewNextLocal = state.previewNextLocal,
                    onKindChange = { nextKind ->
                        if (!rearm && kind != nextKind) {
                            kind = nextKind
                            value = defaultTimingValue(nextKind, timezone)
                        }
                    },
                    onValueChange = { value = it },
                    onTimezoneChange = { timezone = it },
                    onPreview = { onPreview(kind, value, timezone) },
                )
                Text(
                    text = if (rearm) {
                        "保存后将重新启用此单次任务，原有执行历史保留。"
                    } else {
                        "仅修改定时规则和时区；已暂停的任务保持暂停，任务内容与权限不变。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                state.error?.let { err ->
                    Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(kind, value, timezone) },
                enabled = !state.busy && state.ready && !stale,
            ) {
                Text("保存时间")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !state.busy) {
                Text("取消")
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimingEditorFields(
    kind: String,
    value: String,
    timezone: String,
    rearm: Boolean,
    enabled: Boolean,
    previewBusy: Boolean,
    previewNextLocal: String?,
    onKindChange: (String) -> Unit,
    onValueChange: (String) -> Unit,
    onTimezoneChange: (String) -> Unit,
    onPreview: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("触发方式", style = MaterialTheme.typography.labelMedium)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf("once" to "单次", "interval" to "固定间隔", "cron" to "Cron").forEach { (k, label) ->
                FilterChip(
                    selected = kind == k,
                    onClick = { onKindChange(k) },
                    enabled = enabled && !rearm,
                    label = { Text(label) },
                )
            }
        }

        val presets = when (kind) {
            "once" -> listOf(
                "10分钟后" to futureIsoAfterMinutes(10, timezone),
                "1小时后" to futureIsoAfterMinutes(60, timezone),
                "明天09:00" to tomorrowAtNineIso(timezone),
            )
            "interval" -> listOf(
                "每10分钟" to "600",
                "每1小时" to "3600",
                "每24小时" to "86400",
            )
            else -> listOf(
                "每天09:00" to "0 9 * * *",
                "工作日09:00" to "0 9 * * 1-5",
                "每周一09:00" to "0 9 * * 1",
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            presets.forEach { (label, presetValue) ->
                FilterChip(
                    selected = value.trim() == presetValue,
                    onClick = { onValueChange(presetValue) },
                    enabled = enabled,
                    label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }

        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = {
                Text(
                    when (kind) {
                        "once" -> "执行时间（RFC3339 含时区偏移）"
                        "interval" -> "间隔秒数（60–31536000）"
                        else -> "五段 Cron（分 时 日 月 周）"
                    },
                )
            },
            placeholder = {
                Text(
                    when (kind) {
                        "once" -> "2026-12-10T18:00:00+08:00"
                        "interval" -> "3600"
                        else -> "0 9 * * 1-5"
                    },
                )
            },
            singleLine = true,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = timezone,
            onValueChange = onTimezoneChange,
            label = { Text("IANA 时区") },
            placeholder = { Text("Asia/Shanghai") },
            singleLine = true,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onPreview,
                enabled = enabled && !previewBusy,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(if (previewBusy) "计算中…" else "预览下次时间")
            }
            if (!previewNextLocal.isNullOrBlank()) {
                Text(
                    text = previewNextLocal,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.primary,
                )
            }
        }
    }
}

private fun defaultTimingValue(kind: String, timezone: String): String = when (kind) {
    "once" -> futureIsoAfterMinutes(60, timezone)
    "interval" -> "3600"
    else -> "0 9 * * *"
}

private fun safeZoneId(timezone: String): ZoneId =
    runCatching { ZoneId.of(timezone.trim().ifBlank { "Asia/Shanghai" }) }
        .getOrDefault(ZoneId.of("Asia/Shanghai"))

private fun futureIsoAfterMinutes(minutes: Long, timezone: String): String =
    OffsetDateTime.now(safeZoneId(timezone))
        .plusMinutes(minutes)
        .withSecond(0)
        .withNano(0)
        .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

private fun tomorrowAtNineIso(timezone: String): String =
    OffsetDateTime.now(safeZoneId(timezone))
        .plusDays(1)
        .with(LocalTime.of(9, 0))
        .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
