package com.deerflow.app.data.tts

import java.io.File
import java.security.MessageDigest

/** Disk LRU cache for synthesized TTS MP3 segments, isolated under app cacheDir. */
class TtsAudioCache(
    private val cacheDir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    private val lock = Any()

    fun cacheKey(settings: TtsSettings, text: String): String {
        val fields = "${settings.endpoint.trim()}|${settings.model.trim()}|${settings.referenceId.trim()}|mp3|$text"
        // Keep the original Fish Audio key so upgrades can reuse downloaded segments.
        val raw = when (settings.provider) {
            TtsProvider.FISH_AUDIO -> fields
            TtsProvider.MINIMAX -> "minimax|$fields"
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun get(key: String): File? = synchronized(lock) {
        val file = File(cacheDir, "$key.mp3")
        if (!file.isFile || file.length() <= 0L) return@synchronized null
        file.setLastModified(System.currentTimeMillis())
        file
    }

    fun put(key: String, bytes: ByteArray): File = synchronized(lock) {
        require(bytes.isNotEmpty()) { "空音频响应" }
        cacheDir.mkdirs()
        val target = File(cacheDir, "$key.mp3")
        val tmp = File(cacheDir, "$key.mp3.tmp")
        try {
            tmp.writeBytes(bytes)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target.setLastModified(System.currentTimeMillis())
        } catch (error: Throwable) {
            tmp.delete()
            throw error
        }
        trimLocked(keep = target)
        target
    }

    fun writePreviewTemp(bytes: ByteArray): File = synchronized(lock) {
        require(bytes.isNotEmpty()) { "空音频响应" }
        cacheDir.mkdirs()
        val preview = File(cacheDir, PREVIEW_FILE_NAME)
        val tmp = File(cacheDir, "$PREVIEW_FILE_NAME.tmp")
        try {
            tmp.writeBytes(bytes)
            if (preview.exists()) preview.delete()
            if (!tmp.renameTo(preview)) {
                tmp.copyTo(preview, overwrite = true)
                tmp.delete()
            }
        } catch (error: Throwable) {
            tmp.delete()
            throw error
        }
        preview
    }

    fun totalSizeBytes(): Long = synchronized(lock) {
        if (!cacheDir.exists()) return@synchronized 0L
        cacheDir.listFiles()?.asSequence()
            ?.filter { it.isFile && it.name.endsWith(".mp3") }
            ?.sumOf { it.length() }
            ?: 0L
    }

    fun clear() = synchronized(lock) {
        if (!cacheDir.exists()) return@synchronized
        cacheDir.listFiles()?.forEach { file ->
            if (file.isFile) file.delete()
        }
    }

    private fun trimLocked(keep: File) {
        val files = cacheDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".mp3") }
            ?.toMutableList()
            ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        files.sortBy { it.lastModified() }
        for (file in files) {
            if (total <= maxBytes) break
            if (file.absolutePath == keep.absolutePath) continue
            val len = file.length()
            if (file.delete()) {
                total -= len
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 30L * 1024 * 1024
        private const val PREVIEW_FILE_NAME = "preview_sample.tmp"
    }
}
