package com.deerflow.app.ui.settings

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import com.deerflow.app.data.background.TaskNotifications
import com.deerflow.app.data.settings.SettingsBackup
import com.deerflow.app.ui.theme.deerflowColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onOpenMemory: () -> Unit = {},
    onOpenOss: () -> Unit = {},
    onOpenTts: () -> Unit = {},
    onOpenAsr: () -> Unit = {},
    vm: SettingsViewModel = viewModel(),
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = MaterialTheme.deerflowColors
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val draft = state.draft
    val enabled = state.loaded && !state.saving && !state.backupBusy
    var showToken by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }
    var exportPassword by remember { mutableStateOf("") }
    var showExportPassword by remember { mutableStateOf(false) }
    var pendingExportPassword by remember { mutableStateOf<String?>(null) }
    var unlockPassword by remember { mutableStateOf("") }
    var showUnlockPassword by remember { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val password = pendingExportPassword
        pendingExportPassword = null
        if (uri != null) {
            val appVersion = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
            }.getOrDefault("")
            vm.exportBackup(uri, password, appVersion)
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            vm.inspectBackup(uri)
        }
    }

    LaunchedEffect(state.pendingEncryptedBackup) {
        if (state.pendingEncryptedBackup == null) {
            unlockPassword = ""
            showUnlockPassword = false
        }
    }

    BackHandler(enabled = state.saving || state.backupBusy) { }
    LaunchedEffect(state.saved) { if (state.saved) onBack() }

    Scaffold(
        containerColor = scheme.background,
        topBar = {
            TopAppBar(
                title = { Text("设置") },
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
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (draft.needsReconfiguration) {
                Surface(
                    color = scheme.errorContainer,
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text(
                        text = "连接方式已升级。请填写 Waku 服务地址和 Token 并保存。旧 AG-UI 地址不会自动迁移，旧对话保留为只读历史。",
                        color = scheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                    )
                }
            }

            // Section 1: Server connection
            SettingsGroupCard(title = "服务器连接") {
                OutlinedTextField(
                    value = draft.endpoint,
                    onValueChange = vm::endpointChanged,
                    enabled = enabled,
                    label = { Text("Waku 服务地址") },
                    supportingText = { Text("例如 ws://10.0.2.2:18787/v1；远程连接使用 wss://") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draft.token,
                    onValueChange = vm::tokenChanged,
                    enabled = enabled,
                    label = { Text("连接 Token") },
                    visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showToken = !showToken }) {
                            Icon(
                                imageVector = if (showToken) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (showToken) "隐藏 Token" else "显示 Token",
                            )
                        }
                    },
                    supportingText = { Text("由服务器管理员提供，保存在设备加密存储中") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draft.workspace,
                    onValueChange = vm::workspaceChanged,
                    enabled = enabled,
                    label = { Text("服务器工作目录") },
                    supportingText = { Text("例如 /workspaces；这是服务器上的目录") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draft.modelName.orEmpty(),
                    onValueChange = vm::selectModel,
                    enabled = enabled,
                    label = { Text("服务端模型 ID（可选）") },
                    supportingText = { Text("留空跟随后端默认。填写服务器已配置的模型 ID，保存后在新会话生效。") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (state.loaded) {
                    draft.validationError?.let {
                        Text(it, color = scheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
                state.saveError?.let {
                    Text(it, color = scheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    onClick = vm::save,
                    enabled = state.canSave,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                ) {
                    Text(if (state.saving) "保存中…" else "保存连接")
                }
                Text(
                    text = "更换服务器后将重新同步会话。网络断开时可查看缓存历史，任务继续由服务器执行。",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }

            // Section 2: Data & Extensions
            SettingsGroupCard(title = "数据与扩展", contentPadding = false) {
                SettingsNavRow(
                    icon = Icons.Default.Psychology,
                    title = "个人记忆",
                    subtitle = "管理跨会话共享的个人资料与偏好",
                    enabled = enabled,
                    onClick = onOpenMemory,
                )
                HorizontalDivider(
                    color = scheme.outlineVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                SettingsNavRow(
                    icon = Icons.Outlined.CloudUpload,
                    title = "OSS 附件存储",
                    subtitle = "配置 S3 直传凭据与客户端标识",
                    enabled = enabled,
                    onClick = onOpenOss,
                )
                HorizontalDivider(
                    color = scheme.outlineVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                SettingsNavRow(
                    icon = Icons.AutoMirrored.Filled.VolumeUp,
                    title = "语音朗读（TTS）",
                    subtitle = state.ttsSummary,
                    enabled = enabled,
                    onClick = onOpenTts,
                )
                HorizontalDivider(color = scheme.outlineVariant, modifier = Modifier.padding(horizontal = 16.dp))
                SettingsNavRow(
                    icon = Icons.Outlined.Mic,
                    title = "语音输入（ASR）",
                    subtitle = state.asrSummary,
                    enabled = enabled,
                    onClick = onOpenAsr,
                )
            }

            // Section 2.5: Backup & Restore
            SettingsGroupCard(title = "备份与还原") {
                Text(
                    text = "可备份服务器连接、OSS 存储、语音朗读、后台同步及各会话自动朗读状态。导出可选口令加密，不包含语音输入设置、聊天记录与临时缓存。",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = enabled,
                        shape = RoundedCornerShape(12.dp),
                        onClick = {
                            vm.clearBackupMessages()
                            exportPassword = ""
                            showExportPassword = false
                            showExportDialog = true
                        },
                    ) {
                        Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("导出备份 (ZIP)")
                    }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = enabled,
                        shape = RoundedCornerShape(12.dp),
                        onClick = {
                            vm.clearBackupMessages()
                            importLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                        },
                    ) {
                        Icon(Icons.Outlined.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("导入还原 (ZIP)")
                    }
                }
                state.backupNotice?.let { notice ->
                    Surface(
                        color = semantic.successContainer,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            text = notice,
                            color = semantic.onSuccessContainer,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                        )
                    }
                }
                state.backupError?.let { error ->
                    Surface(
                        color = scheme.errorContainer,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            text = error,
                            color = scheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                        )
                    }
                }
            }

            // Section 3: Background & System permissions
            SettingsGroupCard(title = "后台连接与系统权限") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "后台持续同步会话",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = scheme.onSurface,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = if (state.keepBackgroundConnection) {
                                "已开启：切后台后保持前台服务与长连接，静默接收当前及多端会话更新。可在通知栏随时暂停。"
                            } else {
                                "已关闭（默认）：任务执行时保持后台连接，任务完成后保留 60 秒宽限；空闲切后台 60 秒后暂停。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.keepBackgroundConnection,
                        onCheckedChange = vm::keepBackgroundConnectionChanged,
                        enabled = enabled,
                    )
                }
                Text(
                    text = "国产系统若限制后台联网或冻结进程，请在电池设置中将本应用设为“无限制”并锁定后台。",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        onClick = {
                            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            try {
                                context.startActivity(intent)
                            } catch (_: Exception) {
                                try {
                                    context.startActivity(
                                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                            data = Uri.fromParts("package", context.packageName, null)
                                        },
                                    )
                                } catch (_: Exception) {
                                    Toast.makeText(context, "无法打开系统设置", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                    ) {
                        Icon(Icons.Outlined.Notifications, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("通知设置")
                    }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        onClick = {
                            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                            try {
                                context.startActivity(intent)
                            } catch (_: Exception) {
                                try {
                                    context.startActivity(
                                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                            data = Uri.fromParts("package", context.packageName, null)
                                        },
                                    )
                                } catch (_: Exception) {
                                    Toast.makeText(context, "无法打开电池设置", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                    ) {
                        Icon(Icons.Outlined.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("电池优化")
                    }
                }
            }

            ScheduleNotificationSettings(state.scheduleAlerts, enabled, vm::scheduleAlertsChanged)

            // Section 4: Tool Permissions
            SettingsGroupCard(title = "工具权限") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        color = semantic.successContainer,
                        contentColor = semantic.onSuccessContainer,
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Outlined.Security, contentDescription = null, modifier = Modifier.size(14.dp))
                            Text("Full Access 自动授权", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                Text(
                    text = "普通工具自动授权。已有会话在发送下一条消息前应用；服务器要求的特殊审批与凭据录入仍会弹出确认。",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
    }

    if (showExportDialog) {
        AlertDialog(
            onDismissRequest = { if (!state.backupBusy) showExportDialog = false },
            shape = RoundedCornerShape(20.dp),
            containerColor = scheme.surfaceContainerLow,
            title = { Text("导出全部设置备份") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = exportPassword,
                        onValueChange = { exportPassword = it },
                        label = { Text("备份加密密码（可选）") },
                        visualTransformation = if (showExportPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showExportPassword = !showExportPassword }) {
                                Icon(
                                    imageVector = if (showExportPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (showExportPassword) "隐藏密码" else "显示密码",
                                )
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "填写密码将以 AES-256-GCM 加密备份凭据；留空则导出明文 JSON，请妥善保管切勿公开分享。",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingExportPassword = exportPassword.takeIf { it.isNotEmpty() }
                        showExportDialog = false
                        exportLauncher.launch(SettingsBackup.defaultBackupFileName())
                    },
                    shape = RoundedCornerShape(12.dp),
                ) { Text("选择保存位置") }
            },
            dismissButton = {
                TextButton(onClick = { showExportDialog = false }) { Text("取消") }
            },
        )
    }

    state.pendingEncryptedBackup?.let {
        AlertDialog(
            onDismissRequest = { vm.dismissBackupDialogs() },
            shape = RoundedCornerShape(20.dp),
            containerColor = scheme.surfaceContainerLow,
            title = { Text("输入备份密码") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "该备份文件已加密，请输入导出时设置的密码以预览内容。",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = unlockPassword,
                        onValueChange = { unlockPassword = it },
                        enabled = !state.backupBusy,
                        label = { Text("备份密码") },
                        visualTransformation = if (showUnlockPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showUnlockPassword = !showUnlockPassword }) {
                                Icon(
                                    imageVector = if (showUnlockPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (showUnlockPassword) "隐藏密码" else "显示密码",
                                )
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    state.unlockError?.let { err ->
                        Text(err, color = scheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !state.backupBusy && unlockPassword.isNotEmpty(),
                    onClick = { vm.unlockBackup(unlockPassword) },
                    shape = RoundedCornerShape(12.dp),
                ) { Text(if (state.backupBusy) "解密中…" else "解密预览") }
            },
            dismissButton = {
                TextButton(enabled = !state.backupBusy, onClick = vm::dismissBackupDialogs) { Text("取消") }
            },
        )
    }

    state.pendingRestore?.let { pending ->
        val exportedTime = remember(pending.manifest.exportedAtMillis) {
            formatBackupTimestamp(pending.manifest.exportedAtMillis)
        }
        val summaryLines = remember(pending.payload) { pending.payload.summaryLines() }
        AlertDialog(
            onDismissRequest = { vm.dismissBackupDialogs() },
            shape = RoundedCornerShape(20.dp),
            containerColor = scheme.surfaceContainerLow,
            title = { Text("确认覆盖还原设置？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "导出时间：$exportedTime · ${if (pending.manifest.encrypted) "加密备份" else "明文备份"}",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.primary,
                    )
                    summaryLines.forEach { line ->
                        Text(
                            text = "• $line",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurface,
                        )
                    }
                    Text(
                        text = "确认后将覆盖当前设备上的对应设置；若服务器连接变化将自动重新同步。",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = !state.backupBusy,
                    onClick = vm::confirmRestore,
                    shape = RoundedCornerShape(12.dp),
                ) { Text(if (state.backupBusy) "还原中…" else "确认还原") }
            },
            dismissButton = {
                TextButton(enabled = !state.backupBusy, onClick = vm::dismissBackupDialogs) { Text("取消") }
            },
        )
    }
}

private val BACKUP_DISPLAY_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    .withZone(ZoneId.systemDefault())

private fun formatBackupTimestamp(millis: Long): String = runCatching {
    BACKUP_DISPLAY_TIME_FORMAT.format(Instant.ofEpochMilli(millis))
}.getOrDefault("未知时间")

@Composable
private fun ScheduleNotificationSettings(checked: Boolean, enabled: Boolean, onToggle: (Boolean) -> Unit) {
    val context = LocalContext.current
    val notifications = remember(context) { TaskNotifications(context.applicationContext) }
    var allowed by remember { mutableStateOf(notifications.scheduleEnabled()) }
    LifecycleResumeEffect(notifications) {
        allowed = notifications.scheduleEnabled()
        onPauseOrDispose { }
    }
    SettingsGroupCard(title = "定时任务通知") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("在通知栏提醒我", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Switch(checked = checked, onCheckedChange = onToggle, enabled = enabled)
        }
        val blocked = checked && !allowed
        Text(
            when {
                blocked -> "系统通知已关闭。请允许 DeerFlow 发送通知，并开启「定时任务通知」渠道。"
                !checked -> "已关闭本机提醒和定期补查。原会话仍会同步，桌面端不受影响。"
                else -> "发回会话的任务有新结果时提醒。连接中及时接收，断开后由系统约每 15 分钟联网补查，省电模式下可能延迟。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (blocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp),
                onClick = {
                    val intent = if (context.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()) {
                        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_CHANNEL_ID, TaskNotifications.SCHEDULE_CHANNEL)
                    } else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    try {
                        context.startActivity(intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                    } catch (_: Exception) {
                        Toast.makeText(context, "请在系统设置中打开 DeerFlow 通知", Toast.LENGTH_SHORT).show()
                    }
                },
            ) { Text("提醒方式") }
            OutlinedButton(
                modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp),
                enabled = enabled && checked && allowed,
                onClick = {
                    val posted = runCatching { notifications.testSchedule() }.getOrDefault(false)
                    if (!posted) Toast.makeText(context, "发送失败，请检查通知权限", Toast.LENGTH_SHORT).show()
                },
            ) { Text("发送测试通知") }
        }
    }
}

@Composable
internal fun SettingsGroupCard(
    title: String,
    contentPadding: Boolean = true,
    content: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = scheme.primary,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = scheme.surfaceContainerLow,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, scheme.outlineVariant),
        ) {
            Column(
                modifier = if (contentPadding) Modifier.padding(14.dp) else Modifier,
                verticalArrangement = if (contentPadding) Arrangement.spacedBy(12.dp) else Arrangement.Top,
            ) {
                content()
            }
        }
    }
}

@Composable
private fun SettingsNavRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(scheme.primaryContainer.copy(alpha = 0.65f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = scheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = scheme.onSurfaceVariant,
        )
    }
}
