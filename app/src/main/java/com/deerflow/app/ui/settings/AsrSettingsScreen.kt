package com.deerflow.app.ui.settings

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.deerflow.app.data.asr.AsrModel
import com.deerflow.app.data.asr.AsrSettings
import com.deerflow.app.data.asr.VoiceInputManager
import com.deerflow.app.data.settings.SettingsStore
import com.deerflow.app.ui.chat.VoiceRecordingBar
import com.deerflow.app.ui.chat.latencyLabel
import com.deerflow.app.ui.chat.microphoneAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal class AsrSettingsViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SettingsStore(app)
    val test = VoiceInputManager(viewModelScope)
    var draft by mutableStateOf<AsrSettings?>(null)
        private set
    var saving by mutableStateOf(false)
        private set
    var saved by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    init {
        viewModelScope.launch {
            try {
                draft = store.asrFlow.first()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "无法读取语音设置，请返回重试" }
        }
    }

    fun edit(value: AsrSettings) {
        if (saving || test.state.value.active) return
        error = null
        test.cancel()
        draft = value
    }

    fun save() {
        val settings = draft?.normalized() ?: return
        if (settings.validationError != null || saving || test.state.value.active) return
        saving = true
        viewModelScope.launch {
            try {
                store.saveAsr(settings)
                saved = true
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "语音设置保存失败，请重试" }
            finally { saving = false }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AsrSettingsScreen(onBack: () -> Unit, vm: AsrSettingsViewModel = viewModel()) {
    val draft = vm.draft
    val state by vm.test.state.collectAsStateWithLifecycle()
    val enabled = !vm.saving && !state.active
    val validation = draft?.normalized()?.validationError
    val testSettings = draft?.normalized()?.copy(enabled = true)
    val tryRecording = microphoneAction("settings") {
        if (testSettings?.isReady == true && !vm.saving) vm.test.start(testSettings)
    }
    fun back() {
        if (state.active) vm.test.cancel() else if (!vm.saving) onBack()
    }
    BackHandler { back() }
    LifecycleResumeEffect(vm) { onPauseOrDispose { vm.test.interrupt() } }
    LaunchedEffect(vm.saved) { if (vm.saved) onBack() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("语音输入（ASR）") },
                navigationIcon = {
                    IconButton(onClick = ::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
                },
                actions = {
                    TextButton(onClick = vm::save, enabled = enabled && draft != null && validation == null) {
                        Text(if (vm.saving) "保存中" else "保存")
                    }
                },
            )
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    (vm.error ?: validation)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (state.active) {
                        VoiceRecordingBar(state, vm.test::finish, vm.test::cancel, vm.test::interrupt)
                    } else {
                        state.result?.let { report ->
                            Column(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                                report.notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                                if (report.text.isNotBlank()) {
                                    Text(report.text, maxLines = 3)
                                    if (!report.incomplete) Hint(latencyLabel(report))
                                }
                            }
                        }
                        OutlinedButton(
                            onClick = tryRecording,
                            enabled = testSettings?.isReady == true && enabled,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Outlined.Mic, null)
                            Text("试录并识别", Modifier.padding(start = 8.dp))
                        }
                    }
                }
            }
        },
    ) { padding ->
        if (draft == null) return@Scaffold
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            SettingsGroupCard("阿里云百炼 · 北京") {
                VoiceSwitch("启用语音输入", draft.enabled, enabled) { vm.edit(draft.copy(enabled = it)) }
                Hint("录音和试录会把声音及热词发给百炼，按服务用量计费。仅在前台录音，不保存音频。聊天中只写入草稿，发送前请核对。")
                AsrModel.entries.forEach { model ->
                    val selected = model == draft.model
                    Row(
                        Modifier.fillMaxWidth().selectable(selected, enabled, Role.RadioButton) {
                            vm.edit(draft.copy(model = model))
                        }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(selected, onClick = null, enabled = enabled)
                        Column {
                            Text(model.label, style = MaterialTheme.typography.titleSmall)
                            Hint(if (model == AsrModel.MESSAGE) "推荐 · 近场拾音、热词、可选原生整理" else "连续口述 · 服务端自动断句")
                        }
                    }
                }
                KeyField("百炼 API Key", draft.apiKey, enabled) { vm.edit(draft.copy(apiKey = it)) }
                Hint("使用个人 Key，密钥在本机加密保存。语音输入设置不参与备份。")
                OutlinedTextField(
                    value = draft.workspaceId, onValueChange = { vm.edit(draft.copy(workspaceId = it)) },
                    label = { Text("业务空间 ID（可选）") }, singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth(),
                )
                Hint("留空使用默认北京接入点。需要独立域名时填写 Workspace ID。")
            }
            SettingsGroupCard("识别与纠错") {
                VoiceSwitch("录音时预览文字", draft.showPreview, enabled) { vm.edit(draft.copy(showPreview = it)) }
                if (draft.model == AsrModel.MESSAGE) {
                    VoiceSwitch("百炼原生整理", draft.nativePolish, enabled) { vm.edit(draft.copy(nativePolish = it)) }
                    Hint("过滤口癖和重复。开启后服务返回的是整理稿，无法恢复服务端整理前的逐字稿。")
                }
                OutlinedTextField(
                    value = draft.vocabulary, onValueChange = { vm.edit(draft.copy(vocabulary = it)) },
                    modifier = Modifier.fillMaxWidth(), enabled = enabled, label = { Text("专业术语与纠错词表") },
                    placeholder = { Text("DeerFlow\nWaku\n扣得克斯 -> Codex") }, minLines = 3, maxLines = 7,
                )
                Hint("每行一个术语或“误听词 -> 正确写法”。两种模型都在本机应用纠错映射。Message 还会发送前 200 个符合要求的热词。")
            }
            SettingsGroupCard("可选的 AI 整理") {
                VoiceSwitch("使用大模型整理口述", draft.llmEnabled, enabled) { vm.edit(draft.copy(llmEnabled = it)) }
                Hint("将本次识别文字和词表发给下方的模型，整理改口、重复和长段落。不会发送聊天记录或已有草稿。失败时保留原文。")
                if (draft.llmEnabled) {
                    OutlinedTextField(
                        value = draft.llmBaseUrl, onValueChange = { vm.edit(draft.copy(llmBaseUrl = it, llmKey = "")) },
                        label = { Text("OpenAI 兼容接口根地址") }, enabled = enabled,
                        modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                    Hint("填写 HTTPS 根地址，应用会追加 /chat/completions。更改地址会清空整理密钥。")
                    OutlinedTextField(
                        value = draft.llmModel, onValueChange = { vm.edit(draft.copy(llmModel = it)) },
                        label = { Text("整理模型") }, enabled = enabled, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    KeyField("整理服务 API Key", draft.llmKey, enabled) { vm.edit(draft.copy(llmKey = it)) }
                    Hint(if (draft.normalized().llmBaseUrl == AsrSettings.BAILIAN_BASE) "留空使用上方百炼 Key。" else "其他服务请填写独立的 API Key。")
                }
            }
        }
    }
}

@Composable
private fun Hint(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun VoiceSwitch(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun KeyField(label: String, value: String, enabled: Boolean, onChange: (String) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) },
        singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(if (visible) Icons.Default.VisibilityOff else Icons.Default.Visibility, if (visible) "隐藏密钥" else "显示密钥")
            }
        },
    )
}
