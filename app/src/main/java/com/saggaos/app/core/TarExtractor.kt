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
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Asynchronous tar.gz / tar.xz / plain tar extractor derived from Winlator's TarCompressorUtils.
 * Preserves POSIX permissions and symbolic links, skips special device/FIFO nodes cleanly,
 * and auto-detects compression magic bytes so AAPT2 asset handling never breaks rootfs boot.
 */
object TarExtractor {

    enum class Compression {
        AUTO,
        GZIP,
        XZ,
        NONE
    }

    private const val BUFFER_SIZE = 64 * 1024

    suspend fun extractAsset(
        context: Context,
        assetPath: String,
        destinationDir: File,
        compression: Compression = Compression.AUTO,
        onEntryExtracted: ((entryName: String, extractedBytes: Long) -> Unit)? = null
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val stream = openAssetWithFallback(context, assetPath)
            stream.use { assetStream ->
                extractStreamInternal(assetStream, destinationDir, compression, onEntryExtracted)
            }
        }
    }

    suspend fun extractStream(
        source: InputStream,
        destinationDir: File,
        compression: Compression = Compression.AUTO,
        onEntryExtracted: ((entryName: String, extractedBytes: Long) -> Unit)? = null
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            extractStreamInternal(source, destinationDir, compression, onEntryExtracted)
        }
    }

    private fun openAssetWithFallback(context: Context, assetPath: String): InputStream {
        return try {
            context.assets.open(assetPath)
        } catch (primaryError: FileNotFoundException) {
            // Fallback in case AAPT2 stripped the .gz suffix when packaging assets
            val stripped = assetPath.removeSuffix(".gz")
            if (stripped != assetPath) {
                try {
                    return context.assets.open(stripped)
                } catch (_: FileNotFoundException) {
                    // Fall through to throw informative error below
                }
            }
            val available = runCatching { context.assets.list("")?.joinToString(", ").orEmpty() }
                .getOrDefault("unavailable")
            throw FileNotFoundException(
                "Asset '$assetPath' not found (available root assets: [$available])"
            ).apply { initCause(primaryError) }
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
        val resolvedCompression = if (compression == Compression.AUTO) {
            detectCompressionFromMagic(bufferedSource)
        } else {
            compression
        }

        val decompressedStream: InputStream = when (resolvedCompression) {
            Compression.GZIP -> GzipCompressorInputStream(bufferedSource)
            Compression.XZ -> XZCompressorInputStream(bufferedSource)
            Compression.NONE, Compression.AUTO -> bufferedSource
        }

        TarArchiveInputStream(decompressedStream).use { tar ->
            var entry: TarArchiveEntry? = tar.nextEntry
            while (entry != null) {
                if (!tar.canReadEntryData(entry)) {
                    entry = tar.nextEntry
                    continue
                }

                // Skip special filesystem nodes unsupported in non-root Android filesDir
                if (entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO) {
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
                        runCatching {
                            targetFile.parentFile?.mkdirs()
                            PosixFileUtils.symlink(entry.linkName, targetFile.absolutePath)
                        }
                    }
                    entry.isLink -> {
                        // Fall back to symlink for hard links in non-root Android filesDir
                        runCatching {
                            targetFile.parentFile?.mkdirs()
                            val linkTarget = File(destinationDir, entry.linkName)
                            PosixFileUtils.symlink(linkTarget.absolutePath, targetFile.absolutePath)
                        }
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
                    runCatching { PosixFileUtils.chmod(targetFile, safeMode) }
                }

                onEntryExtracted?.invoke(entry.name, totalExtractedBytes)
                entry = tar.nextEntry
            }
        }

        return totalExtractedBytes
    }

    private fun detectCompressionFromMagic(stream: BufferedInputStream): Compression {
        stream.mark(6)
        val header = ByteArray(6)
        val read = stream.read(header)
        stream.reset()
        if (read >= 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte()) {
            return Compression.GZIP
        }
        if (read >= 6 &&
            header[0] == 0xFD.toByte() &&
            header[1] == 0x37.toByte() &&
            header[2] == 0x7A.toByte() &&
            header[3] == 0x58.toByte() &&
            header[4] == 0x5A.toByte() &&
            header[5] == 0x00.toByte()
        ) {
            return Compression.XZ
        }
        return Compression.NONE
    }
}
