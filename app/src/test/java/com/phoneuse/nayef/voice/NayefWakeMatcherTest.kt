package com.phoneuse.nayef.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NayefWakeMatcherTest {
    private val defaultPhrases = NayefWakeConfig.DEFAULT_PHRASES

    @Test
    fun matchesArabicWakeAndCommand() {
        val result = NayefWakeMatcher.match("يا نايف افتح واتساب وارسل رسالة", defaultPhrases)
        assertEquals(NayefWakeMatch.WithCommand("يا نايف", "افتح واتساب وارسل رسالة"), result)
    }

    @Test
    fun matchesFlexibleNaturalContext() {
        val result = NayefWakeMatcher.match("لو سمحت يا نايف شغل يوتيوب", defaultPhrases, flexibleContext = true)
        assertEquals(NayefWakeMatch.WithCommand("يا نايف", "شغل يوتيوب"), result)
    }

    @Test
    fun matchesWakeOnlyForGeminiOverlay() {
        val result = NayefWakeMatcher.match("ألو نايف", defaultPhrases, flexibleContext = true)
        assertTrue(result is NayefWakeMatch.WakeOnly)
    }

    @Test
    fun matchesCustomUserDefinedName() {
        val custom = NayefWakeMatcher.parsePhrases("يا صقر، صقر، اسمعني يا صقر")
        val result = NayefWakeMatcher.match("ممكن يا صقر تفتح الإعدادات", custom, flexibleContext = true)
        assertEquals(NayefWakeMatch.WithCommand("يا صقر", "تفتح الإعدادات"), result)
    }

    @Test
    fun ignoresUnrelatedSpeech() {
        val result = NayefWakeMatcher.match("السلام عليكم كيف حالك اليوم", defaultPhrases, flexibleContext = true)
        assertEquals(NayefWakeMatch.None, result)
    }
}
