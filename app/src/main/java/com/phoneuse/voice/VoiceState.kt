package com.phoneuse.voice

import com.phoneuse.app.SettingsStore
import com.phoneuse.app.VoiceLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import com.phoneuse.i18n.tr
import java.util.Locale

/**
 * In-app speech input, the pure part: what the mic UI shows ([VoiceState]), how recognizer callbacks change it
 * ([reduce]), which recognizer to use ([pickVoiceEngine]) and in which language ([speechLanguageTag]).
 * [VoiceRecognizer] feeds Android's SpeechRecognizer callbacks through here; the UI only draws the state.
 */
enum class VoicePhase {
    IDLE,

    /** Asked the recognizer to start; the mic is not open yet. */
    STARTING,
    LISTENING,

    /** Speech ended (or the user tapped done); waiting for the final text. */
    PROCESSING,

    /** A short inline message ([VoiceState.error]); the UI clears it after a moment. */
    ERROR,
}

/** Why listening ended without text, grouped the way the inline message words it. */
enum class VoiceError {
    NO_MATCH, NETWORK, BUSY, PERMISSION, LANGUAGE, AUDIO, UNAVAILABLE;

    /** The one-line inline message. */
    val message: String
        get() = when (this) {
            NO_MATCH -> tr("Didn't catch that. Try again", "잘 못 들었어요. 다시 말해 주세요")
            NETWORK -> tr("No connection for voice input", "음성 인식에 연결할 수 없어요")
            BUSY -> tr("Voice input is busy. Try again in a moment", "음성 인식이 사용 중이에요. 잠시 후 다시 해 주세요")
            PERMISSION -> tr("Allow the microphone to talk to me", "말하려면 마이크 권한을 허용해 주세요")
            LANGUAGE -> tr("This language isn't available for voice input", "이 언어는 음성 인식을 쓸 수 없어요")
            AUDIO -> tr("Couldn't use the microphone", "마이크를 쓸 수 없어요")
            UNAVAILABLE -> tr("Voice input isn't available on this device", "이 기기에서 음성 입력을 쓸 수 없어요")
        }
}

data class VoiceState(
    val phase: VoicePhase = VoicePhase.IDLE,
    /** What has been heard so far (partial results), shown live. */
    val partial: String = "",
    /** Input loudness, 0..1, for the waveform. */
    val level: Float = 0f,
    val error: VoiceError? = null,
) {
    /** True while the mic UI replaces the normal input (listening, finishing, or showing an error). */
    val active: Boolean get() = phase != VoicePhase.IDLE
    val listening: Boolean get() = phase == VoicePhase.STARTING || phase == VoicePhase.LISTENING
}

sealed interface VoiceEvent {
    data object Start : VoiceEvent
    data object Ready : VoiceEvent
    data class Rms(val db: Float) : VoiceEvent
    data class Partial(val text: String) : VoiceEvent

    /** Silence after speech, or the user tapped done. */
    data object EndOfSpeech : VoiceEvent

    /** The recognizer's final candidates, best first. */
    data class Final(val results: List<String>) : VoiceEvent
    data class Failed(val error: VoiceError) : VoiceEvent

    /** The user cancelled, or the error message has been shown long enough. */
    data object Reset : VoiceEvent
}

fun VoiceState.reduce(event: VoiceEvent): VoiceState = when (event) {
    VoiceEvent.Start -> VoiceState(phase = VoicePhase.STARTING)
    VoiceEvent.Ready -> if (phase == VoicePhase.STARTING) copy(phase = VoicePhase.LISTENING) else this
    is VoiceEvent.Rms -> if (listening) copy(level = rmsLevel(event.db)) else this
    is VoiceEvent.Partial -> if (listening || phase == VoicePhase.PROCESSING) {
        // Some engines send an empty partial between words; keep what was shown.
        if (event.text.isBlank()) this else copy(partial = event.text.trim())
    } else {
        this
    }
    VoiceEvent.EndOfSpeech -> if (listening) copy(phase = VoicePhase.PROCESSING, level = 0f) else this
    is VoiceEvent.Final -> VoiceState()
    is VoiceEvent.Failed -> if (active) VoiceState(phase = VoicePhase.ERROR, error = event.error) else this
    VoiceEvent.Reset -> VoiceState()
}

/**
 * The text a session ends with: the best final candidate, or what was last heard when the engine returns
 * nothing (some do after a manual stop). Null when there is nothing to use.
 */
fun finalText(state: VoiceState, results: List<String>): String? =
    results.firstOrNull { it.isNotBlank() }?.trim() ?: state.partial.takeIf { it.isNotBlank() }

/** SpeechRecognizer's onRmsChanged gives roughly -2..10 dB; mapped to 0..1 for drawing. */
fun rmsLevel(db: Float): Float = ((db + 2f) / 12f).coerceIn(0f, 1f)

