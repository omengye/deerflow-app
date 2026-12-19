package com.deerflow.app

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.deerflow.app.data.asr.AsrSettings
import com.deerflow.app.data.asr.FRAME_BYTES
import com.deerflow.app.data.asr.SpeechRecognizer
import com.deerflow.app.data.asr.VoiceInputManager
import com.deerflow.app.data.settings.SettingsStore
import com.deerflow.app.ui.MainActivity
import com.deerflow.app.ui.chat.ChatScreen
import com.deerflow.app.ui.chat.ChatViewModel
import com.deerflow.app.ui.proposal.ProposalViewModel
import com.deerflow.app.ui.theme.DeerflowTheme
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Disposable emulator only. Exercise AudioRecord and the shipped composer without a cloud connection. */
internal fun runVoiceInputSmoke(test: Instrumentation) = runBlocking {
    val store = SettingsStore(test.targetContext)
    val profile = store.current()
    check(profile.endpoint == "ws://127.0.0.1:49272/v1" && profile.token == "voice-fixture")
    val original = store.asrFlow.first()
    val settings = AsrSettings(enabled = true, apiKey = "dummy-test-only", vocabulary = "原始识别 -> 整理稿")
    val intent = Intent(test.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val activity = test.startActivitySync(intent) as MainActivity
    val recognizer = SpeechRecognizer { _, frames, ready, preview ->
        ready()
        check(frames.receive().size == FRAME_BYTES)
        preview("原始识别")
        for (frame in frames) check(frame.size <= FRAME_BYTES)
        "原始识别"
    }
    lateinit var vm: ChatViewModel
    var restore: (() -> Unit)? = null
    try {
        store.saveAsr(settings)
        test.runOnMainSync {
            vm = ChatViewModel(activity.application) { VoiceInputManager(it, recognizer = recognizer) }
            val proposals = ViewModelProvider(activity)[ProposalViewModel::class.java]
            activity.setContent {
                DeerflowTheme { ChatScreen(vm, proposals, {}, {}, {}, {}, {}, {}) }
            }
            vm.setForeground(true)
        }
        withTimeout(12_000) { vm.asrSettings.first { it == settings } }
        val key = withTimeout(12_000) { vm.profileKey.first { it.isNotBlank() } } + "|" + vm.state.value.threadId
        val saved = withTimeout(12_000) { vm.composer.first { key in it.loaded } }.drafts[key]?.text.orEmpty()
        restore = { vm.updateDraftText(key, saved) }
        fun editor(text: String, cursor: Int? = null) = test.waitForNodes { nodes ->
            nodes.firstOrNull { it.isEditable && it.text?.toString() == text &&
                (cursor == null || it.textSelectionStart == cursor && it.textSelectionEnd == cursor) }
        }
        fun start(text: String, from: Int, to: Int) {
            check(editor(text).performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, from)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, to)
            }))
            test.waitForNodes { nodes -> nodes.firstOrNull { it.isEditable && it.textSelectionStart == from && it.textSelectionEnd == to } }
            test.tapLabel("开始语音输入")
            test.waitForNodes { nodes -> nodes.firstOrNull { it.text?.toString() == "原始识别" && !it.isEditable } }
        }
        test.runOnMainSync { vm.updateDraftText(key, "前后") }
        start("前后", 1, 1)
        test.tapLabel("完成语音输入")
        editor("前整理稿后", 4)
        test.tapLabel("原文")
        test.tapLabel("恢复原文")
        editor("前原始识别后", 5)
        start("前原始识别后", 1, 5)
        test.tapLabel("完成语音输入")
        editor("前整理稿后", 4)
        start("前整理稿后", 1, 1)
        test.runOnMainSync { vm.updateDraftText(key, "手动编辑") }
        test.tapLabel("完成语音输入")
        test.waitForNodes { nodes -> nodes.firstOrNull { it.text?.toString() == "草稿已变化，请核对后插入" } }
        editor("手动编辑")
        test.tapLabel("插入")
        editor("手动编辑整理稿", 7)
        start("手动编辑整理稿", 0, 0)
        test.tapLabel("取消")
        test.waitForNodes { nodes -> nodes.firstOrNull { it.contentDescription?.toString() == "开始语音输入" } }
        editor("手动编辑整理稿")
        check(vm.composer.value.submitting.isEmpty() && vm.voiceState.value.result == null)
    } finally {
        test.runOnMainSync {
            restore?.invoke()
            vm.setForeground(false)
            activity.finish()
        }
        test.waitForIdleSync()
        vm.viewModelScope.cancel()
        store.saveAsr(original)
    }
}
