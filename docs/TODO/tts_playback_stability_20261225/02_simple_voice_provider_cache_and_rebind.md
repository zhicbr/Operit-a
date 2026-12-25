---
title: SimpleVoiceProvider 校验缓存、串行提交与断连重绑
status: done
step: 2
---

# SimpleVoiceProvider 校验缓存、串行提交与断连重绑

[返回计划首页](./index.md)

## 旧实现情况

- `SimpleVoiceProvider.speak` 和 `resume` 每次调用都执行 `ensureVoiceAndLocaleReady`，高频调用 `textToSpeech.voices`、`availableLanguages` 和 `setLanguage`，引发 `TextToSpeech$Connection.runAction` 严重锁竞争。
- `SimpleVoiceProvider.initialize` 缺乏并发互斥，并发调用会创建多个 `TextToSpeech` 实例；同时 `speak` 每次重新构造 `SpeechServicesPreferences`。
- 当系统 TTS 引擎覆盖安装或被系统终止导致 Binder 断开时，`_isInitialized` 仍为 `true`，`voices` 和 `availableLanguages` 返回 `null` 后被 `resolveBestLocale` 误报为语言不支持，也不会自动重新绑定。

## 修正意图与新实现

- 使用 `Mutex` 串行化 `initialize`、`speak`、`stop`、`pause`、`resume`、`getAvailableVoices` 和 `setVoice` 等引擎操作，复用单个 `SpeechServicesPreferences` 实例，并以 `CompletableDeferred` 消除初始化同步回调与协程取消竞态。
- 增加 `isVoiceAndLocaleConfigured` 状态，仅在初始化完成、重绑后或语音变更后执行一次语音与语言配置，消除每句重复 Binder 查询。
- 抽离纯函数 `resolveBestLocaleFromSnapshot` 明确区分引擎未绑定态与语言不支持：当 API 21 及以上 `voices == null && availableLanguages == null` 或提交返回 `TextToSpeech.ERROR` 且引擎断连时，销毁失效 `TextToSpeech` 实例并执行一次重新绑定；若重绑后仍无法绑定，按初始化失败抛错，不再误报语言不支持。

## 细化作用域

- `app/src/main/java/com/ai/assistance/operit/api/voice/AccessibilityVoiceProvider.kt`
- `app/src/main/java/com/ai/assistance/operit/api/voice/SimpleVoiceLocaleResolver.kt`
- `app/src/test/java/com/ai/assistance/operit/api/voice/SimpleVoiceProviderStateTest.kt`

[DONE]
