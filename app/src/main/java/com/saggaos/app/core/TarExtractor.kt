/*
 * SaggaOS — Derived from Winlator (https://github.com/brunodev85/winlator)
 * Original author: brunodev85
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Asynchronous tar.gz / tar.xz extractor derived from Winlator's TarCompressorUtils.
 * Preserves POSIX permissions and symbolic links for Linux ARM64 rootfs archives.
 */
object TarExtractor {

    enum class Compression {
        GZIP,
        XZ
    }

    private const val BUFFER_SIZE = 64 * 1024

    suspend fun extractAsset(
        context: Context,
        assetPath: String,
        destinationDir: File,
        compression: Compression = detectCompression(assetPath),
        onEntryExtracted: ((entryName: String, extractedBytes: Long) -> Unit)? = null
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            context.assets.open(assetPath).use { assetStream ->
                extractStreamInternal(assetStream, destinationDir, compression, onEntryExtracted)
            }
        }
    }

    suspend fun extractStream(
        source: InputStream,
        destinationDir: File,
        compression: Compression,
        onEntryExtracted: ((entryName: String, extractedBytes: Long) -> Unit)? = null
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            extractStreamInternal(source, destinationDir, compression, onEntryExtracted)
        }
    }

    private fun extractStreamInternal(
        source: InputStream,
        destinationDir: File,
        compression: Compression,
        onEntryExtracted: ((entryName: String, extractedBytes: Long) -> Unit)?
    ): Long {
        if (!destinationDir.exists() && !destinationDir.mkdirs()) {
            throw IOException("Failed to create destination directory: ${destinationDir.absolutePath}")
        }

        val canonicalDestPath = destinationDir.canonicalPath
        var totalExtractedBytes = 0L
        val buffer = ByteArray(BUFFER_SIZE)

        val bufferedSource = BufferedInputStream(source, BUFFER_SIZE)
        val decompressedStream: InputStream = when (compression) {
            Compression.GZIP -> GzipCompressorInputStream(bufferedSource)
            Compression.XZ -> XZCompressorInputStream(bufferedSource)
        }

        TarArchiveInputStream(decompressedStream).use { tar ->
            var entry: TarArchiveEntry? = tar.nextEntry
            while (entry != null) {
                if (!tar.canReadEntryData(entry)) {
                    entry = tar.nextEntry
                    continue
                }

                val targetFile = File(destinationDir, entry.name)
                val canonicalTarget = targetFile.canonicalPath
                if (!canonicalTarget.startsWith(canonicalDestPath + File.separator) &&
                    canonicalTarget != canonicalDestPath
                ) {
                    throw IOException("Blocked path traversal entry in tar archive: ${entry.name}")
                }

                when {
                    entry.isDirectory -> {
                        if (!targetFile.isDirectory) targetFile.mkdirs()
                    }
                    entry.isSymbolicLink -> {
                        targetFile.parentFile?.mkdirs()
                        PosixFileUtils.symlink(entry.linkName, targetFile.absolutePath)
                    }
                    entry.isLink -> {
                        // Fall back to symlink for hard links in non-root Android filesDir
                        targetFile.parentFile?.mkdirs()
                        val linkTarget = File(destinationDir, entry.linkName)
                        PosixFileUtils.symlink(linkTarget.absolutePath, targetFile.absolutePath)
                    }
                    else -> {
                        targetFile.parentFile?.mkdirs()
                        if (PosixFileUtils.isSymlink(targetFile)) {
                            targetFile.delete()
                        }
                        BufferedOutputStream(FileOutputStream(targetFile), BUFFER_SIZE).use { out ->
                            var read: Int
                            while (tar.read(buffer).also { read = it } != -1) {
                                out.write(buffer, 0, read)
                                totalExtractedBytes += read
                            }
                        }
                    }
                }

                if (!entry.isSymbolicLink && !entry.isLink) {
                    val mode = entry.mode and 0x1FF
                    val safeMode = if (mode != 0) (mode or 0b110_000_000) else 0b111_101_101
                    PosixFileUtils.chmod(targetFile, safeMode)
                }

                onEntryExtracted?.invoke(entry.name, totalExtractedBytes)
                entry = tar.nextEntry
            }
        }

        return totalExtractedBytes
    }

    private fun detectCompression(path: String): Compression =
        when {
            path.endsWith(".xz", ignoreCase = true) || path.endsWith(".txz", ignoreCase = true) ->
                Compression.XZ
            else -> Compression.GZIP
        }
}
