/*
 * SaggaOS beta 2.0 — Resident Fallback Model Manager (Zero APK Bloat + SHA-256 Verification)
 * Stores fallback GGUF in <filesDir>/sagga_models/fallback/ without inflating APK.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core.models_manager

import android.content.Context
import com.saggaos.core.settings.FallbackModelConfig
import com.saggaos.core.system.LlamaAndroid
import com.saggaos.core.system.SaggaForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale

enum class FallbackIntegrityStatus {
    READY,
    MISSING,
    INVALID_GGUF,
    HASH_MISMATCH
}

data class FallbackCheckResult(
    val status: FallbackIntegrityStatus,
    val file: File,
    val computedSha256: String? = null,
    val sizeBytes: Long = 0L
)

/**
 * Manages the resident fallback model (`Llama-3.2-1B-Instruct-Q4_K_M.gguf` or alternative Gemma GGUF)
 * in `<filesDir>/sagga_models/fallback/` with SHA-256 verification and zero APK bloat.
 */
class FallbackModelManager(
    private val context: Context,
    private val modelsManager: ModelsManager
) {
    private val fallbackDir: File
        get() = File(File(context.filesDir, ModelsManager.MODELS_DIR_NAME), ModelFamily.FALLBACK.dirName)
            .apply { mkdirs() }

    fun resolveFallbackFile(config: FallbackModelConfig): File =
        File(fallbackDir, config.fileName)

    /**
     * Resolves an already-verified fallback model file (either configured fallback file or
     * any valid GGUF inside sagga_models/fallback/).
     */
    fun findReadyFallbackFile(config: FallbackModelConfig): File? {
        val preferred = resolveFallbackFile(config)
        if (preferred.isFile && hasValidGgufMagic(preferred)) return preferred
        return fallbackDir.listFiles()
            ?.firstOrNull { it.isFile && it.name.endsWith(".gguf", true) && hasValidGgufMagic(it) }
    }

    suspend fun verifyIntegrity(
        config: FallbackModelConfig,
        computeHash: Boolean = config.expectedSha256.isNotBlank()
    ): FallbackCheckResult = withContext(Dispatchers.IO) {
        val file = resolveFallbackFile(config)
        if (!file.isFile || file.length() < 4L) {
            return@withContext FallbackCheckResult(FallbackIntegrityStatus.MISSING, file)
        }
        if (!hasValidGgufMagic(file)) {
            return@withContext FallbackCheckResult(FallbackIntegrityStatus.INVALID_GGUF, file, sizeBytes = file.length())
        }
        val sha = if (computeHash) computeSha256(file) else null
        val expected = config.expectedSha256.trim().lowercase(Locale.US)
        if (expected.isNotEmpty() && sha != expected) {
            SaggaForegroundService.log("[FALLBACK:ERR] SHA-256 mismatch for ${file.name}: expected=$expected actual=$sha")
            return@withContext FallbackCheckResult(
                status = FallbackIntegrityStatus.HASH_MISMATCH,
                file = file,
                computedSha256 = sha,
                sizeBytes = file.length()
            )
        }
        FallbackCheckResult(
            status = FallbackIntegrityStatus.READY,
            file = file,
            computedSha256 = sha,
            sizeBytes = file.length()
        )
    }

    fun triggerProvisionDownload(config: FallbackModelConfig) {
        modelsManager.startDownload(
            entryKey = FALLBACK_DOWNLOAD_KEY,
            rawUrl = config.downloadUrl,
            family = ModelFamily.FALLBACK,
            fallbackFileName = config.fileName,
            expectedSha256 = config.expectedSha256
        )
    }

    companion object {
        const val FALLBACK_DOWNLOAD_KEY = "resident_fallback_model"

        fun hasValidGgufMagic(file: File): Boolean = runCatching {
            FileInputStream(file).use { fis ->
                val header = ByteArray(4)
                fis.read(header) == 4 && header.contentEquals(LlamaAndroid.GGUF_MAGIC)
            }
        }.getOrDefault(false)

        fun computeSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            BufferedInputStream(FileInputStream(file), 256 * 1024).use { bis ->
                val buf = ByteArray(256 * 1024)
                var read: Int
                while (bis.read(buf).also { read = it } != -1) {
                    digest.update(buf, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
