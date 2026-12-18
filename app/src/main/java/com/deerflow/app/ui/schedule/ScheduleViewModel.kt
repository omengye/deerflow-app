package com.deerflow.app.ui.schedule

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.deerflow.app.data.schedule.ScheduleApi
import com.deerflow.app.data.schedule.ScheduleChatTarget
import com.deerflow.app.data.schedule.ScheduleItem
import com.deerflow.app.data.schedule.ScheduleOccurrence
import com.deerflow.app.data.schedule.ScheduleStore
import com.deerflow.app.data.schedule.ScheduleTab
import com.deerflow.app.data.schedule.ScheduleUiState
import com.deerflow.app.data.settings.SettingsStore
import kotlinx.coroutines.flow.StateFlow

class ScheduleViewModel(app: Application) : AndroidViewModel(app) {
    private val settingsStore = SettingsStore(app)
    private val store = ScheduleStore(
        scope = viewModelScope,
        serviceFactory = { ScheduleApi(settingsStore.current()) },
        defaultWorkspaceProvider = { settingsStore.current().workspace },
    )

    val state: StateFlow<ScheduleUiState> = store.state

    fun refresh(silent: Boolean = false) = store.refresh(silent)

    fun selectTab(tab: ScheduleTab) = store.selectTab(tab)

    fun selectHistoryFilter(scheduleId: String, switchToHistoryTab: Boolean = false) =
        store.selectHistoryFilter(scheduleId, switchToHistoryTab)

    fun previewTiming(kind: String, value: String, timezone: String) =
        store.previewTiming(kind, value, timezone)

    fun clearPreview() = store.clearPreview()

    fun createSchedule(
        name: String,
        workspace: String,
        prompt: String,
        kind: String,
        value: String,
        timezone: String,
        approval: String,
        notifyTarget: ScheduleChatTarget?,
        onSuccess: () -> Unit = {},
    ) = store.createSchedule(
        name = name,
        workspace = workspace,
        prompt = prompt,
        kind = kind,
        value = value,
        timezone = timezone,
        approval = approval,
        notifyTarget = notifyTarget,
        onSuccess = onSuccess,
    )

    fun reschedule(
        item: ScheduleItem,
        kind: String,
        value: String,
        timezone: String,
        rearm: Boolean,
        onSuccess: () -> Unit = {},
    ) = store.reschedule(
        item = item,
        kind = kind,
        value = value,
        timezone = timezone,
        rearm = rearm,
        onSuccess = onSuccess,
    )

    fun togglePause(item: ScheduleItem) = store.togglePause(item)

    fun deleteSchedule(item: ScheduleItem, onSuccess: () -> Unit = {}) =
        store.deleteSchedule(item, onSuccess)

    fun acknowledge(occurrence: ScheduleOccurrence) = store.acknowledge(occurrence)

    fun acknowledgeReview() = store.acknowledgeReview()

    fun clearMessage() = store.clearMessage()

    fun setOpeningSession(opening: Boolean) = store.setOpeningSession(opening)

    fun reportError(message: String) = store.reportError(message)
}
