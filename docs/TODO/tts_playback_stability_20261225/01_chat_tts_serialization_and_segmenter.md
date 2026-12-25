---
title: 聊天朗读串行队列与分句器边界修复
status: done
step: 1
---

# 聊天朗读串行队列与分句器边界修复

[返回计划首页](./index.md)

## 旧实现情况

- `ChatViewModel.speakMessage` 在 `interrupt = false` 时直接并发 `viewModelScope.launch`，既不等待前序任务完成，也丢失了前序 `Job` 引用，使 `stopSpeaking`、`pauseSpeaking` 和新的 `interrupt = true` 无法取消已在途的旧协程。
- `TtsSegmenter.END_CHARS` 包含英文冒号 `:`，且 `isSegmentEndingChar` 在 `next == null` 时将 `.` 直接判定为断句点；流式逐字追加场景中遇到 `16:`、`12.`、`https://example.com` 或 `TTSService.java` 时会提前误切。

## 修正意图与新实现

- 为 `ChatViewModel` 引入同步保护的 `SpeechPlaybackQueue`，非中断请求严格先 `join` 前一个排队任务，中断、停止、暂停与档案重建统一取消队列中全部未完成任务并等待退出后再提交新语音。
- 从 `TtsSegmenter.END_CHARS` 移除英文冒号 `:`，在 `isSegmentEndingChar` 中对 `.` 和 `:` 统一要求存在后续字符再判定边界，排除数字间 `:`、`://`、`::` 以及域名和文件名中的 ASCII 标识句点；文本或流结束由调用方既有尾部冲刷路径输出。

## 细化作用域

- `app/src/main/java/com/ai/assistance/operit/ui/features/chat/viewmodel/ChatViewModel.kt`
- `app/src/main/java/com/ai/assistance/operit/ui/features/chat/viewmodel/SpeechPlaybackQueue.kt`
- `app/src/main/java/com/ai/assistance/operit/util/TtsSegmenter.kt`
- `app/src/test/java/com/ai/assistance/operit/util/TtsSegmenterTest.kt`
- `app/src/test/java/com/ai/assistance/operit/ui/features/chat/viewmodel/SpeechPlaybackQueueTest.kt`

[DONE]
