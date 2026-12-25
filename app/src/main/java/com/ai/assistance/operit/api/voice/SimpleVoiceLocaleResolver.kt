package com.ai.assistance.operit.api.voice

import android.speech.tts.TextToSpeech
import java.util.Locale

internal sealed interface VoiceLocaleResolution {
    data class Matched(val locale: Locale) : VoiceLocaleResolution
    data object EngineDisconnected : VoiceLocaleResolution
    data object Unsupported : VoiceLocaleResolution
}

/**
 * 基于当前 TTS 引擎返回的语音与语言快照解析目标 Locale。
 *
 * 为什么必须显式返回 EngineDisconnected：
 * 系统 TTS 引擎覆盖安装或进程被杀后，Android TextToSpeech 的 Binder 连接失效，
 * voices 与 availableLanguages 会同时返回 null（logcat 输出 not bound to TTS engine）。
 * 若不区分断连态，直接进入 isLanguageAvailable 会返回 -1 并被误报为“系统TTS语言不支持”。
 */
internal fun resolveBestLocaleFromSnapshot(
    requestedTag: String,
    voiceLocales: Collection<Locale>?,
    availableLocales: Collection<Locale>?,
    isLanguageAvailable: (Locale) -> Int
): VoiceLocaleResolution {
    if (voiceLocales == null && availableLocales == null) {
        return VoiceLocaleResolution.EngineDisconnected
    }

    val normalizedTag = requestedTag.trim().replace('_', '-')
    if (normalizedTag.isBlank()) {
        return VoiceLocaleResolution.Matched(Locale.getDefault())
    }

    val requestedLocale = Locale.forLanguageTag(normalizedTag)
    val collectedLocales = linkedSetOf<Locale>()
    voiceLocales?.forEach { collectedLocales.add(it) }
    availableLocales?.forEach { collectedLocales.add(it) }

    collectedLocales.firstOrNull {
        it.toLanguageTag().equals(normalizedTag, ignoreCase = true)
    }?.let {
        return VoiceLocaleResolution.Matched(it)
    }

    val requestedLanguage = requestedLocale.language
    if (requestedLanguage.isNotBlank()) {
        collectedLocales.firstOrNull {
            it.language.equals(requestedLanguage, ignoreCase = true)
        }?.let {
            return VoiceLocaleResolution.Matched(it)
        }
    }

    return if (isLanguageAvailable(requestedLocale) >= TextToSpeech.LANG_AVAILABLE) {
        VoiceLocaleResolution.Matched(requestedLocale)
    } else {
        VoiceLocaleResolution.Unsupported
    }
}
