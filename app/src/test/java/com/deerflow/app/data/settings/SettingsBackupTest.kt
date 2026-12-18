package com.deerflow.app.data.settings

import com.deerflow.app.data.oss.S3Settings
import com.deerflow.app.data.tts.TtsSettings
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsBackupTest {
    private fun samplePayload() = SettingsBackupPayload(
        connection = SettingsBackupConnection(
            endpoint = "wss://deerflow.example.com/v1",
            token = "waku-secret-token-xyz",
            workspace = "/workspaces",
            modelName = "gpt-5",
        ),
        keepBackgroundConnection = true,
        oss = S3Settings(
            endpoint = "https://s3.example.com",
            bucket = "deerflow-bucket",
            region = "us-east-1",
            accessKeyId = "AKIA-TEST-123",
            accessKeySecret = "SECRET-KEY-XYZ",
            sessionToken = "",
            userAgent = "S3Drive",
        ),
        tts = TtsSettings(
            enabled = true,
            endpoint = "https://api.fish.audio/v1/tts",
            apiKey = "sk-fish-dummy-key-123",
            model = "s2.1-pro-free",
            referenceId = "voice-ref-1",
        ),
        autoReadThreads = listOf("wss://deerflow.example.com/v1|/workspaces|thread-1"),
    )

    @Test
    fun `plaintext zip export and inspect round-trips all settings`() {
        val payload = samplePayload()
        val zipBytes = SettingsBackup.exportZip(
            payload = payload,
            password = null,
            appVersion = "2.5.1",
            nowMillis = 1_700_000_000_000L,
        )

        val inspection = SettingsBackup.inspectZip(zipBytes)
        assertFalse(inspection.manifest.encrypted)
        assertEquals("2.5.1", inspection.manifest.appVersion)
        assertEquals(1_700_000_000_000L, inspection.manifest.exportedAtMillis)
        assertNull(inspection.encryptedEnvelope)
        assertEquals(payload, inspection.payload)
    }

    @Test
    fun `encrypted zip hides secrets and validates password on decrypt`() {
        val payload = samplePayload()
        val zipBytes = SettingsBackup.exportZip(
            payload = payload,
            password = "StrongBackupPassword!23",
            appVersion = "2.5.1",
            nowMillis = 1_700_000_000_000L,
        )

        val rawZipText = zipBytes.toString(Charsets.ISO_8859_1)
        assertFalse(rawZipText.contains("waku-secret-token-xyz"))
        assertFalse(rawZipText.contains("SECRET-KEY-XYZ"))
        assertFalse(rawZipText.contains("sk-fish-dummy-key-123"))

        val inspection = SettingsBackup.inspectZip(zipBytes)
        assertTrue(inspection.manifest.encrypted)
        assertNull(inspection.payload)
        assertNotNull(inspection.encryptedEnvelope)

        assertThrows(BackupInvalidPasswordException::class.java) {
            SettingsBackup.decryptInspection(inspection, "WrongPassword")
        }

        val decrypted = SettingsBackup.decryptInspection(inspection, "StrongBackupPassword!23")
        assertEquals(payload, decrypted)
    }

    @Test
    fun `rejects path traversal entries and invalid settings payloads`() {
        val badZipOut = ByteArrayOutputStream()
        ZipOutputStream(badZipOut).use { zip ->
            zip.putNextEntry(ZipEntry("../evil.json"))
            zip.write("{}".toByteArray())
            zip.closeEntry()
        }
        assertThrows(BackupFormatException::class.java) {
            SettingsBackup.inspectZip(badZipOut.toByteArray())
        }

        val invalidConnection = samplePayload().copy(
            connection = SettingsBackupConnection(
                endpoint = "https://wrong-scheme.example.com/v1",
                token = "tok",
                workspace = "/workspaces",
            ),
        )
        assertThrows(BackupFormatException::class.java) {
            SettingsBackup.exportZip(invalidConnection, password = null)
        }
    }
}
