package com.deerflow.app.data.settings

import com.deerflow.app.data.oss.S3Settings
import com.deerflow.app.data.tts.TtsSettings
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class BackupFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

class BackupInvalidPasswordException(message: String = "备份密码错误，无法解密") : Exception(message)

@Serializable
data class SettingsBackupManifest(
    val schemaVersion: Int = SettingsBackup.CURRENT_SCHEMA_VERSION,
    val exportedAtMillis: Long,
    val appVersion: String = "",
    val encrypted: Boolean = false,
    val sections: List<String> = emptyList(),
)

@Serializable
data class SettingsBackupConnection(
    val endpoint: String,
    val token: String,
    val workspace: String,
    val modelName: String? = null,
) {
    override fun toString(): String =
        "SettingsBackupConnection(endpoint=$endpoint, workspace=$workspace, modelName=$modelName, hasToken=${token.isNotBlank()})"
}

@Serializable
data class SettingsBackupPayload(
    val schemaVersion: Int = SettingsBackup.CURRENT_SCHEMA_VERSION,
    val connection: SettingsBackupConnection? = null,
    val keepBackgroundConnection: Boolean = false,
    val oss: S3Settings? = null,
    val tts: TtsSettings? = null,
    val autoReadThreads: List<String> = emptyList(),
) {
    fun summaryLines(): List<String> = buildList {
        add(
            connection?.let {
                "服务器连接：${it.endpoint}（工作目录 ${it.workspace}）"
            } ?: "服务器连接：备份中未包含（保持当前配置）",
        )
        add(
            oss?.let {
                "OSS 附件存储：${it.endpoint} / ${it.bucket}"
            } ?: "OSS 附件存储：未配置（将清空现有 OSS 配置）",
        )
        add(
            tts?.let {
                val stateLabel = if (it.enabled) "已启用" else "已保存但未启用"
                "语音朗读（TTS）：$stateLabel（${it.provider.displayName} · ${it.model}）"
            } ?: "语音朗读（TTS）：未配置（将清空现有 TTS 配置）",
        )
        add("后台持续同步：${if (keepBackgroundConnection) "开启" else "关闭"}")
        val threadCount = autoReadThreads.count { it.isNotBlank() }
        add("会话自动朗读开关：${if (threadCount > 0) "保留 $threadCount 个会话开启" else "全部默认静音"}")
    }
}

@Serializable
data class EncryptedBackupEnvelope(
    val algorithm: String = SettingsBackup.ALGORITHM,
    val iterations: Int = SettingsBackup.PBKDF2_ITERATIONS,
    val saltBase64: String,
    val ivBase64: String,
    val ciphertextBase64: String,
)

data class BackupInspection(
    val manifest: SettingsBackupManifest,
    val payload: SettingsBackupPayload?,
    val encryptedEnvelope: EncryptedBackupEnvelope?,
)

object SettingsBackup {
    const val CURRENT_SCHEMA_VERSION = 1
    const val MAX_ZIP_BYTES = 512 * 1024
    const val MAX_UNCOMPRESSED_BYTES = 256 * 1024
    private const val MAX_ENTRY_COUNT = 8

    const val MANIFEST_ENTRY = "manifest.json"
    const val PLAINTEXT_ENTRY = "settings.json"
    const val ENCRYPTED_ENTRY = "settings.enc"

    const val ALGORITHM = "PBKDF2WithHmacSHA256/AES-256-GCM"
    const val PBKDF2_ITERATIONS = 120_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128

    private val ALLOWED_ENTRIES = setOf(MANIFEST_ENTRY, PLAINTEXT_ENTRY, ENCRYPTED_ENTRY)
    private val FILE_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")
        .withZone(ZoneId.systemDefault())

    private val compactJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val prettyJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val random = SecureRandom()

    fun defaultBackupFileName(nowMillis: Long = System.currentTimeMillis()): String =
        "deerflow-settings-${FILE_TIME_FORMAT.format(Instant.ofEpochMilli(nowMillis))}.zip"

