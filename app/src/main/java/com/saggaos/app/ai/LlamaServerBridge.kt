/*
 * SaggaOS beta 2.0 — Native Linux ARM64 + Local AI Core (Hardened Localhost Bridge)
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
import java.security.SecureRandom

/**
 * Runtime configuration for libllama_server.so (llama.cpp ARM64 server).
 * Enforces strict loopback binding (127.0.0.1), disables open web UI/CORS,
 * and supports ephemeral internal Bearer API keys.
 */
data class LlamaServerConfig(
    val modelPath: String = "",
    val gpuLayers: Int = 99,
    val contextSize: Int = 4096,
    val threads: Int = 6,
    val host: String = DEFAULT_HOST,
    val port: Int = DEFAULT_PORT,
    val apiKey: String = "",
    val isFallback: Boolean = false,
    val fallbackBadge: String? = null
) {
    val strictHost: String get() = DEFAULT_HOST
    val baseUrl: String get() = "http://$strictHost:$port"
    val openAiEndpoint: String get() = "$baseUrl/v1"
    val healthUrl: String get() = "$baseUrl/health"
    val unloadUrl: String get() = "$baseUrl/models/unload"

    companion object {
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 8080

        fun generateEphemeralToken(): String {
            val bytes = ByteArray(18)
            SecureRandom().nextBytes(bytes)
            return "sgo_" + bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * SELinux W^X-compliant launcher, unload client, and health bridge for libllama_server.so.
 */
object LlamaServerBridge {

    const val LLAMA_SERVER_LIB_NAME = "libllama_server.so"

    fun binaryFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, LLAMA_SERVER_LIB_NAME)

    fun isBinaryAvailable(context: Context): Boolean = binaryFile(context).isFile

    fun buildCommand(
        context: Context,
        config: LlamaServerConfig,
        includeApiKeyFlag: Boolean = true,
        includeNoWebUiFlag: Boolean = true
    ): List<String> {
        require(config.modelPath.isNotBlank()) { "GGUF model path must not be blank." }
        val args = mutableListOf(
            binaryFile(context).absolutePath,
            "-m", config.modelPath,
            "-ngl", config.gpuLayers.toString(),
            "-c", config.contextSize.toString(),
            "-t", config.threads.toString(),
            "--host", LlamaServerConfig.DEFAULT_HOST,
            "--port", config.port.toString()
        )
        if (includeNoWebUiFlag) {
            args.add("--no-webui")
        }
        if (includeApiKeyFlag && config.apiKey.isNotBlank()) {
            args.add("--api-key")
            args.add(config.apiKey)
        }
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
            env.put("GGML_VK_DISABLE_COOPMAT", "1")
            env.put("GGML_VK_DISABLE_F16", "1")
        }
        return env
    }

    suspend fun checkHealth(config: LlamaServerConfig): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(config.healthUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1_000
                readTimeout = 1_000
                if (config.apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.apiKey}")
                }
            }
            try {
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    /**
     * Requests clean model unload (`POST /models/unload`, Open WebUI `unloadModel` contract)
     * before process teardown so VRAM/RAM is freed deterministically on POCO F8 Pro.
     */
    suspend fun requestUnload(config: LlamaServerConfig): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(config.unloadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 1_000
                readTimeout = 1_500
                setRequestProperty("Content-Type", "application/json")
                if (config.apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.apiKey}")
                }
            }
            try {
                conn.outputStream.use { it.write("{}".toByteArray()) }
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }
}
