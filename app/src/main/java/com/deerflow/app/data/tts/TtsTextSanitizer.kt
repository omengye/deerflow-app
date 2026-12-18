package com.deerflow.app.data.tts

/**
 * Cleans assistant Markdown responses into natural spoken text and chunks them
 * incrementally so streaming replies can start TTS playback as soon as the first sentence finishes.
 */
object TtsTextSanitizer {
    private val CONTROL_TOKEN_REGEX = Regex("<\\|[^|<>]*\\|>")
    private val MARKDOWN_IMAGE_REGEX = Regex("!\\[[^\\]]*\\]\\([^)]*\\)")
    private val STANDALONE_IMAGE_REGEX = Regex("^!\\[[^\\]]*\\]\\([^)]+\\)$")
    private val MARKDOWN_LINK_REGEX = Regex("\\[([^\\]]+)\\]\\(([^)]+)\\)")
    private val BARE_URL_REGEX = Regex("https?://\\S+")
    private val DIVIDER_REGEX = Regex("^([-*_])\\1{2,}$")
    private val HEADING_PREFIX_REGEX = Regex("^#{1,6}\\s+")
    private val BLOCKQUOTE_PREFIX_REGEX = Regex("^(?:>\\s?)+")
    private val UNORDERED_LIST_PREFIX_REGEX = Regex("^[-*]\\s+")
    private val ORDERED_LIST_PREFIX_REGEX = Regex("^\\d+\\.\\s+")
    private val BOLD_ASTERISK_REGEX = Regex("\\*\\*(.+?)\\*\\*")
    private val BOLD_UNDERSCORE_REGEX = Regex("__(.+?)__")
    private val STRIKETHROUGH_REGEX = Regex("~~(.+?)~~")
    private val INLINE_CODE_REGEX = Regex("`([^`]+)`")
    private val ITALIC_ASTERISK_REGEX = Regex("(?<!\\*)\\*([^*\\n]+)\\*(?!\\*)")
    private val MULTI_SPACE_REGEX = Regex("[\\t ]{2,}")

    internal fun mapDisplayContent(raw: String): String = when (raw) {
        "The turn completed without a text response." -> "本轮处理已完成（无额外文字回复）。"
        "The turn stopped before a response." -> "处理在生成回复前已停止。"
        else -> raw
    }

    fun sanitizeInline(raw: String, stripBlockPrefix: Boolean = true): String {
        var text = raw
            .replace(CONTROL_TOKEN_REGEX, " ")
            .replace(MARKDOWN_IMAGE_REGEX, " ")
            .replace(MARKDOWN_LINK_REGEX, "$1")
            .replace(BARE_URL_REGEX, " ")

        if (stripBlockPrefix) {
            val trimmedStart = text.trimStart()
            text = when {
                trimmedStart.startsWith(">") -> trimmedStart.replaceFirst(BLOCKQUOTE_PREFIX_REGEX, "")
                trimmedStart.startsWith("#") -> trimmedStart.replaceFirst(HEADING_PREFIX_REGEX, "")
                UNORDERED_LIST_PREFIX_REGEX.containsMatchIn(trimmedStart) ->
                    trimmedStart.replaceFirst(UNORDERED_LIST_PREFIX_REGEX, "")
                ORDERED_LIST_PREFIX_REGEX.containsMatchIn(trimmedStart) ->
                    trimmedStart.replaceFirst(ORDERED_LIST_PREFIX_REGEX, "")
                else -> text
            }
        }

        text = text
            .replace(BOLD_ASTERISK_REGEX, "$1")
            .replace(BOLD_UNDERSCORE_REGEX, "$1")
            .replace(STRIKETHROUGH_REGEX, "$1")
            .replace(INLINE_CODE_REGEX, " $1 ")
            .replace(ITALIC_ASTERISK_REGEX, "$1")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()

        return text
    }

    fun extractSpeakableSegments(markdown: String): List<String> {
        val chunker = IncrementalTtsChunker()
        val first = chunker.append(markdown)
        val tail = chunker.finish()
        return first + tail
    }

    internal fun isStandaloneImageLine(trimmedLine: String): Boolean =
        STANDALONE_IMAGE_REGEX.matches(trimmedLine)

