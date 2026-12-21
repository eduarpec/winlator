/*
 * SaggaOS — Blind Orchestrator (Layer 2: core/orchestrator)
 * Routes User <-> Embedded Linux <-> BlindComputeEngine <-> AxisPersonaLayer.
 * Raw model output is strictly isolated and NEVER sent directly to ui/chat.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core.orchestrator

import android.content.Context
import com.saggaos.app.core.axis_persona.AxisMemoryStore
import com.saggaos.app.core.axis_persona.AxisPersonaLayer
import com.saggaos.app.core.engine.BlindComputeEngine
import com.saggaos.app.core.engine.EngineComputeRequest
import com.saggaos.app.core.engine.IpcFrame
import com.saggaos.app.core.engine.RawEngineEvent
import com.saggaos.app.core.engine.SaggaIpcChannel
import com.saggaos.app.core.linux.LinuxCommandExecutor
import com.saggaos.app.core.linux.LinuxCommandResult
import com.saggaos.app.core.models_manager.ModelsManager
import com.saggaos.app.service.AiEngineRepository
import com.saggaos.app.service.EngineStatus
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
 * Decoupled 3-layer orchestrator ready for direct export into Open Axis / Axis.
 * Layer 1 (ui/chat) talks ONLY to SaggaOrchestrator and receives ONLY Axis-shaped messages.
 */
