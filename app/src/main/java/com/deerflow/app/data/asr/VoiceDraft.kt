package com.deerflow.app.data.asr

/** Selection offsets use UTF-16, like Compose. Replacing a selection never consumes adjacent text. */
internal class VoiceDraft(
    val key: String,
    private val revision: Long,
    private val original: String,
    start: Int,
    end: Int,
) {
    private val from = minOf(start, end).coerceIn(0, original.length)
    private val to = maxOf(start, end).coerceIn(0, original.length)

    fun matches(key: String, revision: Long, current: String) =
        key == this.key && revision == this.revision && current == original

    fun replace(value: String) = original.replaceRange(from, to, value)
    fun cursor(value: String) = from + value.length
}