    internal fun isDividerLine(trimmedLine: String): Boolean =
        DIVIDER_REGEX.matches(trimmedLine)

    internal fun isTableLine(trimmedLine: String): Boolean =
        trimmedLine.startsWith("|") && trimmedLine.endsWith("|") && trimmedLine.length > 1

    internal fun hasSpeakableContent(text: String): Boolean =
        text.any { it.isLetterOrDigit() }
}

/**
 * Stateful incremental chunker over growing assistant Markdown text.
 *
 * Emits a shorter first chunk (15..60 chars) so playback starts quickly, then batches
 * subsequent sentences (35..140 chars) to reduce request count and avoid rate limits.
 */
class IncrementalTtsChunker {
    private var lastMarkdown = ""
    private var lastRawLength = 0
    private var processedIndex = 0
    private var atLineStart = true
    private var inCodeFence = false
    private var inTable = false
    private val pending = StringBuilder()
    private var emittedCount = 0
    private var finished = false

    fun append(fullMarkdownText: String): List<String> {
        if (finished) return emptyList()
        val mapped = TtsTextSanitizer.mapDisplayContent(fullMarkdownText)
        if (mapped.length < lastRawLength) {
            // Text shrank unexpectedly; avoid corrupting offsets.
            return emptyList()
        }
        lastMarkdown = fullMarkdownText
        lastRawLength = mapped.length

        val out = mutableListOf<String>()
        while (true) {
            val nlIdx = mapped.indexOf('\n', processedIndex)
            if (nlIdx < 0) break
            val line = mapped.substring(processedIndex, nlIdx)
            processedIndex = nlIdx + 1
            consumeLine(line, isFullLine = atLineStart, out = out)
            atLineStart = true
        }

        // Speculatively consume completed sentences on the trailing incomplete line for lower TTFA.
        if (!inCodeFence && !inTable && processedIndex < mapped.length) {
            val trailing = mapped.substring(processedIndex)
            if (!shouldWaitForNewline(trailing, atLineStart)) {
                val safeCut = findSafeSentenceCut(trailing, atLineStart)
                if (safeCut > 0) {
                    val slice = trailing.substring(0, safeCut)
                    processedIndex += safeCut
                    consumeLine(slice, isFullLine = atLineStart, out = out, ensurePause = false)
                    atLineStart = false
                }
            }
        }

        drainReadyChunks(out)
        return out
    }

    fun finish(fullMarkdownText: String? = null): List<String> {
        if (finished) return emptyList()
        val out = mutableListOf<String>()
        val targetText = fullMarkdownText ?: lastMarkdown
        if (fullMarkdownText != null) {
            out += append(fullMarkdownText)
        }
        val mapped = TtsTextSanitizer.mapDisplayContent(targetText)
        if (processedIndex < mapped.length) {
            val remaining = mapped.substring(processedIndex)
            processedIndex = mapped.length
            consumeLine(remaining, isFullLine = atLineStart, out = out)
        }
        finished = true
        drainAllRemaining(out)
        return out
    }

    private fun consumeLine(
        rawSegment: String,
        isFullLine: Boolean,
        out: MutableList<String>,
        ensurePause: Boolean = true,
    ) {
        val trimmed = rawSegment.trim()
        if (isFullLine && trimmed.startsWith("```")) {
            inTable = false
            if (!inCodeFence) {
                flushPendingIfAny(out)
                inCodeFence = true
            } else {
                inCodeFence = false
            }
            return
        }
        if (inCodeFence) return

        if (isFullLine && TtsTextSanitizer.isTableLine(trimmed)) {
            if (!inTable) {
                flushPendingIfAny(out)
                inTable = true
            }
            return
        }
        if (inTable) {
            inTable = false
        }

        if (isFullLine && (trimmed.isEmpty() || TtsTextSanitizer.isDividerLine(trimmed) || TtsTextSanitizer.isStandaloneImageLine(trimmed))) {
            if (trimmed.isEmpty()) {
                appendBoundaryPause()
                if (pending.length >= PARAGRAPH_FLUSH_MIN_CHARS) {
                    flushPendingIfAny(out)
                }
            }
            return
        }

        if (isFullLine && isNewBlockStart(trimmed) && pending.length >= PARAGRAPH_FLUSH_MIN_CHARS) {
            flushPendingIfAny(out)
        }

        val cleaned = TtsTextSanitizer.sanitizeInline(rawSegment, stripBlockPrefix = isFullLine)
        if (cleaned.isEmpty()) return

        if (pending.isNotEmpty()) {
            val lastChar = pending.last()
            if (!lastChar.isWhitespace() && lastChar !in SENTENCE_END_CHARS && lastChar !in CLAUSE_BREAK_CHARS) {
                pending.append(' ')
            }
        }
        pending.append(cleaned)
        if (ensurePause && cleaned.last() !in SENTENCE_END_CHARS && cleaned.last() !in CLAUSE_BREAK_CHARS) {
            pending.append('。')
        }
    }

