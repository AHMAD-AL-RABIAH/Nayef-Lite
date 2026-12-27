package com.phoneuse.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.phoneuse.app.SettingsStore
import com.phoneuse.nayef.voice.NayefWakeService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Runs Android's SpeechRecognizer without the system dialog and exposes what the mic UI draws as [state].
 * The recognised text goes to [onText] once per session. Automatically coordinates with [NayefWakeService]
 * to prevent microphone contention, retries regional Arabic tags (ar-JO -> ar-SA -> ar), retries without
 * segmented-session extras when rejected on HyperOS/Android 13-16, rotates through fallback recognition
 * services, and can finally fall back to the Android system speech dialog via [onFallbackToDialog].
 * Main thread only; call [destroy] when the UI goes.
 */
class VoiceRecognizer(
    private val context: Context,
    private val onText: (String) -> Unit,
    private val onPartial: (String) -> Unit,
    private val onInterrupted: (String) -> Unit,
    private val onAudioActivity: () -> Unit,
    private val onFallbackToDialog: ((String) -> Unit)? = null,
) {
    private val _state = MutableStateFlow(VoiceState())
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var recognizerEngine: VoiceEngine? = null

    /** The session in flight, or the last one. It keeps the mic open across the service's own endings. */
    private var dictation: DictationSession? = null

    /** Bumped by every start and cancel, so callbacks from an older session are ignored. */
    private var session = 0

    /** Whether we currently hold a foreground mic pause against NayefWakeService. */
    private var wakePaused = false

    /** Ordered fallback engines detected on this device. */
    private val engines: List<VoiceEngine> by lazy { detectEngines(context) }

    /** Preferred engine index that succeeded or is currently being attempted. */
    private var preferredEngineIndex = 0

    /** Which recognizer this device offers; [VoiceEngine.Dialog] means the caller shows the system dialog. */
    val engine: VoiceEngine by lazy { engines.firstOrNull() ?: VoiceEngine.Dialog }

    /**
     * Opens the mic. It waits [waitSeconds] for the first words and [pauseSeconds] after the last ones, however
     * early the recognition service ends an utterance. A screen that sends what it hears without a tap passes
     * [SERVICE_PAUSE]: it then ends when the service does, a second or two after the last word.
     */
    fun start(
        languageTag: String,
        waitSeconds: Int = SettingsStore.DEFAULT_DICTATION_WAIT_SECONDS,
        pauseSeconds: Int = waitSeconds,
    ) {
        val deadlineMs = SystemClock.uptimeMillis() + DictationFlow.MAX_SESSION_MS
        pauseWakeIfNeeded()
        begin(
            start = VoiceStart(languageTag, waitSeconds, pauseSeconds, deadlineMs),
            engineIdx = preferredEngineIndex.coerceIn(0, (engines.size - 1).coerceAtLeast(0)),
            allowSegmented = true,
        )
    }

    private fun pauseWakeIfNeeded() {
        if (!wakePaused) {
            wakePaused = true
            NayefWakeService.pauseForForegroundMic(context)
        }
    }

    private fun resumeWakeIfNeeded() {
        if (wakePaused) {
            wakePaused = false
            NayefWakeService.resumeAfterForegroundMic(context)
        }
    }

    private fun begin(start: VoiceStart, engineIdx: Int, allowSegmented: Boolean) {
        val currentEngine = engines.getOrNull(engineIdx) ?: VoiceEngine.Dialog
        if (currentEngine == VoiceEngine.Dialog) {
            if (onFallbackToDialog != null) {
                session++
                main.removeCallbacksAndMessages(null)
                dictation?.close()
                emit(VoiceEvent.Reset)
                // Keep wake paused until dialog returns (VoiceInput clears via onExternalUi/result) or release now.
                resumeWakeIfNeeded()
                onFallbackToDialog.invoke(start.languageTag)
            } else {
                emit(VoiceEvent.Failed(VoiceError.UNAVAILABLE))
                resumeWakeIfNeeded()
            }
            return
        }
        val id = ++session
        main.removeCallbacksAndMessages(null)
        dictation?.close()
        val r = recognizerFor(currentEngine) ?: run {
            if (engineIdx + 1 < engines.size) {
                begin(start, engineIdx + 1, allowSegmented = false)
            } else {
                emit(VoiceEvent.Start)
                emit(VoiceEvent.Failed(VoiceError.UNAVAILABLE))
                resumeWakeIfNeeded()
            }
            return
        }
        emit(VoiceEvent.Start)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        if (start.languageTag.isNotBlank()) {
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, start.languageTag)
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, start.languageTag)
        }
        // A draft input asks the service to listen on through pauses. No other request carries a length or a
        // silence extra: without a segmented session they put Google's service into a mode whose final is empty.
        val segmented = allowSegmented && asksForSegments(Build.VERSION.SDK_INT, start.pauseSeconds, currentEngine)
        if (segmented) intent.withSegmentedSession()
        val started = DictationSession(r, intent, start, segmented, Listener(id, start, engineIdx, segmented))
        dictation = started
        started.listen()
    }

    /** Done: stop listening and keep what was said (the final text follows shortly). */
    fun stop() {
        if (!_state.value.listening) return
        emit(VoiceEvent.EndOfSpeech)
        awaitFinal()
        dictation?.stop()
    }

    /** Some engines never return a final. Recover their last words if they stop responding. */
    private fun awaitFinal() {
        val id = session
        main.removeCallbacksAndMessages(null)
        main.postDelayed({
            if (id == session && _state.value.phase == VoicePhase.PROCESSING) {
                finish(emptyList(), timedOut = true)
            }
        }, FINAL_WAIT_MS)
    }

    /** Cancel: drop what was heard. */
    fun cancel() {
        session++
        main.removeCallbacksAndMessages(null)
        dictation?.close()
        emit(VoiceEvent.Reset)
        resumeWakeIfNeeded()
    }

    /** An external UI change ends recording but keeps any words already shown. */
    fun interrupt() {
        val heard = _state.value.partial
        cancel()
        if (heard.isNotBlank()) onInterrupted(heard)
    }

    /** Shows [error] inline without running the recognizer (permission denied, no dialog either). */
    fun fail(error: VoiceError) {
        emit(VoiceEvent.Start)
        emit(VoiceEvent.Failed(error))
        resumeWakeIfNeeded()
    }

    /** Clears an error message once it has been shown. */
    fun clearError() {
        if (_state.value.phase == VoicePhase.ERROR) emit(VoiceEvent.Reset)
    }

    fun destroy() {
        interrupt()
        releaseRecognizer()
        resumeWakeIfNeeded()
    }

    private fun releaseRecognizer() {
        dictation?.close()
        dictation = null
        recognizer?.let { runCatching { it.destroy() } }
        recognizer = null
        recognizerEngine = null
    }

    private fun recognizerFor(engine: VoiceEngine): SpeechRecognizer? {
        recognizer?.let { if (recognizerEngine == engine) return it }
        releaseRecognizer()
        recognizer = createForEngine(context, engine)
        recognizerEngine = if (recognizer != null) engine else null
        return recognizer
    }

    private fun finish(results: List<String>, timedOut: Boolean = false) {
        val text = finalText(_state.value, results)
        session++
        main.removeCallbacksAndMessages(null)
        if (timedOut) releaseRecognizer()
        resumeWakeIfNeeded()
        if (text == null) {
            emit(VoiceEvent.Failed(VoiceError.NO_MATCH))
        } else {
            emit(VoiceEvent.Final(results))
            onText(text)
        }
    }

    private fun emit(event: VoiceEvent) {
        _state.value = _state.value.reduce(event)
    }

    private inner class Listener(
        private val id: Int,
        private val start: VoiceStart,
        private val engineIdx: Int,
        private val segmented: Boolean,
    ) : RecognitionListener {
        private var nextAudioReport = 0L

        private fun reportAudioActivity() {
            val now = SystemClock.elapsedRealtime()
            if (now >= nextAudioReport) {
                nextAudioReport = now + AUDIO_REPORT_INTERVAL_MS
                onAudioActivity()
            }
        }

        private fun current(block: () -> Unit) {
            if (id == session) block()
        }

        override fun onReadyForSpeech(params: Bundle?) = current {
            preferredEngineIndex = engineIdx
            emit(VoiceEvent.Ready)
        }
        override fun onBeginningOfSpeech() = current {
            preferredEngineIndex = engineIdx
            emit(VoiceEvent.Ready)
            reportAudioActivity()
        }
        override fun onRmsChanged(rmsdB: Float) = current {
            emit(VoiceEvent.Rms(rmsdB))
            if (_state.value.listening && rmsdB >= 2f) reportAudioActivity()
        }
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = current {
            if (_state.value.listening) {
                emit(VoiceEvent.EndOfSpeech)
                awaitFinal()
            }
        }
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) = current {
            val previous = _state.value.partial
            texts(partialResults).firstOrNull()?.let { emit(VoiceEvent.Partial(it)) }
            val heard = _state.value.partial
            if (heard != previous && heard.isNotBlank()) onPartial(heard)
        }

        override fun onResults(results: Bundle?) = current { finish(texts(results)) }

        override fun onError(error: Int) = current {
            val heard = _state.value.partial
            val kind = voiceErrorOf(error)
            // A manual stop that ends in "no match" still has whatever was heard.
            if (heard.isNotBlank() && kind == VoiceError.NO_MATCH) {
                finish(emptyList())
                return@current
            }

            // Before anything has been heard while listening, automatically recover from HyperOS / Android 13-16
            // recognizer quirks (regional locale ar-JO rejected, segmented session rejected, broken Google service).
            if (heard.isBlank() && _state.value.listening) {
                // 1) Regional locale fallback (e.g. ar-JO -> ar-SA -> ar)
                if (kind == VoiceError.LANGUAGE) {
                    val simpler = fallbackLanguageTag(start.languageTag)
                    if (simpler != null && simpler != start.languageTag) {
                        Log.i(TAG, "Language ${start.languageTag} rejected (err=$error); retrying with $simpler")
                        releaseRecognizer()
                        begin(start.copy(languageTag = simpler), engineIdx, allowSegmented = false)
                        return@current
                    }
                }
                // 2) Retry same engine once without EXTRA_SEGMENTED_SESSION if segmented failed immediately
                if (segmented && error in RECOVERABLE_START_ERRORS) {
                    Log.i(TAG, "Segmented session failed (err=$error); retrying unsegmented")
                    releaseRecognizer()
                    begin(start, engineIdx, allowSegmented = false)
                    return@current
                }
                // 3) Reconnect once on ERROR_SERVER_DISCONNECTED
                val retry = start.reconnectAfter(error, _state.value)
                if (retry != null) {
                    releaseRecognizer()
                    begin(retry, engineIdx, allowSegmented = false)
                    return@current
                }
                // 4) Step to next fallback recognizer (e.g. Google TTS -> OnDevice -> Default -> System Dialog)
                if (error in RECOVERABLE_START_ERRORS && engineIdx + 1 < engines.size) {
                    Log.i(TAG, "Engine #${engineIdx} (${engines[engineIdx]}) failed (err=$error); trying #${engineIdx + 1}")
                    releaseRecognizer()
                    begin(start, engineIdx + 1, allowSegmented = false)
                    return@current
                }
            }

            session++
            main.removeCallbacksAndMessages(null)
            resumeWakeIfNeeded()
            emit(VoiceEvent.Failed(kind))
            if (heard.isNotBlank()) onInterrupted(heard)
        }

        private fun texts(bundle: Bundle?): List<String> =
            bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
    }

    companion object {
        private const val TAG = "VoiceRecognizer"
        private const val AUDIO_REPORT_INTERVAL_MS = 10_000L

        /** SpeechRecognizer error codes that indicate the chosen engine/config failed to start properly. */
        private val RECOVERABLE_START_ERRORS = setOf(
            3,  // ERROR_AUDIO
            5,  // ERROR_CLIENT
            8,  // ERROR_RECOGNIZER_BUSY
            9,  // ERROR_INSUFFICIENT_PERMISSIONS (often a restricted internal RecognitionService)
            11, // ERROR_SERVER_DISCONNECTED
            12, // ERROR_LANGUAGE_NOT_SUPPORTED
            13, // ERROR_LANGUAGE_UNAVAILABLE
        )

        /** How long to wait after speech ends before using the latest partial. */
        const val FINAL_WAIT_MS = 4_000L

        /** A pause of zero seconds: the recognition service decides when the speaker has finished. */
        const val SERVICE_PAUSE = 0

        fun detectEngine(context: Context): VoiceEngine = detectEngines(context).firstOrNull() ?: VoiceEngine.Dialog

        /** Returns the full ordered fallback list of exported speech recognizers available on this device. */
        fun detectEngines(context: Context): List<VoiceEngine> {
            val services = runCatching {
                context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
                    .mapNotNull { it.serviceInfo }
                    .filter { it.exported && it.packageName != context.packageName }
                    .map { it.packageName to it.name }
            }.getOrDefault(emptyList())
            val onDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
            val allowDefault = runCatching {
                if (!SpeechRecognizer.isRecognitionAvailable(context)) return@runCatching false
                val current = Settings.Secure.getString(context.contentResolver, "voice_recognition_service").orEmpty()
                !current.startsWith("${context.packageName}/")
            }.getOrDefault(false)
            return orderedVoiceEngines(services, context.packageName, onDevice, allowDefault)
        }

        fun createForEngine(context: Context, engine: VoiceEngine): SpeechRecognizer? = try {
            when (engine) {
                is VoiceEngine.Service -> SpeechRecognizer.createSpeechRecognizer(
                    context,
                    ComponentName(engine.packageName, engine.className),
                )
                VoiceEngine.OnDevice -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else null
                VoiceEngine.Default -> SpeechRecognizer.createSpeechRecognizer(context)
                VoiceEngine.Dialog -> null
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "speech recognizer could not be created for $engine", e)
            null
        }
    }
}
