package com.deerflow.app.data.tts

import com.deerflow.app.data.NetworkStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class TtsSynthesisTest {
    private val network = MutableStateFlow(NetworkStatus(available = false))

    @Test fun offlineCacheHitIsImmediateAndFailureWaitsForConnectivity() = runTest {
        assertEquals("cached", synthesizeWithRecovery(network) { "cached" })
        var attempts = 0
        val result = async {
            synthesizeWithRecovery(network) {
                if (++attempts == 1) throw TtsException("offline", isNetworkFailure = true)
                "next"
            }
        }
        delay(5_000)
        assertEquals(1, attempts)
        network.value = NetworkStatus(available = true)
        assertEquals("next", result.await())
        assertEquals(2, attempts)
    }

    @Test fun invalidKeyOrRateLimitDoesNotTriggerNetworkReplay() = runTest {
        var attempts = 0
        val error = runCatching {
            synthesizeWithRecovery<String>(network) { attempts++; throw TtsException("unauthorized") }
        }.exceptionOrNull()
        assertTrue(error is TtsException)
        assertEquals(1, attempts)
    }

    @Test fun timeoutAndRetryBudgetAreBounded() = runTest {
        for (available in listOf(false, true)) {
            network.value = NetworkStatus(available = available)
            var attempts = 0
            val error = runCatching {
                synthesizeWithRecovery<String>(network) { attempts++; throw TtsException("network", isNetworkFailure = true) }
            }.exceptionOrNull()
            assertTrue(error is TtsException)
            assertEquals(if (available) 3 else 1, attempts)
        }
    }
}