    private fun appendBoundaryPause() {
        if (pending.isNotEmpty() && pending.last() !in SENTENCE_END_CHARS) {
            pending.append('。')
        }
    }

    private fun flushPendingIfAny(out: MutableList<String>) {
        drainAllRemaining(out)
    }

    private fun drainReadyChunks(out: MutableList<String>) {
        while (pending.isNotEmpty()) {
            val isFirst = emittedCount == 0
            val minSentenceLen = if (isFirst) FIRST_MIN_SENTENCE_CHARS else NEXT_MIN_SENTENCE_CHARS
            val minClauseLen = if (isFirst) FIRST_MIN_CLAUSE_CHARS else NEXT_MIN_CLAUSE_CHARS
            val hardMaxLen = if (isFirst) FIRST_HARD_MAX_CHARS else NEXT_HARD_MAX_CHARS

            val cutIndex = findChunkSplitIndex(
                text = pending,
                minSentenceLen = minSentenceLen,
                minClauseLen = minClauseLen,
                hardMaxLen = hardMaxLen,
            )
            if (cutIndex <= 0) break
            emitChunk(cutIndex, out)
        }
    }

    private fun drainAllRemaining(out: MutableList<String>) {
        while (pending.isNotEmpty()) {
            if (pending.length <= NEXT_HARD_MAX_CHARS) {
                emitChunk(pending.length, out)
                break
            }
            val cut = findChunkSplitIndex(
                text = pending,
                minSentenceLen = NEXT_MIN_SENTENCE_CHARS,
                minClauseLen = NEXT_MIN_CLAUSE_CHARS,
                hardMaxLen = NEXT_HARD_MAX_CHARS,
            ).takeIf { it > 0 } ?: NEXT_HARD_MAX_CHARS.coerceAtMost(pending.length)
            emitChunk(cut, out)
        }
    }

    private fun emitChunk(endExclusive: Int, out: MutableList<String>) {
        val rawChunk = pending.substring(0, endExclusive).trim()
        pending.delete(0, endExclusive)
        while (pending.isNotEmpty() && pending[0].isWhitespace()) {
            pending.deleteCharAt(0)
        }
        if (TtsTextSanitizer.hasSpeakableContent(rawChunk)) {
            out += rawChunk
            emittedCount++
        }
    }

    private fun isNewBlockStart(trimmed: String): Boolean =
        trimmed.startsWith("#") ||
            trimmed.startsWith(">") ||
            trimmed.startsWith("- ") ||
            trimmed.startsWith("* ") ||
            ORDERED_PREFIX_CAPTURE.containsMatchIn(trimmed)

    private fun shouldWaitForNewline(trailing: String, isLineStart: Boolean): Boolean {
        val trimmedStart = trailing.trimStart()
        if (trimmedStart.isEmpty()) return true
        if (isLineStart) {
            if (trimmedStart.startsWith("`") || trimmedStart.startsWith("|") || trimmedStart.startsWith("!")) {
                return true
            }
            if (trimmedStart.length <= 3 && trimmedStart.all { it == '-' || it == '*' || it == '_' }) {
                return true
            }
            if (trimmedStart.all { it.isDigit() || it == '.' }) {
                return true
            }
        }
        return false
    }

