/*
 * SaggaOS beta 2.0 — Core System: ExternalModelLoader
 * Architecture based on ljcamargo/kotlinllamacpp (2-slot mmap loader + GGUF validation + FD detach)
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

enum class LoaderSlot(val index: Int, val defaultPort: Int) {
    SLOT_1_FIXED(0, 8081),
    SLOT_2_DYNAMIC(1, 8080)
}

sealed interface LLMEvent {
    data class Token(val text: String) : LLMEvent
    data class Completed(val fullText: String) : LLMEvent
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
    val port: Int
)

/**
 * Lightweight Kotlin-native 2-slot runtime controller inspired by ljcamargo/kotlinllamacpp.
 * Enforces llamaContextLimit = 2 (Slot 1 fixed + Slot 2 dynamic), validates GGUF magic bytes
 * (0x47, 0x47, 0x55, 0x46), supports SAF content:// via openFileDescriptor("r")?.detachFd()
 * with use_mmap = true and n_batch = 512, and cleanly releases slots prior to swap.
 */
class LlamaAndroid(
    private val context: Context,
    private val contentResolver: ContentResolver = context.contentResolver
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val processRunner = NativeProcessRunner(scope)
    private val slotMutex = Mutex()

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

    /**
     * Validates the 4-byte GGUF magic header ('G', 'G', 'U', 'F' = 0x47 0x47 0x55 0x46).
     */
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
                if (!valid) {
                    lastLoadError = "Invalid GGUF magic header in ${file.name}"
                }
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
                if (!valid) {
                    lastLoadError = "Invalid GGUF magic header for URI $uri"
                }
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
        releaseSlotLocked(slot)
    }

    private fun releaseSlotLocked(slot: LoaderSlot) {
        slotHandles.remove(slot)?.let { handle ->
            processRunner.terminate(handle)
        }
        slotInfos.remove(slot)?.detachedFd?.let { fd ->
            runCatching { Os.close(java.io.FileDescriptor().apply { setIntFd(fd) }) }
        }
    }

    /**
     * Loads a local file path into [slot] after cleanly unloading any previous resident.
     */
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

            // If exact same model is already active and healthy in this slot, keep it (0 ms swap)
            val existing = slotInfos[slot]
            if (existing != null && existing.filePath == modelFile.absolutePath) {
                val cfg = LlamaServerConfig(
                    modelPath = modelFile.absolutePath,
                    port = existing.port
                )
                if (LlamaServerBridge.checkHealth(cfg)) {
                    return@withContext Result.success(existing)
                }
            }

            // Release previous model before loading new one
            releaseSlotLocked(slot)

            // If user already booted this model on the primary AiEngineService port 8080, attach cleanly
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
                    port = primaryState.config.port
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

            val config = LlamaServerConfig(
                modelPath = modelFile.absolutePath,
                gpuLayers = gpuLayers,
                contextSize = nCtx,
                threads = threads,
                port = slot.defaultPort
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
                    onLine = { line ->
                        SaggaForegroundService.log("[SLOT${slot.index + 1}] $line")
                    },
                    onExit = { code ->
                        if (code != 0) exitFailure = "Slot ${slot.index + 1} exited with code $code"
                    }
                )
            }.getOrElse { err ->
                lastLoadError = "Failed to spawn slot ${slot.index + 1}: ${err.message}"
                return@withContext Result.failure(err)
            }

            slotHandles[slot] = handle

            // Wait up to 20s for /health ready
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
                port = slot.defaultPort
            )
            slotInfos[slot] = info
            lastLoadError = null
            SaggaForegroundService.log("[LOADER] Loaded $modelKey into ${slot.name} (mmap=$useMmap, n_batch=$nBatch)")
            Result.success(info)
        }
    }

    /**
     * Opens an external SAF content:// URI via openFileDescriptor("r")?.detachFd(),
     * validates the GGUF magic header, and loads via /proc/self/fd/<fd> with use_mmap=true.
     */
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
        slotMutex.withLock {
            slotInfos[slot] = loaded
        }
        Result.success(loaded)
    }

    private fun java.io.FileDescriptor.setIntFd(fd: Int) {
        val field = java.io.FileDescriptor::class.java.getDeclaredField("descriptor")
        field.isAccessible = true
        field.setInt(this, fd)
    }

    companion object {
        val GGUF_MAGIC: ByteArray = byteArrayOf(0x47, 0x47, 0x55, 0x46) // "GGUF"
        const val DEFAULT_N_BATCH = 512
    }
}

/**
 * High-level 2-slot external model loader facade for saggaOS beta 2.0.
 * Manages Slot 1 (fixed Qwen 2.5 0.5B) and Slot 2 (dynamic Gemma 3 4B / Qwen 3 1.7B),
 * streaming LLMEvent tokens and propagating errors cleanly so coroutines never hang.
 */
