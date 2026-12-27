package com.phoneuse.nayef.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.app.SettingsStore
import com.phoneuse.nayef.localai.LocalModelCatalog
import com.phoneuse.nayef.localai.LocalModelManager
import com.phoneuse.nayef.localai.LocalModelSpec
import com.phoneuse.nayef.voice.NayefVoiceLang
import com.phoneuse.nayef.voice.NayefVoiceOverlayActivity
import com.phoneuse.nayef.voice.NayefWakeService
import com.phoneuse.nayef.voice.NayefWakeStatus
import com.phoneuse.nayef.voice.NayefWakeStore
import com.phoneuse.ui.theme.ScreenBar
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.launch

@Composable
fun NayefWakeSettingsPage(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = pu
    val context = LocalContext.current
    val store = remember { NayefWakeStore.get(context) }
    val cfg by store.config.collectAsState()
    val status by store.status.collectAsState()
    val lastCmd by store.lastCommand.collectAsState()
    var phrasesDraft by remember(cfg.phrasesText) { mutableStateOf(cfg.phrasesText) }

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            store.update { it.copy(enabled = true) }
            NayefWakeService.syncFromForeground(context)
        } else {
            Toast.makeText(context, "يلزم السماح بالميكروفون للاستماع الصوتي", Toast.LENGTH_SHORT).show()
        }
    }

    Column(
        modifier
            .fillMaxSize()
            .background(c.bg)
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)),
    ) {
        ScreenBar("الاستماع الصوتي (يا نايف)", onBack)
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NayefCard {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("الاستماع المستمر في الخلفية", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = c.text)
                        val statusText = when (val s = status) {
                            NayefWakeStatus.Stopped -> "متوقف"
                            NayefWakeStatus.Listening -> "يستمع الآن لـ \"${cfg.primaryName}\""
                            NayefWakeStatus.AwaitingCommand -> "بانتظار أمرك الآن..."
                            NayefWakeStatus.Paused -> "متوقف مؤقتاً أثناء تنفيذ المهمة"
                            is NayefWakeStatus.Error -> "تنبيه: ${s.detail}"
                        }
                        Text(statusText, fontSize = 13.sp, color = c.textSub)
                    }
                    Switch(
                        checked = cfg.enabled,
                        onCheckedChange = { enable ->
                            if (enable && !NayefWakeService.hasMicPermission(context)) {
                                micPermission.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                store.update { it.copy(enabled = enable) }
                                NayefWakeService.syncFromForeground(context)
                            }
                        },
                    )
                }

                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { NayefVoiceOverlayActivity.launch(context) },
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Text("جرّب نافذة جيمناي الصوتية")
                    }
                }
            }

            NayefCard {
                Text("أسماء وعبارات النداء (بأي سياق تختاره)", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = c.text)
                Spacer(Modifier.height(4.dp))
                Text(
                    "اكتب أي اسم أو طريقة نداء تريدها مفصولة بفاصلة أو سطر جديد (مثلاً: يا نايف، نايف، ألو نايف، اسمعني يا نايف، ساعدني يا نايف، Hey Nayef).",
                    fontSize = 12.5.sp,
                    color = c.textSub,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = phrasesDraft,
                    onValueChange = { phrasesDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 4,
                    label = { Text("عبارات النداء") },
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        store.update { it.copy(phrasesText = phrasesDraft.trim()) }
                        if (cfg.enabled) NayefWakeService.syncFromForeground(context)
                        Toast.makeText(context, "تم حفظ عبارات النداء بنجاح", Toast.LENGTH_SHORT).show()
                    },
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("حفظ عبارات النداء")
                }
            }

            NayefCard {
                ToggleLine(
                    title = "الفهم المرن للسياقات المتعددة",
                    sub = "يستجيب للنداء الطبيعي حتى لو سبقته كلمات مثل (لو سمحت يا نايف، ممكن يا نايف، ألو نايف...)",
                    checked = cfg.flexibleContext,
                    onChecked = { v -> store.update { it.copy(flexibleContext = v) } },
                )
                Spacer(Modifier.height(10.dp))
                ToggleLine(
                    title = "إظهار نافذة الصوت بأسلوب Gemini",
                    sub = "تظهر بطاقة متوهجة أسفل الشاشة فور ندائك لالتقاط الأمر بوضوح.",
                    checked = cfg.showGeminiOverlay,
                    onChecked = { v -> store.update { it.copy(showGeminiOverlay = v) } },
                )
                Spacer(Modifier.height(10.dp))
                ToggleLine(
                    title = "رد صوتي فوري (نعم؟ / حاضر)",
                    sub = "يؤكد نايف سماعه لأمرك بصوت لطيف فور الاستجابة.",
                    checked = cfg.spokenReply,
                    onChecked = { v -> store.update { it.copy(spokenReply = v) } },
                )
            }

            NayefCard {
                Text("لغة الاستماع", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = c.text)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        NayefVoiceLang.Arabic to "العربية",
                        NayefVoiceLang.English to "English",
                        NayefVoiceLang.Auto to "تلقائي",
                    ).forEach { (lang, title) ->
                        val selected = cfg.language == lang
                        if (selected) {
                            Button(onClick = { store.update { it.copy(language = lang) } }) { Text(title) }
                        } else {
                            OutlinedButton(onClick = { store.update { it.copy(language = lang) } }) { Text(title) }
                        }
                    }
                }
            }

            NayefCard {
                Text("إعدادات أجهزة شاومي (HyperOS / MIUI)", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = c.text)
                Spacer(Modifier.height(4.dp))
                Text(
                    "لضمان بقاء نايف وإمكانية الوصول يعملان دائماً في الخلفية بدون توقف على HyperOS، فعّل التشغيل التلقائي واستثناء البطارية.",
                    fontSize = 12.5.sp,
                    color = c.textSub,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { openXiaomiAutostart(context) }) {
                    Text("فتح التشغيل التلقائي (Autostart)")
                }
            }

            if (lastCmd.isNotBlank()) {
                NayefCard {
                    Text("آخر أمر صوتي تم التقاطه", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = c.text)
                    Spacer(Modifier.height(4.dp))
                    Text(lastCmd, fontSize = 14.sp, color = c.textSub)
                }
            }
        }
    }
}

