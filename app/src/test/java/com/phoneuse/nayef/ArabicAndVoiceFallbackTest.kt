package com.phoneuse.nayef

import com.phoneuse.i18n.ArabicStrings
import com.phoneuse.ui.settings.SettingsIndex
import com.phoneuse.voice.VoiceEngine
import com.phoneuse.voice.fallbackLanguageTag
import com.phoneuse.voice.orderedVoiceEngines
import com.phoneuse.voice.speechErrorArabic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArabicAndVoiceFallbackTest {
    @Test
    fun orderedVoiceEnginesPrefersGoogleTtsAndClassicGoogleRecognitionService() {
        val own = "com.nayef.lite" to "com.phoneuse.assist.StubRecognitionService"
        val voiceIme = "com.google.android.googlequicksearchbox" to "com.google.android.apps.search.transcription.voiceime.VoiceImeRecognitionService"
        val gsa = "com.google.android.googlequicksearchbox" to "com.google.android.voicesearch.serviceapi.GoogleRecognitionService"
        val tts = "com.google.android.tts" to "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService"

        val chain = orderedVoiceEngines(
            services = listOf(own, voiceIme, gsa, tts),
            ownPackage = "com.nayef.lite",
            onDeviceAvailable = true,
            allowDefault = true,
        )
        assertEquals(VoiceEngine.Service(tts.first, tts.second), chain[0])
        assertEquals(VoiceEngine.Service(gsa.first, gsa.second), chain[1])
        assertEquals(VoiceEngine.Service(voiceIme.first, voiceIme.second), chain[2])
        assertEquals(VoiceEngine.OnDevice, chain[3])
        assertEquals(VoiceEngine.Default, chain[4])
        assertEquals(VoiceEngine.Dialog, chain[5])
    }

    @Test
    fun fallbackLanguageTagStepsDownRegionalArabicCleanly() {
        assertEquals("ar-SA", fallbackLanguageTag("ar-JO"))
        assertEquals("ar", fallbackLanguageTag("ar-SA"))
        assertNull(fallbackLanguageTag("ar"))
        assertEquals("en", fallbackLanguageTag("en-US"))
        assertNull(fallbackLanguageTag(""))
    }

    @Test
    fun speechErrorArabicReturnsClearDiagnosticMessage() {
        for (code in listOf(1, 2, 3, 5, 7, 8, 9, 11, 12, 13, 99)) {
            assertTrue(speechErrorArabic(code).isNotBlank())
        }
    }

    @Test
    fun arabicTranslationsCoverMajorUiSectionsAndTemplates() {
        val samples = listOf(
            "AI models",
            "Personalization",
            "Phone control",
            "Privacy and data",
            "Language",
            "Display",
            "Voice",
            "Listening…",
            "My routines",
            "Use memory",
            "Connectors",
            "Didn't catch that. Try again",
        )
        for (en in samples) {
            val ar = ArabicStrings.translate(en)
            assertNotEquals("Expected Arabic translation for $en", en, ar)
        }
        assertEquals("تم العثور على 3", ArabicStrings.translate("3 found"))
        assertEquals("حذف 5 محادثات؟", ArabicStrings.translate("Delete 5 chats?"))
        assertEquals("تم ربط Gemini", ArabicStrings.translate("Gemini connected"))
    }

    @Test
    fun settingsSearchSupportsArabicQueries() {
        assertTrue(SettingsIndex.search("اللغة").any { it.id == "display.language" })
        assertTrue(SettingsIndex.search("دليل").any { it.id == "nayef.guide" })
        assertTrue(SettingsIndex.search("المظهر").any { it.id == "display.theme" })
    }
}
