package com.ai.assistance.operit.util

object TtsSegmenter {
    const val MAX_SEGMENT_LENGTH = 50
    // 英文冒号 ':' 与句点 '.' 依赖后文上下文（如时间 16:18、小数 12.25、URL https://、作用域 ::），
    // 不能放进无条件断句集合，否则流式逐字追加会把 "16:" / "12." / "https:" 切成碎片轰炸 TTS 引擎。
    const val END_CHARS = "!?;。！？；：\n"

    fun findFirstEndCharIndex(text: CharSequence): Int {
        for (index in 0 until text.length) {
            if (isSegmentEndingChar(text, index)) return index
        }
        return -1
    }

    fun nextSegmentEnd(buffer: CharSequence): Int {
        val endIndex = findFirstEndCharIndex(buffer)
        if (endIndex >= 0) {
            var boundary = endIndex + 1
            while (boundary < buffer.length && isTrailingEndingChar(buffer, boundary)) {
                boundary++
            }
            return boundary
        }
        if (buffer.length >= MAX_SEGMENT_LENGTH) return buffer.length
        return -1
    }

    fun split(text: String): List<String> {
        val buffer = StringBuilder(text)
        val segments = mutableListOf<String>()

        while (buffer.isNotEmpty()) {
            val endIndex = nextSegmentEnd(buffer)
            if (endIndex < 0) break

            val segment = buffer.substring(0, endIndex).trim()
            if (segment.isNotEmpty()) segments += segment
            buffer.delete(0, endIndex)
        }

        val remaining = buffer.toString().trim()
        if (remaining.isNotEmpty()) segments += remaining
        return segments
    }

    private fun isSegmentEndingChar(text: CharSequence, index: Int): Boolean {
        val current = text[index]
        if (END_CHARS.indexOf(current) >= 0) {
            return true
        }

        if (current == '.') {
            // 流式缓冲末尾（next == null）尚无法判断下一字符是否为数字、省略号或域名/文件名后缀，
            // 必须等待下一字符到达再判定；文本/流结束时由调用方尾部冲刷输出。
            val next = text.getOrNull(index + 1) ?: return false
            if (next.isDigit() || next == '.') {
                return false
            }
            val previous = text.getOrNull(index - 1)
            if (previous != null && previous.isAsciiIdentifierPart() && next.isAsciiIdentifierPart()) {
                return false
            }
            return true
        }

        if (current == ':') {
            // 流式缓冲末尾同样等待下一字符，防止把 "16:18"、"127.0.0.1:7890"、"https://"、"::" 提前切碎。
            val next = text.getOrNull(index + 1) ?: return false
            val previous = text.getOrNull(index - 1)
            return !next.isDigit() && next != '/' && next != ':' && previous != ':'
        }

        return false
    }

    private fun Char.isAsciiIdentifierPart(): Boolean {
        return this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_'
    }

    private fun isTrailingEndingChar(text: CharSequence, index: Int): Boolean {
        val current = text[index]
        if (END_CHARS.indexOf(current) >= 0) {
            return true
        }

        if (current != '.') {
            return false
        }

        val previous = text.getOrNull(index - 1)
        return previous == '.'
    }

    private fun CharSequence.getOrNull(index: Int): Char? {
        if (index < 0 || index >= length) {
            return null
        }
        return this[index]
    }
}
