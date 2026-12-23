/*
 * SaggaOS beta 2.0 — Native Linux ARM64 + Local AI Core State Bus
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.service

import com.saggaos.app.ai.LlamaServerConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File

enum class EngineStatus {
    STOPPED,
    BOOTING,
    ONLINE,
    ERROR
}

data class AiEngineState(
    val status: EngineStatus = EngineStatus.STOPPED,
    val config: LlamaServerConfig = LlamaServerConfig(),
    val pid: Int = -1,
    val processRssMb: Long = 0L,
    val systemUsedRamMb: Long = 0L,
    val systemTotalRamMb: Long = 0L,
    val tokensPerSecond: Float = 0f,
    val errorMessage: String? = null,
    val isFallbackActive: Boolean = false,
    val fallbackBadge: String? = null,
    val adrenoCpuForced: Boolean = false,
    val authProtected: Boolean = false
) {
    val modelName: String
        get() = config.modelPath
            .takeIf { it.isNotBlank() }
            ?.let { File(it).name }
            ?: "NO_MODEL"

    val endpointDisplay: String
        get() = "${config.strictHost}:${config.port}"

    val isActive: Boolean
        get() = status == EngineStatus.BOOTING || status == EngineStatus.ONLINE
}

/**
 * Shared reactive state bus between AiEngineService, ProotBridge, and the Jetpack Compose UI.
 */
object AiEngineRepository {
    private const val MAX_LOG_LINES = 800

    private val _state = MutableStateFlow(AiEngineState())
    val state: StateFlow<AiEngineState> = _state.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    fun updateState(transform: (AiEngineState) -> AiEngineState) {
        _state.update(transform)
    }

    fun appendLog(line: String) {
        _logs.update { current ->
            val next = current + line
            if (next.size > MAX_LOG_LINES) next.takeLast(MAX_LOG_LINES) else next
        }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }
}
