package com.deerflow.app.ui.chat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.deerflow.app.data.asr.VoiceInputState
import com.deerflow.app.data.asr.VoicePhase
import com.deerflow.app.data.asr.VoiceResult
import java.util.Locale

@Composable
internal fun microphoneAction(target: String, start: () -> Unit): () -> Unit {
    val context = LocalContext.current
    var pending by remember(target) { mutableStateOf(false) }
    var denied by remember(target) { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (pending) {
            pending = false
            if (granted) start() else denied = true
        }
    }
    if (denied) {
        AlertDialog(
            onDismissRequest = { denied = false },
            title = { Text("需要麦克风权限") },
            text = { Text("语音输入仅在录音时使用麦克风。可以在应用权限中允许录音，或继续使用键盘。") },
            confirmButton = {
                TextButton(onClick = {
                    denied = false
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
                    }.onFailure { Toast.makeText(context, "请在系统设置中开启麦克风权限", Toast.LENGTH_SHORT).show() }
                }) { Text("打开设置") }
            },
            dismissButton = { TextButton(onClick = { denied = false }) { Text("取消") } },
        )
    }
    return {
        val permission = Manifest.permission.RECORD_AUDIO
        if (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) start()
        else if (!pending) {
            pending = true
            launcher.launch(permission)
        }
    }
}

@Composable
internal fun VoiceRecordingBar(
    state: VoiceInputState,
    finish: () -> Unit,
    cancel: () -> Unit,
    stopPolishing: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val seconds = state.elapsedMs / 1000
    val label = when (state.phase) {
        VoicePhase.CONNECTING -> "正在连接 · 已开麦"
        VoicePhase.RECORDING -> "录音中"
        VoicePhase.FINALIZING -> "正在完成识别"
        VoicePhase.POLISHING -> "正在整理文字"
        VoicePhase.IDLE -> return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (state.preview.isNotEmpty()) {
            Text(
                state.preview.takeLast(256).dropWhile { it.isLowSurrogate() },
                modifier = Modifier.heightIn(max = 72.dp).verticalScroll(rememberScrollState(), reverseScrolling = true),
                color = scheme.primary, style = MaterialTheme.typography.bodyMedium,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (state.recording) {
                val tint = scheme.primary
                Canvas(Modifier.weight(1f).height(34.dp)) {
                    val count = 28
                    val step = size.width / count
                    for (i in 0 until count) {
                        val x = (i + 0.5f) * step
                        val level = state.levels.getOrNull(i - count + state.levels.size) ?: 0f
                        val half = (0.055f + level * 0.42f) * size.height
                        drawLine(tint.copy(alpha = 0.4f + 0.6f * level),
                            Offset(x, center.y - half), Offset(x, center.y + half),
                            strokeWidth = minOf(3.dp.toPx(), step * 0.65f), cap = StrokeCap.Round)
                    }
                }
                Column {
                    Text(label, color = scheme.primary, style = MaterialTheme.typography.labelSmall)
                    Text(String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60),
                        style = MaterialTheme.typography.labelLarge)
                }
            } else {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            }
            if (state.phase == VoicePhase.POLISHING) {
                TextButton(onClick = stopPolishing) { Text("保留原文") }
            } else {
                TextButton(onClick = cancel) { Text("取消") }
            }
            if (state.recording) {
                FilledIconButton(onClick = finish) {
                    Icon(Icons.Default.Check, contentDescription = "完成语音输入")
                }
            }
        }
    }
}

@Composable
internal fun VoiceReviewBar(
    result: VoiceResult,
    onUse: (raw: Boolean) -> Boolean,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    var showRaw by remember(result) { mutableStateOf(false) }
    fun use(raw: Boolean) {
        if (onUse(raw)) showRaw = false
        else Toast.makeText(context, "草稿已变化，请核对后手动复制", Toast.LENGTH_SHORT).show()
    }
    Surface(shape = RoundedCornerShape(12.dp), color = scheme.surfaceContainerHigh) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 2.dp)) {
            val pending = !result.inserted && result.text.isNotBlank()
            val label = result.notice ?: when {
                pending -> "草稿已变化，请核对后插入"
                result.raw != result.text -> "已整理 · 可恢复原文"
                else -> "已识别"
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(label, style = MaterialTheme.typography.labelMedium,
                        color = if (result.notice == null) scheme.onSurface else scheme.error)
                    if (!result.incomplete) Text(
                        latencyLabel(result), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant,
                    )
                }
                if (result.raw.isNotBlank()) {
                    TextButton(onClick = { showRaw = true }) { Text("原文") }
                    if (pending) TextButton(onClick = { use(false) }) { Text("插入") }
                }
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "关闭语音提示", Modifier.size(18.dp)) }
            }
            if (pending) {
                SelectionContainer {
                    Text(result.text, Modifier.heightIn(max = 100.dp).verticalScroll(rememberScrollState()).padding(bottom = 8.dp),
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
    if (showRaw) {
        AlertDialog(
            onDismissRequest = { showRaw = false },
            title = { Text(if (result.incomplete) "未确认的识别片段" else "识别原文") },
            text = {
                SelectionContainer {
                    Text(result.raw, Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()))
                }
            },
            confirmButton = {
                if (!result.inserted || result.raw != result.text) {
                    TextButton(onClick = { use(true) }) { Text(if (result.inserted) "恢复原文" else "插入原文") }
                }
            },
            dismissButton = { TextButton(onClick = { showRaw = false }) { Text("关闭") } },
        )
    }
}

internal fun latencyLabel(result: VoiceResult) = buildString {
    append("收尾 ${result.finishMs} ms")
    if (result.polishMs > 0) append(" · 整理 ${result.polishMs} ms")
}
