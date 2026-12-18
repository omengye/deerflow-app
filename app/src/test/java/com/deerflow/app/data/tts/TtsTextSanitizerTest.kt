package com.deerflow.app.data.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsTextSanitizerTest {
    @Test
    fun `strips code blocks tables images dividers urls and control tokens`() {
        val markdown = """
            # 总结报告

            第一段包含 **加粗文字**、*斜体*、`inlineCode` 和 [文档链接](https://example.com/doc) 以及裸链接 https://example.com/raw 。

            ![图片说明](waku-blob:img-1)

            ```kotlin
            fun secretCode() = println("do not read aloud")
            ```

            | 列1 | 列2 |
            | --- | --- |
            | A | B |

            ---

            - 列表项 <|phoneme_start|>R EH1 D<|phoneme_end|> 完成
        """.trimIndent()

        val segments = TtsTextSanitizer.extractSpeakableSegments(markdown)
        val joined = segments.joinToString(" ")

        assertTrue(joined.contains("总结报告"))
        assertTrue(joined.contains("加粗文字"))
        assertTrue(joined.contains("文档链接"))
        assertTrue(joined.contains("列表项"))
        assertFalse(joined.contains("secretCode"))
        assertFalse(joined.contains("do not read aloud"))
        assertFalse(joined.contains("waku-blob"))
        assertFalse(joined.contains("https://"))
        assertFalse(joined.contains("列1"))
        assertFalse(joined.contains("phoneme_start"))
        assertFalse(joined.contains("**"))
        assertFalse(joined.contains("---"))
    }

    @Test
    fun `incremental chunker emits short first chunk early and holds unclosed code fences`() {
        val chunker = IncrementalTtsChunker()

        // Short prefix without sentence end should buffer
        assertEquals(emptyList<String>(), chunker.append("你好"))

        // First sentence >= 15 chars with boundary emits immediately for fast TTFA
        val firstBatch = chunker.append("你好，这是一句用于快速开始朗读的测试文本。")
        assertEquals(1, firstBatch.size)
        assertTrue(firstBatch[0].startsWith("你好"))

        // Unclosed code fence must not emit code lines while streaming
        val streamWithOpenCode = "你好，这是一句用于快速开始朗读的测试文本。\n```python\nprint('hello world')\n"
        assertEquals(emptyList<String>(), chunker.append(streamWithOpenCode))

        // Once code fence closes and trailing text arrives, finish flushes only trailing prose
        val afterClose = streamWithOpenCode + "```\n结论已经整理完成。"
        val finalBatch = chunker.append(afterClose) + chunker.finish(afterClose)
        val joinedFinal = finalBatch.joinToString(" ")
        assertTrue(joinedFinal.contains("结论已经整理完成"))
        assertFalse(joinedFinal.contains("print"))
    }

    @Test
    fun `flushes completed paragraphs early during streaming and caps subsequent chunk length`() {
        val chunker = IncrementalTtsChunker()

        // First short paragraph followed by a blank line should flush immediately without finish()
        val firstStream = "第一段很短但是已经结束。\n\n"
        val flushedFirst = chunker.append(firstStream)
        assertEquals(1, flushedFirst.size)
        assertTrue(flushedFirst[0].contains("第一段很短但是已经结束"))

        // Second short paragraph followed by a blank line also flushes eagerly for prefetching
        val secondStream = firstStream + "第二段只有十几个字。\n\n"
        val flushedSecond = chunker.append(secondStream)
        assertEquals(1, flushedSecond.size)
        assertTrue(flushedSecond[0].contains("第二段只有十几个字"))

        // Long text (> 90 chars) should be split into multiple chunks <= 90 chars
        val longBody = "这是一段比较长的说明文字，用来验证后续分段不会累积到太大，从而确保后台合成速度始终快于上一段的播放时长。这是第二部分内容，继续补充一些细节描述。最后加上第三句话，确保总字数明显超过九十字上限。"
        val segments = chunker.append(secondStream + longBody) + chunker.finish(secondStream + longBody)
        assertTrue(segments.size >= 2)
        assertTrue(segments.all { it.length <= 90 })
    }

    @Test
    fun `maps fallback status messages`() {
        assertEquals(
            listOf("本轮处理已完成（无额外文字回复）。"),
            TtsTextSanitizer.extractSpeakableSegments("The turn completed without a text response."),
        )
    }
}
