package com.phoneuse.i18n

import android.content.Context
import android.os.LocaleList
import com.phoneuse.app.AppLanguage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * The app's language: follows the user's explicit in-app language override when set (Arabic, English, Korean),
 * otherwise follows Android's device/per-app locale (English by default, Korean when Korean, Arabic when Arabic).
 *
 * User-facing text is written in place as [tr]("English", "한국어"), so both languages stay next to each other
 * and plain JVM code (routines, nudges, cards) can be localized without a Context. Arabic is looked up by the
 * English text in [ArabicStrings]; a string with no Arabic entry stays English. Unit tests run in Korean
 * (`user.language=ko` in app/build.gradle.kts) with override = SYSTEM, so existing assertions keep their Korean text.
 */
object Lang {
    private const val PREFS = "nayef_ui_prefs"
    private const val KEY_APP_LANG = "app_language"

    @Volatile
    var korean: Boolean = isKorean(Locale.getDefault())

    @Volatile
    var arabic: Boolean = isArabic(Locale.getDefault())

    @Volatile
    private var lastSystemLocale: Locale = Locale.getDefault()

    private val _override = MutableStateFlow(AppLanguage.SYSTEM)
    val override: StateFlow<AppLanguage> = _override.asStateFlow()

    /** Incremented whenever the active language changes so Compose recomposes immediately with RTL/LTR updated. */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    /** Loads the persisted in-app language override synchronously at startup (before first frame). */
    fun loadOverride(context: Context) {
        val saved = runCatching {
            val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_APP_LANG, null)
            AppLanguage.entries.firstOrNull { it.name == raw } ?: AppLanguage.SYSTEM
        }.getOrDefault(AppLanguage.SYSTEM)
        _override.value = saved
        applyFlags()
    }

    /** Persists a new in-app language choice and triggers immediate UI recomposition. */
    fun setOverride(context: Context, language: AppLanguage) {
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_APP_LANG, language.name)
                .apply()
        }
        _override.value = language
        applyFlags()
        _version.value = _version.value + 1
    }

    /** Follows [locales]' first language when override is SYSTEM; called at startup and on configuration changes. */
    fun update(locales: LocaleList) {
        lastSystemLocale = locales.takeIf { !it.isEmpty }?.get(0) ?: Locale.getDefault()
        applyFlags()
        _version.value = _version.value + 1
    }

    private fun applyFlags() {
        when (_override.value) {
            AppLanguage.ARABIC -> {
                arabic = true
                korean = false
            }
            AppLanguage.ENGLISH -> {
                arabic = false
                korean = false
            }
            AppLanguage.KOREAN -> {
                arabic = false
                korean = true
            }
            AppLanguage.SYSTEM -> {
                korean = isKorean(lastSystemLocale)
                arabic = isArabic(lastSystemLocale)
            }
        }
    }

    fun isKorean(locale: Locale): Boolean = locale.language == "ko"

    fun isArabic(locale: Locale): Boolean = locale.language == "ar"

    /** The language's English name, for instructions to the model. */
    val name: String get() = if (korean) "Korean" else if (arabic) "Arabic" else "English"

    /** The language tag the model is told to answer in when the user's own words do not settle it. */
    val tag: String get() = if (korean) "ko" else if (arabic) "ar" else "en"
}

/** [en], or [ko] when the app runs in Korean, or its Arabic text when it runs in Arabic (English if it has none). */
fun tr(en: String, ko: String): String = when {
    Lang.korean -> ko
    Lang.arabic -> ArabicStrings.translate(en)
    else -> en
}
