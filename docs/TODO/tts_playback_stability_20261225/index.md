---
title: TTS 朗读排队、切句边界与系统引擎重绑修复
status: done
fork: https://github.com/zhicbr/Operit-a
branch: fix/tts-playback-stability
date: 2026-12-25
---

# TTS 朗读排队、切句边界与系统引擎重绑修复

[返回总计划](../README.md)

## 原本状况

在自动朗读流式输出与系统 TTS 引擎重装场景下，当前实现存在四类已定位缺陷。

- `ChatViewModel.speakMessage` 在 `interrupt = false` 时直接并发启动协程并覆盖 `speechPlaybackJob`，导致多个朗读段争抢 `TextToSpeech$Connection.runAction` 锁并乱序进入引擎，迟到的首句携带 `QUEUE_FLUSH` 还会打断抢先进入的第二句。
- `SimpleVoiceProvider.speak` 每次朗读都会重复执行 `ensureVoiceAndLocaleReady`，高频触发 `voices`、`availableLanguages` 和 `setLanguage` 的跨进程调用，放大锁竞争。
- 当系统 TTS 引擎覆盖安装或进程重建后，`SimpleVoiceProvider` 的 `_isInitialized` 仍保持 `true`，`not bound to TTS engine` 被误报为语言不支持。
- `TtsSegmenter` 将英文冒号 `:` 作为无条件断句符，且流式缓冲末尾对 `.` 和 `:` 未等待下一字符确认，导致 `16:18`、`12.25`、`https://example.com` 等被切出无语义碎片。

## 修改意图与预期结果

本次修改保持对外接口和配置格式不变，集中修复上述四个根因。

- 主聊天页朗读入口按严格 FIFO 串行调度，中断、停止、暂停与档案重建统一取消全部排队中的朗读任务。
- 系统 TTS 语音和语言校验仅在绑定建立或语音变更时执行一次，检测到 Binder 断连后直接重建 `TextToSpeech` 实例再重新绑定，不再把断连误报为语言不支持。
- 分句器在流式和整段模式下均基于上下文判断英文 `.` 与 `:`，避免时间戳、小数、版本号、文件名和 URL 被误切。

## 作用域

- `app/src/main/java/com/ai/assistance/operit/ui/features/chat/viewmodel/ChatViewModel.kt`
- `app/src/main/java/com/ai/assistance/operit/ui/features/chat/viewmodel/SpeechPlaybackQueue.kt`
- `app/src/main/java/com/ai/assistance/operit/util/TtsSegmenter.kt`
- `app/src/main/java/com/ai/assistance/operit/api/voice/AccessibilityVoiceProvider.kt`
- `app/src/main/java/com/ai/assistance/operit/api/voice/SimpleVoiceLocaleResolver.kt`
- `app/src/test/java/com/ai/assistance/operit/util/TtsSegmenterTest.kt`
- `app/src/test/java/com/ai/assistance/operit/ui/features/chat/viewmodel/SpeechPlaybackQueueTest.kt`
- `app/src/test/java/com/ai/assistance/operit/api/voice/SimpleVoiceProviderStateTest.kt`

## 验证边界

- `TtsSegmenterTest`、`SpeechPlaybackQueueTest` 和 `SimpleVoiceProviderStateTest` 共 15 个 JVM 单元测试已全部编译运行通过。
- `:app:compileDebugKotlin` 检查确认本次新增与修改的全部源文件零编译错误；基线提交 `2a190f3` 中既有的 `HtmlPdfWriter.kt:76` 未纳入本次改动范围，保持 PR 聚焦。

## 步骤

1. [聊天朗读串行队列与分句器边界修复 [DONE]](./01_chat_tts_serialization_and_segmenter.md)
2. [SimpleVoiceProvider 校验缓存、串行提交与断连重绑 [DONE]](./02_simple_voice_provider_cache_and_rebind.md)

[DONE]
