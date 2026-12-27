package com.phoneuse.nayef.voice

import android.Manifest
import android.content.ComponentName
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.phoneuse.R
import com.phoneuse.app.AppGraph
import com.phoneuse.app.Source
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlin.math.abs
import kotlin.math.sin

/**
 * Gemini-style floating glowing bottom sheet summoned whenever the user calls Nayef
 * by any custom name/phrase or taps the Quick Settings tile.
 */
class NayefVoiceOverlayActivity : ComponentActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var transcript by mutableStateOf("")
    private var statusHint by mutableStateOf("أسمعك الآن... تكلّم بأمرك")
    private var listening by mutableStateOf(false)
    private var rmsLevel by mutableFloatStateOf(0f)
    private var dispatched = false

    private val requestMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startListening() else {
            Toast.makeText(this, "يلزم إذن الميكروفون للتحدث مع نايف", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        val initialPrompt = intent.getStringExtra(EXTRA_INITIAL_COMMAND).orEmpty().trim()
        val store = NayefWakeStore.get(this)
        val assistantName = store.config.value.primaryName

        setContent {
            GeminiStyleVoiceOverlay(
                assistantName = assistantName,
                transcript = transcript,
                statusHint = statusHint,
                listening = listening,
                rmsLevel = rmsLevel,
                onTapMic = { if (listening) stopAndSend() else startListening() },
                onSend = { stopAndSend() },
                onDismiss = { finish() },
            )
        }

        if (initialPrompt.isNotEmpty()) {
            transcript = initialPrompt
            dispatchCommand(initialPrompt)
            return
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            mainHandler.postDelayed({ startListening() }, 180L)
        } else {
            requestMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        destroyRecognizer()
        super.onDestroy()
    }

    private fun startListening() {
        if (isFinishing || isDestroyed) return
        destroyRecognizer()
        val sr = createExternalRecognizer(this)
        if (sr == null) {
            statusHint = "لا يوجد محرك تعرّف صوتي مثبت على الجهاز"
            listening = false
            return
        }
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                listening = true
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
                } else {
                    statusHint = "اضغط على الميكروفون وحاول مرة أخرى"
                }
            }

            override fun onResults(results: Bundle?) {
                listening = false
                rmsLevel = 0f
                val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (best.isNotEmpty()) {
                    transcript = best
                    dispatchCommand(best)
                } else if (transcript.isNotBlank()) {
                    dispatchCommand(transcript)
                } else {
                    statusHint = "لم ألتقط أمراً، اضغط الميكروفون للتحدث"
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (partial.isNotEmpty()) transcript = partial
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val cfg = NayefWakeStore.get(this).config.value
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
            cfg.language.tag?.let { tag ->
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, tag)
            }
        }
        runCatching { sr.startListening(intent) }
            .onFailure {
                Log.w(TAG, "startListening failed", it)
                listening = false
                statusHint = "تعذّر تشغيل الميكروفون، حاول مجدداً"
            }
    }

    private fun stopAndSend() {
        val text = transcript.trim()
        destroyRecognizer()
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
        dispatched = true
        NayefWakeStore.get(this).recordCommand(cleaned)
        val source = if (PhoneUseAccessibilityService.instance?.overlay != null) Source.ASSIST else Source.APP
        val launched = runCatching { AppGraph.runner.send(null, cleaned, source) }.getOrDefault(false)
        if (!launched) {
            Toast.makeText(this, "نايف: $cleaned", Toast.LENGTH_SHORT).show()
        }
        mainHandler.postDelayed({ finish() }, 220L)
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
            val pm = context.packageManager
            val services = pm.queryIntentServices(Intent("android.speech.RecognitionService"), 0)
            val chosen = services
                .mapNotNull { it.serviceInfo }
                .filter { it.packageName != context.packageName }
                .sortedBy {
                    when {
                        it.packageName.contains("google", ignoreCase = true) -> 0
                        it.packageName.contains("samsung", ignoreCase = true) -> 1
                        else -> 2
                    }
                }
                .firstOrNull()
            return if (chosen != null) {
                SpeechRecognizer.createSpeechRecognizer(context, ComponentName(chosen.packageName, chosen.name))
            } else if (SpeechRecognizer.isRecognitionAvailable(context)) {
                SpeechRecognizer.createSpeechRecognizer(context)
            } else {
                null
            }
        }
    }
}

@Composable
private fun GeminiStyleVoiceOverlay(
    assistantName: String,
    transcript: String,
    statusHint: String,
    listening: Boolean,
    rmsLevel: Float,
    onTapMic: () -> Unit,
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
            .background(Color(0x66040712))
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
                    .padding(horizontal = 20.dp, vertical = 18.dp),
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

                Spacer(Modifier.height(14.dp))

                Text(
                    text = transcript.ifBlank { statusHint },
                    color = if (transcript.isNotBlank()) Color.White else Color(0xFF94A3B8),
                    fontSize = if (transcript.isNotBlank()) 19.sp else 15.sp,
                    fontWeight = if (transcript.isNotBlank()) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                )

                Spacer(Modifier.height(16.dp))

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

                Spacer(Modifier.height(16.dp))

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
            }
        }
    }
}
