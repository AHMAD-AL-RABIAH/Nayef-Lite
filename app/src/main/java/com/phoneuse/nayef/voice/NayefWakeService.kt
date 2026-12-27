package com.phoneuse.nayef.voice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.phoneuse.R
import com.phoneuse.app.AppGraph
import com.phoneuse.app.Source
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.ui.MainActivity
import com.phoneuse.voice.VoiceEngine
import com.phoneuse.voice.VoiceRecognizer
import com.phoneuse.voice.fallbackLanguageTag
import com.phoneuse.voice.speechErrorArabic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Always-ready background voice listener for Nayef Lite.
 * Recognizes any user-defined name or flexible natural context ("يا نايف افتح واتساب", "ألو نايف", etc.),
 * rotates automatically across available Android speech engines on HyperOS/Android 13-16,
 * and yields the microphone immediately whenever an in-app voice UI or Gemini overlay is active.
 */
class NayefWakeService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var store: NayefWakeStore
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var destroyed = false
    private var awaitingCommand = false
    private var runnerBusy = false
    private var restartBackoffMs = 400L

    private var engines: List<VoiceEngine> = emptyList()
    private var engineIndex = 0
    private var currentLanguageTag: String? = null
    private var consecutiveHardErrors = 0

    private val restartRunnable = Runnable { startListeningLoop() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        store = NayefWakeStore.get(this)
        engines = VoiceRecognizer.detectEngines(this).filter { it != VoiceEngine.Dialog }
        currentLanguageTag = store.config.value.language.tag
        ensureChannel()
        if (!promoteForeground("في انتظار ندائك...")) {
            stopSelf()
            return
        }
        initTts()
        serviceScope.launch {
            AppGraph.runner.running.collectLatest { busy ->
                runnerBusy = busy
                if (busy) {
                    mainHandler.removeCallbacks(restartRunnable)
                    stopRecognizer()
                    store.setStatus(NayefWakeStatus.Paused)
                    updateNotification("نايف ينفذ الأمر الحالي...")
                } else if (!destroyed && store.config.value.enabled && foregroundMicHolds.get() == 0) {
                    scheduleRestart(700L)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                store.update { it.copy(enabled = false) }
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_LISTEN_NOW -> {
                awaitingCommand = true
                mainHandler.removeCallbacks(restartRunnable)
                stopRecognizer()
                scheduleRestart(180L)
                return START_STICKY
            }
            ACTION_PAUSE_FOR_MIC -> {
                mainHandler.removeCallbacks(restartRunnable)
                stopRecognizer()
                store.setStatus(NayefWakeStatus.Paused)
                updateNotification("الميكروفون قيد الاستخدام داخل التطبيق...")
                return START_STICKY
            }
            ACTION_RESUME_AFTER_MIC -> {
                if (foregroundMicHolds.get() == 0 && !runnerBusy && store.config.value.enabled) {
                    scheduleRestart(650L)
                }
                return START_STICKY
            }
        }
        if (!store.config.value.enabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!hasMicPermission(this)) {
            store.setStatus(NayefWakeStatus.Error("يلزم إذن الميكروفون"))
            stopSelf()
            return START_NOT_STICKY
        }
        currentLanguageTag = store.config.value.language.tag
        consecutiveHardErrors = 0
        if (!runnerBusy && foregroundMicHolds.get() == 0) scheduleRestart(250L)
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        if (activeInstance === this) activeInstance = null
        mainHandler.removeCallbacksAndMessages(null)
        serviceScope.cancel()
        stopRecognizer()
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        store.setStatus(NayefWakeStatus.Stopped)
        super.onDestroy()
    }

    internal fun pauseImmediately() {
        mainHandler.post {
            if (destroyed) return@post
            mainHandler.removeCallbacks(restartRunnable)
            stopRecognizer()
            store.setStatus(NayefWakeStatus.Paused)
            updateNotification("الميكروفون قيد الاستخدام الآن...")
        }
    }

    internal fun resumeIfEligible() {
        mainHandler.post {
            if (destroyed || runnerBusy || foregroundMicHolds.get() > 0) return@post
            if (store.config.value.enabled) scheduleRestart(650L)
        }
    }

    private fun promoteForeground(text: String): Boolean {
        val notification = buildNotification(text)
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
            true
        }.onFailure {
            Log.w(TAG, "Cannot start microphone foreground service from current state", it)
            store.setStatus(NayefWakeStatus.Error("افتح التطبيق لتفعيل الاستماع الصوتي"))
        }.getOrDefault(false)
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                val loc = if (store.config.value.language == NayefVoiceLang.English) Locale.US else Locale("ar")
                runCatching { tts?.language = loc }
            }
        }
    }

    private fun speak(text: String) {
        if (!ttsReady || !store.config.value.spokenReply) return
        runCatching { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "nayef_ack") }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (destroyed || runnerBusy || foregroundMicHolds.get() > 0 || !store.config.value.enabled) return
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun startListeningLoop() {
        if (destroyed || runnerBusy || foregroundMicHolds.get() > 0 || !store.config.value.enabled) return
        if (!hasMicPermission(this)) {
            store.setStatus(NayefWakeStatus.Error("يلزم إذن الميكروفون"))
            stopSelf()
            return
        }
        stopRecognizer()

        if (engines.isEmpty()) {
            engines = VoiceRecognizer.detectEngines(this).filter { it != VoiceEngine.Dialog }
        }
        if (engines.isEmpty()) {
            store.setStatus(NayefWakeStatus.Error("لا يوجد محرك تعرّف صوتي مثبت (ثبّت خدمات Google الكلامية)"))
            return
        }

        val engine = engines[engineIndex % engines.size]
        val sr = VoiceRecognizer.createForEngine(this, engine)
        if (sr == null) {
            rotateEngine()
            scheduleRestart(600L)
            return
        }
        recognizer = sr
        sr.setRecognitionListener(listener)

        val cfg = store.config.value
        val langTag = currentLanguageTag ?: cfg.language.tag
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            if (!langTag.isNullOrBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
            }
        }

        store.setStatus(if (awaitingCommand) NayefWakeStatus.AwaitingCommand else NayefWakeStatus.Listening)
        updateNotification(if (awaitingCommand) "تكلّم بأمرك الآن..." else "يستمع لـ \"${cfg.primaryName}\"")
        runCatching { sr.startListening(intent) }
            .onFailure {
                Log.w(TAG, "startListening failed on $engine", it)
                rotateEngine()
                scheduleRestart(1200L)
            }
    }

    private fun rotateEngine() {
        if (engines.size > 1) {
            engineIndex = (engineIndex + 1) % engines.size
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            restartBackoffMs = 400L
            consecutiveHardErrors = 0
        }
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) {
            if (awaitingCommand) return
            val cfg = store.config.value
            val texts = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            for (t in texts) {
                if (NayefWakeMatcher.match(t, cfg.phrases, cfg.flexibleContext) is NayefWakeMatch.WakeOnly) {
                    updateNotification("تم سماع ندائك...")
                    break
                }
            }
        }

        override fun onResults(results: Bundle?) {
            consecutiveHardErrors = 0
            val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            handleCandidates(candidates)
        }

        override fun onError(error: Int) {
            if (destroyed || foregroundMicHolds.get() > 0) return
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    consecutiveHardErrors = 0
                    awaitingCommand = false
                    scheduleRestart(400L)
                }
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                    val nextLang = fallbackLanguageTag(currentLanguageTag)
                    if (nextLang != currentLanguageTag) {
                        currentLanguageTag = nextLang
                    } else {
                        currentLanguageTag = store.config.value.language.tag
                        rotateEngine()
                    }
                    consecutiveHardErrors++
                    if (consecutiveHardErrors >= 3) {
                        store.setStatus(NayefWakeStatus.Error(speechErrorArabic(error)))
                    }
                    scheduleRestart(900L)
                }
                SpeechRecognizer.ERROR_CLIENT,
                SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                SpeechRecognizer.ERROR_AUDIO -> {
                    consecutiveHardErrors++
                    rotateEngine()
                    if (consecutiveHardErrors >= engines.size.coerceAtLeast(2)) {
                        store.setStatus(NayefWakeStatus.Error(speechErrorArabic(error)))
                    }
                    restartBackoffMs = (restartBackoffMs * 2).coerceAtMost(5000L)
                    scheduleRestart(restartBackoffMs)
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    scheduleRestart(1400L)
                }
                else -> {
                    consecutiveHardErrors++
                    if (consecutiveHardErrors >= 3) {
                        store.setStatus(NayefWakeStatus.Error(speechErrorArabic(error)))
                    }
                    restartBackoffMs = (restartBackoffMs * 2).coerceAtMost(5000L)
                    scheduleRestart(restartBackoffMs)
                }
            }
        }
    }

    private fun handleCandidates(candidates: List<String>) {
        val cfg = store.config.value
        if (awaitingCommand) {
            awaitingCommand = false
            val best = candidates.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (best.isNotEmpty()) {
                val cmd = when (val m = NayefWakeMatcher.match(best, cfg.phrases, cfg.flexibleContext)) {
                    is NayefWakeMatch.WithCommand -> m.command
                    else -> best
                }
                dispatchCommand(cmd)
            }
            scheduleRestart(900L)
            return
        }

        var matchedWakeOnly = false
        for (c in candidates) {
            when (val m = NayefWakeMatcher.match(c, cfg.phrases, cfg.flexibleContext)) {
                is NayefWakeMatch.WithCommand -> {
                    dispatchCommand(m.command)
                    scheduleRestart(1200L)
                    return
                }
                is NayefWakeMatch.WakeOnly -> matchedWakeOnly = true
                NayefWakeMatch.None -> Unit
            }
        }

        if (matchedWakeOnly) {
            speak("نعم؟")
            if (cfg.showGeminiOverlay) {
                mainHandler.removeCallbacks(restartRunnable)
                stopRecognizer()
                store.setStatus(NayefWakeStatus.Paused)
                // NayefVoiceOverlayActivity holds foregroundMicHolds while open and resumes us in onDestroy.
                NayefVoiceOverlayActivity.launch(this)
            } else {
                awaitingCommand = true
                scheduleRestart(450L)
            }
        } else {
            scheduleRestart(400L)
        }
    }

    private fun dispatchCommand(command: String) {
        val clean = command.trim()
        if (clean.isEmpty()) return
        store.recordCommand(clean)
        speak("حاضر")
        val source = if (PhoneUseAccessibilityService.instance?.overlay != null) Source.ASSIST else Source.APP
        val launched = runCatching { AppGraph.runner.send(null, clean, source) }.getOrDefault(false)
        if (launched && source == Source.APP) {
            runCatching {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
        }
    }

    private fun stopRecognizer() {
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(CHANNEL_ID, "نايف الصوتي", NotificationManager.IMPORTANCE_LOW).apply {
            description = "الاستماع الدائم لنداء نايف"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(subtitle: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val voiceIntent = PendingIntent.getActivity(
            this, 1,
            Intent(this, NayefVoiceOverlayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this, 2,
            Intent(this, NayefWakeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_phoneuse)
            .setContentTitle("نايف لايت جاهز")
            .setContentText(subtitle)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(0, "تحدث الآن", voiceIntent)
            .addAction(0, "إيقاف", stopIntent)
            .build()
    }

    private fun updateNotification(subtitle: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIF_ID, buildNotification(subtitle)) }
    }

    companion object {
        private const val TAG = "NayefWakeService"
        private const val CHANNEL_ID = "nayef_lite_wake_channel"
        private const val NOTIF_ID = 4189
        const val ACTION_STOP = "com.nayef.lite.action.WAKE_STOP"
        const val ACTION_LISTEN_NOW = "com.nayef.lite.action.WAKE_LISTEN_NOW"
        private const val ACTION_PAUSE_FOR_MIC = "com.nayef.lite.action.WAKE_PAUSE_MIC"
        private const val ACTION_RESUME_AFTER_MIC = "com.nayef.lite.action.WAKE_RESUME_MIC"

        @Volatile
        private var activeInstance: NayefWakeService? = null
        private val foregroundMicHolds = AtomicInteger(0)

        fun hasMicPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        /**
         * Immediately releases the background SpeechRecognizer so in-app dictation or the Gemini voice overlay
         * never collides with the background wake listener (prevents ERROR_RECOGNIZER_BUSY / ERROR_AUDIO).
         */
        fun pauseForForegroundMic(context: Context) {
            foregroundMicHolds.incrementAndGet()
            activeInstance?.pauseImmediately()
        }

        /** Releases one foreground mic hold and resumes background wake listening when no foreground mic remains. */
        fun resumeAfterForegroundMic(context: Context) {
            val remaining = foregroundMicHolds.updateAndGet { (it - 1).coerceAtLeast(0) }
            if (remaining == 0) {
                activeInstance?.resumeIfEligible()
            }
        }

        /** Only call from a visible foreground Activity/UI context to stay compliant with Android 14/15/16 FGS rules. */
        fun syncFromForeground(context: Context) {
            val app = context.applicationContext
            val store = NayefWakeStore.get(app)
            if (store.config.value.enabled && hasMicPermission(app)) {
                runCatching {
                    ContextCompat.startForegroundService(app, Intent(app, NayefWakeService::class.java))
                }.onFailure { Log.w(TAG, "syncFromForeground start failed", it) }
            } else {
                runCatching { app.stopService(Intent(app, NayefWakeService::class.java)) }
            }
        }
    }
}
