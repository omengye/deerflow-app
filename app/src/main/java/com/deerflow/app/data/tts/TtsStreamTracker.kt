package com.deerflow.app.data.tts

import com.deerflow.app.domain.BlockKind
import com.deerflow.app.domain.ConversationState
import com.deerflow.app.domain.DisplayBlock

internal class TtsSegment(val blockKey: String, val text: String)

/**
 * Consume cumulative snapshots, not deltas. A manual read ends at the selected message.
 * An automatic read can continue across tools, but only in the same native turn.
 */
internal class TtsStreamTracker(
    private val first: DisplayBlock,
    auto: Boolean,
) {
    private val turn = first.turnId.takeIf { auto && !it.isNullOrBlank() }
    private val completed = mutableSetOf<String>()
    private var current = first
    private var chunker = IncrementalTtsChunker()
    var open = true
        private set

    fun start(follow: Boolean): List<TtsSegment> {
        val segments = consume(first, final = !follow || first.streaming == false)
        open = follow && (turn != null || first.key !in completed)
        return segments
    }

    fun update(state: ConversationState): List<TtsSegment> {
        if (!open) return emptyList()
        val end = !state.running || state.waitingForInput ||
            (turn != null && state.activeTurnId != null && state.activeTurnId != turn)
        val index = state.blocks.indexOfFirst { it.key == first.key }
        // A reconnect can temporarily publish an incomplete snapshot. Never jump to another message.
        if (index < 0) return if (end && state.blocks.isNotEmpty()) finish() else emptyList()
        val targets = if (turn == null) listOf(state.blocks[index]) else state.blocks.drop(index)
            .takeWhile { it.kind != BlockKind.USER }
            .filter { it.kind == BlockKind.ASSISTANT && it.turnId == turn }
        val segments = mutableListOf<TtsSegment>()
        for ((i, block) in targets.withIndex()) {
            if (block.key in completed || block.kind != BlockKind.ASSISTANT) continue
            if (block.key != current.key) {
                if (current.key !in completed) segments += consume(current, final = true)
                current = block
                chunker = IncrementalTtsChunker()
            }
            val final = end || i < targets.lastIndex || block.streaming == false ||
                (block.streaming == null && state.blocks.lastOrNull()?.key != block.key)
            segments += consume(block, final)
        }
        if (end || (turn == null && first.key in completed)) segments += finish()
        return segments
    }

    /** Flush a trailing partial sentence once and let already queued audio drain. */
    fun finish(): List<TtsSegment> {
        if (!open) return emptyList()
        open = false
        return consume(current, final = true)
    }

    private fun consume(block: DisplayBlock, final: Boolean): List<TtsSegment> {
        if (block.key in completed) return emptyList()
        // Do not rewind the cursor on a shorter replay or re-read a rewritten prefix.
        if (block.content.startsWith(current.content)) current = block
        val chunks = if (final) {
            completed.add(block.key)
            chunker.finish(current.content)
        } else chunker.append(current.content)
        return chunks.map { TtsSegment(block.key, it) }
    }
}