class SaggaOrchestrator(
    val modelsManager: ModelsManager,
    private val linuxExecutor: LinuxCommandExecutor,
    private val ipcChannel: SaggaIpcChannel,
    private val computeEngine: BlindComputeEngine,
    private val axisPersona: AxisPersonaLayer,
    private val memoryStore: AxisMemoryStore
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
            val history = memoryStore.load()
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
                            content = "Axis listo sobre Sagga OS. Los modelos locales operan en segundo plano como motores de cálculo aislados; todo lo que ves aquí pasa por esta capa.\n\nEscribe tu consulta o usa `/sh <comando>` para ejecutar en el subsistema Linux embebido."
                        )
                    )
                }
            }
        }
    }

    fun submitUserMessage(rawInput: String) {
        val userText = rawInput.trim()
        if (userText.isEmpty() || _state.value.isBusy) return

        val requestId = UUID.randomUUID().toString().take(8)
        val userMsg = AxisChatMessage(author = ChatAuthor.USER, content = userText)
        val axisPlaceholderId = UUID.randomUUID().toString()

        val activeModel = modelsManager.activeModel
        val engineLabel = activeModel?.family?.displayName ?: "Local Engine"
        val pipelineBadge = "$engineLabel -> Axis"

        _messages.update {
            it + userMsg + AxisChatMessage(
                id = axisPlaceholderId,
                author = ChatAuthor.AXIS,
                content = "",
                pipelineBadge = pipelineBadge,
                isStreaming = true
            )
        }

        activeJob = scope.launch {
            try {
                // Step 1: Optional synchronous embedded Linux execution (/sh <cmd> or /linux <cmd>)
                val linuxCommand = extractLinuxCommand(userText)
                var linuxResult: LinuxCommandResult? = null
                if (linuxCommand != null) {
                    _state.value = OrchestratorState(
                        phase = OrchestratorPhase.RUNNING_LINUX,
                        subtleStatus = "Alpine Linux -> Axis"
                    )
                    linuxResult = linuxExecutor.executeSync(linuxCommand)
                    ipcChannel.emitInMemory(
                        IpcFrame(
                            requestId = requestId,
                            sourceEngine = "Alpine",
                            type = IpcFrame.FrameType.LINUX_OUTPUT,
                            payload = linuxResult.toRawSummary()
                        )
                    )

                    // If inference engine is offline, Axis still responds cleanly with Linux output
                    if (AiEngineRepository.state.value.status != EngineStatus.ONLINE) {
                        val shaped = axisPersona.shapeLinuxOnlyResponse(linuxResult)
                        finalizeAxisMessage(axisPlaceholderId, userText, shaped, "Alpine -> Axis")
                        return@launch
                    }
                }

                // Step 2: Query blind compute engine (raw tokens never touch UI directly)
                _state.value = OrchestratorState(
                    phase = OrchestratorPhase.COMPUTING,
                    subtleStatus = pipelineBadge
                )

                val request = EngineComputeRequest(
                    userQuery = if (linuxResult != null) {
                        "Explain and summarize the result of the executed Linux command clearly for the user: $linuxCommand"
                    } else {
                        userText
                    },
                    memoryContext = memoryStore.buildCompactContext(),
                    linuxContext = linuxResult?.toRawSummary().orEmpty()
                )

                val rawAccumulator = StringBuilder()
                var failedReason: String? = null

                computeEngine.streamRawCompute(requestId, engineLabel, request).collect { event ->
                    when (event) {
                        is RawEngineEvent.Token -> {
                            rawAccumulator.append(event.chunk)
                            val shapedStream = axisPersona.shapeStreamingDraft(rawAccumulator.toString())
                            updateStreamingAxisMessage(axisPlaceholderId, shapedStream, pipelineBadge)
                        }
                        is RawEngineEvent.Completed -> {
                            _state.value = OrchestratorState(
                                phase = OrchestratorPhase.SHAPING_AXIS,
                                subtleStatus = pipelineBadge
                            )
                        }
                        is RawEngineEvent.Failed -> {
                            failedReason = event.reason
                        }
                    }
                }

                // Step 3: Axis Persona final shaping & memory persistence
                val finalAxisText = if (failedReason != null && rawAccumulator.isEmpty()) {
                    if (linuxResult != null) {
                        axisPersona.shapeLinuxOnlyResponse(linuxResult)
                    } else {
                        axisPersona.shapeEngineUnavailable(failedReason.orEmpty(), activeModel?.displayName)
                    }
                } else {
                    axisPersona.shapeFinalResponse(rawAccumulator.toString(), linuxResult)
                }

                finalizeAxisMessage(axisPlaceholderId, userText, finalAxisText, pipelineBadge)
            } finally {
                _state.value = OrchestratorState(phase = OrchestratorPhase.IDLE, subtleStatus = null)
            }
        }
    }

    fun clearConversation() {
        activeJob?.cancel()
        scope.launch {
            memoryStore.clear()
            _state.value = OrchestratorState()
            _messages.value = listOf(
                AxisChatMessage(
                    author = ChatAuthor.AXIS,
                    content = "Memoria de conversación reiniciada. ¿En qué trabajamos ahora?"
                )
            )
        }
    }

    private fun updateStreamingAxisMessage(id: String, shapedText: String, badge: String) {
        _messages.update { list ->
            list.map { msg ->
                if (msg.id == id) {
                    msg.copy(content = shapedText, pipelineBadge = badge, isStreaming = true)
                } else {
                    msg
                }
            }
        }
    }

    private suspend fun finalizeAxisMessage(
        id: String,
        userPrompt: String,
        finalAxisText: String,
        badge: String
    ) {
        _messages.update { list ->
            list.map { msg ->
                if (msg.id == id) {
                    msg.copy(content = finalAxisText, pipelineBadge = badge, isStreaming = false)
                } else {
                    msg
                }
            }
        }
        memoryStore.recordTurn(userPrompt, finalAxisText)
    }

    private fun extractLinuxCommand(input: String): String? {
        return when {
            input.startsWith("/sh ", ignoreCase = true) -> input.removeRange(0, 4).trim().takeIf { it.isNotEmpty() }
            input.startsWith("/linux ", ignoreCase = true) -> input.removeRange(0, 7).trim().takeIf { it.isNotEmpty() }
            else -> null
        }
    }
}

/**
 * Lightweight modular container holding the decoupled Sagga OS Core graph.
 * Designed so Open Axis / Axis can instantiate this single core object directly.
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
        val linuxExecutor = LinuxCommandExecutor(appContext)
        val ipcChannel = SaggaIpcChannel()
        val computeEngine = BlindComputeEngine(ipcChannel)
        val axisPersona = AxisPersonaLayer()
        val memoryStore = AxisMemoryStore(appContext)
        return SaggaOrchestrator(
            modelsManager = modelsManager,
            linuxExecutor = linuxExecutor,
            ipcChannel = ipcChannel,
            computeEngine = computeEngine,
            axisPersona = axisPersona,
            memoryStore = memoryStore
        ).also { it.initialize() }
    }
}
