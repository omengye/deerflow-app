package com.deerflow.app.data.tts

import com.deerflow.app.data.settings.SettingsBackup
import com.deerflow.app.data.settings.SettingsBackupPayload
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsSettingsTest {
    @Test fun backgroundPlaybackDefaultsOnAndSurvivesProviderSwitchAndStorage() {
        val old = Json.decodeFromString(TtsSettings.serializer(), """{"enabled":false}""")
        assertTrue(old.backgroundPlayback)
        assertFalse(old.enabled)
        val disabled = old.copy(backgroundPlayback = false)
        assertTrue(disabled.hasSavedConfiguration)
        val encoded = Json.encodeToString(TtsSettings.serializer(), disabled.withProvider(TtsProvider.MINIMAX))
        assertFalse(Json.decodeFromString(TtsSettings.serializer(), encoded).backgroundPlayback)
    }

    @Test
    fun `disabled settings allow blank api key unless endpoint is invalid`() {
        val disabled = TtsSettings(enabled = false, apiKey = "")
        assertNull(disabled.validationError)
        assertNotNull(disabled.connectionValidationError)
        assertFalse(disabled.isConfigured)
        assertFalse(disabled.isReady)
        assertEquals("已关闭".takeIf { disabled.isConfigured } ?: "未配置", disabled.summaryLabel())

        val badEndpointDisabled = disabled.copy(endpoint = "http://remote.example.com/v1/tts")
        assertNotNull(badEndpointDisabled.validationError)
    }

    @Test
    fun `enabled settings validate https or loopback http and required fields`() {
        val validHttps = TtsSettings(
            enabled = true,
            endpoint = "https://api.fish.audio/v1/tts",
            apiKey = "test-key-abc",
            model = "s2.1-pro-free",
            referenceId = "ref-123",
        )
        assertNull(validHttps.validationError)
        assertTrue(validHttps.isConfigured)
        assertTrue(validHttps.isReady)
        assertEquals("已开启", validHttps.summaryLabel())

        val validLocalhost = validHttps.copy(
            endpoint = "http://127.0.0.1:8080/v1/tts",
        )
        assertNull(validLocalhost.validationError)
        assertEquals("已开启", validLocalhost.summaryLabel())
        assertEquals("已关闭", validHttps.copy(enabled = false).summaryLabel())

        assertNotNull(validHttps.copy(endpoint = "http://api.fish.audio/v1/tts").validationError)
        assertNotNull(validHttps.copy(apiKey = "   ").validationError)
        assertNotNull(validHttps.copy(apiKey = "bad key").validationError)
        assertNotNull(validHttps.copy(model = "").validationError)
        assertNotNull(validHttps.copy(referenceId = "bad id").validationError)
    }

    @Test
    fun `toString redacts api key`() {
        val secret = "sk-test-secret-value-999"
        val settings = TtsSettings(
            enabled = true,
            apiKey = secret,
            referenceId = "voice-1",
        )
        val rendered = settings.toString()
        assertFalse(rendered.contains(secret))
        assertTrue(rendered.contains("configured=true"))
    }

    @Test
    fun `legacy settings load as Fish and switching starts with MiniMax defaults and a separate key`() {
        val legacy = """{"enabled":true,"apiKey":"fish-key","referenceId":"fish-voice"}"""
        val fish = Json.decodeFromString(TtsSettings.serializer(), legacy)
        assertEquals(TtsProvider.FISH_AUDIO, fish.provider)
        assertEquals(TtsSettings.DEFAULT_ENDPOINT, fish.endpoint)
        assertEquals(TtsSettings.DEFAULT_MODEL, fish.model)
        val mini = fish.withProvider(TtsProvider.MINIMAX)
        assertEquals("https://api.minimax.cn/v1/t2a_v2", mini.endpoint)
        assertEquals("speech-2.8-turbo", mini.model)
        assertEquals("male-qn-qingse", mini.referenceId)
        assertEquals("", mini.apiKey)
        assertFalse(mini.isReady)
        assertEquals(fish, mini.withProvider(TtsProvider.FISH_AUDIO))
        assertTrue(mini.copy(apiKey = "mini-key").isReady)
        assertFalse(mini.copy(apiKey = "mini-key", referenceId = "").isReady)
        assertTrue(fish.copy(referenceId = "").isReady)
    }

    @Test
    fun `custom credentials and endpoints stay with their provider after saving and reloading`() {
        val fish = TtsSettings(
            enabled = true,
            endpoint = "https://fish.example/tts",
            apiKey = "fish-secret",
            model = "fish-model",
            referenceId = "fish-voice",
        )
        val mini = fish.withProvider(TtsProvider.MINIMAX).copy(
            endpoint = "https://mini.example/speech",
            apiKey = "mini-secret",
            model = "mini-model",
            referenceId = "mini-voice",
        )
        val reloaded = Json.decodeFromString(
            TtsSettings.serializer(),
            Json.encodeToString(TtsSettings.serializer(), mini.normalized()),
        )
        assertEquals(mini, reloaded)
        val restoredFish = reloaded.withProvider(TtsProvider.FISH_AUDIO)
        assertEquals(fish.endpoint, restoredFish.endpoint)
        assertEquals(fish.apiKey, restoredFish.apiKey)
        assertEquals(fish.model, restoredFish.model)
        assertEquals(fish.referenceId, restoredFish.referenceId)
        assertEquals(mini, restoredFish.withProvider(TtsProvider.MINIMAX))
        assertFalse(reloaded.toString().contains(fish.apiKey))
        assertFalse(reloaded.toString().contains(mini.apiKey))
    }

    @Test
    fun `backup retains MiniMax credentials when disabled Fish has no key`() {
        assertFalse(TtsSettings().hasSavedConfiguration)
        val mini = TtsSettings(provider = TtsProvider.MINIMAX, apiKey = "mini-backup-key")
        val fish = mini.withProvider(TtsProvider.FISH_AUDIO)
        assertFalse(fish.isConfigured)
        assertTrue(fish.hasSavedConfiguration)
        val zip = SettingsBackup.exportZip(SettingsBackupPayload(tts = fish), password = "backup-password")
        val restored = SettingsBackup.decryptInspection(SettingsBackup.inspectZip(zip), "backup-password")
        assertEquals(fish, restored.tts)
        assertEquals(mini, restored.tts?.withProvider(TtsProvider.MINIMAX))
    }
}
