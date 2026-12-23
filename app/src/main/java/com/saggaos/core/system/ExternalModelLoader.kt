/*
 * SaggaOS beta 2.0 — Core System: ExternalModelLoader
 * 2-slot mmap loader + GGUF validation + FD detach + persistent Adreno Vulkan fallback
 * + real HTTP stream cancellation (cancelRun) + Bearer auth + chat_template_kwargs (enableThinking).
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.system

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.system.Os
import com.saggaos.app.ai.LlamaServerBridge
import com.saggaos.app.ai.LlamaServerConfig
import com.saggaos.app.core.NativeProcessRunner
import com.saggaos.app.service.AiEngineRepository
import com.saggaos.app.service.EngineStatus
import com.saggaos.core.settings.SaggaSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

enum class LoaderSlot(val index: Int, val defaultPort: Int) {
    SLOT_1_FIXED(0, 8081),
    SLOT_2_DYNAMIC(1, 8080)
}

sealed interface LLMEvent {
    data class Token(val text: String, val isReasoning: Boolean = false) : LLMEvent
    data class Completed(
        val fullText: String,
        val reasoningText: String = "",
        val tokensPerSecond: Float = 0f,
        val latencyMs: Long = 0L
    ) : LLMEvent
    data class Error(val message: String, val cause: Throwable? = null) : LLMEvent
}

data class LoadedSlotInfo(
    val slot: LoaderSlot,
    val modelKey: String,
    val sourceDisplay: String,
    val filePath: String?,
    val detachedFd: Int?,
    val nCtx: Int,
    val nBatch: Int,
    val useMmap: Boolean,
    val port: Int,
    val apiKey: String = ""
)

data class CompletionMetrics(
    val fullText: String,
    val reasoningText: String = "",
    val tokensPerSecond: Float = 0f,
    val latencyMs: Long = 0L
)

class LlamaAndroid(
    private val context: Context,
    private val contentResolver: ContentResolver = context.contentResolver
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val processRunner = NativeProcessRunner(scope)
    private val slotMutex = Mutex()
    private val settingsRepo = SaggaSettingsRepository.getInstance(context)

    @Volatile
    private var contextLimit: Int = 2

    @Volatile
    private var lastLoadError: String? = null

    private val slotHandles = mutableMapOf<LoaderSlot, NativeProcessRunner.RunningHandle>()
    private val slotInfos = mutableMapOf<LoaderSlot, LoadedSlotInfo>()

    fun setContextLimit(limit: Int) {
        contextLimit = limit.coerceIn(1, 2)
    }

    fun getContextLimit(): Int = contextLimit
    fun getLastLoadError(): String? = lastLoadError
    fun getSlotInfo(slot: LoaderSlot): LoadedSlotInfo? = slotInfos[slot]

    fun validateGgufMagic(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) {
            lastLoadError = "Model file missing or too small: ${file.absolutePath}"
            return false
        }
        return runCatching {
            FileInputStream(file).use { fis ->
                val header = ByteArray(4)
                val read = fis.read(header)
                val valid = read == 4 && header.contentEquals(GGUF_MAGIC)
                if (!valid) lastLoadError = "Invalid GGUF magic header in ${file.name}"
                valid
            }
        }.getOrElse { err ->
            lastLoadError = "GGUF header read failed: ${err.message}"
            false
        }
    }

    fun validateGgufMagic(uri: Uri): Boolean {
        return runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
                val header = ByteArray(4)
                val read = input.read(header)
                val valid = read == 4 && header.contentEquals(GGUF_MAGIC)
                if (!valid) lastLoadError = "Invalid GGUF magic header for URI $uri"
                valid
            } ?: run {
                lastLoadError = "Unable to open InputStream for $uri"
                false
            }
        }.getOrElse { err ->
            lastLoadError = "GGUF URI header read failed: ${err.message}"
            false
        }
    }

    suspend fun releaseSlot(slot: LoaderSlot) = slotMutex.withLock {
        val existing = slotInfos[slot]
        if (existing != null) {
            LlamaServerBridge.requestUnload(
                LlamaServerConfig(
                    modelPath = existing.filePath.orEmpty(),
                    port = existing.port,
                    apiKey = existing.apiKey
                )
            )
        }
        releaseSlotLocked(slot)
    }

    private fun releaseSlotLocked(slot: LoaderSlot) {
        slotHandles.remove(slot)?.let { handle -> processRunner.terminate(handle) }
        slotInfos.remove(slot)?.detachedFd?.let { fd ->
            runCatching { Os.close(java.io.FileDescriptor().apply { setIntFd(fd) }) }
        }
    }

    suspend fun loadFromFile(
        slot: LoaderSlot,
        modelKey: String,
        modelFile: File,
        nCtx: Int = 4096,
        nBatch: Int = DEFAULT_N_BATCH,
        threads: Int = 6,
        gpuLayers: Int = 0,
        useMmap: Boolean = true
    ): Result<LoadedSlotInfo> = withContext(Dispatchers.IO) {
        slotMutex.withLock {
            if (slot.index >= contextLimit) {
                val err = "Slot ${slot.name} exceeds llamaContextLimit=$contextLimit"
                lastLoadError = err
                return@withContext Result.failure(IllegalStateException(err))
            }

            if (!validateGgufMagic(modelFile)) {
                return@withContext Result.failure(IllegalArgumentException(lastLoadError ?: "Invalid GGUF file"))
            }

            val existing = slotInfos[slot]
            if (existing != null && existing.filePath == modelFile.absolutePath) {
                val cfg = LlamaServerConfig(modelPath = modelFile.absolutePath, port = existing.port, apiKey = existing.apiKey)
                if (LlamaServerBridge.checkHealth(cfg)) {
                    return@withContext Result.success(existing)
                }
            }

            releaseSlotLocked(slot)

            val primaryState = AiEngineRepository.state.value
            if (slot == LoaderSlot.SLOT_2_DYNAMIC &&
                primaryState.status == EngineStatus.ONLINE &&
                primaryState.config.modelPath == modelFile.absolutePath
            ) {
                val info = LoadedSlotInfo(
                    slot = slot,
                    modelKey = modelKey,
                    sourceDisplay = modelFile.name,
                    filePath = modelFile.absolutePath,
                    detachedFd = null,
                    nCtx = primaryState.config.contextSize,
                    nBatch = nBatch,
                    useMmap = useMmap,
                    port = primaryState.config.port,
                    apiKey = primaryState.config.apiKey
                )
                slotInfos[slot] = info
                lastLoadError = null
                return@withContext Result.success(info)
            }

            if (!LlamaServerBridge.isBinaryAvailable(context)) {
                val err = "libllama_server.so not found in nativeLibraryDir"
                lastLoadError = err
                return@withContext Result.failure(IllegalStateException(err))
            }

            val effectiveGpu = if (settingsRepo.isAdrenoVulkanFallbackEnabledBlocking()) 0 else gpuLayers
            val token = LlamaServerConfig.generateEphemeralToken()
            val config = LlamaServerConfig(
                modelPath = modelFile.absolutePath,
                gpuLayers = effectiveGpu,
                contextSize = nCtx,
                threads = threads,
                port = slot.defaultPort,
                apiKey = token
            )

            val command = LlamaServerBridge.buildCommand(context, config).toMutableList().apply {
                add("--batch-size")
                add(nBatch.toString())
                if (!useMmap) add("--no-mmap")
            }
            val env = LlamaServerBridge.buildEnv(context, config)

            var exitFailure: String? = null
            val handle = runCatching {
                processRunner.launch(
                    command = command,
                    envVars = env,
                    workingDir = context.filesDir,
                    tag = "SLOT${slot.index + 1}",
                    onLine = { line -> SaggaForegroundService.log("[SLOT${slot.index + 1}] $line") },
                    onExit = { code -> if (code != 0) exitFailure = "Slot ${slot.index + 1} exited with code $code" }
                )
            }.getOrElse { err ->
                lastLoadError = "Failed to spawn slot ${slot.index + 1}: ${err.message}"
                return@withContext Result.failure(err)
            }

            slotHandles[slot] = handle

            var ready = false
            for (attempt in 0 until 40) {
                if (exitFailure != null) break
                if (LlamaServerBridge.checkHealth(config)) {
                    ready = true
                    break
                }
                delay(500L)
            }

            if (!ready) {
                releaseSlotLocked(slot)
                val err = exitFailure ?: "Timed out waiting for slot ${slot.index + 1} (${modelFile.name}) to boot"
                lastLoadError = err
                return@withContext Result.failure(IllegalStateException(err))
            }

            val info = LoadedSlotInfo(
                slot = slot,
                modelKey = modelKey,
                sourceDisplay = modelFile.name,
                filePath = modelFile.absolutePath,
                detachedFd = null,
                nCtx = nCtx,
                nBatch = nBatch,
                useMmap = useMmap,
                port = slot.defaultPort,
                apiKey = token
            )
            slotInfos[slot] = info
            lastLoadError = null
            SaggaForegroundService.log("[LOADER] Loaded $modelKey into ${slot.name} (mmap=$useMmap, n_batch=$nBatch, gpu=$effectiveGpu)")
            Result.success(info)
        }
    }

    suspend fun loadFromContentUri(
        slot: LoaderSlot,
        modelKey: String,
        uri: Uri,
        nCtx: Int = 4096,
        nBatch: Int = DEFAULT_N_BATCH,
        threads: Int = 6,
        gpuLayers: Int = 0
    ): Result<LoadedSlotInfo> = withContext(Dispatchers.IO) {
        if (!validateGgufMagic(uri)) {
            return@withContext Result.failure(IllegalArgumentException(lastLoadError ?: "Invalid GGUF URI"))
        }

        val detachedFd = runCatching {
            contentResolver.openFileDescriptor(uri, "r")?.detachFd()
        }.getOrNull()

        if (detachedFd == null || detachedFd < 0) {
            val err = "Failed to openFileDescriptor(\"r\")?.detachFd() for $uri"
            lastLoadError = err
            return@withContext Result.failure(IllegalStateException(err))
        }

        val procFdPath = File("/proc/self/fd/$detachedFd")
        val result = loadFromFile(
            slot = slot,
            modelKey = modelKey,
            modelFile = procFdPath,
            nCtx = nCtx,
            nBatch = nBatch,
            threads = threads,
            gpuLayers = gpuLayers,
            useMmap = true
        )

        if (result.isFailure) {
            runCatching { Os.close(java.io.FileDescriptor().apply { setIntFd(detachedFd) }) }
            return@withContext result
        }

        val loaded = result.getOrThrow().copy(
            sourceDisplay = uri.lastPathSegment ?: modelKey,
            detachedFd = detachedFd
        )
        slotMutex.withLock { slotInfos[slot] = loaded }
        Result.success(loaded)
    }

    private fun java.io.FileDescriptor.setIntFd(fd: Int) {
        val field = java.io.FileDescriptor::class.java.getDeclaredField("descriptor")
        field.isAccessible = true
        field.setInt(this, fd)
    }

    companion object {
        val GGUF_MAGIC: ByteArray = byteArrayOf(0x47, 0x47, 0x55, 0x46)
        const val DEFAULT_N_BATCH = 512
    }
}

class ExternalModelLoader(private val context: Context) {

    val llamaAndroid = LlamaAndroid(context, context.contentResolver).apply {
        setContextLimit(2)
    }

    private val _slot1State = MutableStateFlow<LoadedSlotInfo?>(null)
    val slot1State: StateFlow<LoadedSlotInfo?> = _slot1State.asStateFlow()

    private val _slot2State = MutableStateFlow<LoadedSlotInfo?>(null)
    val slot2State: StateFlow<LoadedSlotInfo?> = _slot2State.asStateFlow()

    private val activeConnections = ConcurrentHashMap<String, HttpURLConnection>()

    fun getLastLoadError(): String? = llamaAndroid.getLastLoadError()

    suspend fun loadSlot(
        slot: LoaderSlot,
        modelKey: String,
        modelFile: File,
        nCtx: Int = 4096,
        threads: Int = 6,
        gpuLayers: Int = 0
    ): Result<LoadedSlotInfo> {
        val res = llamaAndroid.loadFromFile(
            slot = slot,
            modelKey = modelKey,
            modelFile = modelFile,
            nCtx = nCtx,
            nBatch = LlamaAndroid.DEFAULT_N_BATCH,
            threads = threads,
            gpuLayers = gpuLayers,
            useMmap = true
        )
        if (res.isSuccess) updateSlotFlow(slot, res.getOrNull())
        return res
    }

    suspend fun loadSlotFromUri(
        slot: LoaderSlot,
        modelKey: String,
        uri: Uri,
        nCtx: Int = 4096,
        threads: Int = 6,
        gpuLayers: Int = 0
    ): Result<LoadedSlotInfo> {
        val res = llamaAndroid.loadFromContentUri(
            slot = slot,
            modelKey = modelKey,
            uri = uri,
            nCtx = nCtx,
            nBatch = LlamaAndroid.DEFAULT_N_BATCH,
            threads = threads,
            gpuLayers = gpuLayers
        )
        if (res.isSuccess) updateSlotFlow(slot, res.getOrNull())
        return res
    }

    suspend fun releaseSlot(slot: LoaderSlot) {
        llamaAndroid.releaseSlot(slot)
        updateSlotFlow(slot, null)
    }

    suspend fun unloadAllSlots() {
        releaseSlot(LoaderSlot.SLOT_1_FIXED)
        releaseSlot(LoaderSlot.SLOT_2_DYNAMIC)
    }

    /**
     * Immediately aborts the active HTTP stream associated with [runId] (Open WebUI cancelRun).
     */
    fun cancelActiveRequest(runId: String) {
        activeConnections.remove(runId)?.let { conn ->
            runCatching { conn.disconnect() }
        }
    }

    private data class EndpointTarget(val port: Int, val apiKey: String)

    private fun resolveTarget(slot: LoaderSlot): EndpointTarget? {
        llamaAndroid.getSlotInfo(slot)?.let { return EndpointTarget(it.port, it.apiKey) }
        val primary = AiEngineRepository.state.value
        if (primary.status == EngineStatus.ONLINE) {
            return EndpointTarget(primary.config.port, primary.config.apiKey)
        }
        return null
    }

    fun resolveActivePort(slot: LoaderSlot): Int? = resolveTarget(slot)?.port

    fun isSlotReady(slot: LoaderSlot): Boolean = resolveTarget(slot) != null

    fun generate(
        slot: LoaderSlot,
        systemPrompt: String,
        userPrompt: String,
        temperature: Float = 0.4f,
        topP: Float = 0.9f,
        maxTokens: Int = 512,
        enableThinking: Boolean = false,
        runId: String? = null
    ): Flow<LLMEvent> = flow {
        val target = resolveTarget(slot)
        if (target == null) {
            val detail = getLastLoadError() ?: "No GGUF model loaded in ${slot.name}"
            emit(LLMEvent.Error(detail))
            return@flow
        }

        val startMs = System.currentTimeMillis()
        val endpoint = "http://127.0.0.1:${target.port}/v1/chat/completions"
        val messages = JSONArray().apply {
            if (systemPrompt.isNotBlank()) {
                put(JSONObject().apply {
                    put("role", "system")
                    put("content", systemPrompt)
                })
            }
            put(JSONObject().apply {
                put("role", "user")
                put("content", userPrompt)
            })
        }

        val body = JSONObject().apply {
            put("model", "sagga-slot-${slot.index + 1}")
            put("messages", messages)
            put("stream", true)
            put("temperature", temperature.toDouble())
            put("top_p", topP.toDouble())
            put("max_tokens", maxTokens)
            put("chat_template_kwargs", JSONObject().apply {
                put("enable_thinking", enableThinking)
            })
        }.toString()

        val contentBuf = StringBuilder()
        val reasoningBuf = StringBuilder()
        var tokenCount = 0
        var conn: HttpURLConnection? = null

        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5_000
                readTimeout = 90_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                if (target.apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${target.apiKey}")
                }
            }
            if (runId != null) {
                activeConnections[runId] = conn
            }

            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { writer ->
                writer.write(body)
                writer.flush()
            }

            val status = conn.responseCode
            if (status !in 200..299) {
                val errBody = runCatching { conn.errorStream?.bufferedReader()?.readText().orEmpty() }.getOrDefault("")
                emit(LLMEvent.Error("LLM slot HTTP $status: $errBody".trim()))
                return@flow
            }

            BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    val trimmed = line.trim()
                    if (trimmed.startsWith("data:")) {
                        val payload = trimmed.removePrefix("data:").trim()
                        if (payload == "[DONE]") break
                        val parsed = extractDelta(payload)
                        if (parsed.reasoning.isNotEmpty()) {
                            tokenCount++
                            reasoningBuf.append(parsed.reasoning)
                            emit(LLMEvent.Token(parsed.reasoning, isReasoning = true))
                        }
                        if (parsed.content.isNotEmpty()) {
                            tokenCount++
                            contentBuf.append(parsed.content)
                            emit(LLMEvent.Token(parsed.content, isReasoning = false))
                        }
                    }
                    line = reader.readLine()
                }
            }

            val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            val tps = if (tokenCount > 0) (tokenCount * 1000f) / latency.toFloat() else 0f
            if (tps > 0f) {
                AiEngineRepository.updateState { it.copy(tokensPerSecond = tps) }
            }
            emit(
                LLMEvent.Completed(
                    fullText = contentBuf.toString(),
                    reasoningText = reasoningBuf.toString(),
                    tokensPerSecond = tps,
                    latencyMs = latency
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val detail = getLastLoadError()?.let { "$it | ${e.message}" } ?: (e.message ?: e.javaClass.simpleName)
            emit(LLMEvent.Error(detail, e))
        } finally {
            if (runId != null) activeConnections.remove(runId)
            conn?.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    suspend fun complete(
        slot: LoaderSlot,
        systemPrompt: String,
        userPrompt: String,
        temperature: Float = 0.4f,
        topP: Float = 0.9f,
        maxTokens: Int = 512,
        enableThinking: Boolean = false,
        runId: String? = null,
        onToken: (suspend (String) -> Unit)? = null
    ): Result<String> {
        return completeWithMetrics(
            slot = slot,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            temperature = temperature,
            topP = topP,
            maxTokens = maxTokens,
            enableThinking = enableThinking,
            runId = runId,
            onDelta = { text, isReasoning ->
                if (!isReasoning) onToken?.invoke(text)
            }
        ).map { it.fullText }
    }

    suspend fun completeWithMetrics(
        slot: LoaderSlot,
        systemPrompt: String,
        userPrompt: String,
        temperature: Float = 0.4f,
        topP: Float = 0.9f,
        maxTokens: Int = 512,
        enableThinking: Boolean = false,
        runId: String? = null,
        onDelta: (suspend (text: String, isReasoning: Boolean) -> Unit)? = null
    ): Result<CompletionMetrics> {
        var finalMetrics: CompletionMetrics? = null
        var error: LLMEvent.Error? = null

        generate(
            slot = slot,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            temperature = temperature,
            topP = topP,
            maxTokens = maxTokens,
            enableThinking = enableThinking,
            runId = runId
        ).collect { event ->
            when (event) {
                is LLMEvent.Token -> onDelta?.invoke(event.text, event.isReasoning)
                is LLMEvent.Completed -> {
                    finalMetrics = CompletionMetrics(
                        fullText = event.fullText,
                        reasoningText = event.reasoningText,
                        tokensPerSecond = event.tokensPerSecond,
                        latencyMs = event.latencyMs
                    )
                }
                is LLMEvent.Error -> error = event
            }
        }

        val err = error
        val metrics = finalMetrics
        return if (err != null && (metrics == null || (metrics.fullText.isEmpty() && metrics.reasoningText.isEmpty()))) {
            Result.failure(err.cause ?: IllegalStateException(err.message))
        } else {
            Result.success(metrics ?: CompletionMetrics(""))
        }
    }

    private fun updateSlotFlow(slot: LoaderSlot, info: LoadedSlotInfo?) {
        when (slot) {
            LoaderSlot.SLOT_1_FIXED -> _slot1State.value = info
            LoaderSlot.SLOT_2_DYNAMIC -> _slot2State.value = info
        }
    }

    private data class ParsedDelta(val content: String, val reasoning: String)

    private fun extractDelta(jsonLine: String): ParsedDelta {
        return runCatching {
            val root = JSONObject(jsonLine)
            val choices = root.optJSONArray("choices") ?: return ParsedDelta("", "")
            if (choices.length() == 0) return ParsedDelta("", "")
            val choice = choices.getJSONObject(0)
            val delta = choice.optJSONObject("delta")
            if (delta != null) {
                val content = if (!delta.isNull("content")) delta.optString("content", "") else ""
                val reasoning = when {
                    !delta.isNull("reasoning_content") -> delta.optString("reasoning_content", "")
                    !delta.isNull("reasoning") -> delta.optString("reasoning", "")
                    else -> ""
                }
                ParsedDelta(content, reasoning)
            } else {
                val msg = choice.optJSONObject("message")
                ParsedDelta(
                    content = msg?.optString("content", "").orEmpty(),
                    reasoning = msg?.optString("reasoning_content", "").orEmpty()
                )
            }
        }.getOrDefault(ParsedDelta("", ""))
    }
}
