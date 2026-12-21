/*
 * SaggaOS — Private Local Models Manager (Exportable Module for Axis)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core.models_manager

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.saggaos.app.core.PosixFileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

enum class ModelFamily(val dirName: String, val displayName: String) {
    LLAMA("llama", "Llama"),
    QWEN_1_5("qwen_1_5", "Qwen 1.5"),
    QWEN_3_5("qwen_3_5", "Qwen 3.5"),
    QWEN("qwen", "Qwen"),
    OTHER("other", "Custom");

    companion object {
        fun detectFromFileName(name: String): ModelFamily {
            val lower = name.lowercase(Locale.US)
            return when {
                lower.contains("qwen3.5") || lower.contains("qwen-3.5") || lower.contains("qwen_3_5") -> QWEN_3_5
                lower.contains("qwen1.5") || lower.contains("qwen-1.5") || lower.contains("qwen_1_5") -> QWEN_1_5
                lower.contains("qwen") -> QWEN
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

/**
 * Manages local .gguf / .bin models inside <app_files>/sagga_models/<family>/
 * so the APK remains lightweight and models can be swapped cleanly by the orchestrator.
 */
class ModelsManager(private val context: Context) {

    private val modelsRootDir = File(context.filesDir, MODELS_DIR_NAME)
    private val indexFile = File(modelsRootDir, INDEX_FILE_NAME)

    private val _models = MutableStateFlow<List<LocalModel>>(emptyList())
    val models: StateFlow<List<LocalModel>> = _models.asStateFlow()

    private val _activeModelId = MutableStateFlow<String?>(null)
    val activeModelId: StateFlow<String?> = _activeModelId.asStateFlow()

    private val _importProgress = MutableStateFlow<ModelImportProgress?>(null)
    val importProgress: StateFlow<ModelImportProgress?> = _importProgress.asStateFlow()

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
                "Unsupported file format: $rawName (expected .gguf or .bin)"
            }

            val family = overrideFamily ?: ModelFamily.detectFromFileName(rawName)
            val familyDir = File(modelsRootDir, family.dirName).apply { mkdirs() }
            val safeFileName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val destFile = File(familyDir, safeFileName)
            val tempFile = File(familyDir, "$safeFileName.importing")

            val input = context.contentResolver.openInputStream(uri)
                ?: error("Unable to open selected model stream.")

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
                    error("Failed to finalize imported model at ${destFile.absolutePath}")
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

        // Also scan legacy filesDir/models/ if user imported models before restructuring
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
    }
}
