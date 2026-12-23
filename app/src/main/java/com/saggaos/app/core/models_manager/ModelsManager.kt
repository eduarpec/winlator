/*
 * SaggaOS beta 2.0 — Private Local Models Manager & Hugging Face Direct Downloader
 * Supports ModelFamily.FALLBACK (sagga_models/fallback/) with SHA-256 verification & zero APK bloat.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core.models_manager

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.saggaos.app.core.PosixFileUtils
import com.saggaos.app.service.AiEngineRepository
import com.saggaos.core.settings.FallbackModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class ModelFamily(val dirName: String, val displayName: String) {
    LLAMA("llama", "Llama"),
    QWEN_1_5("qwen_1_5", "Qwen 1.5"),
    QWEN_3_5("qwen_3_5", "Qwen 3"),
    QWEN("qwen", "Qwen"),
    FALLBACK("fallback", "Fallback"),
    OTHER("other", "Custom");

    companion object {
        fun detectFromFileName(name: String): ModelFamily {
            val lower = name.lowercase(Locale.US)
            return when {
                lower.contains("qwen3") || lower.contains("qwen-3") || lower.contains("qwen_3") -> QWEN_3_5
                lower.contains("qwen1.5") || lower.contains("qwen-1.5") || lower.contains("qwen_1_5") -> QWEN_1_5
                lower.contains("qwen") -> QWEN
                lower.contains("llama-3.2-1b") || lower.contains("llama_3_2_1b") -> FALLBACK
                lower.contains("llama") -> LLAMA
                else -> OTHER
            }
        }

        fun fromDirName(dirName: String): ModelFamily =
            entries.firstOrNull { it.dirName == dirName } ?: OTHER
    }
}

enum class ModelStatus {
    READY,
    MISSING
}

data class LocalModel(
    val id: String,
    val displayName: String,
    val fileName: String,
    val absolutePath: String,
    val family: ModelFamily,
    val sizeBytes: Long,
    val status: ModelStatus = ModelStatus.READY,
    val importedAtMs: Long = System.currentTimeMillis()
) {
    val formattedSize: String
        get() {
            val gb = sizeBytes / (1024.0 * 1024.0 * 1024.0)
            return if (gb >= 1.0) {
                String.format(Locale.US, "%.2f GB", gb)
            } else {
                String.format(Locale.US, "%.1f MB", sizeBytes / (1024.0 * 1024.0))
            }
        }
}

data class ModelImportProgress(
    val fileName: String,
    val copiedBytes: Long,
    val totalBytes: Long
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (copiedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

data class HfCatalogEntry(
    val key: String,
    val title: String,
    val family: ModelFamily,
    val recommendedQuant: String,
    val estimatedSize: String,
    val defaultUrl: String,
    val defaultFileName: String
)

enum class DownloadStatus {
    DOWNLOADING,
    FAILED,
    CANCELLED
}

data class ModelDownloadState(
    val key: String,
    val fileName: String,
    val family: ModelFamily,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val status: DownloadStatus = DownloadStatus.DOWNLOADING,
    val errorMessage: String? = null
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f

    val progressPercent: Int
        get() = (progressFraction * 100f).toInt().coerceIn(0, 100)

    val downloadedMb: Long get() = downloadedBytes / (1024L * 1024L)
    val totalMb: Long get() = if (totalBytes > 0L) totalBytes / (1024L * 1024L) else -1L
}

class ModelsManager(private val context: Context) {

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val modelsRootDir = File(context.filesDir, MODELS_DIR_NAME)
    private val indexFile = File(modelsRootDir, INDEX_FILE_NAME)

    private val _models = MutableStateFlow<List<LocalModel>>(emptyList())
    val models: StateFlow<List<LocalModel>> = _models.asStateFlow()

    private val _activeModelId = MutableStateFlow<String?>(null)
    val activeModelId: StateFlow<String?> = _activeModelId.asStateFlow()

    private val _importProgress = MutableStateFlow<ModelImportProgress?>(null)
    val importProgress: StateFlow<ModelImportProgress?> = _importProgress.asStateFlow()

    private val _downloads = MutableStateFlow<Map<String, ModelDownloadState>>(emptyMap())
    val downloads: StateFlow<Map<String, ModelDownloadState>> = _downloads.asStateFlow()

    private val activeDownloadJobs = ConcurrentHashMap<String, Job>()

    val catalog: List<HfCatalogEntry> = DEFAULT_HF_CATALOG

    val activeModel: LocalModel?
        get() = _models.value.firstOrNull { it.id == _activeModelId.value }
            ?: _models.value.firstOrNull { it.status == ModelStatus.READY }

    suspend fun refreshIndex() = withContext(Dispatchers.IO) {
        ensureDirectoryStructure()
        val persisted = loadPersistedIndex()
        val scanned = scanDiskModels(persisted.models)
        val merged = scanned.sortedByDescending { it.importedAtMs }

        val resolvedActiveId = persisted.activeId
            ?.takeIf { id -> merged.any { it.id == id && it.status == ModelStatus.READY } }
            ?: merged.firstOrNull { it.status == ModelStatus.READY }?.id

        _models.value = merged
        _activeModelId.value = resolvedActiveId
        saveIndex(merged, resolvedActiveId)
    }

    fun startDownload(
        entryKey: String,
        rawUrl: String,
        family: ModelFamily,
        fallbackFileName: String,
        expectedSha256: String = ""
    ) {
        val trimmedUrl = rawUrl.trim()
        if (trimmedUrl.isBlank() || (!trimmedUrl.startsWith("https://") && !trimmedUrl.startsWith("http://"))) {
            val err = "URL inválida. Pega un enlace directo https://huggingface.co/.../resolve/main/...gguf"
            AiEngineRepository.appendLog("[MODELS:ERR] ($entryKey) $err")
            _downloads.update {
                it + (entryKey to ModelDownloadState(
                    key = entryKey,
                    fileName = fallbackFileName,
                    family = family,
                    status = DownloadStatus.FAILED,
                    errorMessage = err
                ))
            }
            return
        }

        activeDownloadJobs[entryKey]?.cancel()

        val resolvedName = extractFileNameFromUrl(trimmedUrl, fallbackFileName)
        val safeFileName = resolvedName.replace(Regex("[^A-Za-z0-9._-]"), "_")

        val job = managerScope.launch {
            ensureDirectoryStructure()
            val familyDir = File(modelsRootDir, family.dirName).apply { mkdirs() }
            val destFile = File(familyDir, safeFileName)
            val partFile = File(familyDir, "$safeFileName.part")

            _downloads.update {
                it + (entryKey to ModelDownloadState(
                    key = entryKey,
                    fileName = safeFileName,
                    family = family,
                    downloadedBytes = 0L,
                    totalBytes = -1L,
                    status = DownloadStatus.DOWNLOADING,
                    errorMessage = null
                ))
            }
            AiEngineRepository.appendLog("[MODELS] Starting HF download: $safeFileName -> ${family.dirName}/")

            var connection: HttpURLConnection? = null
            try {
                connection = openWithRedirects(trimmedUrl)
                val statusCode = connection.responseCode
                if (statusCode !in 200..299) {
                    throw IOException("HTTP $statusCode ${connection.responseMessage.orEmpty()}".trim())
                }

                val totalBytes = connection.contentLengthLong
                var downloaded = 0L
                var lastEmitMs = 0L

                _downloads.update {
                    it + (entryKey to ModelDownloadState(
                        key = entryKey,
                        fileName = safeFileName,
                        family = family,
                        downloadedBytes = 0L,
                        totalBytes = totalBytes,
                        status = DownloadStatus.DOWNLOADING
                    ))
                }

                BufferedInputStream(connection.inputStream, COPY_BUFFER_SIZE).use { bis ->
                    BufferedOutputStream(FileOutputStream(partFile), COPY_BUFFER_SIZE).use { bos ->
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        var read: Int
                        while (bis.read(buffer).also { read = it } != -1) {
                            ensureActive()
                            bos.write(buffer, 0, read)
                            downloaded += read

                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= 150L) {
                                lastEmitMs = now
                                _downloads.update { map ->
                                    map + (entryKey to ModelDownloadState(
                                        key = entryKey,
                                        fileName = safeFileName,
                                        family = family,
                                        downloadedBytes = downloaded,
                                        totalBytes = totalBytes,
                                        status = DownloadStatus.DOWNLOADING
                                    ))
                                }
                            }
                        }
                        bos.flush()
                    }
                }

                // Verify GGUF magic header & optional SHA-256 checksum before atomic promote
                if (safeFileName.endsWith(".gguf", true) && !FallbackModelManager.hasValidGgufMagic(partFile)) {
                    throw IOException("El archivo descargado no tiene cabecera GGUF válida.")
                }
                val cleanExpectedSha = expectedSha256.trim().lowercase(Locale.US)
                if (cleanExpectedSha.isNotEmpty()) {
                    val actualSha = FallbackModelManager.computeSha256(partFile)
                    if (actualSha != cleanExpectedSha) {
                        throw IOException("SHA-256 mismatch (esperado ${cleanExpectedSha.take(12)}…, obtenido ${actualSha.take(12)}…)")
                    }
                }

                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    throw IOException("Atomic rename failed for ${destFile.absolutePath}")
                }

                val model = LocalModel(
                    id = "${family.dirName}/$safeFileName",
                    displayName = deriveDisplayName(safeFileName, family),
                    fileName = safeFileName,
                    absolutePath = destFile.absolutePath,
                    family = family,
                    sizeBytes = destFile.length(),
                    status = ModelStatus.READY,
                    importedAtMs = System.currentTimeMillis()
                )

                val updated = _models.value.filterNot { it.id == model.id } + model
                _models.value = updated.sortedByDescending { it.importedAtMs }
                if (family != ModelFamily.FALLBACK || _activeModelId.value == null) {
                    _activeModelId.value = model.id
                }
                saveIndex(_models.value, _activeModelId.value)

                _downloads.update { it - entryKey }
                AiEngineRepository.appendLog(
                    "[MODELS] Downloaded & verified ${model.fileName} (${model.formattedSize}) in ${family.dirName}/"
                )
            } catch (_: CancellationException) {
                if (partFile.exists()) partFile.delete()
                _downloads.update {
                    it + (entryKey to ModelDownloadState(
                        key = entryKey,
                        fileName = safeFileName,
                        family = family,
                        status = DownloadStatus.CANCELLED,
                        errorMessage = "Descarga cancelada."
                    ))
                }
                AiEngineRepository.appendLog("[MODELS] Download cancelled: $safeFileName")
            } catch (e: Exception) {
                if (partFile.exists()) partFile.delete()
                val errMsg = "${e.javaClass.simpleName}: ${e.message ?: "Error de red"}"
                _downloads.update {
                    it + (entryKey to ModelDownloadState(
                        key = entryKey,
                        fileName = safeFileName,
                        family = family,
                        status = DownloadStatus.FAILED,
                        errorMessage = errMsg
                    ))
                }
                AiEngineRepository.appendLog("[MODELS:ERR] Download failed ($safeFileName): $errMsg")
            } finally {
                connection?.disconnect()
                activeDownloadJobs.remove(entryKey)
            }
        }

        activeDownloadJobs[entryKey] = job
    }

    fun cancelDownload(entryKey: String) {
        activeDownloadJobs[entryKey]?.cancel()
        activeDownloadJobs.remove(entryKey)
    }

    fun dismissDownloadState(entryKey: String) {
        _downloads.update { it - entryKey }
    }

    private fun openWithRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0 until MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "SaggaOS-Android/2.0 (ARM64)")
                setRequestProperty("Accept", "*/*")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("Redirect ($code) missing Location header")
                currentUrl = URL(URL(currentUrl), location).toString()
                continue
            }
            return conn
        }
        throw IOException("Too many HTTP redirects (>$MAX_REDIRECTS) from Hugging Face")
    }

    private fun extractFileNameFromUrl(url: String, fallback: String): String {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        val candidate = cleanPath.substringAfterLast('/')
        return if (candidate.endsWith(".gguf", true) || candidate.endsWith(".bin", true)) candidate else fallback
    }

    suspend fun importModelFromUri(
        uri: Uri,
        overrideFamily: ModelFamily? = null
    ): Result<LocalModel> = withContext(Dispatchers.IO) {
        runCatching {
            ensureDirectoryStructure()
            val meta = queryUriMetadata(uri)
            val rawName = meta.displayName?.takeIf { it.isNotBlank() }
                ?: "model_${System.currentTimeMillis()}.gguf"

            val lower = rawName.lowercase(Locale.US)
            require(lower.endsWith(".gguf") || lower.endsWith(".bin")) {
                "Formato no soportado: $rawName (se esperaba .gguf o .bin)"
            }

            val family = overrideFamily ?: ModelFamily.detectFromFileName(rawName)
            val familyDir = File(modelsRootDir, family.dirName).apply { mkdirs() }
            val safeFileName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val destFile = File(familyDir, safeFileName)
            val tempFile = File(familyDir, "$safeFileName.part")

            val input = context.contentResolver.openInputStream(uri)
                ?: error("No se pudo abrir el archivo seleccionado.")

            var copied = 0L
            try {
                _importProgress.value = ModelImportProgress(safeFileName, 0L, meta.sizeBytes)
                BufferedInputStream(input, COPY_BUFFER_SIZE).use { bis ->
                    BufferedOutputStream(FileOutputStream(tempFile), COPY_BUFFER_SIZE).use { bos ->
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        var read: Int
                        while (bis.read(buffer).also { read = it } != -1) {
                            bos.write(buffer, 0, read)
                            copied += read
                            _importProgress.value = ModelImportProgress(safeFileName, copied, meta.sizeBytes)
                        }
                    }
                }
                if (destFile.exists()) destFile.delete()
                if (!tempFile.renameTo(destFile)) {
                    error("Error al finalizar la importación en ${destFile.absolutePath}")
                }
            } finally {
                if (tempFile.exists()) tempFile.delete()
                _importProgress.value = null
            }

            val model = LocalModel(
                id = "${family.dirName}/$safeFileName",
                displayName = deriveDisplayName(safeFileName, family),
                fileName = safeFileName,
                absolutePath = destFile.absolutePath,
                family = family,
                sizeBytes = destFile.length(),
                status = ModelStatus.READY,
                importedAtMs = System.currentTimeMillis()
            )

            val updated = _models.value.filterNot { it.id == model.id } + model
            _models.value = updated.sortedByDescending { it.importedAtMs }
            _activeModelId.value = model.id
            saveIndex(_models.value, model.id)
            model
        }
    }

    suspend fun selectActiveModel(modelId: String) = withContext(Dispatchers.IO) {
        if (_models.value.any { it.id == modelId && it.status == ModelStatus.READY }) {
            _activeModelId.value = modelId
            saveIndex(_models.value, modelId)
        }
    }

    suspend fun deleteModel(model: LocalModel): Boolean = withContext(Dispatchers.IO) {
        val deleted = PosixFileUtils.deleteRecursively(File(model.absolutePath))
        refreshIndex()
        deleted
    }

    private fun ensureDirectoryStructure() {
        if (!modelsRootDir.exists()) modelsRootDir.mkdirs()
        ModelFamily.entries.forEach { family ->
            File(modelsRootDir, family.dirName).mkdirs()
        }
    }

    private fun scanDiskModels(known: List<LocalModel>): List<LocalModel> {
        val knownById = known.associateBy { it.id }
        val found = mutableListOf<LocalModel>()

        ModelFamily.entries.forEach { family ->
            val dir = File(modelsRootDir, family.dirName)
            dir.listFiles()?.forEach { file ->
                if (file.isFile && (file.name.endsWith(".gguf", true) || file.name.endsWith(".bin", true))) {
                    val id = "${family.dirName}/${file.name}"
                    val prev = knownById[id]
                    found += LocalModel(
                        id = id,
                        displayName = prev?.displayName ?: deriveDisplayName(file.name, family),
                        fileName = file.name,
                        absolutePath = file.absolutePath,
                        family = family,
                        sizeBytes = file.length(),
                        status = ModelStatus.READY,
                        importedAtMs = prev?.importedAtMs ?: file.lastModified()
                    )
                }
            }
        }

        val legacyDir = File(context.filesDir, "models")
        if (legacyDir.isDirectory) {
            legacyDir.listFiles()?.forEach { file ->
                if (file.isFile && (file.name.endsWith(".gguf", true) || file.name.endsWith(".bin", true))) {
                    val family = ModelFamily.detectFromFileName(file.name)
                    val target = File(File(modelsRootDir, family.dirName), file.name)
                    if (!target.exists() && file.renameTo(target)) {
                        val id = "${family.dirName}/${target.name}"
                        found += LocalModel(
                            id = id,
                            displayName = deriveDisplayName(target.name, family),
                            fileName = target.name,
                            absolutePath = target.absolutePath,
                            family = family,
                            sizeBytes = target.length(),
                            status = ModelStatus.READY,
                            importedAtMs = target.lastModified()
                        )
                    }
                }
            }
        }

        return found
    }

    private data class PersistedIndex(val activeId: String?, val models: List<LocalModel>)

    private fun loadPersistedIndex(): PersistedIndex {
        val raw = PosixFileUtils.readString(indexFile) ?: return PersistedIndex(null, emptyList())
        return runCatching {
            val root = JSONObject(raw)
            val activeId = root.optString("activeModelId").takeIf { it.isNotBlank() }
            val arr = root.optJSONArray("models") ?: JSONArray()
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val path = obj.optString("absolutePath")
                    val file = File(path)
                    add(
                        LocalModel(
                            id = obj.getString("id"),
                            displayName = obj.optString("displayName", file.name),
                            fileName = obj.optString("fileName", file.name),
                            absolutePath = path,
                            family = ModelFamily.fromDirName(obj.optString("family", "other")),
                            sizeBytes = if (file.isFile) file.length() else obj.optLong("sizeBytes", 0L),
                            status = if (file.isFile) ModelStatus.READY else ModelStatus.MISSING,
                            importedAtMs = obj.optLong("importedAtMs", 0L)
                        )
                    )
                }
            }
            PersistedIndex(activeId, list)
        }.getOrDefault(PersistedIndex(null, emptyList()))
    }

    private fun saveIndex(models: List<LocalModel>, activeId: String?) {
        val arr = JSONArray()
        models.forEach { m ->
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("displayName", m.displayName)
                    put("fileName", m.fileName)
                    put("absolutePath", m.absolutePath)
                    put("family", m.family.dirName)
                    put("sizeBytes", m.sizeBytes)
                    put("importedAtMs", m.importedAtMs)
                }
            )
        }
        val root = JSONObject().apply {
            put("activeModelId", activeId.orEmpty())
            put("models", arr)
        }
        PosixFileUtils.writeString(indexFile, root.toString(2))
    }

    private data class UriMetadata(val displayName: String?, val sizeBytes: Long)

    private fun queryUriMetadata(uri: Uri): UriMetadata {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    UriMetadata(
                        displayName = cursor.getString(0),
                        sizeBytes = if (!cursor.isNull(1)) cursor.getLong(1) else 0L
                    )
                } else {
                    UriMetadata(null, 0L)
                }
            } ?: UriMetadata(null, 0L)
        }.getOrDefault(UriMetadata(null, 0L))
    }

    private fun deriveDisplayName(fileName: String, family: ModelFamily): String {
        val base = fileName.substringBeforeLast('.')
        return if (base.length > 28) "${family.displayName} • ${base.take(22)}…" else base
    }

    companion object {
        const val MODELS_DIR_NAME = "sagga_models"
        private const val INDEX_FILE_NAME = "models_index.json"
        private const val COPY_BUFFER_SIZE = 256 * 1024
        private const val MAX_REDIRECTS = 10

        val DEFAULT_HF_CATALOG: List<HfCatalogEntry> = listOf(
            HfCatalogEntry(
                key = "fallback_llama_1b",
                title = "Llama 3.2 1B Fallback (Resident)",
                family = ModelFamily.FALLBACK,
                recommendedQuant = "Q4_K_M",
                estimatedSize = "~0.81 GB",
                defaultUrl = FallbackModelConfig.DEFAULT_DOWNLOAD_URL,
                defaultFileName = FallbackModelConfig.DEFAULT_FILE_NAME
            ),
            HfCatalogEntry(
                key = "qwen_1_5",
                title = "Qwen 1.5 1.8B Chat",
                family = ModelFamily.QWEN_1_5,
                recommendedQuant = "Q4_K_M",
                estimatedSize = "~1.15 GB",
                defaultUrl = "https://huggingface.co/Qwen/Qwen1.5-1.8B-Chat-GGUF/resolve/main/qwen1_5-1_8b-chat-q4_k_m.gguf",
                defaultFileName = "qwen1_5-1_8b-chat-q4_k_m.gguf"
            ),
            HfCatalogEntry(
                key = "qwen_3_4b",
                title = "Qwen3 4B Instruct",
                family = ModelFamily.QWEN_3_5,
                recommendedQuant = "Q4_K_M",
                estimatedSize = "~2.50 GB",
                defaultUrl = "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf",
                defaultFileName = "Qwen3-4B-Q4_K_M.gguf"
            ),
            HfCatalogEntry(
                key = "llama",
                title = "Llama 3.2 3B Instruct",
                family = ModelFamily.LLAMA,
                recommendedQuant = "Q4_K_M",
                estimatedSize = "~2.0 GB",
                defaultUrl = "https://huggingface.co/bartowski/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-Q4_K_M.gguf",
                defaultFileName = "Llama-3.2-3B-Instruct-Q4_K_M.gguf"
            ),
            HfCatalogEntry(
                key = "custom_hf",
                title = "Custom Hugging Face GGUF",
                family = ModelFamily.OTHER,
                recommendedQuant = "Q4_K_M",
                estimatedSize = "Custom",
                defaultUrl = "",
                defaultFileName = "custom-model-q4_k_m.gguf"
            )
        )
    }
}
