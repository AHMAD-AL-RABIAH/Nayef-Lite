package com.phoneuse.nayef.voice

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class NayefVoiceLang(val wire: String, val tag: String?) {
    Arabic("ar", "ar-JO"),
    English("en", "en-US"),
    Auto("auto", null),
    ;

    companion object {
        fun fromWire(v: String?): NayefVoiceLang = entries.firstOrNull { it.wire == v } ?: Arabic
    }
}

data class NayefWakeConfig(
    val enabled: Boolean = false,
    val phrasesText: String = DEFAULT_PHRASES_TEXT,
    val flexibleContext: Boolean = true,
    val showGeminiOverlay: Boolean = true,
    val spokenReply: Boolean = true,
    val language: NayefVoiceLang = NayefVoiceLang.Arabic,
) {
    val phrases: List<String>
        get() = NayefWakeMatcher.parsePhrases(phrasesText).ifEmpty { DEFAULT_PHRASES }

    val primaryName: String
        get() = phrases.firstOrNull() ?: "نايف"

    companion object {
        val DEFAULT_PHRASES = listOf(
            "يا نايف", "نايف", "ألو نايف", "اسمعني يا نايف", "ساعدني يا نايف", "هلا نايف",
            "Hey Nayef", "OK Nayef", "Nayef",
        )
        const val DEFAULT_PHRASES_TEXT = "يا نايف، نايف، ألو نايف، اسمعني يا نايف، ساعدني يا نايف، Hey Nayef، OK Nayef"
    }
}

sealed interface NayefWakeStatus {
    data object Stopped : NayefWakeStatus
    data object Listening : NayefWakeStatus
    data object AwaitingCommand : NayefWakeStatus
    data object Paused : NayefWakeStatus
    data class Error(val detail: String) : NayefWakeStatus
}

class NayefWakeStore private constructor(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val _config = MutableStateFlow(read())
    val config: StateFlow<NayefWakeConfig> = _config.asStateFlow()

    private val _status = MutableStateFlow<NayefWakeStatus>(NayefWakeStatus.Stopped)
    val status: StateFlow<NayefWakeStatus> = _status.asStateFlow()

    private val _lastCommand = MutableStateFlow(prefs.getString(KEY_LAST, "").orEmpty())
    val lastCommand: StateFlow<String> = _lastCommand.asStateFlow()

    private fun read() = NayefWakeConfig(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        phrasesText = prefs.getString(KEY_PHRASES, NayefWakeConfig.DEFAULT_PHRASES_TEXT)
            ?.takeIf { it.isNotBlank() } ?: NayefWakeConfig.DEFAULT_PHRASES_TEXT,
        flexibleContext = prefs.getBoolean(KEY_FLEX, true),
        showGeminiOverlay = prefs.getBoolean(KEY_OVERLAY, true),
        spokenReply = prefs.getBoolean(KEY_TTS, true),
        language = NayefVoiceLang.fromWire(prefs.getString(KEY_LANG, NayefVoiceLang.Arabic.wire)),
    )

    @Synchronized
    fun update(transform: (NayefWakeConfig) -> NayefWakeConfig): NayefWakeConfig {
        val next = transform(_config.value)
        prefs.edit()
            .putBoolean(KEY_ENABLED, next.enabled)
            .putString(KEY_PHRASES, next.phrasesText)
            .putBoolean(KEY_FLEX, next.flexibleContext)
            .putBoolean(KEY_OVERLAY, next.showGeminiOverlay)
            .putBoolean(KEY_TTS, next.spokenReply)
            .putString(KEY_LANG, next.language.wire)
            .apply()
        _config.value = next
        return next
    }

    internal fun setStatus(s: NayefWakeStatus) {
        _status.value = s
    }

    internal fun recordCommand(cmd: String) {
        val clean = cmd.trim()
        if (clean.isEmpty()) return
        prefs.edit().putString(KEY_LAST, clean).apply()
        _lastCommand.value = clean
    }

    companion object {
        private const val PREFS = "nayef_lite_wake"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PHRASES = "phrases"
        private const val KEY_FLEX = "flex"
        private const val KEY_OVERLAY = "overlay"
        private const val KEY_TTS = "tts"
        private const val KEY_LANG = "lang"
        private const val KEY_LAST = "last_cmd"

        @Volatile
        private var instance: NayefWakeStore? = null

        fun get(context: Context): NayefWakeStore =
            instance ?: synchronized(this) {
                instance ?: NayefWakeStore(context).also { instance = it }
            }
    }
}
