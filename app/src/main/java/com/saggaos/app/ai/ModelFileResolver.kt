/*
 * SaggaOS — SAF (.gguf) Model Path Resolver
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.ai

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Resolves a Storage Access Framework (SAF) Document Uri for a .gguf model
 * into a POSIX filesystem path readable by native libllama_server.so.
 */
object ModelFileResolver {

    private const val COPY_BUFFER_SIZE = 256 * 1024

    suspend fun resolveToPosixPath(
        context: Context,
        uri: Uri,
        onStatus: ((String) -> Unit)? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            // 1. Try direct readable path on primary external storage (zero-copy fast path)
            tryResolveDirectExternalPath(context, uri)?.let { directFile ->
                if (directFile.isFile && directFile.canRead()) {
                    onStatus?.invoke("Direct path resolved: ${directFile.name}")
                    return@runCatching directFile.absolutePath
                }
            }

            // 2. Fallback: stream into app-private filesDir/models/<filename>
            val fileName = queryDisplayName(context, uri) ?: "model_${System.currentTimeMillis()}.gguf"
            val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
            val destFile = File(modelsDir, fileName)

            onStatus?.invoke("Importing $fileName into SaggaOS storage...")
            val input = context.contentResolver.openInputStream(uri)
                ?: error("Unable to open SAF input stream for $uri")

            BufferedInputStream(input, COPY_BUFFER_SIZE).use { bis ->
                BufferedOutputStream(FileOutputStream(destFile), COPY_BUFFER_SIZE).use { bos ->
                    val buf = ByteArray(COPY_BUFFER_SIZE)
                    var read: Int
                    while (bis.read(buf).also { read = it } != -1) {
                        bos.write(buf, 0, read)
                    }
                }
            }

            destFile.absolutePath
        }
    }

    private fun tryResolveDirectExternalPath(context: Context, uri: Uri): File? {
        if (!DocumentsContract.isDocumentUri(context, uri)) return null
        if (uri.authority != "com.android.externalstorage.documents") return null
        val docId = DocumentsContract.getDocumentId(uri)
        val parts = docId.split(":", limit = 2)
        if (parts.size != 2) return null
        if (parts[0].equals("primary", ignoreCase = true)) {
            return File(Environment.getExternalStorageDirectory(), parts[1])
        }
        return null
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
    }
}
