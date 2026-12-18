package com.deerflow.app.data.background

import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.deerflow.app.data.ConversationRepository
import com.deerflow.app.data.settings.SettingsStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Never put connection credentials in WorkManager's persistent inputs. */
class ScheduleCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val settings = SettingsStore(applicationContext)
            if (!settings.scheduleAlertsFlow.first() || !TaskNotifications(applicationContext).scheduleEnabled()) {
                return@withContext Result.success()
            }
            val config = settings.current()
            if (!config.isConfigured) return@withContext Result.success()
            val checked = withTimeoutOrNull(65_000L) {
                ConversationRepository.get(applicationContext).checkSchedules(config)
                true
            }
            if (checked == true) Result.success() else retryLater()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            retryLater()
        }
    }

    private fun retryLater() = if (runAttemptCount < 2) Result.retry() else Result.success()

    companion object {
        private const val NAME = "deerflow-schedule-results"

        fun configure(context: Context, enabled: Boolean) {
            val manager = WorkManager.getInstance(context)
            if (!enabled) {
                manager.cancelUniqueWork(NAME)
                return
            }
            // CONNECTED can require public Internet validation. Private Wi-Fi and VPN
            // connections can reach a self-hosted Waku server without that validation.
            val network = NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val request = PeriodicWorkRequestBuilder<ScheduleCheckWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkRequest(network, NetworkType.CONNECTED).build())
                .build()
            manager.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
