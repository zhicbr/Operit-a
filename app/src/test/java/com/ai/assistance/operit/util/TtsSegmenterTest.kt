package com.ai.assistance.operit.util

import org.junit.Assert.assertEquals
import org.junit.Test

class TtsSegmenterTest {
    private fun simulateStreamingSegments(text: String): List<String> {
        val buffer = StringBuilder()
        val segments = mutableListOf<String>()
        for (ch in text) {
            buffer.append(ch)
            while (true) {
                val cutIdx = TtsSegmenter.nextSegmentEnd(buffer)
                if (cutIdx < 0) break
                val segment = buffer.substring(0, cutIdx).trim()
                buffer.delete(0, cutIdx)
                if (segment.isNotEmpty()) segments += segment
            }
        }
        val remaining = buffer.toString().trim()
        if (remaining.isNotEmpty()) segments += remaining
        return segments
    }

    @Test
    fun decimalNumber_isNotSplitByDot() {
        assertEquals(listOf("价格是 12.25 元。"), TtsSegmenter.split("价格是 12.25 元。"))
        assertEquals(listOf("价格是 12.25 元。"), simulateStreamingSegments("价格是 12.25 元。"))
    }

    @Test
    fun versionNumber_isNotSplitByDot() {
        assertEquals(listOf("当前版本 v1.2 已发布。"), TtsSegmenter.split("当前版本 v1.2 已发布。"))
        assertEquals(listOf("当前版本 v1.2 已发布。"), simulateStreamingSegments("当前版本 v1.2 已发布。"))
    }

    @Test
    fun sentenceEndingDot_stillSplitsNormally() {
        assertEquals(listOf("第一句.", "第二句"), TtsSegmenter.split("第一句.第二句"))
        assertEquals(listOf("第一句.", "第二句"), simulateStreamingSegments("第一句.第二句"))
    }

    @Test
    fun ellipsis_isNotFragmentedDuringStreaming() {
        assertEquals(listOf("请稍等...", "来了。"), TtsSegmenter.split("请稍等...来了。"))
        assertEquals(listOf("请稍等...", "来了。"), simulateStreamingSegments("请稍等...来了。"))
    }

    @Test
    fun timestampAndHostPort_areNotSplitByAsciiColon() {
        assertEquals(listOf("现在是 16:18。"), TtsSegmenter.split("现在是 16:18。"))
        assertEquals(listOf("现在是 16:18。"), simulateStreamingSegments("现在是 16:18。"))
        assertEquals(listOf("记录 16:18:05 代理 127.0.0.1:7890。"), simulateStreamingSegments("记录 16:18:05 代理 127.0.0.1:7890。"))
    }

    @Test
    fun urlAndDoubleColon_areNotSplitByAsciiColon() {
        assertEquals(listOf("打开 https://example.com 看看。"), TtsSegmenter.split("打开 https://example.com 看看。"))
        assertEquals(listOf("打开 https://example.com 看看。"), simulateStreamingSegments("打开 https://example.com 看看。"))
        assertEquals(listOf("检查 TTSService.java 文件。"), simulateStreamingSegments("检查 TTSService.java 文件。"))
        assertEquals(listOf("调用 ChatViewModel::speakMessage 完成。"), simulateStreamingSegments("调用 ChatViewModel::speakMessage 完成。"))
    }

    @Test
    fun englishSentenceDotBeforeSpace_stillSplitsNormally() {
        assertEquals(listOf("Hello.", "World."), TtsSegmenter.split("Hello. World."))
        assertEquals(listOf("Hello.", "World."), simulateStreamingSegments("Hello. World."))
    }

    @Test
    fun proseColon_stillSplitsWhenFollowedByTextOrSpace() {
        assertEquals(listOf("提示:", "请查收。"), TtsSegmenter.split("提示: 请查收。"))
        assertEquals(listOf("提示:", "请查收。"), simulateStreamingSegments("提示: 请查收。"))
        assertEquals(listOf("提示：", "请查收。"), simulateStreamingSegments("提示：请查收。"))
    }
}
