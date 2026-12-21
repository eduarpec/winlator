/*
 * SaggaOS — Native Linux ARM64 + Local AI Core
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.ai

import android.content.Context
import com.saggaos.app.core.EnvVars
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Runtime configuration for libllama_server.so (llama.cpp Vulkan/ARM64 server).
 * Defaults are tuned for Snapdragon 8 Elite (POCO F8 Pro, 12 GB RAM, Adreno Vulkan).
 */
data class LlamaServerConfig(
    val modelPath: String = "",
    val gpuLayers: Int = 99,
    val contextSize: Int = 4096,
    val threads: Int = 6,
    val host: String = DEFAULT_HOST,
    val port: Int = DEFAULT_PORT
) {
    val baseUrl: String get() = "http://$host:$port"
    val openAiEndpoint: String get() = "$baseUrl/v1"
    val healthUrl: String get() = "$baseUrl/health"

    companion object {
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 8080
    }
}

/**
 * SELinux W^X-compliant launcher & health bridge for libllama_server.so packaged in
 * app/src/main/jniLibs/arm64-v8a/libllama_server.so.
 */
object LlamaServerBridge {

    const val LLAMA_SERVER_LIB_NAME = "libllama_server.so"

    fun binaryFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, LLAMA_SERVER_LIB_NAME)

    fun isBinaryAvailable(context: Context): Boolean = binaryFile(context).isFile

    fun buildCommand(context: Context, config: LlamaServerConfig): List<String> {
        require(config.modelPath.isNotBlank()) { "GGUF model path must not be blank." }
        val args = mutableListOf(
            binaryFile(context).absolutePath,
            "-m", config.modelPath,
            "-ngl", config.gpuLayers.toString(),
            "-c", config.contextSize.toString(),
            "-t", config.threads.toString(),
            "--host", config.host,
            "--port", config.port.toString()
        )
        // Explicitly disable Vulkan backend when running CPU-only so llama-server never
        // initializes Adreno compute pipelines on Oryon CPU runs.
        if (config.gpuLayers <= 0) {
            args.add("--device")
            args.add("none")
        }
        return args
    }

    fun buildEnv(context: Context, config: LlamaServerConfig = LlamaServerConfig()): EnvVars {
        val env = EnvVars()
            .put("LD_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir)

        if (config.gpuLayers <= 0) {
            env.put("GGML_VK_VISIBLE_DEVICES", "")
        } else {
            env.put("GGML_VK_VISIBLE_DEVICES", "0")
            // Adreno Vulkan compatibility workarounds (cooperative matrix & fp16 compute pipelines)
            env.put("GGML_VK_DISABLE_COOPMAT", "1")
            env.put("GGML_VK_DISABLE_F16", "1")
        }
        return env
    }

    suspend fun checkHealth(config: LlamaServerConfig): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(config.healthUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1000
                readTimeout = 1000
            }
            try {
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }
}
