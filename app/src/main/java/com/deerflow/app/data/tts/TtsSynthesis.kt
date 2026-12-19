package com.deerflow.app.data.tts

import com.deerflow.app.data.NetworkStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** A failed segment must not restart the whole reply. Cache hits never wait for connectivity. */
internal suspend fun <T : Any> synthesizeWithRecovery(
    network: StateFlow<NetworkStatus>,
    synthesize: suspend () -> T,
): T = withTimeoutOrNull(90_000L) {
    for (attempt in 1..2) {
        try {
            return@withTimeoutOrNull synthesize()
        } catch (e: TtsException) {
            if (!e.isNetworkFailure) throw e
            delay(1_500L * attempt)
            network.first { it.available }
        }
    }
    synthesize()
} ?: throw TtsException("语音合成超时，请检查网络后重试")
