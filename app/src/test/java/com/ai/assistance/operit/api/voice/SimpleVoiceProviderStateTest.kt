package com.ai.assistance.operit.api.voice

import android.speech.tts.TextToSpeech
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SimpleVoiceProviderStateTest {
    @Test
    fun nullVoicesAndNullAvailableLanguages_reportsEngineDisconnectedInsteadOfUnsupported() {
        var isLanguageAvailableCalled = false
        val resolution =
            resolveBestLocaleFromSnapshot(
                requestedTag = "zh",
                voiceLocales = null,
                availableLocales = null,
                isLanguageAvailable = {
                    isLanguageAvailableCalled = true
                    TextToSpeech.ERROR
                }
            )

        assertEquals(VoiceLocaleResolution.EngineDisconnected, resolution)
        assertFalse(isLanguageAvailableCalled)
    }

    @Test
    fun multiTtsShortLanguageTags_matchRequestedTagExactly() {
        val resolution =
            resolveBestLocaleFromSnapshot(
                requestedTag = "zh",
                voiceLocales = listOf(Locale.CHINESE, Locale.ENGLISH),
                availableLocales = emptySet(),
                isLanguageAvailable = { TextToSpeech.LANG_NOT_SUPPORTED }
            )

        assertEquals(VoiceLocaleResolution.Matched(Locale.CHINESE), resolution)
    }

    @Test
    fun boundEngineWithUnsupportedLocale_reportsUnsupported() {
        val resolution =
            resolveBestLocaleFromSnapshot(
                requestedTag = "fr-FR",
                voiceLocales = listOf(Locale.CHINESE, Locale.ENGLISH),
                availableLocales = setOf(Locale.CHINA, Locale.US),
                isLanguageAvailable = { TextToSpeech.LANG_NOT_SUPPORTED }
            )

        assertEquals(VoiceLocaleResolution.Unsupported, resolution)
    }

    @Test
    fun boundEngineMatchesLocaleViaIsLanguageAvailable() {
        val resolution =
            resolveBestLocaleFromSnapshot(
                requestedTag = "ja-JP",
                voiceLocales = emptyList(),
                availableLocales = emptySet(),
                isLanguageAvailable = { locale ->
                    if (locale.language == "ja") TextToSpeech.LANG_AVAILABLE else TextToSpeech.LANG_NOT_SUPPORTED
                }
            )

        assertEquals(VoiceLocaleResolution.Matched(Locale.forLanguageTag("ja-JP")), resolution)
    }
}