class ExternalModelLoader(private val context: Context) {

    val llamaAndroid = LlamaAndroid(context, context.contentResolver).apply {
        setContextLimit(2)
    }

    private val _slot1State = MutableStateFlow<LoadedSlotInfo?>(null)
    val slot1State: StateFlow<LoadedSlotInfo?> = _slot1State.asStateFlow()

    private val _slot2State = MutableStateFlow<LoadedSlotInfo?>(null)
    val slot2State: StateFlow<LoadedSlotInfo?> = _slot2State.asStateFlow()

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
        if (res.isSuccess) {
            updateSlotFlow(slot, res.getOrNull())
        }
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
        if (res.isSuccess) {
            updateSlotFlow(slot, res.getOrNull())
        }
        return res
    }

    suspend fun releaseSlot(slot: LoaderSlot) {
        llamaAndroid.releaseSlot(slot)
        updateSlotFlow(slot, null)
    }

    /**
     * Resolves an active inference port for [slot], falling back to the primary
     * AiEngineService port (8080) if already online so single-model setups work seamlessly.
     */
    fun resolveActivePort(slot: LoaderSlot): Int? {
        llamaAndroid.getSlotInfo(slot)?.let { return it.port }
        val primary = AiEngineRepository.state.value
        if (primary.status == EngineStatus.ONLINE) {
            return primary.config.port
        }
        return null
    }

    fun isSlotReady(slot: LoaderSlot): Boolean = resolveActivePort(slot) != null

    /**
     * Streams a chat completion from [slot], emitting [LLMEvent.Token], [LLMEvent.Completed],
     * or [LLMEvent.Error] (with getLastLoadError() details) so callers never hang.
     */
    fun generate(
        slot: LoaderSlot,
        systemPrompt: String,
        userPrompt: String,
        temperature: Float = 0.4f,
        maxTokens: Int = 512
    ): Flow<LLMEvent> = flow {
        val port = resolveActivePort(slot)
        if (port == null) {
            val detail = getLastLoadError() ?: "No GGUF model loaded in ${slot.name}"
            emit(LLMEvent.Error(detail))
            return@flow
        }

        val endpoint = "http://127.0.0.1:$port/v1/chat/completions"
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
            put("max_tokens", maxTokens)
        }.toString()

        val buffer = StringBuilder()
        var conn: HttpURLConnection? = null

        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5_000
                readTimeout = 90_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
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
                        val token = extractToken(payload)
                        if (token.isNotEmpty()) {
                            buffer.append(token)
                            emit(LLMEvent.Token(token))
                        }
                    }
                    line = reader.readLine()
                }
            }

            emit(LLMEvent.Completed(buffer.toString()))
        } catch (e: Exception) {
            val detail = getLastLoadError()?.let { "$it | ${e.message}" } ?: (e.message ?: e.javaClass.simpleName)
            emit(LLMEvent.Error(detail, e))
        } finally {
            conn?.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Convenience one-shot completion that collects [generate] and returns Result<String>.
     */
    suspend fun complete(
        slot: LoaderSlot,
        systemPrompt: String,
        userPrompt: String,
        temperature: Float = 0.4f,
        maxTokens: Int = 512,
        onToken: (suspend (String) -> Unit)? = null
    ): Result<String> {
        var finalText = ""
        var error: LLMEvent.Error? = null

        generate(slot, systemPrompt, userPrompt, temperature, maxTokens).collect { event ->
            when (event) {
                is LLMEvent.Token -> onToken?.invoke(event.text)
                is LLMEvent.Completed -> finalText = event.fullText
                is LLMEvent.Error -> error = event
            }
        }

        val err = error
        return if (err != null && finalText.isEmpty()) {
            Result.failure(err.cause ?: IllegalStateException(err.message))
        } else {
            Result.success(finalText)
        }
    }

    private fun updateSlotFlow(slot: LoaderSlot, info: LoadedSlotInfo?) {
        when (slot) {
            LoaderSlot.SLOT_1_FIXED -> _slot1State.value = info
            LoaderSlot.SLOT_2_DYNAMIC -> _slot2State.value = info
        }
    }

    private fun extractToken(jsonLine: String): String {
        return runCatching {
            val root = JSONObject(jsonLine)
            val choices = root.optJSONArray("choices") ?: return ""
            if (choices.length() == 0) return ""
            val choice = choices.getJSONObject(0)
            val delta = choice.optJSONObject("delta")
            if (delta != null && !delta.isNull("content")) {
                delta.optString("content", "")
            } else {
                choice.optJSONObject("message")?.optString("content", "").orEmpty()
            }
        }.getOrDefault("")
    }
}
