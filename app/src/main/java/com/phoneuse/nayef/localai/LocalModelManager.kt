package com.phoneuse.nayef.localai

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.phoneuse.app.AuthMode
import com.phoneuse.app.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class DownloadState(
    val modelId: String,
    val downloadedBytes: Long,
    val totalBytes: Long,
) {
    val progress: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
}

data class LocalAiUiState(
    val downloadedIds: Set<String> = emptySet(),
    val activeModelId: String? = null,
    val activeBackendLabel: String = "",
    val loadingModelId: String? = null,
    val download: DownloadState? = null,
    val error: String? = null,
    val serverRunning: Boolean = false,
)

/**
 * Manages on-device .litertlm model downloads, single-threaded LiteRT-LM Engine lifecycle,
 * and automatic 1-tap registration with Nayef Lite's OpenAI-compatible local server.
 */
class LocalModelManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val modelsDir = File(appContext.filesDir, "nayef-models").apply { mkdirs() }
    private val cacheDir = File(appContext.cacheDir, "litertlm-cache").apply { mkdirs() }
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // LiteRT-LM requires one single-thread executor to own Engine initialization, inference, and close.
    private val engineDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nayef-litertlm").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engineMutex = Mutex()

    private val downloadHttp = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private var engine: Engine? = null
    private var loadedModelId: String? = null
    private var downloadJob: Job? = null

    private val server = LocalOpenAiServer(
        port = LocalOpenAiServer.PORT,
        activeModelId = { loadedModelId ?: _state.value.activeModelId ?: LocalModelCatalog.models.first().id },
        listedModelIds = {
            val dl = scanDownloadedIds()
            if (dl.isNotEmpty()) dl.toList() else listOfNotNull(loadedModelId)
        },
        generateStream = { systemPrompt, userPrompt, onDelta ->
            generateWithLoadedEngine(systemPrompt, userPrompt, onDelta)
        },
    )

    private val _state = MutableStateFlow(
        LocalAiUiState(
            downloadedIds = scanDownloadedIds(),
            activeModelId = prefs.getString(KEY_ACTIVE_MODEL, null),
        ),
    )
    val state: StateFlow<LocalAiUiState> = _state.asStateFlow()

    fun modelFile(spec: LocalModelSpec): File = File(modelsDir, spec.fileName)

    fun refreshDownloaded() {
        _state.value = _state.value.copy(downloadedIds = scanDownloadedIds())
    }

    private fun scanDownloadedIds(): Set<String> =
        LocalModelCatalog.models.filter { f ->
            val file = modelFile(f)
            file.exists() && file.length() > 10 * 1024 * 1024L
        }.map { it.id }.toSet()

    fun startDownload(spec: LocalModelSpec) {
        if (downloadJob?.isActive == true) return
        _state.value = _state.value.copy(error = null, download = DownloadState(spec.id, 0L, 0L))
        downloadJob = managerScope.launch {
            val target = modelFile(spec)
            val tmp = File(modelsDir, "${spec.fileName}.part")
            try {
                val request = Request.Builder().url(spec.downloadUrl).build()
                downloadHttp.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        error("فشل التحميل (HTTP ${response.code})")
                    }
                    val body = response.body ?: error("استجابة فارغة من الخادم")
                    val total = body.contentLength()
                    var written = 0L
                    var lastEmit = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(tmp).use { out ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                written += read
                                val now = System.currentTimeMillis()
                                if (now - lastEmit >= 200L) {
                                    lastEmit = now
                                    _state.value = _state.value.copy(download = DownloadState(spec.id, written, total))
                                }
                            }
                            out.flush()
                        }
                    }
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                    _state.value = _state.value.copy(
                        downloadedIds = scanDownloadedIds(),
                        download = null,
                        error = null,
                    )
                }
            } catch (e: CancellationException) {
                tmp.delete()
                _state.value = _state.value.copy(download = null)
                throw e
            } catch (e: Exception) {
                tmp.delete()
                Log.w(TAG, "Model download failed for ${spec.id}", e)
                _state.value = _state.value.copy(
                    download = null,
                    error = e.message ?: "تعذّر تحميل النموذج",
                )
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _state.value = _state.value.copy(download = null)
    }

    suspend fun deleteModel(spec: LocalModelSpec) {
        if (loadedModelId == spec.id) {
            unloadEngine()
        }
        withContext(Dispatchers.IO) {
            modelFile(spec).delete()
            File(modelsDir, "${spec.fileName}.part").delete()
        }
        if (prefs.getString(KEY_ACTIVE_MODEL, null) == spec.id) {
            prefs.edit().remove(KEY_ACTIVE_MODEL).apply()
        }
        _state.value = _state.value.copy(
            downloadedIds = scanDownloadedIds(),
            activeModelId = if (_state.value.activeModelId == spec.id) null else _state.value.activeModelId,
        )
    }

    /** Loads [spec] into LiteRT-LM (GPU -> CPU fallback), starts localhost server, and activates it in SettingsStore. */
    suspend fun activateModel(spec: LocalModelSpec, settings: SettingsStore): Result<Unit> = runCatching {
        val file = modelFile(spec)
        require(file.exists() && file.length() > 10 * 1024 * 1024L) {
            "يرجى تحميل النموذج أولاً قبل التفعيل"
        }
        _state.value = _state.value.copy(loadingModelId = spec.id, error = null)
        try {
            val backendUsed = loadEngine(spec, file)
            val started = server.ensureStarted()
            require(started) { "تعذّر تشغيل الخادم المحلي على المنفذ ${LocalOpenAiServer.PORT}" }
            prefs.edit().putString(KEY_ACTIVE_MODEL, spec.id).apply()

            settings.saveCompatibleServer(server.baseUrl, "")
            settings.rememberListedModels(AuthMode.COMPATIBLE, scanDownloadedIds().toList(), server.baseUrl)
            settings.setModel(spec.id, AuthMode.COMPATIBLE)
            settings.setAuthMode(AuthMode.COMPATIBLE)

            _state.value = _state.value.copy(
                activeModelId = spec.id,
                activeBackendLabel = backendUsed,
                loadingModelId = null,
                serverRunning = true,
                error = null,
            )
        } catch (e: Exception) {
            _state.value = _state.value.copy(
                loadingModelId = null,
                error = e.message ?: "فشل تشغيل النموذج المحلي",
            )
            throw e
        }
    }

    /** Ensures local server is running if user previously selected a local model. */
    fun restoreServerIfNeeded() {
        val savedId = prefs.getString(KEY_ACTIVE_MODEL, null) ?: return
        val spec = LocalModelCatalog.byId(savedId) ?: return
        val file = modelFile(spec)
        if (file.exists() && file.length() > 10 * 1024 * 1024L) {
            if (server.ensureStarted()) {
                _state.value = _state.value.copy(serverRunning = true, activeModelId = savedId)
            }
        }
    }

    private suspend fun loadEngine(spec: LocalModelSpec, file: File): String = engineMutex.withLock {
        if (loadedModelId == spec.id && engine != null) {
            return@withLock _state.value.activeBackendLabel.ifBlank { "LiteRT-LM" }
        }
        withContext(engineDispatcher) {
            closeEngineUnlocked()
            val backends = if (spec.preferGpu) listOf("GPU" to Backend.GPU(), "CPU" to Backend.CPU()) else listOf("CPU" to Backend.CPU())
            var lastError: Throwable? = null
            for ((label, backend) in backends) {
                try {
                    val candidate = Engine(
                        EngineConfig(
                            modelPath = file.absolutePath,
                            backend = backend,
                            cacheDir = cacheDir.absolutePath,
                        ),
                    )
                    candidate.initialize()
                    engine = candidate
                    loadedModelId = spec.id
                    return@withContext label
                } catch (t: Throwable) {
                    lastError = t
                    Log.w(TAG, "LiteRT-LM init failed on $label for ${spec.id}, trying fallback", t)
                }
            }
            throw (lastError ?: IllegalStateException("تعذّر تهيئة محرك LiteRT-LM"))
        }
    }

    private suspend fun unloadEngine() = engineMutex.withLock {
        withContext(engineDispatcher) { closeEngineUnlocked() }
    }

    private fun closeEngineUnlocked() {
        val current = engine
        engine = null
        loadedModelId = null
        if (current != null) {
            runCatching { current.close() }.onFailure { Log.w(TAG, "Engine close failed", it) }
        }
    }

    private suspend fun generateWithLoadedEngine(
        systemPrompt: String?,
        userPrompt: String,
        onDelta: (String) -> Unit,
    ) = engineMutex.withLock {
        val activeSpec = LocalModelCatalog.byId(_state.value.activeModelId.orEmpty())
            ?: LocalModelCatalog.models.firstOrNull { modelFile(it).exists() }
            ?: error("لا يوجد نموذج محلي محمّل")

        withContext(engineDispatcher) {
            if (engine == null || loadedModelId != activeSpec.id) {
                val file = modelFile(activeSpec)
                require(file.exists()) { "ملف النموذج غير موجود" }
                closeEngineUnlocked()
                val backends = if (activeSpec.preferGpu) listOf("GPU" to Backend.GPU(), "CPU" to Backend.CPU()) else listOf("CPU" to Backend.CPU())
                var initialized = false
                var lastErr: Throwable? = null
                for ((label, backend) in backends) {
                    try {
                        val candidate = Engine(
                            EngineConfig(
                                modelPath = file.absolutePath,
                                backend = backend,
                                cacheDir = cacheDir.absolutePath,
                            ),
                        )
                        candidate.initialize()
                        engine = candidate
                        loadedModelId = activeSpec.id
                        _state.value = _state.value.copy(activeBackendLabel = label)
                        initialized = true
                        break
                    } catch (t: Throwable) {
                        lastErr = t
                    }
                }
                if (!initialized) throw (lastErr ?: IllegalStateException("فشل تحميل النموذج"))
            }

            val eng = engine ?: error("المحرك غير جاهز")
            val convConfig = ConversationConfig(
                systemInstruction = systemPrompt?.takeIf { it.isNotBlank() }?.let {
                    Contents.of(listOf(Content.Text(it)))
                },
                samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.7),
            )
            val conv = eng.createConversation(convConfig)
            try {
                conv.sendMessageAsync(userPrompt).collect { msg ->
                    val chunk = msg.toString()
                    if (chunk.isNotEmpty()) onDelta(chunk)
                }
            } finally {
                runCatching { conv.close() }
            }
        }
    }

    companion object {
        private const val TAG = "LocalModelManager"
        private const val PREFS = "nayef_lite_local_ai"
        private const val KEY_ACTIVE_MODEL = "active_model_id"

        @Volatile
        private var instance: LocalModelManager? = null

        fun get(context: Context): LocalModelManager =
            instance ?: synchronized(this) {
                instance ?: LocalModelManager(context).also { instance = it }
            }
    }
}