@Composable
fun NayefLocalModelsPage(
    settings: SettingsStore,
    onAccountChanged: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = pu
    val context = LocalContext.current
    val manager = remember { LocalModelManager.get(context) }
    val state by manager.state.collectAsState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) { manager.refreshDownloaded() }

    Column(
        modifier
            .fillMaxSize()
            .background(c.bg)
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)),
    ) {
        ScreenBar("النماذج المحلية (بدون إنترنت)", onBack)
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NayefCard {
                Text("ذكاء اصطناعي محلي بالكامل (LiteRT-LM)", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = c.text)
                Spacer(Modifier.height(4.dp))
                Text(
                    "حمّل أي نموذج من أقوى النماذج العالمية المفتوحة على هاتفك مباشرة، ثم اضغط «تفعيل في نايف» للعمل بدون إنترنت وبدون أي مفتاح API أو اشتراك.",
                    fontSize = 13.sp,
                    color = c.textSub,
                )
                if (state.serverRunning && state.activeModelId != null) {
                    Spacer(Modifier.height(8.dp))
                    val activeName = LocalModelCatalog.byId(state.activeModelId!!)?.nameEn ?: state.activeModelId!!
                    val backend = state.activeBackendLabel.ifBlank { "On-Device" }
                    Text(
                        "● نشط الآن: $activeName ($backend)",
                        color = Color(0xFF10B981),
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.5.sp,
                    )
                }
                if (!state.error.isNullOrBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(state.error!!, color = Color(0xFFEF4444), fontSize = 13.sp)
                }
            }

            LocalModelCatalog.models.forEach { spec ->
                LocalModelItemCard(
                    spec = spec,
                    downloaded = spec.id in state.downloadedIds,
                    active = state.activeModelId == spec.id && state.serverRunning,
                    loading = state.loadingModelId == spec.id,
                    downloadProgress = if (state.download?.modelId == spec.id) state.download!!.progress else null,
                    downloadBytes = if (state.download?.modelId == spec.id) state.download!!.downloadedBytes else 0L,
                    downloadTotal = if (state.download?.modelId == spec.id) state.download!!.totalBytes else 0L,
                    anyDownloadActive = state.download != null,
                    onDownload = { manager.startDownload(spec) },
                    onCancelDownload = { manager.cancelDownload() },
                    onActivate = {
                        scope.launch {
                            manager.activateModel(spec, settings)
                                .onSuccess {
                                    onAccountChanged()
                                    Toast.makeText(context, "تم تفعيل ${spec.nameEn} محلياً!", Toast.LENGTH_SHORT).show()
                                }
                                .onFailure { err ->
                                    Toast.makeText(context, err.message ?: "فشل التفعيل", Toast.LENGTH_LONG).show()
                                }
                        }
                    },
                    onDelete = {
                        scope.launch {
                            manager.deleteModel(spec)
                            Toast.makeText(context, "تم حذف ملف النموذج", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun LocalModelItemCard(
    spec: LocalModelSpec,
    downloaded: Boolean,
    active: Boolean,
    loading: Boolean,
    downloadProgress: Float?,
    downloadBytes: Long,
    downloadTotal: Long,
    anyDownloadActive: Boolean,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onActivate: () -> Unit,
    onDelete: () -> Unit,
) {
    val c = pu
    NayefCard(highlighted = active) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(spec.nameAr, fontWeight = FontWeight.Bold, fontSize = 15.5.sp, color = c.text, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x220EA5E9))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(spec.sizeLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF0EA5E9))
            }
        }
        Spacer(Modifier.height(4.dp))
        Text("${spec.badgeAr} · ذاكرة مقترحة ${spec.minRamGb}GB+", fontSize = 12.sp, color = c.accentText, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))
        Text(spec.descriptionAr, fontSize = 13.sp, color = c.textSub)

        if (downloadProgress != null) {
            Spacer(Modifier.height(10.dp))
            LinearProgressIndicator(
                progress = { downloadProgress },
                modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(4.dp)),
            )
            Spacer(Modifier.height(4.dp))
            val dlMb = downloadBytes / (1024 * 1024)
            val totMb = if (downloadTotal > 0) downloadTotal / (1024 * 1024) else 0L
            Text(
                if (totMb > 0) "جارٍ التحميل: $dlMb MB / $totMb MB (${(downloadProgress * 100).toInt()}%)" else "جارٍ التحميل: $dlMb MB...",
                fontSize = 12.sp,
                color = c.textSub,
            )
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = onCancelDownload) { Text("إلغاء التحميل") }
        } else {
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!downloaded) {
                    Button(
                        onClick = onDownload,
                        enabled = !anyDownloadActive,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("تحميل (${spec.sizeLabel})")
                    }
                } else {
                    Button(
                        onClick = onActivate,
                        enabled = !loading,
                        shape = RoundedCornerShape(12.dp),
                        colors = if (active) ButtonDefaults.buttonColors(containerColor = Color(0xFF059669)) else ButtonDefaults.buttonColors(),
                    ) {
                        Text(
                            when {
                                loading -> "جارٍ التحميل للذاكرة..."
                                active -> "✓ مُفعّل في نايف"
                                else -> "تفعيل في نايف"
                            },
                        )
                    }
                    OutlinedButton(onClick = onDelete, enabled = !loading, shape = RoundedCornerShape(12.dp)) {
                        Text("حذف")
                    }
                }
            }
        }
    }
}

@Composable
private fun ToggleLine(title: String, sub: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    val c = pu
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.5.sp, color = c.text)
            Text(sub, fontSize = 12.sp, color = c.textSub)
        }
        Switch(checked = checked, onCheckedChange = onChecked)
    }
}

@Composable
private fun NayefCard(highlighted: Boolean = false, content: @Composable () -> Unit) {
    val c = pu
    val borderColor = if (highlighted) Color(0xFF10B981) else c.line
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(c.surface)
            .border(1.dp, borderColor, RoundedCornerShape(18.dp))
            .padding(14.dp),
    ) {
        content()
    }
}

fun openXiaomiAutostart(context: Context) {
    val intents = listOf(
        Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
        Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.powercenter.PowerSettings")),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
    )
    for (intent in intents) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) return
    }
}
