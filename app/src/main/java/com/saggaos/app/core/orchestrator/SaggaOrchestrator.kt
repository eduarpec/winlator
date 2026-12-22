/*
 * SaggaOS beta 2.0 — Orchestrator Bridge (Layer 2 -> SaggaAgentRegistry)
 * Delegates user orders to SaggaAgentRegistry.dispatchUserOrderDetailed() so every
 * message flows through @orquesta -> (@runner / @investigador / @axis+@code) -> @axis.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core.orchestrator

import android.content.Context
import com.saggaos.app.core.models_manager.ModelsManager
import com.saggaos.core.agents.SaggaAgentRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

enum class ChatAuthor {
    USER,
    AXIS
}

data class AxisChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val author: ChatAuthor,
    val content: String,
    val pipelineBadge: String? = null,
    val isStreaming: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

enum class OrchestratorPhase {
    IDLE,
    RUNNING_LINUX,
    COMPUTING,
    SHAPING_AXIS
}

data class OrchestratorState(
    val phase: OrchestratorPhase = OrchestratorPhase.IDLE,
    val subtleStatus: String? = null
) {
    val isBusy: Boolean get() = phase != OrchestratorPhase.IDLE
}

/**
 * Reactive chat facade backed by [SaggaAgentRegistry] (saggaOS beta 2.0 multi-agent swarm).
 * Layer 1 (ui/chat) talks ONLY to SaggaOrchestrator and receives ONLY @axis-consolidated responses.
 */
class SaggaOrchestrator(
    val modelsManager: ModelsManager,
    val agentRegistry: SaggaAgentRegistry
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _messages = MutableStateFlow<List<AxisChatMessage>>(emptyList())
    val messages: StateFlow<List<AxisChatMessage>> = _messages.asStateFlow()

    private val _state = MutableStateFlow(OrchestratorState())
    val state: StateFlow<OrchestratorState> = _state.asStateFlow()

    private var activeJob: Job? = null

    fun initialize() {
        scope.launch {
            modelsManager.refreshIndex()
            val history = agentRegistry.memoryStore.load()
            if (_messages.value.isEmpty()) {
                if (history.isNotEmpty()) {
                    _messages.value = history.flatMap { turn ->
                        listOf(
                            AxisChatMessage(author = ChatAuthor.USER, content = turn.userPrompt, timestampMs = turn.timestampMs),
                            AxisChatMessage(author = ChatAuthor.AXIS, content = turn.axisResponse, timestampMs = turn.timestampMs)
                        )
                    }
                } else {
                    _messages.value = listOf(
                        AxisChatMessage(
                            author = ChatAuthor.AXIS,
                            content = "Axis listo sobre saggaOS beta 2.0.\n\nEnjambre local activo: `@orquesta` (Slot 1), `@runner` (Alpine ash), `@investigador` (SQLite FTS5 + BM25) y `@axis/@code` (Slot 2).\n\nEscribe tu consulta, usa `/sh <comando>` para Alpine o `/docs <consulta>` para búsqueda FTS5.",
                            pipelineBadge = "@axis"
                        )
                    )
                }
            }
        }
    }

    fun submitUserMessage(rawInput: String) {
        val userText = rawInput.trim()
        if (userText.isEmpty() || _state.value.isBusy) return

        val userMsg = AxisChatMessage(author = ChatAuthor.USER, content = userText)
        val axisPlaceholderId = UUID.randomUUID().toString()

        val initialBadge = "@orquesta -> @axis"
        _messages.update {
            it + userMsg + AxisChatMessage(
                id = axisPlaceholderId,
                author = ChatAuthor.AXIS,
                content = "",
                pipelineBadge = initialBadge,
                isStreaming = true
            )
        }

        activeJob = scope.launch {
            try {
                _state.value = OrchestratorState(
                    phase = OrchestratorPhase.COMPUTING,
                    subtleStatus = "@orquesta -> @axis"
                )

                val swarmResponse = agentRegistry.dispatchUserOrderDetailed(userText)

                _messages.update { list ->
                    list.map { msg ->
                        if (msg.id == axisPlaceholderId) {
                            msg.copy(
                                content = swarmResponse.finalText,
                                pipelineBadge = swarmResponse.routeSummary,
                                isStreaming = false
                            )
                        } else {
                            msg
                        }
                    }
                }
            } catch (e: Exception) {
                val errText = "Error en el enjambre local: ${e.message ?: e.javaClass.simpleName}"
                _messages.update { list ->
                    list.map { msg ->
                        if (msg.id == axisPlaceholderId) {
                            msg.copy(
                                content = errText,
                                pipelineBadge = "@axis [ERR]",
                                isStreaming = false
                            )
                        } else {
                            msg
                        }
                    }
                }
            } finally {
                _state.value = OrchestratorState(phase = OrchestratorPhase.IDLE, subtleStatus = null)
            }
        }
    }

    fun clearConversation() {
        activeJob?.cancel()
        scope.launch {
            agentRegistry.memoryStore.clear()
            _state.value = OrchestratorState()
            _messages.value = listOf(
                AxisChatMessage(
                    author = ChatAuthor.AXIS,
                    content = "Memoria de conversación reiniciada. ¿En qué trabajamos ahora?",
                    pipelineBadge = "@axis"
                )
            )
        }
    }
}

/**
 * Single modular container holding the saggaOS beta 2.0 runtime graph.
 */
object SaggaCoreRuntime {
    @Volatile
    private var orchestratorInstance: SaggaOrchestrator? = null

    fun getOrchestrator(context: Context): SaggaOrchestrator {
        return orchestratorInstance ?: synchronized(this) {
            orchestratorInstance ?: buildGraph(context.applicationContext).also {
                orchestratorInstance = it
            }
        }
    }

    private fun buildGraph(appContext: Context): SaggaOrchestrator {
        val modelsManager = ModelsManager(appContext)
        val agentRegistry = SaggaAgentRegistry.getInstance(appContext)
        return SaggaOrchestrator(
            modelsManager = modelsManager,
            agentRegistry = agentRegistry
        ).also { it.initialize() }
    }
}
