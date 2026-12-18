package com.deerflow.app.ui.chat

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.deerflow.app.data.ConversationRepository
import com.deerflow.app.data.PendingAttachment
import com.deerflow.app.data.drafts.ComposerDraft
import com.deerflow.app.data.drafts.ComposerDraftStore
import com.deerflow.app.data.drafts.DraftAttachment
import com.deerflow.app.data.schedule.ScheduleAlert
import com.deerflow.app.data.schedule.ScheduleView
import com.deerflow.app.data.settings.SettingsStore
import com.deerflow.app.data.tts.TtsAudioCache
import com.deerflow.app.data.tts.TtsClient
import com.deerflow.app.data.tts.TtsPhase
import com.deerflow.app.data.tts.TtsPlaybackManager
import com.deerflow.app.data.tts.TtsPlaybackState
import com.deerflow.app.data.tts.TtsSettings
import com.deerflow.app.data.tts.TtsTextSanitizer
import com.deerflow.app.domain.BlockKind
import com.deerflow.app.domain.ConversationState
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray

data class ComposerState(
    val drafts: Map<String, ComposerDraft> = emptyMap(),
    val loaded: Set<String> = emptySet(),
    val errors: Map<String, String> = emptyMap(),
    val unavailable: Map<String, Set<String>> = emptyMap(),
    val checkingAttachments: Set<String> = emptySet(),
    val submitting: Set<String> = emptySet(),
)

data class ThreadDeletionState(val threadId: String, val profileKey: String, val error: String? = null) {
    val inProgress: Boolean get() = error == null
}

class ChatViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = ConversationRepository.get(app)
    private val settingsStore = SettingsStore(app)
    private val ttsCache = TtsAudioCache(TtsPlaybackManager.defaultCacheDir(app))
    private val ttsClient = TtsClient(ttsCache)
    private val ttsManager = TtsPlaybackManager(app, viewModelScope, ttsClient)
    private val draftStore = ComposerDraftStore(File(app.filesDir, "composer_drafts"))
    private val mutableComposer = MutableStateFlow(ComposerState())
    val composer = mutableComposer.asStateFlow()
    private val mutableDeletion = MutableStateFlow<ThreadDeletionState?>(null)
    val deletion = mutableDeletion.asStateFlow()
    private val loading = mutableSetOf<String>()
    private val saves = mutableMapOf<String, Job>()
    private val revisions = mutableMapOf<String, Long>()
    private var isForeground = false
    private val dismissedAutoReadBlocks = mutableSetOf<String>()
    private val knownBlockKeysByThread = mutableMapOf<String, MutableSet<String>>()

    val ttsSettings: StateFlow<TtsSettings> = settingsStore.ttsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, TtsSettings())
    val ttsPlayback: StateFlow<TtsPlaybackState> = ttsManager.state
    private val autoReadThreads: StateFlow<Set<String>> = settingsStore.autoReadThreadsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())
    val autoReadEnabled: StateFlow<Boolean> = combine(
        repo.profileKey,
        repo.state,
        autoReadThreads,
        ttsSettings,
    ) { profile, conv, enabledThreads, settings ->
        settings.isReady && profile.isNotBlank() && threadAutoReadKey(profile, conv.threadId) in enabledThreads
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, false)

    init {
        viewModelScope.launch {
            combine(repo.state, ttsSettings, autoReadEnabled) { conv, settings, autoRead ->
                Triple(conv, settings, autoRead)
            }.collect { (conv, settings, autoRead) ->
                handleConversationTtsUpdate(conv, settings, autoRead)
            }
        }
    }
    val state = repo.state
    val threads = repo.threads
    val runningThreadIds = repo.runningThreadIds
    val scheduleChatTarget = repo.scheduleChatTarget
    val unreadScheduleThreads = repo.unreadScheduleThreads
    val unreadScheduleHistory = repo.unreadScheduleHistory
    val scheduleAlerts = repo.scheduleAlerts
    fun setScheduleView(view: ScheduleView) = repo.setScheduleView(view)
    suspend fun scheduleThread(alert: ScheduleAlert) = repo.scheduleThread(alert)
    val artifactHeaders = repo.artifactHeaders
    val taskFiles = repo.taskFiles
    fun refreshArtifacts() = repo.refreshArtifacts()
    suspend fun resolveArtifact(file: com.deerflow.app.domain.model.AgentArtifact, threadId: String) = repo.resolveArtifact(file, threadId)
    suspend fun resolveMessageFile(file: com.deerflow.app.domain.model.MessageFile, threadId: String) = repo.resolveMessageFile(file, threadId)
    suspend fun resolveGeneratedImage(reference: String, messageId: String?, threadId: String, profileKey: String) =
        repo.resolveGeneratedImage(reference, messageId, threadId, profileKey)
    val connection = repo.connection
    val isConnected = repo.isConnected
    val profileKey = repo.profileKey
    val secureCredentialTransport = repo.secureCredentialTransport
    val pendingPermissions = repo.pendingPermissions
    val pendingQuestions = repo.pendingQuestions
    val canSend = repo.canSend
    val submissionStatus = repo.submissionStatus
    fun acknowledgeUnknown() = repo.acknowledgeUnknown()

    fun loadDraft(key: String) {
        if (key in mutableComposer.value.loaded || !loading.add(key)) return
        val revision = revisions[key] ?: 0
        viewModelScope.launch {
            try {
                val draft = draftStore.load(key)
                val missing = unavailableFiles(draft.attachments)
                if ((revisions[key] ?: 0) != revision) return@launch
                val current = mutableComposer.value
                mutableComposer.value = current.copy(
                    drafts = current.drafts + (key to draft), loaded = current.loaded + key,
                    unavailable = current.unavailable + (key to missing), errors = current.errors - key,
                )
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                mutableComposer.value = mutableComposer.value.copy(errors = mutableComposer.value.errors + (key to "无法读取已保存草稿。请重试，或核对后清空草稿。"))
            } finally { loading.remove(key) }
        }
    }
    fun updateDraftText(key: String, text: String) {
        if (key !in mutableComposer.value.loaded) return
        setDraft(key, (mutableComposer.value.drafts[key] ?: ComposerDraft()).copy(text = text))
    }
    fun updateDraftAttachments(key: String, attachments: List<PendingAttachment>) {
        if (key !in mutableComposer.value.loaded) return
        val encoded = attachments.map { DraftAttachment(it.uri.toString(), it.displayName, it.mimeType, it.sizeBytes, it.uploadToOss) }
        setDraft(key, (mutableComposer.value.drafts[key] ?: ComposerDraft()).copy(attachments = encoded))
        mutableComposer.value = mutableComposer.value.copy(checkingAttachments = mutableComposer.value.checkingAttachments + key)
        viewModelScope.launch {
            val missing = unavailableFiles(encoded)
            if (mutableComposer.value.drafts[key]?.attachments == encoded) {
                mutableComposer.value = mutableComposer.value.copy(unavailable = mutableComposer.value.unavailable + (key to missing), checkingAttachments = mutableComposer.value.checkingAttachments - key)
            }
        }
    }
    fun addDraftAttachments(key: String, attachments: List<PendingAttachment>) {
        if (key !in mutableComposer.value.loaded) {
            viewModelScope.launch {
                loadDraft(key)
                val loaded = composer.first { key in it.loaded || key in it.errors }
                if (key in loaded.loaded) addDraftAttachments(key, attachments)
                else mutableComposer.value = mutableComposer.value.copy(errors = mutableComposer.value.errors + (key to "无法读取原草稿，附件尚未加入。请重试草稿后重新选择附件。"))
            }
            return
        }
        val existingDrafts = mutableComposer.value.drafts[key]?.attachments.orEmpty()
        val targetUploadToOss = DraftAttachment.targetUploadToOss(existingDrafts)
        val existing = existingDrafts.map { PendingAttachment(Uri.parse(it.uri), it.displayName, it.mimeType, it.sizeBytes, it.uploadToOss) }
        updateDraftAttachments(key, existing + attachments.map { it.copy(uploadToOss = targetUploadToOss) })
    }
    fun setDraftOss(key: String, useOss: Boolean) {
        val files = mutableComposer.value.drafts[key]?.attachments.orEmpty()
        updateDraftAttachments(key, files.map { PendingAttachment(Uri.parse(it.uri), it.displayName, it.mimeType, it.sizeBytes, useOss) })
    }
    fun retryDraft(key: String) {
        if (key !in mutableComposer.value.loaded) loadDraft(key)
        else {
            val draft = mutableComposer.value.drafts[key] ?: ComposerDraft()
            setDraft(key, draft, immediate = true)
            updateDraftAttachments(key, draft.attachments.map { PendingAttachment(Uri.parse(it.uri), it.displayName, it.mimeType, it.sizeBytes, it.uploadToOss) })
        }
    }
    fun clearDraft(key: String) {
        val current = mutableComposer.value
        mutableComposer.value = current.copy(loaded = current.loaded + key, errors = current.errors - key, unavailable = current.unavailable - key, checkingAttachments = current.checkingAttachments - key)
        setDraft(key, ComposerDraft(), immediate = true)
    }
    private fun setDraft(key: String, draft: ComposerDraft, immediate: Boolean = false) {
        val current = mutableComposer.value
        mutableComposer.value = current.copy(drafts = current.drafts + (key to draft))
        val revision = (revisions[key] ?: 0) + 1
        revisions[key] = revision
        saves.remove(key)?.cancel()
        saves[key] = viewModelScope.launch {
            try {
                if (!immediate) delay(250)
                draftStore.save(key, draft)
                if (revisions[key] == revision) mutableComposer.value = mutableComposer.value.copy(errors = mutableComposer.value.errors - key)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (revisions[key] == revision) mutableComposer.value = mutableComposer.value.copy(errors = mutableComposer.value.errors + (key to "草稿尚未保存到设备，请保留当前界面并重试"))
            }
        }
    }
    private fun flushDrafts() {
        mutableComposer.value.drafts.forEach { (key, draft) -> setDraft(key, draft, immediate = true) }
    }
    private suspend fun unavailableFiles(attachments: List<DraftAttachment>): Set<String> = withContext(Dispatchers.IO) {
        attachments.filter { attachment ->
            runCatching {
                getApplication<Application>().contentResolver.openFileDescriptor(Uri.parse(attachment.uri), "r")?.use { true } ?: false
            }.getOrDefault(false).not()
        }.mapTo(mutableSetOf()) { it.uri }
    }
    fun submit(text: String, attachments: List<PendingAttachment> = emptyList(), draftKey: String? = null): Boolean {
        if (!canSend.value) return false
        val key = draftKey ?: (profileKey.value + "|" + state.value.threadId)
        val composer = mutableComposer.value
        if (key in composer.submitting) return false
        if (draftKey != null && (key !in composer.loaded || key in composer.errors || key in composer.checkingAttachments || composer.unavailable[key].orEmpty().isNotEmpty())) return false
        val revision = revisions[key] ?: 0
        mutableComposer.value = composer.copy(submitting = composer.submitting + key)
        stopTts(dismissCurrentBlock = true)
        try {
            val job = repo.send(text, attachments) {
                viewModelScope.launch {
                    // Do not erase text or attachments edited after the user pressed Send.
                    if ((revisions[key] ?: 0) == revision) clearDraft(key)
                }
            }
            job.invokeOnCompletion {
                viewModelScope.launch { mutableComposer.value = mutableComposer.value.copy(submitting = mutableComposer.value.submitting - key) }
            }
        } catch (_: Exception) {
            mutableComposer.value = mutableComposer.value.copy(submitting = mutableComposer.value.submitting - key)
            return false
        }
        return true
    }
    fun cancel() {
        stopTts(dismissCurrentBlock = true)
        repo.cancel()
    }
    fun newThread() {
        stopTts(dismissCurrentBlock = true)
        repo.newThread()
    }
    fun selectThread(id: String, notificationProfile: String? = null) {
        if (id != state.value.threadId) {
            stopTts(dismissCurrentBlock = true)
        }
        repo.selectThread(id, notificationProfile)
    }
    suspend fun openScheduledSession(
        nativeSessionId: String,
        scheduleName: String,
        workspace: String,
        approval: String,
        dueIso: String,
    ): String {
        stopTts(dismissCurrentBlock = true)
        return repo.openScheduledSession(
            nativeSessionId = nativeSessionId,
            scheduleName = scheduleName,
            workspace = workspace,
            approval = approval,
            dueIso = dueIso,
        )
    }
    fun renameThread(id: String, newTitle: String) = repo.renameThread(id, newTitle)
    fun restorePendingToDraft(draftKey: String? = null) {
        val threadId = state.value.threadId
        val key = draftKey ?: (profileKey.value + "|" + threadId)
        viewModelScope.launch {
            if (key !in mutableComposer.value.loaded) {
                loadDraft(key)
                val loaded = composer.first { key in it.loaded || key in it.errors }
                if (key !in loaded.loaded) return@launch
            }
            val (pendingText, pendingAttachments) = repo.takeRestorablePrompt(threadId) ?: return@launch
            if (pendingText.isNotBlank()) {
                val current = mutableComposer.value.drafts[key]?.text.orEmpty()
                val newText = if (current.isBlank()) pendingText else "$current\n$pendingText"
                updateDraftText(key, newText)
            }
            if (pendingAttachments.isNotEmpty()) {
                val existing = mutableComposer.value.drafts[key]?.attachments.orEmpty().map {
                    PendingAttachment(Uri.parse(it.uri), it.displayName, it.mimeType, it.sizeBytes, it.uploadToOss)
                }
                val existingUris = existing.mapTo(mutableSetOf()) { it.uri.toString() }
                val merged = existing + pendingAttachments.filter { it.uri.toString() !in existingUris }
                updateDraftAttachments(key, merged)
            }
        }
    }
    fun deleteThread(id: String) {
        if (mutableDeletion.value?.inProgress == true) return
        stopTts(dismissCurrentBlock = true)
        val targetProfile = profileKey.value
        val pending = ThreadDeletionState(id, targetProfile)
        mutableDeletion.value = pending
        viewModelScope.launch {
            try {
                repo.deleteThread(id, targetProfile)
                clearDraft(targetProfile + "|" + id)
                settingsStore.removeThreadAutoRead(threadAutoReadKey(targetProfile, id))
                mutableDeletion.value = null
            } catch (cancelled: CancellationException) {
                mutableDeletion.value = pending.copy(error = "连接已改变，删除结果尚未确认，请重新同步后核对")
                throw cancelled
            } catch (error: Exception) {
                mutableDeletion.value = pending.copy(error = error.message ?: "删除失败，请重新同步后重试")
            }
        }
    }
    fun dismissDeletion() {
        if (mutableDeletion.value?.inProgress != true) mutableDeletion.value = null
    }
    fun refresh() = repo.refresh()
    fun setForeground(value: Boolean) {
        isForeground = value
        if (!value) {
            flushDrafts()
            stopTts(dismissCurrentBlock = false)
        }
        repo.setForeground(value)
    }

    fun toggleAutoRead(): Boolean {
        val settings = ttsSettings.value
        val profile = profileKey.value
        val threadId = state.value.threadId
        if (!settings.isReady || profile.isBlank()) return false

        val key = threadAutoReadKey(profile, threadId)
        val next = !autoReadEnabled.value
        viewModelScope.launch {
            settingsStore.setThreadAutoRead(key, next)
        }

        if (!next) {
            stopTts(dismissCurrentBlock = true)
        } else if (isForeground && state.value.running) {
            val conv = state.value
            val lastBlock = conv.blocks.lastOrNull()
            val alreadyActive = ttsManager.state.value.let {
                it.isActive && it.phase != TtsPhase.ERROR &&
                    it.threadId == conv.threadId && it.blockKey == lastBlock?.key
            }
            if (lastBlock != null &&
                lastBlock.kind == BlockKind.ASSISTANT &&
                TtsTextSanitizer.hasSpeakableContent(lastBlock.content) &&
                !alreadyActive
            ) {
                knownBlockKeysByThread.getOrPut(conv.threadId) { mutableSetOf() }.add(lastBlock.key)
                dismissedAutoReadBlocks.remove("${conv.threadId}|${lastBlock.key}")
                ttsManager.readBlock(
                    threadId = conv.threadId,
                    blockKey = lastBlock.key,
                    markdown = lastBlock.content,
                    isStreaming = true,
                    settings = settings,
                    isAuto = true,
                )
            }
        }
        return next
    }

    private fun threadAutoReadKey(profile: String, threadId: String): String = "$profile|$threadId"

    fun toggleReadBlock(blockKey: String, content: String, isStreaming: Boolean) {
        val threadId = state.value.threadId
        val active = ttsPlayback.value
        if (active.isActive && active.phase != TtsPhase.ERROR &&
            active.threadId == threadId && active.blockKey == blockKey
        ) {
            stopTts(dismissCurrentBlock = true)
            return
        }
        val settings = ttsSettings.value
        if (!settings.isReady) return
        knownBlockKeysByThread.getOrPut(threadId) { mutableSetOf() }.add(blockKey)
        dismissedAutoReadBlocks.remove("$threadId|$blockKey")
        ttsManager.readBlock(
            threadId = threadId,
            blockKey = blockKey,
            markdown = content,
            isStreaming = isStreaming,
            settings = settings,
            isAuto = false,
        )
    }

    fun togglePauseResumeTts() {
        ttsManager.togglePauseResume()
    }

    fun stopTts(dismissCurrentBlock: Boolean = true) {
        val active = ttsPlayback.value
        if (dismissCurrentBlock && active.threadId != null && active.blockKey != null) {
            dismissedAutoReadBlocks.add("${active.threadId}|${active.blockKey}")
            knownBlockKeysByThread.getOrPut(active.threadId) { mutableSetOf() }.add(active.blockKey)
        }
        ttsManager.stop()
    }

    private fun handleConversationTtsUpdate(
        conv: ConversationState,
        settings: TtsSettings,
        autoRead: Boolean,
    ) {
        val threadId = conv.threadId
        val knownKeys = knownBlockKeysByThread.getOrPut(threadId) {
            conv.blocks.mapTo(mutableSetOf()) { it.key }
        }

        val currentPlayback = ttsManager.state.value
        if (!settings.isReady || currentPlayback.provider != settings.provider) {
            if (currentPlayback.isActive) ttsManager.stop()
        } else if (currentPlayback.isActive && currentPlayback.isFollowingStream) {
            if (currentPlayback.threadId != threadId) {
                ttsManager.stop()
            } else {
                val target = conv.blocks.firstOrNull { it.key == currentPlayback.blockKey }
                if (target == null) {
                    ttsManager.stop()
                } else {
                    val stillStreaming = conv.running && conv.blocks.lastOrNull()?.key == target.key
                    ttsManager.onBlockUpdated(
                        threadId = threadId,
                        blockKey = target.key,
                        markdown = target.content,
                        isStreaming = stillStreaming,
                    )
                }
            }
        }

        if (!conv.running) {
            knownKeys.addAll(conv.blocks.map { it.key })
            return
        }

        if (isForeground && settings.isReady && autoRead) {
            val lastBlock = conv.blocks.lastOrNull()
            if (lastBlock != null &&
                lastBlock.kind == BlockKind.ASSISTANT &&
                TtsTextSanitizer.hasSpeakableContent(lastBlock.content)
            ) {
                val blockId = "$threadId|${lastBlock.key}"
                val alreadyActive = ttsManager.state.value.let {
                    it.isActive && it.threadId == threadId && it.blockKey == lastBlock.key
                }
                if (lastBlock.key !in knownKeys && blockId !in dismissedAutoReadBlocks && !alreadyActive) {
                    knownKeys.add(lastBlock.key)
                    ttsManager.readBlock(
                        threadId = threadId,
                        blockKey = lastBlock.key,
                        markdown = lastBlock.content,
                        isStreaming = true,
                        settings = settings,
                        isAuto = true,
                    )
                }
            }
        }
    }

    override fun onCleared() {
        ttsManager.release()
        super.onCleared()
    }

    fun respondCredential(requestId: String, sealed: kotlinx.serialization.json.JsonObject) = repo.respondCredential(requestId, sealed)
    fun respondPermission(requestId: String, optionId: String) = repo.respondPermission(requestId, optionId)
    fun respondUserInput(requestId: String, answers: JsonArray) = repo.respondUserInput(requestId, answers)
}
