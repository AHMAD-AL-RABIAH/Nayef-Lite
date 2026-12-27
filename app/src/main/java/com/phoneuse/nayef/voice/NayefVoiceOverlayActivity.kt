package com.phoneuse.nayef.voice

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.phoneuse.R
import com.phoneuse.app.AppGraph
import com.phoneuse.app.Source
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.ui.MainActivity
import com.phoneuse.ui.loadAccount
import com.phoneuse.voice.VoiceEngine
import com.phoneuse.voice.VoiceRecognizer
import com.phoneuse.voice.fallbackLanguageTag
import com.phoneuse.voice.speechErrorArabic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sin

/**
 * Gemini-style floating glowing bottom sheet summoned whenever the user calls Nayef
 * by any custom name/phrase, taps the Quick Settings tile, or tests voice from settings.
 *
 * Automatically pauses NayefWakeService while open, rotates across all installed speech
 * engines on HyperOS/Android 13-16, falls back to Android's system voice dialog if silent
 * recognition services reject binding, verifies AI model readiness before dispatching,
 * and opens MainActivity to show the live response when the Accessibility overlay is off.
 */
class NayefVoiceOverlayActivity : ComponentActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var engines: List<VoiceEngine> = emptyList()
    private var engineIndex = 0
    private var currentLanguageTag: String? = null
    private var autoDialogAttempted = false

    private var transcript by mutableStateOf("")
    private var statusHint by mutableStateOf("أسمعك الآن... تكلّم بأمرك")
    private var errorBanner by mutableStateOf<String?>(null)
    private var needsModelSetup by mutableStateOf(false)
    private var showKeyboardInput by mutableStateOf(false)
    private var listening by mutableStateOf(false)
    private var rmsLevel by mutableFloatStateOf(0f)
    private var dispatched = false

    private val requestMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            beginEngineChain()
        } else {
            errorBanner = "يلزم منح إذن الميكروفون للتحدث مع نايف"
            statusHint = "اضغط «نافذة جوجل الصوتية» أو اكتب أمرك بالأسفل"
            showKeyboardInput = true
        }
    }

    private val systemVoiceDialog = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val heard = if (result.resultCode == Activity.RESULT_OK) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        } else ""
        if (heard.isNotEmpty()) {
            transcript = heard
            errorBanner = null
            dispatchCommand(heard)
        } else {
            listening = false
            statusHint = "لم ألتقط أمراً — اضغط «تحدث» أو «جوجل الصوتي» أو اكتب أمرك"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        // Release background wake listener immediately so the microphone is 100% free.
        NayefWakeService.pauseForForegroundMic(this)

        val initialPrompt = intent.getStringExtra(EXTRA_INITIAL_COMMAND).orEmpty().trim()
        val store = NayefWakeStore.get(this)
        val cfg = store.config.value
        val assistantName = cfg.primaryName
        currentLanguageTag = cfg.language.tag
        engines = VoiceRecognizer.detectEngines(this)

        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                val loc = if (cfg.language == NayefVoiceLang.English) Locale.US else Locale("ar")
                runCatching { tts?.language = loc }
            }
        }

        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                GeminiStyleVoiceOverlay(
                    assistantName = assistantName,
                    transcript = transcript,
                    statusHint = statusHint,
                    errorBanner = errorBanner,
                    needsModelSetup = needsModelSetup,
                    showKeyboardInput = showKeyboardInput,
                    listening = listening,
                    rmsLevel = rmsLevel,
                    onTranscriptChange = { transcript = it },
                    onTapMic = {
                        errorBanner = null
                        needsModelSetup = false
                        if (listening) stopAndSend() else beginEngineChain()
                    },
                    onOpenSystemVoice = { launchSystemVoiceDialog() },
                    onToggleKeyboard = { showKeyboardInput = !showKeyboardInput },
                    onOpenAppSettings = {
                        runCatching {
                            startActivity(
                                Intent(this, MainActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                            )
                        }
                        finish()
                    },
                    onSend = { stopAndSend() },
                    onDismiss = { finish() },
                )
            }
        }

        if (initialPrompt.isNotEmpty()) {
            transcript = initialPrompt
            dispatchCommand(initialPrompt)
            return
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            mainHandler.postDelayed({ beginEngineChain() }, 200L)
        } else {
            requestMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        uiScope.cancel()
        destroyRecognizer()
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        NayefWakeService.resumeAfterForegroundMic(this)
        super.onDestroy()
    }

    private fun beginEngineChain() {
        engineIndex = 0
        autoDialogAttempted = false
        currentLanguageTag = NayefWakeStore.get(this).config.value.language.tag
        startListeningWithEngine(0)
    }

    private fun startListeningWithEngine(idx: Int) {
        if (isFinishing || isDestroyed) return
        destroyRecognizer()

        val engine = engines.getOrNull(idx) ?: VoiceEngine.Dialog
        if (engine == VoiceEngine.Dialog) {
            listening = false
            if (!autoDialogAttempted) {
                autoDialogAttempted = true
                statusHint = "جارٍ فتح نافذة التعرّف الصوتي للنظام..."
                launchSystemVoiceDialog()
            } else {
                statusHint = "اضغط «جوجل الصوتي» للتحدث أو اكتب أمرك بالأسفل"
                showKeyboardInput = true
            }
            return
        }

        val sr = VoiceRecognizer.createForEngine(this, engine)
        if (sr == null) {
            startListeningWithEngine(idx + 1)
            return
        }
        recognizer = sr
        listening = true
        statusHint = "جارٍ فتح الميكروفون..."
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                listening = true
                errorBanner = null
                statusHint = "أسمعك الآن... اطلب أي شيء"
            }

            override fun onBeginningOfSpeech() {
                listening = true
                statusHint = "جارٍ الاستماع..."
            }

            override fun onRmsChanged(rmsdB: Float) {
                rmsLevel = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                listening = false
                statusHint = "جارٍ التحليل..."
            }

            override fun onError(error: Int) {
                listening = false
                rmsLevel = 0f
                if (transcript.isNotBlank() && !dispatched) {
                    dispatchCommand(transcript)
                    return
                }
                // Automatic recovery: regional Arabic fallback -> next engine -> system speech dialog.
                if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                ) {
                    val simpler = fallbackLanguageTag(currentLanguageTag)
                    if (simpler != currentLanguageTag) {
                        currentLanguageTag = simpler
                        mainHandler.postDelayed({ startListeningWithEngine(idx) }, 120L)
                        return
                    }
                }
                if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    if (idx + 1 < engines.size) {
                        engineIndex = idx + 1
                        statusHint = "جارٍ تجربة محرك صوتي بديل..."
                        mainHandler.postDelayed({ startListeningWithEngine(engineIndex) }, 160L)
                        return
                    }
                }
                errorBanner = speechErrorArabic(error)
                statusHint = "اضغط «تحدث» أو «جوجل الصوتي» أو اكتب أمرك"
            }

            override fun onResults(results: Bundle?) {
                listening = false
                rmsLevel = 0f
                val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                if (best.isNotEmpty()) {
                    transcript = best
                    dispatchCommand(best)
                } else if (transcript.isNotBlank()) {
                    dispatchCommand(transcript)
                } else {
                    statusHint = "لم ألتقط أمراً، اضغط «تحدث» وحاول مجدداً"
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                if (partial.isNotEmpty()) transcript = partial
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val langTag = currentLanguageTag
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            if (!langTag.isNullOrBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
            }
        }
        runCatching { sr.startListening(intent) }
            .onFailure {
                Log.w(TAG, "startListening failed on $engine", it)
                listening = false
                if (idx + 1 < engines.size) {
                    startListeningWithEngine(idx + 1)
                } else {
                    errorBanner = "تعذّر تشغيل الميكروفون مباشرة — جرّب «جوجل الصوتي»"
                    statusHint = "يمكنك التحدث عبر نافذة النظام أو الكتابة بالأسفل"
                }
            }
    }

    private fun launchSystemVoiceDialog() {
        destroyRecognizer()
        listening = false
        val langTag = currentLanguageTag ?: "ar-SA"
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "تكلّم مع نايف الآن...")
        }
        runCatching { systemVoiceDialog.launch(intent) }
            .onFailure {
                errorBanner = "لا يوجد تطبيق تعرّف صوتي مثبت على الجهاز (ثبّت خدمات Google الكلامية)"
                showKeyboardInput = true
            }
    }

    private fun stopAndSend() {
        val text = transcript.trim()
        destroyRecognizer()
        listening = false
        if (text.isNotEmpty()) {
            dispatchCommand(text)
        } else {
            finish()
        }
    }

    private fun dispatchCommand(rawText: String) {
        if (dispatched) return
        val cfg = NayefWakeStore.get(this).config.value
        val cleaned = when (val m = NayefWakeMatcher.match(rawText, cfg.phrases, cfg.flexibleContext)) {
            is NayefWakeMatch.WithCommand -> m.command
            else -> rawText.trim()
        }
        if (cleaned.isEmpty()) return

        uiScope.launch {
            val accountReady = runCatching {
                withContext(Dispatchers.Default) { loadAccount(AppGraph.settings).ready }
            }.getOrDefault(false)
            if (!accountReady) {
                needsModelSetup = true
                errorBanner = "لم يتم تفعيل أي نموذج ذكاء اصطناعي بعد! افتح الإعدادات ← «النماذج المحلية» (بدون إنترنت) أو اربط مفتاح API."
                statusHint = "تم التقاط أمرك: «$cleaned»"
                return@launch
            }

            dispatched = true
            NayefWakeStore.get(this@NayefVoiceOverlayActivity).recordCommand(cleaned)
            if (ttsReady && cfg.spokenReply) {
                runCatching { tts?.speak("حاضر", TextToSpeech.QUEUE_FLUSH, null, "nayef_overlay_ack") }
            }
            val source = if (PhoneUseAccessibilityService.instance?.overlay != null) Source.ASSIST else Source.APP
            val launched = runCatching { AppGraph.runner.send(null, cleaned, source) }.getOrDefault(false)
            if (!launched) {
                dispatched = false
                errorBanner = "نايف مشغول حالياً بمهمة أخرى — أوقفها أو انتظر انتهاءها"
                return@launch
            }
            if (source == Source.APP) {
                runCatching {
                    startActivity(
                        Intent(this@NayefVoiceOverlayActivity, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    )
                }
            }
            mainHandler.postDelayed({ finish() }, 250L)
        }
    }

    private fun destroyRecognizer() {
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    companion object {
        private const val TAG = "NayefVoiceOverlay"
        private const val EXTRA_INITIAL_COMMAND = "initial_command"

        fun launch(context: Context, initialCommand: String? = null) {
            val intent = Intent(context, NayefVoiceOverlayActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (!initialCommand.isNullOrBlank()) putExtra(EXTRA_INITIAL_COMMAND, initialCommand)
            }
            runCatching { context.startActivity(intent) }
                .onFailure { Log.w(TAG, "Unable to launch voice overlay", it) }
        }

        internal fun createExternalRecognizer(context: Context): SpeechRecognizer? {
            val first = VoiceRecognizer.detectEngines(context).firstOrNull { it != VoiceEngine.Dialog }
                ?: return null
            return VoiceRecognizer.createForEngine(context, first)
        }
    }
}

@Composable
private fun GeminiStyleVoiceOverlay(
    assistantName: String,
    transcript: String,
    statusHint: String,
    errorBanner: String?,
    needsModelSetup: Boolean,
    showKeyboardInput: Boolean,
    listening: Boolean,
    rmsLevel: Float,
    onTranscriptChange: (String) -> Unit,
    onTapMic: () -> Unit,
    onOpenSystemVoice: () -> Unit,
    onToggleKeyboard: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onSend: () -> Unit,
    onDismiss: () -> Unit,
) {
    val transition = rememberInfiniteTransition(label = "geminiGlow")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 6.2831855f,
        animationSpec = infiniteRepeatable(tween(2400, easing = LinearEasing), RepeatMode.Restart),
        label = "phase",
    )
    val glowBrush = Brush.linearGradient(
        colors = listOf(
            Color(0xFF00D4FF),
            Color(0xFF3B82F6),
            Color(0xFF8B5CF6),
            Color(0xFF06B6D4),
        ),
        start = Offset(0f, 0f),
        end = Offset(600f * (0.5f + 0.5f * sin(phase)), 320f),
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x70040712))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 14.dp)
                .navigationBarsPadding()
                .imePadding()
                .border(2.dp, glowBrush, RoundedCornerShape(28.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = RoundedCornerShape(28.dp),
            color = Color(0xFF0B1222),
            shadowElevation = 24.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.nayef_logo),
                        contentDescription = assistantName,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .border(1.5.dp, glowBrush, CircleShape),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = assistantName,
                        color = Color(0xFFE2F1FF),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }

                Spacer(Modifier.height(12.dp))

                Text(
                    text = transcript.ifBlank { statusHint },
                    color = if (transcript.isNotBlank()) Color.White else Color(0xFF94A3B8),
                    fontSize = if (transcript.isNotBlank()) 18.sp else 14.5.sp,
                    fontWeight = if (transcript.isNotBlank()) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                )

                if (!errorBanner.isNullOrBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0x33EF4444))
                            .border(1.dp, Color(0x88EF4444), RoundedCornerShape(14.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = errorBanner,
                            color = Color(0xFFFECACA),
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                if (needsModelSetup) {
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = onOpenAppSettings,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                    ) {
                        Text("افتح التطبيق لتفعيل نموذج محلي / API", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }

                Spacer(Modifier.height(14.dp))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.height(34.dp),
                ) {
                    val weights = listOf(0.45f, 0.75f, 1.0f, 0.85f, 0.6f, 0.95f, 0.5f)
                    weights.forEachIndexed { i, base ->
                        val wave = if (listening) {
                            val amp = 0.25f + rmsLevel * 0.75f
                            val osc = abs(sin(phase * 1.8f + i * 0.85f))
                            (8f + 24f * base * amp * (0.4f + 0.6f * osc)).dp
                        } else {
                            6.dp
                        }
                        Box(
                            modifier = Modifier
                                .width(5.dp)
                                .height(wave)
                                .clip(RoundedCornerShape(4.dp))
                                .background(glowBrush),
                        )
                    }
                }

                if (showKeyboardInput) {
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = transcript,
                        onValueChange = onTranscriptChange,
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("اكتب أمرك لنايف هنا...", color = Color(0xFF94A3B8)) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(0xFF38BDF8),
                            unfocusedBorderColor = Color(0xFF334155),
                        ),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { onSend() }),
                    )
                }

                Spacer(Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        shape = RoundedCornerShape(18.dp),
                    ) {
                        Text("إغلاق", color = Color(0xFFCBD5E1))
                    }

                    Button(
                        onClick = onTapMic,
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (listening) Color(0xFF0EA5E9) else Color(0xFF1E293B),
                        ),
                    ) {
                        Text(
                            text = if (listening) "● يستمع" else "تحدث",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                        )
                    }

                    Button(
                        onClick = onSend,
                        enabled = transcript.isNotBlank(),
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB)),
                    ) {
                        Text("تنفيذ", color = Color.White, fontWeight = FontWeight.SemiBold)
                    }
                }

                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                ) {
                    OutlinedButton(
                        onClick = onOpenSystemVoice,
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Text("نافذة جوجل الصوتية", color = Color(0xFF38BDF8), fontSize = 12.5.sp)
                    }
                    OutlinedButton(
                        onClick = onToggleKeyboard,
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Text(if (showKeyboardInput) "إخفاء الكتابة" else "كتابة أمر", color = Color(0xFFCBD5E1), fontSize = 12.5.sp)
                    }
                }
            }
        }
    }
}