/**
 * Maps SpeechRecognizer.ERROR_* codes (values as in the platform; kept literal so this stays plain JVM code).
 * Errors after the user's own cancel never get here: [VoiceRecognizer] drops them.
 */
fun voiceErrorOf(code: Int): VoiceError = when (code) {
    6, 7 -> VoiceError.NO_MATCH // SPEECH_TIMEOUT, NO_MATCH
    1, 2, 4, 11 -> VoiceError.NETWORK // NETWORK_TIMEOUT, NETWORK, SERVER, SERVER_DISCONNECTED
    8, 10 -> VoiceError.BUSY // RECOGNIZER_BUSY, TOO_MANY_REQUESTS
    9 -> VoiceError.PERMISSION // INSUFFICIENT_PERMISSIONS
    12, 13 -> VoiceError.LANGUAGE // LANGUAGE_NOT_SUPPORTED, LANGUAGE_UNAVAILABLE
    3 -> VoiceError.AUDIO // AUDIO
    else -> VoiceError.UNAVAILABLE // CLIENT, CANNOT_CHECK_SUPPORT, CANNOT_LISTEN_TO_DOWNLOAD_EVENTS, unknown
}

/**
 * True when a start should be made once more on a new recognizer: the service reported that its connection is
 * gone (SpeechRecognizer.ERROR_SERVER_DISCONNECTED) before anything was heard. Once per tap of the mic, and
 * only while the mic is meant to be open ([listening]), never after Done.
 */
fun shouldReconnect(errorCode: Int, heard: String, alreadyTried: Boolean, listening: Boolean): Boolean =
    errorCode == 11 && heard.isBlank() && !alreadyTried && listening

/** Both recognizers for one tap use the same language and dictation timing. */
internal data class VoiceStart(
    val languageTag: String,
    val waitSeconds: Int,
    val pauseSeconds: Int,
    val deadlineMs: Long,
    private val reconnected: Boolean = false,
) {
    fun reconnectAfter(error: Int, state: VoiceState): VoiceStart? =
        if (shouldReconnect(error, state.partial, reconnected, state.listening)) copy(reconnected = true) else null
}

/**
 * The recognition language: Settings "음성으로 말하기" (the same choice the old system dialog used), or the
 * device language when it is set to follow the device.
 */
fun speechLanguageTag(setting: VoiceLanguage, device: Locale): String = setting.tag ?: device.toLanguageTag()

/** How long a start waits for the saved dictation language before it follows the device. */
const val VOICE_READ_MS = 1_000L

/**
 * The dictation language to start with: [loaded] when the settings have been read, else the saved choice read
 * now ([read]); the device language when that fails or takes longer than [timeoutMs].
 */
suspend fun voiceLanguageNow(
    loaded: VoiceLanguage?,
    read: suspend () -> VoiceLanguage,
    timeoutMs: Long = VOICE_READ_MS,
): VoiceLanguage {
    if (loaded != null) return loaded
    return try {
        withTimeoutOrNull(timeoutMs) { read() } ?: SettingsStore.DEFAULT_VOICE_LANGUAGE
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SettingsStore.DEFAULT_VOICE_LANGUAGE
    }
}

/**
 * The dictation wait to start with, in seconds: the saved choice read now ([read]); the default when that
 * fails or takes longer than [timeoutMs].
 */
suspend fun dictationWaitNow(read: suspend () -> Int, timeoutMs: Long = VOICE_READ_MS): Int = try {
    withTimeoutOrNull(timeoutMs) { read() } ?: SettingsStore.DEFAULT_DICTATION_WAIT_SECONDS
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    SettingsStore.DEFAULT_DICTATION_WAIT_SECONDS
}

/** Which recognizer runs the in-app mic. */
sealed interface VoiceEngine {
    /** A RecognitionService named explicitly (normally Google's), run without its dialog. */
    data class Service(val packageName: String, val className: String) : VoiceEngine

    /** The platform's on-device recognizer (API 31+). */
    data object OnDevice : VoiceEngine

    /** Android's default SpeechRecognizer (only when it does not resolve to our own stub). */
    data object Default : VoiceEngine

    /** No usable in-app recognizer: the old system speech dialog. */
    data object Dialog : VoiceEngine
}

/**
 * True when a start asks the recognition service for a segmented session: one utterance kept open through pauses,
 * with each phrase returned as it is finished. Only an input that waits through a pause wants one ([pauseSeconds]
 * above zero), the request exists from Android 13 ([sdk] 33), and only Google's services are known to answer it.
 */