    fun exportZip(
        payload: SettingsBackupPayload,
        password: String?,
        appVersion: String = "",
        nowMillis: Long = System.currentTimeMillis(),
    ): ByteArray {
        val normalized = validatePayload(payload)
        val cleanPassword = password?.takeIf { it.isNotEmpty() }
        val isEncrypted = cleanPassword != null

        val sections = buildList {
            if (normalized.connection != null) add("connection")
            add("background")
            if (normalized.oss != null) add("oss")
            if (normalized.tts != null) add("tts")
            if (normalized.autoReadThreads.isNotEmpty()) add("autoReadThreads")
        }

        val manifest = SettingsBackupManifest(
            schemaVersion = CURRENT_SCHEMA_VERSION,
            exportedAtMillis = nowMillis,
            appVersion = appVersion.trim(),
            encrypted = isEncrypted,
            sections = sections,
        )

        val manifestBytes = prettyJson.encodeToString(SettingsBackupManifest.serializer(), manifest)
            .toByteArray(Charsets.UTF_8)
        val payloadJsonString = prettyJson.encodeToString(SettingsBackupPayload.serializer(), normalized)

        val dataEntryName: String
        val dataBytes: ByteArray
        if (cleanPassword != null) {
            val envelope = encryptPayload(payloadJsonString.toByteArray(Charsets.UTF_8), cleanPassword)
            dataEntryName = ENCRYPTED_ENTRY
            dataBytes = compactJson.encodeToString(EncryptedBackupEnvelope.serializer(), envelope)
                .toByteArray(Charsets.UTF_8)
        } else {
            dataEntryName = PLAINTEXT_ENTRY
            dataBytes = payloadJsonString.toByteArray(Charsets.UTF_8)
        }

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST_ENTRY).apply { time = nowMillis })
            zip.write(manifestBytes)
            zip.closeEntry()

            zip.putNextEntry(ZipEntry(dataEntryName).apply { time = nowMillis })
            zip.write(dataBytes)
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    fun inspectZip(bytes: ByteArray): BackupInspection {
        if (bytes.isEmpty()) throw BackupFormatException("备份文件为空")
        if (bytes.size > MAX_ZIP_BYTES) throw BackupFormatException("备份文件过大，无法导入")

        val entries = mutableMapOf<String, ByteArray>()
        var totalUncompressed = 0
        var entryCount = 0

        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ENTRY_COUNT) {
                        throw BackupFormatException("备份包包含过多条目，格式无效")
                    }
                    if (entry.isDirectory) {
                        throw BackupFormatException("备份包结构无效")
                    }
                    val name = entry.name
                    if (name.contains('/') || name.contains('\\') || name.contains("..") || name !in ALLOWED_ENTRIES) {
                        throw BackupFormatException("备份包包含不受支持的文件：$name")
                    }
                    if (name in entries) {
                        throw BackupFormatException("备份包存在重复文件：$name")
                    }

                    val buffer = ByteArray(8 * 1024)
                    val entryOut = ByteArrayOutputStream()
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        totalUncompressed += read
                        if (totalUncompressed > MAX_UNCOMPRESSED_BYTES) {
                            throw BackupFormatException("备份包解压内容过大，无法导入")
                        }
                        entryOut.write(buffer, 0, read)
                    }
                    entries[name] = entryOut.toByteArray()
                    zip.closeEntry()
                }
            }
        } catch (e: BackupFormatException) {
            throw e
        } catch (e: Exception) {
            throw BackupFormatException("无法解析 ZIP 备份文件", e)
        }

        val manifestBytes = entries[MANIFEST_ENTRY]
            ?: throw BackupFormatException("备份包缺少 $MANIFEST_ENTRY")
        val manifest = runCatching {
            compactJson.decodeFromString(SettingsBackupManifest.serializer(), manifestBytes.toString(Charsets.UTF_8))
        }.getOrElse { error ->
            throw BackupFormatException("无法读取备份清单信息", error)
        }

        if (manifest.schemaVersion != CURRENT_SCHEMA_VERSION) {
            throw BackupFormatException("不支持的备份版本（v${manifest.schemaVersion}）")
        }

        return if (manifest.encrypted) {
            val encBytes = entries[ENCRYPTED_ENTRY]
                ?: throw BackupFormatException("加密备份缺少 $ENCRYPTED_ENTRY")
            val envelope = runCatching {
                compactJson.decodeFromString(EncryptedBackupEnvelope.serializer(), encBytes.toString(Charsets.UTF_8))
            }.getOrElse { error ->
                throw BackupFormatException("加密备份数据损坏", error)
            }
            BackupInspection(manifest = manifest, payload = null, encryptedEnvelope = envelope)
        } else {
            val plainBytes = entries[PLAINTEXT_ENTRY]
                ?: throw BackupFormatException("明文备份缺少 $PLAINTEXT_ENTRY")
            val parsed = parseAndValidatePayload(plainBytes.toString(Charsets.UTF_8))
            BackupInspection(manifest = manifest, payload = parsed, encryptedEnvelope = null)
        }
    }

    fun decryptInspection(inspection: BackupInspection, password: String): SettingsBackupPayload {
        val envelope = inspection.encryptedEnvelope
            ?: return inspection.payload ?: throw BackupFormatException("备份内容缺失")
        if (password.isEmpty()) {
            throw BackupInvalidPasswordException("请输入备份密码")
        }
        if (envelope.algorithm != ALGORITHM || envelope.iterations !in 10_000..1_000_000) {
            throw BackupFormatException("不支持的备份加密算法")
        }
        val salt = runCatching { Base64.getDecoder().decode(envelope.saltBase64) }
            .getOrElse { throw BackupFormatException("备份盐值格式无效") }
        val iv = runCatching { Base64.getDecoder().decode(envelope.ivBase64) }
            .getOrElse { throw BackupFormatException("备份 IV 格式无效") }
        val ciphertext = runCatching { Base64.getDecoder().decode(envelope.ciphertextBase64) }
            .getOrElse { throw BackupFormatException("备份密文格式无效") }
        if (salt.size < 8 || iv.size != IV_BYTES || ciphertext.size < 16) {
            throw BackupFormatException("加密备份数据不完整")
        }

        val plaintext = try {
            val key = deriveAesKey(password, salt, envelope.iterations)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        } catch (_: AEADBadTagException) {
            throw BackupInvalidPasswordException()
        } catch (e: Exception) {
            throw BackupFormatException("解密备份失败", e)
        }

        return parseAndValidatePayload(plaintext.toString(Charsets.UTF_8))
    }

    fun validatePayload(payload: SettingsBackupPayload): SettingsBackupPayload {
        if (payload.schemaVersion != CURRENT_SCHEMA_VERSION) {
            throw BackupFormatException("不支持的备份配置版本（v${payload.schemaVersion}）")
        }
        val normalizedConnection = payload.connection?.let { conn ->
            val app = AppSettings(
                endpoint = conn.endpoint.trim(),
                token = conn.token.trim(),
                workspace = conn.workspace.trim(),
                modelName = conn.modelName?.trim()?.takeIf { it.isNotEmpty() },
                needsReconfiguration = false,
            )
            app.validationError?.let { throw BackupFormatException("服务器连接配置无效：$it") }
            SettingsBackupConnection(
                endpoint = app.endpoint,
                token = app.token,
                workspace = app.workspace,
                modelName = app.modelName,
            )
        }

        val normalizedOss = payload.oss?.let { oss ->
            val cleaned = oss.copy(
                endpoint = oss.endpoint.trim().trimEnd('/'),
                bucket = oss.bucket.trim(),
                region = oss.region.trim(),
                accessKeyId = oss.accessKeyId.trim(),
                accessKeySecret = oss.accessKeySecret.trim(),
                sessionToken = oss.sessionToken.trim(),
                userAgent = oss.userAgent.trim(),
            )
            cleaned.validationError?.let { throw BackupFormatException("OSS 配置无效：$it") }
            cleaned
        }

        val normalizedTts = payload.tts?.let { tts ->
            val cleaned = tts.normalized()
            cleaned.validationError?.let { throw BackupFormatException("语音朗读配置无效：$it") }
            cleaned
        }

        val cleanedThreads = payload.autoReadThreads
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .toList()

        return payload.copy(
            connection = normalizedConnection,
            oss = normalizedOss,
            tts = normalizedTts,
            autoReadThreads = cleanedThreads,
        )
    }

    private fun parseAndValidatePayload(rawJson: String): SettingsBackupPayload {
        val parsed = runCatching {
            compactJson.decodeFromString(SettingsBackupPayload.serializer(), rawJson)
        }.getOrElse { error ->
            throw BackupFormatException("备份 JSON 格式无效", error)
        }
        return validatePayload(parsed)
    }

    private fun encryptPayload(plaintext: ByteArray, password: String): EncryptedBackupEnvelope {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val key = deriveAesKey(password, salt, PBKDF2_ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plaintext)
        val encoder = Base64.getEncoder()
        return EncryptedBackupEnvelope(
            algorithm = ALGORITHM,
            iterations = PBKDF2_ITERATIONS,
            saltBase64 = encoder.encodeToString(salt),
            ivBase64 = encoder.encodeToString(iv),
            ciphertextBase64 = encoder.encodeToString(ciphertext),
        )
    }

    private fun deriveAesKey(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        return try {
            val encoded = factory.generateSecret(spec).encoded
            SecretKeySpec(encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }
}
