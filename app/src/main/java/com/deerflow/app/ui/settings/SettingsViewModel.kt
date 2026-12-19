package com.deerflow.app.ui.settings

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.deerflow.app.data.settings.AppSettings
import com.deerflow.app.data.settings.BackupFormatException
import com.deerflow.app.data.settings.BackupInspection
import com.deerflow.app.data.settings.BackupInvalidPasswordException
import com.deerflow.app.data.settings.SettingsBackup
import com.deerflow.app.data.settings.SettingsBackupManifest
import com.deerflow.app.data.settings.SettingsBackupPayload
import com.deerflow.app.data.settings.SettingsStore
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PendingRestoreBackup(
    val manifest: SettingsBackupManifest,
    val payload: SettingsBackupPayload,
)

data class SettingsUiState(
    val draft: AppSettings = AppSettings(),
    val keepBackgroundConnection: Boolean = false,
    val scheduleAlerts: Boolean = true,
    val ttsSummary: String = "未配置",
    val asrSummary: String = "未配置",
    val loaded: Boolean = false,
    val saving: Boolean = false,
    val saveError: String? = null,
    val saved: Boolean = false,
    val backupBusy: Boolean = false,
    val backupNotice: String? = null,
    val backupError: String? = null,
    val pendingEncryptedBackup: BackupInspection? = null,
    val unlockError: String? = null,
    val pendingRestore: PendingRestoreBackup? = null,
) {
    val canSave: Boolean get() = loaded && !saving && !backupBusy && draft.validationError == null
}

class SettingsViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SettingsStore(app)
    private val mutableState = MutableStateFlow(SettingsUiState())
    val state = mutableState.asStateFlow()
    init {
        viewModelScope.launch {
            try {
                val stored = store.current()
                mutableState.update { it.copy(draft = stored, loaded = true) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { mutableState.update { it.copy(saveError = "无法读取设置，请返回后重试") } }
        }
        viewModelScope.launch {
            store.backgroundKeepAliveFlow.collect { enabled ->
                mutableState.update { it.copy(keepBackgroundConnection = enabled) }
            }
        }
        viewModelScope.launch {
            store.scheduleAlertsFlow.collect { enabled ->
                mutableState.update { it.copy(scheduleAlerts = enabled) }
            }
        }
        viewModelScope.launch {
            store.asrFlow.collect { asr ->
                val label = when {
                    asr.isReady -> asr.model.label
                    asr.apiKey.isBlank() -> "配置百炼模型和 API Key"
                    else -> "已关闭"
                }
                mutableState.update { it.copy(asrSummary = label) }
            }
        }
        viewModelScope.launch {
            store.ttsFlow.collect { tts ->
                mutableState.update { it.copy(ttsSummary = tts.summaryLabel()) }
            }
        }
    }
    private fun edit(transform: AppSettings.() -> AppSettings) {
        if (!state.value.saving) mutableState.update { it.copy(draft = it.draft.transform(), saveError = null) }
    }
    fun endpointChanged(value: String) = edit { copy(endpoint = value) }
    fun tokenChanged(value: String) = edit { copy(token = value) }
    fun workspaceChanged(value: String) = edit { copy(workspace = value) }
    fun selectModel(value: String?) = edit { copy(modelName = value?.takeIf(String::isNotBlank)) }
    fun keepBackgroundConnectionChanged(enabled: Boolean) {
        mutableState.update { it.copy(keepBackgroundConnection = enabled, saveError = null) }
        viewModelScope.launch {
            try {
                store.setKeepBackgroundConnection(enabled)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                val persisted = runCatching { store.backgroundKeepAliveFlow.first() }.getOrDefault(!enabled)
                mutableState.update { it.copy(keepBackgroundConnection = persisted, saveError = "无法保存后台连接设置，请重试") }
            }
        }
    }
    fun scheduleAlertsChanged(enabled: Boolean) {
        viewModelScope.launch {
            try {
                store.setScheduleAlerts(enabled)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                mutableState.update { it.copy(saveError = "无法保存定时任务通知设置，请重试") }
            }
        }
    }
    fun save() {
        if (!state.value.canSave) return
        val draft = state.value.draft
        mutableState.update { it.copy(saving = true, saveError = null) }
        viewModelScope.launch {
            try {
                store.save(draft)
                mutableState.update { it.copy(saving = false, saved = true) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { mutableState.update { it.copy(saving = false, saveError = "保存失败，请重试") } }
        }
    }

    fun clearBackupMessages() {
        mutableState.update { it.copy(backupNotice = null, backupError = null) }
    }

    fun exportBackup(uri: Uri, password: String?, appVersion: String) {
        if (state.value.backupBusy || state.value.saving) return
        mutableState.update { it.copy(backupBusy = true, backupNotice = null, backupError = null) }
        viewModelScope.launch {
            try {
                val payload = store.exportBackupPayload()
                val zipBytes = withContext(Dispatchers.Default) {
                    SettingsBackup.exportZip(payload = payload, password = password, appVersion = appVersion)
                }
                withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    resolver.openOutputStream(uri)?.use { stream ->
                        stream.write(zipBytes)
                        stream.flush()
                    } ?: error("无法打开导出文件")
                }
                val modeLabel = if (!password.isNullOrEmpty()) "加密" else "明文"
                mutableState.update {
                    it.copy(
                        backupBusy = false,
                        backupNotice = "已导出${modeLabel}设置备份（ZIP）",
                        backupError = null,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: BackupFormatException) {
                mutableState.update {
                    it.copy(backupBusy = false, backupError = error.message ?: "导出设置失败")
                }
            } catch (_: Exception) {
                mutableState.update {
                    it.copy(backupBusy = false, backupError = "导出备份失败，请确认目标位置可写")
                }
            }
        }
    }

    fun inspectBackup(uri: Uri) {
        if (state.value.backupBusy || state.value.saving) return
        mutableState.update {
            it.copy(
                backupBusy = true,
                backupNotice = null,
                backupError = null,
                pendingEncryptedBackup = null,
                unlockError = null,
                pendingRestore = null,
            )
        }
        viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    resolver.openInputStream(uri)?.use { input ->
                        val limit = SettingsBackup.MAX_ZIP_BYTES
                        val buffer = ByteArray(16 * 1024)
                        val out = ByteArrayOutputStream()
                        var total = 0
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > limit) throw BackupFormatException("备份文件过大，无法导入")
                            out.write(buffer, 0, read)
                        }
                        out.toByteArray()
                    } ?: throw BackupFormatException("无法读取所选备份文件")
                }
                val inspection = withContext(Dispatchers.Default) {
                    SettingsBackup.inspectZip(bytes)
                }
                if (inspection.manifest.encrypted) {
                    mutableState.update {
                        it.copy(
                            backupBusy = false,
                            pendingEncryptedBackup = inspection,
                            unlockError = null,
                        )
                    }
                } else {
                    val payload = inspection.payload ?: throw BackupFormatException("备份内容缺失")
                    mutableState.update {
                        it.copy(
                            backupBusy = false,
                            pendingRestore = PendingRestoreBackup(inspection.manifest, payload),
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: BackupFormatException) {
                mutableState.update {
                    it.copy(backupBusy = false, backupError = error.message ?: "备份文件无效")
                }
            } catch (_: Exception) {
                mutableState.update {
                    it.copy(backupBusy = false, backupError = "无法读取或解析备份文件")
                }
            }
        }
    }

    fun unlockBackup(password: String) {
        val inspection = state.value.pendingEncryptedBackup ?: return
        if (state.value.backupBusy) return
        mutableState.update { it.copy(backupBusy = true, unlockError = null) }
        viewModelScope.launch {
            try {
                val payload = withContext(Dispatchers.Default) {
                    SettingsBackup.decryptInspection(inspection, password)
                }
                mutableState.update {
                    it.copy(
                        backupBusy = false,
                        pendingEncryptedBackup = null,
                        unlockError = null,
                        pendingRestore = PendingRestoreBackup(inspection.manifest, payload),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: BackupInvalidPasswordException) {
                mutableState.update {
                    it.copy(backupBusy = false, unlockError = error.message ?: "备份密码错误")
                }
            } catch (error: BackupFormatException) {
                mutableState.update {
                    it.copy(
                        backupBusy = false,
                        pendingEncryptedBackup = null,
                        unlockError = null,
                        backupError = error.message ?: "加密备份文件损坏",
                    )
                }
            } catch (_: Exception) {
                mutableState.update {
                    it.copy(backupBusy = false, unlockError = "解密失败，请重试")
                }
            }
        }
    }

    fun confirmRestore() {
        val pending = state.value.pendingRestore ?: return
        if (state.value.backupBusy || state.value.saving) return
        mutableState.update { it.copy(backupBusy = true, backupError = null, backupNotice = null) }
        viewModelScope.launch {
            try {
                store.restoreBackupPayload(pending.payload)
                val restored = store.current()
                mutableState.update {
                    it.copy(
                        draft = restored,
                        loaded = true,
                        saveError = null,
                        backupBusy = false,
                        pendingRestore = null,
                        backupNotice = "设置已从备份还原",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: BackupFormatException) {
                mutableState.update {
                    it.copy(
                        backupBusy = false,
                        pendingRestore = null,
                        backupError = error.message ?: "备份数据校验失败",
                    )
                }
            } catch (_: Exception) {
                mutableState.update {
                    it.copy(
                        backupBusy = false,
                        pendingRestore = null,
                        backupError = "还原设置失败，请重试",
                    )
                }
            }
        }
    }

    fun dismissBackupDialogs() {
        if (state.value.backupBusy) return
        mutableState.update {
            it.copy(
                pendingEncryptedBackup = null,
                unlockError = null,
                pendingRestore = null,
            )
        }
    }
}