fun asksForSegments(sdk: Int, pauseSeconds: Int, engine: VoiceEngine): Boolean =
    sdk >= 33 && pauseSeconds > 0 && engine is VoiceEngine.Service && engine.packageName in PREFERRED_RECOGNIZERS

/** Google's recognizers, best first: the Google app, then Speech Services by Google. */
val PREFERRED_RECOGNIZERS = listOf("com.google.android.googlequicksearchbox", "com.google.android.tts")

/**
 * Picks the recognizer. Phone Use's own RecognitionService is only a stub for the assistant declaration, and
 * once Phone Use is the default assistant the system's "default" recognizer *is* that stub. So the default is
 * never used: a real service is named explicitly (Google's first), then the on-device recognizer, and only
 * without either the old dialog.
 *
 * @param services installed RecognitionService components as (package, class).
 */
fun pickVoiceEngine(services: List<Pair<String, String>>, ownPackage: String, onDeviceAvailable: Boolean): VoiceEngine {
    val others = services.filter { it.first != ownPackage }
    val best = PREFERRED_RECOGNIZERS.firstNotNullOfOrNull { pkg -> others.firstOrNull { it.first == pkg } }
        ?: others.firstOrNull()
    return when {
        best != null -> VoiceEngine.Service(best.first, best.second)
        onDeviceAvailable -> VoiceEngine.OnDevice
        else -> VoiceEngine.Dialog
    }
}

/**
 * Full ordered fallback chain of speech recognizers, tuned for Android 13-16 / HyperOS devices where
 * one RecognitionService inside Google app (e.g. VoiceIme / Soda) can reject binding or regional locales.
 * Prefer Google Speech Services (com.google.android.tts) and GoogleRecognitionService, then other
 * exported services, then on-device, then platform default (if safe), and finally the system dialog.
 */
fun orderedVoiceEngines(
    services: List<Pair<String, String>>,
    ownPackage: String,
    onDeviceAvailable: Boolean,
    allowDefault: Boolean = false,
): List<VoiceEngine> {
    val others = services
        .filter { it.first != ownPackage }
        .distinct()
        .sortedWith(
            compareBy<Pair<String, String>> { (pkg, cls) ->
                val lower = cls.lowercase()
                when {
                    pkg == "com.google.android.tts" -> 0
                    pkg == "com.google.android.googlequicksearchbox" && "googlerecognitionservice" in lower -> 1
                    pkg == "com.google.android.googlequicksearchbox" && "voiceime" !in lower && "soda" !in lower -> 2
                    pkg == "com.google.android.googlequicksearchbox" -> 3
                    pkg.contains("google", ignoreCase = true) -> 4
                    pkg.contains("samsung", ignoreCase = true) -> 5
                    else -> 6
                }
            }.thenBy { it.first }.thenBy { it.second },
        )
    val result = mutableListOf<VoiceEngine>()
    others.forEach { result.add(VoiceEngine.Service(it.first, it.second)) }
    if (onDeviceAvailable) result.add(VoiceEngine.OnDevice)
    if (allowDefault) result.add(VoiceEngine.Default)
    result.add(VoiceEngine.Dialog)
    return result
}

/**
 * Steps down a regional language tag (such as `ar-JO`) when a recognizer reports LANGUAGE_NOT_SUPPORTED
 * or LANGUAGE_UNAVAILABLE, falling back to widely supported `ar-SA`, then `ar`, then null (auto).
 */
fun fallbackLanguageTag(currentTag: String?): String? {
    val tag = currentTag?.trim().orEmpty()
    if (tag.isEmpty()) return null
    val lower = tag.lowercase()
    return when {
        lower.startsWith("ar-") && lower != "ar-sa" -> "ar-SA"
        lower == "ar-sa" -> "ar"
        '-' in tag -> tag.substringBefore('-')
        else -> null
    }
}

/** Human-readable Arabic diagnostic text for Android SpeechRecognizer.ERROR_* codes. */
fun speechErrorArabic(code: Int): String = when (code) {
    1, 2, 4 -> "تأكد من الاتصال بالإنترنت للتعرّف الصوتي"
    3 -> "الميكروفون مشغول أو تعذّر التسجيل (تحقق من إذن الميكروفون)"
    5 -> "محرك التعرّف الصوتي رفض البدء — جارٍ تجربة محرك بديل"
    6, 7 -> "لم ألتقط كلاماً واضحاً، حاول مجدداً"
    8, 10 -> "محرك الصوت مشغول حالياً، انتظر لحظة"
    9 -> "يلزم منح إذن الميكروفون للتطبيق"
    11 -> "انقطع الاتصال بخدمة التعرّف الصوتي"
    12, 13 -> "اللغة غير مدعومة على هذا المحرك — جارٍ التبديل للغة بديلة"
    else -> "تعذّر تشغيل التعرّف الصوتي (رمز $code)"
}
