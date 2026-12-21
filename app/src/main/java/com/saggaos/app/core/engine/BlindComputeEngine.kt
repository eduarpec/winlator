/*
 * SaggaOS — Blind Compute Engine (Layer 2 Engine Adapter for Axis)
 * Models never speak directly to the user; they produce raw drafts for the Orchestrator.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core.engine

import com.saggaos.app.ai.LlamaServerConfig
import com.saggaos.app.service.AiEngineRepository
import com.saggaos.app.service.EngineStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

sealed interface RawEngineEvent {
    data class Token(val chunk: String) : RawEngineEvent
    data class Completed(val rawOutput: String) : RawEngineEvent
    data class Failed(val reason: String) : RawEngineEvent
}

data class EngineComputeRequest(
    val userQuery: String,
    val memoryContext: String = "",
    val linuxContext: String = "",
    val maxTokens: Int = 768,
    val temperature: Double = 0.5
)

/**
 * Headless inference adapter that queries the local llama.cpp runtime strictly as a
 * blind compute engine. Its output is NEVER rendered directly to the UI — it is always
 * piped through SaggaOrchestrator -> AxisPersonaLayer.
 */
class BlindComputeEngine(
    private val ipcChannel: SaggaIpcChannel
) {

    fun streamRawCompute(
        requestId: String,
        engineLabel: String,
        request: EngineComputeRequest
    ): Flow<RawEngineEvent> = flow {
        val state = AiEngineRepository.state.value
        if (state.status != EngineStatus.ONLINE) {
            val reason = when (state.status) {
                EngineStatus.BOOTING -> "Inference engine is still booting."
                EngineStatus.ERROR -> state.errorMessage ?: "Inference engine reported an error."
                EngineStatus.STOPPED -> "Inference engine is offline. Boot a model in Models."
                EngineStatus.ONLINE -> ""
            }
            ipcChannel.emitInMemory(
                IpcFrame(requestId, engineLabel, IpcFrame.FrameType.ERROR, reason)
            )
            emit(RawEngineEvent.Failed(reason))
            return@flow
        }

        val config = state.config
        val endpoint = "${config.baseUrl}/v1/chat/completions"

        val messages = JSONArray().apply {
            put(
                JSONObject().apply {
                    put("role", "system")
                    put("content", BLIND_ENGINE_SYSTEM_DIRECTIVE)
                }
            )
            if (request.memoryContext.isNotBlank()) {
                put(
                    JSONObject().apply {
                        put("role", "system")
                        put("content", "Conversation context:\n${request.memoryContext}")
                    }
                )
            }
            if (request.linuxContext.isNotBlank()) {
                put(
                    JSONObject().apply {
                        put("role", "system")
                        put("content", "Embedded Linux execution output:\n${request.linuxContext}")
                    }
                )
            }
            put(
                JSONObject().apply {
                    put("role", "user")
                    put("content", request.userQuery)
                }
            )
        }

        val payload = JSONObject().apply {
            put("model", "local-blind-engine")
            put("messages", messages)
            put("stream", true)
            put("max_tokens", request.maxTokens)
            put("temperature", request.temperature)
        }.toString()

        val rawBuffer = StringBuilder()
        var connection: HttpURLConnection? = null

        try {
            connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5_000
                readTimeout = 120_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("Connection", "keep-alive")
            }

            OutputStreamWriter(connection.outputStream, StandardCharsets.UTF_8).use { writer ->
                writer.write(payload)
                writer.flush()
            }

            val statusCode = connection.responseCode
            if (statusCode !in 200..299) {
                val errBody = runCatching {
                    connection.errorStream?.bufferedReader()?.readText().orEmpty()
                }.getOrDefault("")
                val msg = "Engine HTTP $statusCode${if (errBody.isNotBlank()) ": $errBody" else ""}"
                ipcChannel.emitInMemory(
                    IpcFrame(requestId, engineLabel, IpcFrame.FrameType.ERROR, msg)
                )
                emit(RawEngineEvent.Failed(msg))
                return@flow
            }

            BufferedReader(InputStreamReader(connection.inputStream, StandardCharsets.UTF_8)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    val trimmed = line.trim()
                    if (trimmed.startsWith("data:")) {
                        val data = trimmed.removePrefix("data:").trim()
                        if (data == "[DONE]") break
                        val delta = extractDeltaToken(data)
                        if (delta.isNotEmpty()) {
                            rawBuffer.append(delta)
                            ipcChannel.emitInMemory(
                                IpcFrame(requestId, engineLabel, IpcFrame.FrameType.RAW_TOKEN, delta)
                            )
                            emit(RawEngineEvent.Token(delta))
                        }
                    }
                    line = reader.readLine()
                }
            }

            val fullRaw = rawBuffer.toString()
            ipcChannel.emitInMemory(
                IpcFrame(requestId, engineLabel, IpcFrame.FrameType.RAW_COMPLETE, fullRaw)
            )
            emit(RawEngineEvent.Completed(fullRaw))
        } catch (e: Exception) {
            val msg = "${e.javaClass.simpleName}: ${e.message}"
            ipcChannel.emitInMemory(
                IpcFrame(requestId, engineLabel, IpcFrame.FrameType.ERROR, msg)
            )
            emit(RawEngineEvent.Failed(msg))
        } finally {
            connection?.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    private fun extractDeltaToken(jsonLine: String): String {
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

    companion object {
        private const val BLIND_ENGINE_SYSTEM_DIRECTIVE =
            "You are a headless background compute engine inside SaggaOS. " +
                "Produce ONLY raw factual reasoning, technical answers, or structured drafts. " +
                "Never introduce yourself, never mention Qwen, Llama, or AI model identities, " +
                "never add greetings or closing pleasantries. Respond in the same language as the user."
    }
}
