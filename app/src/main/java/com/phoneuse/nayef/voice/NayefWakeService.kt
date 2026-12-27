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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Always-ready background voice listener for Nayef Lite.
 * Recognizes any user-defined name or flexible natural context ("يا نايف افتح واتساب", "ألو نايف", etc.),
 * pops the Gemini-style voice overlay on wake-only, or executes inline commands directly via AppGraph.runner.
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
    private var restartBackoffMs = 350L

    private val restartRunnable = Runnable { startListeningLoop() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = NayefWakeStore.get(this)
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
                } else if (!destroyed && store.config.value.enabled) {
                    scheduleRestart(600L)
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
                scheduleRestart(150L)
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
        if (!runnerBusy) scheduleRestart(250L)
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        serviceScope.cancel()
        stopRecognizer()
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        store.setStatus(NayefWakeStatus.Stopped)
        super.onDestroy()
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
        if (destroyed || runnerBusy || !store.config.value.enabled) return
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun startListeningLoop() {
        if (destroyed || runnerBusy || !store.config.value.enabled) return
        if (!hasMicPermission(this)) {
            store.setStatus(NayefWakeStatus.Error("يلزم إذن الميكروفون"))
            stopSelf()
            return
        }
        stopRecognizer()
        val sr = NayefVoiceOverlayActivity.createExternalRecognizer(this)
        if (sr == null) {
            store.setStatus(NayefWakeStatus.Error("محرك التعرّف الصوتي غير متوفر"))
            return
        }
        recognizer = sr
        sr.setRecognitionListener(listener)
        val cfg = store.config.value
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            cfg.language.tag?.let { tag ->
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, tag)
            }
        }
        store.setStatus(if (awaitingCommand) NayefWakeStatus.AwaitingCommand else NayefWakeStatus.Listening)
        updateNotification(if (awaitingCommand) "تكلّم بأمرك الآن..." else "يستمع لـ \"${cfg.primaryName}\"")
        runCatching { sr.startListening(intent) }
            .onFailure {
                Log.w(TAG, "startListening failed", it)
                scheduleRestart(1500L)
            }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            restartBackoffMs = 350L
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
            val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            handleCandidates(candidates)
        }

        override fun onError(error: Int) {
            if (destroyed) return
            val delay = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    awaitingCommand = false
                    350L
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1200L
                SpeechRecognizer.ERROR_AUDIO,
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> 2500L
                else -> {
                    restartBackoffMs = (restartBackoffMs * 2).coerceAtMost(4000L)
                    restartBackoffMs
                }
            }
            scheduleRestart(delay)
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
                stopRecognizer()
                NayefVoiceOverlayActivity.launch(this)
                scheduleRestart(3500L)
            } else {
                awaitingCommand = true
                scheduleRestart(450L)
            }
        } else {
            scheduleRestart(350L)
        }
    }

    private fun dispatchCommand(command: String) {
        val clean = command.trim()
        if (clean.isEmpty()) return
        store.recordCommand(clean)
        speak("حاضر")
        val source = if (PhoneUseAccessibilityService.instance?.overlay != null) Source.ASSIST else Source.APP
        runCatching { AppGraph.runner.send(null, clean, source) }
            .onFailure { Log.w(TAG, "Failed to dispatch command", it) }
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

        fun hasMicPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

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
