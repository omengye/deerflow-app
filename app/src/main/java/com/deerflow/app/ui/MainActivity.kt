package com.deerflow.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.deerflow.app.data.background.TaskNotifications
import com.deerflow.app.data.schedule.ScheduleAlert
import com.deerflow.app.data.schedule.ScheduleTab
import com.deerflow.app.data.schedule.ScheduleView
import com.deerflow.app.ui.chat.ArtifactsScreen
import com.deerflow.app.ui.chat.ChatScreen
import com.deerflow.app.ui.chat.ChatViewModel
import com.deerflow.app.ui.memory.MemoryScreen
import com.deerflow.app.ui.proposal.ProposalScreen
import com.deerflow.app.ui.proposal.ProposalViewModel
import com.deerflow.app.ui.schedule.ScheduleScreen
import com.deerflow.app.ui.schedule.ScheduleViewModel
import com.deerflow.app.ui.settings.OssSettingsScreen
import com.deerflow.app.ui.settings.SettingsScreen
import com.deerflow.app.ui.settings.TtsSettingsScreen
import com.deerflow.app.ui.settings.AsrSettingsScreen
import com.deerflow.app.ui.theme.DeerflowTheme
import com.deerflow.app.data.tts.TtsMediaSession
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.Serializable

class MainActivity : ComponentActivity() {
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val scheduleClicks = Channel<ScheduleAlert>(Channel.CONFLATED)
    private val clickFlow = scheduleClicks.receiveAsFlow()
    private val playerClicks = Channel<Unit>(Channel.CONFLATED)
    private val playerFlow = playerClicks.receiveAsFlow()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == TtsMediaSession.SHOW_PLAYER) playerClicks.trySend(Unit)
        TaskNotifications.scheduleAlert(intent)?.let { scheduleClicks.trySend(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) TaskNotifications.scheduleAlert(intent)?.let { scheduleClicks.trySend(it) }
        if (savedInstanceState == null && intent.action == TtsMediaSession.SHOW_PLAYER) playerClicks.trySend(Unit)

        setContent {
            DeerflowTheme {
                Box { AppRoot(clickFlow, playerFlow) }
            }
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            val preferences = getSharedPreferences("notification_onboarding", MODE_PRIVATE)
            if (!preferences.getBoolean("requested", false)) {
                preferences.edit().putBoolean("requested", true).apply()
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

@Serializable
private object ChatRoute

@Serializable
private object ArtifactsRoute

@Serializable
private object EvolutionRoute

@Serializable
private object MemoryRoute

@Serializable
private object ScheduleRoute

@Serializable
private object SettingsRoute

@Serializable
private object OssSettingsRoute

@Serializable
private object TtsSettingsRoute

@Serializable
private object AsrSettingsRoute

@Composable
private fun AppRoot(scheduleClicks: Flow<ScheduleAlert>, playerClicks: Flow<Unit>) {
    val navController = rememberNavController()
    val chatVm: ChatViewModel = viewModel()
    val proposalVm: ProposalViewModel = viewModel()
    val scheduleVm: ScheduleViewModel = viewModel()
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentEntry by navController.currentBackStackEntryAsState()
    val scheduleState by scheduleVm.state.collectAsStateWithLifecycle()
    val scheduleView = when {
        currentEntry?.destination?.hasRoute<ChatRoute>() == true -> ScheduleView.CHAT
        currentEntry?.destination?.hasRoute<ScheduleRoute>() == true &&
            scheduleState.selectedTab == ScheduleTab.HISTORY && scheduleState.historyFilterId.isBlank() -> ScheduleView.HISTORY
        else -> ScheduleView.OTHER
    }
    LifecycleResumeEffect(scheduleView) {
        chatVm.setScheduleView(scheduleView)
        onPauseOrDispose { chatVm.setScheduleView(ScheduleView.OTHER) }
    }
    val alerts = remember { SnackbarHostState() }
    LaunchedEffect(playerClicks, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            playerClicks.collectLatest {
                if (chatVm.ttsPlayback.value.isActive) navController.popBackStack<ChatRoute>(inclusive = false)
            }
        }
    }
    suspend fun openAlert(alert: ScheduleAlert) {
        if (chatVm.profileKey.first { it.isNotBlank() } != alert.profileKey) {
            alerts.showSnackbar("连接已切换，请先返回收到通知时的服务器。")
            return
        }
        val id = chatVm.scheduleThread(alert)
        if (id != null) {
            chatVm.selectThread(id, alert.profileKey)
            navController.popBackStack<ChatRoute>(inclusive = false)
        } else {
            scheduleVm.selectHistoryFilter("", switchToHistoryTab = true)
            navController.navigate(ScheduleRoute) {
                popUpTo<ChatRoute> { inclusive = false }
                launchSingleTop = true
            }
        }
    }
    LaunchedEffect(scheduleClicks, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            scheduleClicks.collectLatest {
                alerts.currentSnackbarData?.dismiss()
                openAlert(it)
            }
        }
    }
    LaunchedEffect(chatVm, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            chatVm.scheduleAlerts.collectLatest { alert ->
                val title = when {
                    alert.threadId == null -> "定时任务有新结果，请查看执行历史"
                    alert.pending -> "定时任务有新结果，会话空闲后送达"
                    else -> "定时任务结果已送达原会话"
                }
                if (alerts.showSnackbar(title, "查看", duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
                    openAlert(alert)
                }
            }
        }
    }

    DisposableEffect(lifecycleOwner, chatVm) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> chatVm.setForeground(true)
                Lifecycle.Event.ON_STOP -> chatVm.setForeground(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        chatVm.setForeground(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            chatVm.setForeground(false)
        }
    }

    NavHost(
        navController = navController,
        startDestination = ChatRoute,
        enterTransition = {
            slideIntoContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Left,
                animationSpec = tween(260),
            ) + fadeIn(animationSpec = tween(260))
        },
        exitTransition = {
            slideOutOfContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Left,
                animationSpec = tween(260),
            ) + fadeOut(animationSpec = tween(260))
        },
        popEnterTransition = {
            slideIntoContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Right,
                animationSpec = tween(260),
            ) + fadeIn(animationSpec = tween(260))
        },
        popExitTransition = {
            slideOutOfContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Right,
                animationSpec = tween(260),
            ) + fadeOut(animationSpec = tween(260))
        },
    ) {
        composable<ChatRoute> {
            ChatScreen(
                vm = chatVm,
                proposalVm = proposalVm,
                onOpenArtifacts = {
                    chatVm.refreshArtifacts()
                    navController.navigate(ArtifactsRoute)
                },
                onOpenEvolution = {
                    proposalVm.clearSelection()
                    navController.navigate(EvolutionRoute)
                },
                onOpenSchedules = { navController.navigate(ScheduleRoute) },
                onOpenMemory = { navController.navigate(MemoryRoute) },
                onOpenSettings = { navController.navigate(SettingsRoute) },
                onOpenAsr = {
                    chatVm.stopTts()
                    navController.navigate(AsrSettingsRoute)
                },
            )
        }
        composable<ArtifactsRoute> {
            val taskFiles by chatVm.taskFiles.collectAsStateWithLifecycle()
            val chatState by chatVm.state.collectAsStateWithLifecycle()
            ArtifactsScreen(
                state = taskFiles,
                onBack = { navController.popBackStack() },
                onRefresh = { chatVm.refreshArtifacts() },
                resolve = { chatVm.resolveArtifact(it, chatState.threadId) },
            )
        }
        composable<EvolutionRoute> {
            ProposalScreen(
                vm = proposalVm,
                onBack = { navController.popBackStack() },
            )
        }
        composable<MemoryRoute> {
            MemoryScreen(
                onBack = { navController.popBackStack() },
            )
        }
        composable<ScheduleRoute> {
            val notifyTarget by chatVm.scheduleChatTarget.collectAsStateWithLifecycle()
            ScheduleScreen(
                vm = scheduleVm,
                notifyTarget = notifyTarget,
                onBack = { navController.popBackStack() },
                onOpenSession = { nativeSessionId, scheduleName, workspace, approval, dueIso ->
                    chatVm.openScheduledSession(
                        nativeSessionId = nativeSessionId,
                        scheduleName = scheduleName,
                        workspace = workspace,
                        approval = approval,
                        dueIso = dueIso,
                    )
                    navController.popBackStack()
                },
            )
        }
        composable<SettingsRoute> {
            SettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenMemory = { navController.navigate(MemoryRoute) },
                onOpenOss = { navController.navigate(OssSettingsRoute) },
                onOpenTts = {
                    chatVm.stopTts()
                    navController.navigate(TtsSettingsRoute)
                },
                onOpenAsr = {
                    chatVm.stopTts()
                    navController.navigate(AsrSettingsRoute)
                },
            )
        }
        composable<OssSettingsRoute> {
            OssSettingsScreen(
                onBack = { navController.popBackStack() },
            )
        }
        composable<AsrSettingsRoute> {
            DisposableEffect(chatVm) {
                chatVm.setSpeechSettingsVisible(true)
                onDispose { chatVm.setSpeechSettingsVisible(false) }
            }
            AsrSettingsScreen(onBack = { navController.popBackStack() })
        }
        composable<TtsSettingsRoute> {
            DisposableEffect(chatVm) {
                chatVm.setSpeechSettingsVisible(true)
                onDispose { chatVm.setSpeechSettingsVisible(false) }
            }
            TtsSettingsScreen(
                onBack = { navController.popBackStack() },
            )
        }
    }
    Box(Modifier.fillMaxSize().navigationBarsPadding().imePadding(), contentAlignment = Alignment.BottomCenter) {
        SnackbarHost(alerts)
    }
}