    private fun findSafeSentenceCut(trailing: String, isLineStart: Boolean): Int {
        // Do not cut across an unclosed Markdown link, image, control tag, or trailing URL.
        val lastOpenBracket = trailing.lastIndexOf('[')
        val lastCloseBracket = trailing.lastIndexOf(']')
        val lastOpenTag = trailing.lastIndexOf("<|")
        val lastCloseTag = trailing.lastIndexOf("|>")
        val httpIdx = trailing.indexOf("http://")
        val httpsIdx = trailing.indexOf("https://")
        val urlStart = listOf(httpIdx, httpsIdx).filter { it >= 0 }.minOrNull()

        var limit = trailing.length
        if (lastOpenBracket > lastCloseBracket) {
            limit = minOf(limit, lastOpenBracket)
        }
        if (lastOpenTag > lastCloseTag) {
            limit = minOf(limit, lastOpenTag)
        }
        if (urlStart != null && trailing.indexOf(' ', urlStart) < 0) {
            limit = minOf(limit, urlStart)
        }
        if (limit <= 0) return -1

        var lastCut = -1
        val listPrefixEnd = if (isLineStart) {
            ORDERED_PREFIX_CAPTURE.find(trailing.trimStart())?.let { match ->
                trailing.indexOf(match.value) + match.value.length
            } ?: -1
        } else {
            -1
        }

        for (i in 0 until limit) {
            val ch = trailing[i]
            if (ch in STRONG_CHINESE_END_CHARS || ch == '!' || ch == '?') {
                lastCut = i + 1
            } else if (ch == '.' && i + 1 < limit && trailing[i + 1].isWhitespace()) {
                if (i + 1 > listPrefixEnd) {
                    val prev = trailing.getOrNull(i - 1)
                    val nextAfterSpace = trailing.getOrNull(i + 2)
                    val looksLikeNumbered = prev?.isDigit() == true && nextAfterSpace?.isDigit() == true
                    if (!looksLikeNumbered) {
                        lastCut = i + 1
                    }
                }
            }
        }
        return lastCut
    }

    private fun findChunkSplitIndex(
        text: CharSequence,
        minSentenceLen: Int,
        minClauseLen: Int,
        hardMaxLen: Int,
    ): Int {
        val len = text.length
        val searchLimit = minOf(len, hardMaxLen)

        var lastSentenceCut = -1
        var lastClauseCut = -1
        var lastSpaceCut = -1

        for (i in 0 until searchLimit) {
            val ch = text[i]
            val pos = i + 1
            if (ch in SENTENCE_END_CHARS && pos >= minSentenceLen) {
                lastSentenceCut = pos
            } else if (ch == '.' && i + 1 < len && text[i + 1].isWhitespace() && pos >= minSentenceLen) {
                val prev = if (i > 0) text[i - 1] else null
                if (prev == null || !prev.isDigit()) {
                    lastSentenceCut = pos
                }
            } else if (ch in CLAUSE_BREAK_CHARS && pos >= minClauseLen) {
                lastClauseCut = pos
            } else if (ch.isWhitespace() && pos >= minClauseLen) {
                lastSpaceCut = pos
            }
        }

        if (lastSentenceCut > 0) return lastSentenceCut
        if (lastClauseCut > 0) return lastClauseCut
        if (len >= hardMaxLen) {
            if (lastSpaceCut > 0) return lastSpaceCut
            return hardMaxLen
        }
        return -1
    }

    companion object {
        private const val FIRST_MIN_SENTENCE_CHARS = 12
        private const val FIRST_MIN_CLAUSE_CHARS = 15
        private const val FIRST_HARD_MAX_CHARS = 50

        private const val NEXT_MIN_SENTENCE_CHARS = 20
        private const val NEXT_MIN_CLAUSE_CHARS = 55
        private const val NEXT_HARD_MAX_CHARS = 90

        private const val PARAGRAPH_FLUSH_MIN_CHARS = 10

        private val STRONG_CHINESE_END_CHARS = charArrayOf('。', '！', '？')
        private val SENTENCE_END_CHARS = charArrayOf('。', '！', '？', '!', '?', '\n')
        private val CLAUSE_BREAK_CHARS = charArrayOf('，', ',', '；', ';')
        private val ORDERED_PREFIX_CAPTURE = Regex("^\\d+\\.\\s+")
    }
}
