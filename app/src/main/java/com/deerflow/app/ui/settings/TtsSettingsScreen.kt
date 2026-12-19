package com.deerflow.app.ui.settings

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.deerflow.app.data.settings.SettingsStore
import com.deerflow.app.data.tts.TtsAudioCache
import com.deerflow.app.data.tts.TtsClient
import com.deerflow.app.data.tts.TtsPlaybackManager
import com.deerflow.app.data.tts.TtsProvider
import com.deerflow.app.data.tts.TtsSettings
import com.deerflow.app.ui.theme.deerflowColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class TtsSettingsUiState(
    val draft: TtsSettings = TtsSettings(),
    val loaded: Boolean = false,
    val saving: Boolean = false,
    val saved: Boolean = false,
    val testing: Boolean = false,
    val cacheSizeBytes: Long = 0L,
    val error: String? = null,
    val notice: String? = null,
)

class TtsSettingsViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SettingsStore(app)
    private val cache = TtsAudioCache(TtsPlaybackManager.defaultCacheDir(app))
    private val client = TtsClient(cache)
    private val player = TtsPlaybackManager(app, viewModelScope, client)

    private val mutableState = MutableStateFlow(TtsSettingsUiState())
    val state = mutableState.asStateFlow()
    private var previewGeneration = 0L

    init {
        viewModelScope.launch {
            val loadedSettings = runCatching { store.currentTts() }
            val size = withContext(Dispatchers.IO) { cache.totalSizeBytes() }
            mutableState.value = loadedSettings.fold(
                onSuccess = {
                    TtsSettingsUiState(draft = it, loaded = true, cacheSizeBytes = size)
                },
                onFailure = {
                    TtsSettingsUiState(
                        loaded = true,
                        cacheSizeBytes = size,
                        error = "无法读取语音设置，请重新配置",
                    )
                },
            )
        }
    }

    fun edit(change: (TtsSettings) -> TtsSettings) {
        if (mutableState.value.saving) return
        mutableState.value = mutableState.value.copy(
            draft = change(mutableState.value.draft),
            error = null,
            notice = null,
        )
    }

    fun savedHandled() {
        mutableState.value = mutableState.value.copy(saved = false)
    }

    fun selectProvider(provider: TtsProvider) {
        val state = mutableState.value
        if (!state.loaded || state.saving || state.draft.provider == provider) return
        if (state.testing) stopTestVoice()
        edit { it.withProvider(provider) }
    }

    fun stopTestVoice() {
        if (!mutableState.value.testing) return
        previewGeneration++
        player.stop()
        mutableState.value = mutableState.value.copy(testing = false, notice = null)
    }

    fun toggleTestVoice() {
        if (mutableState.value.testing) {
            stopTestVoice()
            return
        }

        val normalized = mutableState.value.draft.normalized()
        normalized.connectionValidationError?.let { validationError ->
            mutableState.value = mutableState.value.copy(error = validationError, notice = null)
            return
        }

        val generation = ++previewGeneration
        mutableState.value = mutableState.value.copy(
            testing = true,
            error = null,
            notice = "正在连接 ${normalized.provider.displayName} 并试听…",
        )
        viewModelScope.launch {
            if (generation != previewGeneration) return@launch
            val result = player.playTestSample(normalized)
            if (generation != previewGeneration) return@launch
            val error = result.exceptionOrNull()
            mutableState.value = mutableState.value.copy(
                testing = false,
                notice = if (result.isSuccess) "试听完成，语音服务连接正常" else null,
                error = when (error) {
                    null, is CancellationException -> null
                    else -> error.message ?: "试听失败，请检查配置和网络"
                },
            )
        }
    }

    fun clearCache() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { cache.clear() }
            val size = withContext(Dispatchers.IO) { cache.totalSizeBytes() }
            mutableState.value = mutableState.value.copy(
                cacheSizeBytes = size,
                notice = "已清空本地语音缓存",
                error = null,
            )
        }
    }

    fun save() {
        if (!mutableState.value.loaded || mutableState.value.saving) return
        val normalized = mutableState.value.draft.normalized()
        normalized.validationError?.let { validationError ->
            mutableState.value = mutableState.value.copy(error = validationError, notice = null)
            return
        }

        mutableState.value = mutableState.value.copy(saving = true, error = null, notice = null)
        viewModelScope.launch {
            try {
                store.saveTts(normalized)
                mutableState.value = mutableState.value.copy(
                    draft = normalized,
                    saving = false,
                    saved = true,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableState.value = mutableState.value.copy(
                    saving = false,
                    error = "语音设置保存失败，请重试",
                )
            }
        }
    }

    override fun onCleared() {
        player.release()
        super.onCleared()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TtsSettingsScreen(
    onBack: () -> Unit,
    vm: TtsSettingsViewModel = viewModel(),
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = MaterialTheme.deerflowColors
    val state by vm.state.collectAsStateWithLifecycle()
    val draft = state.draft
    val enabled = state.loaded && !state.saving
    var showApiKey by remember(draft.provider) { mutableStateOf(false) }

    BackHandler { if (!state.saving) onBack() }
    LifecycleResumeEffect(vm) { onPauseOrDispose { vm.stopTestVoice() } }
    LaunchedEffect(state.saved) {
        if (state.saved) {
            vm.savedHandled()
            onBack()
        }
    }

    Scaffold(
        containerColor = scheme.background,
        topBar = {
            TopAppBar(
                title = { Text("语音朗读（TTS）") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = scheme.background,
                    titleContentColor = scheme.onBackground,
                ),
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = !state.saving) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding())
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(
                color = scheme.surfaceContainerLow,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, scheme.outlineVariant),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "朗读模式",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = "启用语音朗读",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = scheme.onSurface,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "开启后在会话页右上角显示自动朗读开关，并在助手回复下方显示朗读按钮。",
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = draft.enabled,
                            onCheckedChange = { checked -> vm.edit { it.copy(enabled = checked) } },
                            enabled = enabled,
                        )
                    }
                    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.6f))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("后台继续朗读", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "锁屏或切换应用后继续读完当前回复，可在锁屏和通知栏控制播放。后台不会主动朗读其他会话。",
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = draft.backgroundPlayback,
                            onCheckedChange = { checked -> vm.edit { it.copy(backgroundPlayback = checked) } },
                            enabled = enabled,
                        )
                    }
                }
            }

            Surface(
                color = scheme.surfaceContainerLow,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, scheme.outlineVariant),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "语音服务商",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        TtsProvider.entries.forEachIndexed { index, provider ->
                            SegmentedButton(
                                selected = draft.provider == provider,
                                onClick = { vm.selectProvider(provider) },
                                enabled = enabled,
                                shape = SegmentedButtonDefaults.itemShape(index, TtsProvider.entries.size),
                            ) { Text(provider.displayName) }
                        }
                    }
                    OutlinedTextField(
                        value = draft.endpoint,
                        onValueChange = { value -> vm.edit { it.copy(endpoint = value) } },
                        label = { Text("服务地址（Endpoint）") },
                        supportingText = {
                            Text(
                                when (draft.provider) {
                                    TtsProvider.FISH_AUDIO -> "默认 ${draft.provider.defaultEndpoint}，也可填写自建 HTTPS 代理地址"
                                    TtsProvider.MINIMAX -> "默认使用国内站。国际站账号请填写 https://api.minimax.io/v1/t2a_v2"
                                },
                            )
                        },
                        singleLine = true,
                        enabled = enabled,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = draft.apiKey,
                        onValueChange = { value -> vm.edit { it.copy(apiKey = value) } },
                        label = { Text("API Key") },
                        visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showApiKey = !showApiKey }) {
                                Icon(
                                    imageVector = if (showApiKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (showApiKey) "隐藏 API Key" else "显示 API Key",
                                )
                            }
                        },
                        supportingText = { Text("用于 Authorization Bearer 认证，保存在设备加密存储中") },
                        singleLine = true,
                        enabled = enabled,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = draft.model,
                        onValueChange = { value -> vm.edit { it.copy(model = value) } },
                        label = { Text("模型（Model）") },
                        supportingText = { Text("例如 ${draft.provider.defaultModel}") },
                        singleLine = true,
                        enabled = enabled,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = draft.referenceId,
                        onValueChange = { value -> vm.edit { it.copy(referenceId = value) } },
                        label = {
                            Text(if (draft.provider == TtsProvider.MINIMAX) "音色 ID（Voice ID，必填）" else "音色 ID（Reference ID，可选）")
                        },
                        supportingText = {
                            Text(if (draft.provider == TtsProvider.MINIMAX) "例如 Chinese (Mandarin)_Warm_Girl，保留中间的空格" else "留空使用服务端默认音色")
                        },
                        singleLine = true,
                        enabled = enabled,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Surface(
                color = scheme.surfaceContainerLow,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, scheme.outlineVariant),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "试听与缓存",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                    OutlinedButton(
                        onClick = vm::toggleTestVoice,
                        enabled = enabled,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (state.testing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("停止试听")
                        } else {
                            Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("测试连接并试听")
                        }
                    }
                    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.6f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "本地语音缓存",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = scheme.onSurface,
                            )
                            Text(
                                text = formatCacheSize(state.cacheSizeBytes),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = vm::clearCache,
                            enabled = enabled && state.cacheSizeBytes > 0L,
                        ) {
                            Text("清空缓存")
                        }
                    }
                }
            }

            state.notice?.let { notice ->
                Surface(
                    color = semantic.successContainer,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = notice,
                        color = semantic.onSuccessContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                    )
                }
            }
            state.error?.let { error ->
                Surface(
                    color = scheme.errorContainer,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = error,
                        color = scheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                    )
                }
            }

            Button(
                onClick = vm::save,
                enabled = enabled,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().height(48.dp),
            ) {
                Text(if (state.saving) "保存中…" else "保存语音设置")
            }

            Text(
                text = "API Key 使用 Android Keystore 加密保存于设备本地；修改语音设置不会断开或重连当前会话。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
    }
}

private fun formatCacheSize(bytes: Long): String = when {
    bytes <= 0L -> "0 B"
    bytes >= 1024 * 1024 -> "%.1f MiB".format(bytes.toDouble() / (1024 * 1024))
    bytes >= 1024 -> "%.1f KiB".format(bytes.toDouble() / 1024)
    else -> "$bytes B"
}
