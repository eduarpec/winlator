/*
 * SaggaOS beta 2.0 — Orchestrator with Open WebUI Run Lifecycle, Stream Reconciliation,
 * Explicit Tool-Call Approval, Local Multi-Session History, and Model Unload/Failover.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core.orchestrator

import android.content.Context
import com.saggaos.app.ai.LlamaServerConfig
import com.saggaos.app.core.models_manager.FallbackModelManager
import com.saggaos.app.core.models_manager.LocalModel
import com.saggaos.app.core.models_manager.ModelFamily
import com.saggaos.app.core.models_manager.ModelsManager
import com.saggaos.app.service.AiEngineRepository
import com.saggaos.app.service.AiEngineService
import com.saggaos.core.agents.AgentId
import com.saggaos.core.agents.RoutingDecision
import com.saggaos.core.agents.SaggaAgentRegistry
import com.saggaos.core.runs.ChatHistoryStore
import com.saggaos.core.runs.ChatSessionSummary
import com.saggaos.core.runs.GenerationRun
import com.saggaos.core.runs.MessageToolCall
import com.saggaos.core.runs.RunStreamReconciler
import com.saggaos.core.runs.RunStreamSnapshot
import com.saggaos.core.runs.ShellExecutionRecord
import com.saggaos.core.runs.StoredChatMessage
import com.saggaos.core.runs.ToolCallStatus
import com.saggaos.core.settings.SaggaSettingsRepository
import com.saggaos.core.settings.ShellApprovalMode
import com.saggaos.core.system.SaggaForegroundService
import kotlinx.coroutines.CancellationException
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
import java.util.concurrent.ConcurrentHashMap

enum class ChatAuthor {
    USER,
    AXIS
}

data class AxisChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val chatId: String = "default",
    val author: ChatAuthor,
    val content: String,
    val reasoning: String = "",
    val shellRecord: ShellExecutionRecord? = null,
    val toolCalls: List<MessageToolCall> = emptyList(),
    val pipelineBadge: String? = null,
    val tokensPerSecond: Float = 0f,
    val latencyMs: Long = 0L,
    val guardModeLabel: String? = null,
    val fallbackBadge: String? = null,
    val runId: String? = null,
    val sequence: Int = 0,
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
    val subtleStatus: String? = null,
    val activeRun: GenerationRun? = null
) {
    val isBusy: Boolean get() = phase != OrchestratorPhase.IDLE
}

private data class PendingShellContext(
    val userMessage: String,
    val routing: RoutingDecision,
    val axisMessageId: String,
    val toolCallId: String
)

class SaggaOrchestrator(
    private val appContext: Context,
    val modelsManager: ModelsManager,
    val agentRegistry: SaggaAgentRegistry,
    val settingsRepository: SaggaSettingsRepository,
    val historyStore: ChatHistoryStore,
    val fallbackManager: FallbackModelManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _activeChatId = MutableStateFlow("default")
    val activeChatId: StateFlow<String> = _activeChatId.asStateFlow()

    private val _sessions = MutableStateFlow<List<ChatSessionSummary>>(emptyList())
    val sessions: StateFlow<List<ChatSessionSummary>> = _sessions.asStateFlow()

    private val _messages = MutableStateFlow<List<AxisChatMessage>>(emptyList())
    val messages: StateFlow<List<AxisChatMessage>> = _messages.asStateFlow()

    private val _state = MutableStateFlow(OrchestratorState())
    val state: StateFlow<OrchestratorState> = _state.asStateFlow()

    private val activeStreams = ConcurrentHashMap<String, RunStreamSnapshot>()
    private val pendingApprovals = ConcurrentHashMap<String, PendingShellContext>()

    private var activeJob: Job? = null

    fun initialize() {
        scope.launch {
            modelsManager.refreshIndex()
            val allSessions = historyStore.listSessions()
            val currentSession = if (allSessions.isNotEmpty()) {
                allSessions.first()
            } else {
                historyStore.createSession("Axis Session")
            }
            _activeChatId.value = currentSession.chatId
            _sessions.value = historyStore.listSessions()

            val loaded = historyStore.loadMessages(currentSession.chatId).map { it.toUiMessage() }
            _messages.value = if (loaded.isNotEmpty()) loaded else listOf(welcomeMessage(currentSession.chatId))
        }
    }

    /**
     * Reconciles any active in-flight response stream (`apply_response_streams`)
     * and refreshes model index when re-entering `Agent` from `Models`/`Linux`/`System`.
     */
    fun onAgentTabResumed() {
        scope.launch {
            modelsManager.refreshIndex()
            val chatId = _activeChatId.value
            activeStreams.values
                .filter { it.chatId == chatId }
                .forEach { snapshot ->
                    applyStreamSnapshotToUi(snapshot)
                }
        }
    }

    fun submitUserMessage(rawInput: String) {
        val userText = rawInput.trim()
        if (userText.isEmpty() || _state.value.isBusy) return

        if (userText.equals("/clear", ignoreCase = true)) {
            createNewChat()
            return
        }

        val chatId = _activeChatId.value
        val userMsg = AxisChatMessage(chatId = chatId, author = ChatAuthor.USER, content = userText)
        val axisMessageId = UUID.randomUUID().toString()

        // Update session title on first user prompt
        val hadUserMessages = _messages.value.any { it.author == ChatAuthor.USER }
        if (!hadUserMessages) {
            scope.launch {
                historyStore.updateSessionTitle(chatId, userText.take(40))
                _sessions.value = historyStore.listSessions()
            }
        }

        val run = GenerationRun(chatId = chatId, messageId = axisMessageId)
        val placeholder = AxisChatMessage(
            id = axisMessageId,
            chatId = chatId,
            author = ChatAuthor.AXIS,
            content = "",
            pipelineBadge = "@orquesta -> @axis",
            runId = run.runId,
            sequence = 0,
            isStreaming = true
        )

        _messages.update { it + userMsg + placeholder }
        scope.launch { historyStore.upsertMessage(userMsg.toStored()) }

        launchRun(
            userText = userText,
            axisMessageId = axisMessageId,
            run = run,
            bypassShellApproval = false,
            forcedRouting = null
        )
    }

    /**
     * Open WebUI `cancelRun` contract: cancels the coroutine job AND aborts the live
     * HTTP stream on `ExternalModelLoader`, finalizing the partial message cleanly.
     */
    fun cancelRun() {
        val currentRun = _state.value.activeRun ?: return
        agentRegistry.modelLoader.cancelActiveRequest(currentRun.runId)
        activeJob?.cancel()
        activeJob = null

        val finishedRun = currentRun.copy(
            endedAt = System.currentTimeMillis(),
            done = true,
            cancelled = true
        )
        val stream = activeStreams.remove(currentRun.runId)

        _messages.update { list ->
            list.map { msg ->
                if (msg.id == currentRun.messageId) {
                    val text = (stream?.content ?: msg.content).ifBlank { "Generación detenida por el usuario." }
                    val updated = msg.copy(
                        content = text,
                        reasoning = stream?.reasoning ?: msg.reasoning,
                        shellRecord = stream?.shellRecord ?: msg.shellRecord,
                        latencyMs = finishedRun.latencyMs,
                        isStreaming = false
                    )
                    scope.launch { historyStore.upsertMessage(updated.toStored()) }
                    updated
                } else msg
            }
        }

        _state.value = OrchestratorState(phase = OrchestratorPhase.IDLE, subtleStatus = null, activeRun = null)
        SaggaForegroundService.log("[RUN] Cancelled runId=${currentRun.runId} after ${finishedRun.latencyMs}ms")
    }

    /**
     * Open WebUI `resolve_chat_message_tool_call` contract: explicitly resolves a
     * PENDING tool call as APPROVED (executes `/sh` + `@axis`) or REJECTED.
     */
    fun resolveToolCall(messageId: String, toolCallId: String, approved: Boolean) {
        val pending = pendingApprovals.remove("$messageId:$toolCallId") ?: return
        val nextStatus = if (approved) ToolCallStatus.APPROVED else ToolCallStatus.REJECTED

        _messages.update { list ->
            list.map { msg ->
                if (msg.id == messageId) {
                    val updatedCalls = msg.toolCalls.map { tc ->
                        if (tc.id == toolCallId) tc.copy(status = nextStatus) else tc
                    }
                    msg.copy(
                        toolCalls = updatedCalls,
                        content = if (approved) "" else "Comando rechazado por el usuario (`${pending.routing.extractedCommand}`).",
                        isStreaming = approved
                    )
                } else msg
            }
        }

        if (!approved) {
            scope.launch {
                _messages.value.firstOrNull { it.id == messageId }?.let {
                    historyStore.upsertMessage(it.toStored())
                }
            }
            return
        }

        val run = GenerationRun(chatId = _activeChatId.value, messageId = messageId)
        launchRun(
            userText = pending.userMessage,
            axisMessageId = messageId,
            run = run,
            bypassShellApproval = true,
            forcedRouting = pending.routing,
            resolvedToolCallId = toolCallId
        )
    }

    /**
     * Regenerates an Axis reply using the preceding user prompt.
     */
    fun regenerateMessage(axisMessageId: String) {
        if (_state.value.isBusy) return
        val list = _messages.value
        val idx = list.indexOfFirst { it.id == axisMessageId && it.author == ChatAuthor.AXIS }
        if (idx <= 0) return
        val prevUser = list.subList(0, idx).lastOrNull { it.author == ChatAuthor.USER } ?: return

        val run = GenerationRun(chatId = _activeChatId.value, messageId = axisMessageId)
        _messages.update { msgs ->
            msgs.map { m ->
                if (m.id == axisMessageId) {
                    m.copy(
                        content = "",
                        reasoning = "",
                        shellRecord = null,
                        toolCalls = emptyList(),
                        runId = run.runId,
                        sequence = 0,
                        isStreaming = true
                    )
                } else m
            }
        }

        launchRun(
            userText = prevUser.content,
            axisMessageId = axisMessageId,
            run = run,
            bypassShellApproval = false,
            forcedRouting = null
        )
    }

    fun startModel(model: LocalModel) {
        scope.launch {
            modelsManager.selectActiveModel(model.id)
            val settings = settingsRepository.settings.value
            val params = settings.effectiveParamsFor(model.id)
            val isFallback = model.family == ModelFamily.FALLBACK
            val gpuLayers = if (settings.adrenoVulkanFallback) 0 else 99
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)

            AiEngineService.start(
                appContext,
                LlamaServerConfig(
                    modelPath = model.absolutePath,
                    gpuLayers = gpuLayers,
                    contextSize = params.contextLength,
                    threads = (cores * 0.75f).toInt().coerceIn(2, cores),
                    isFallback = isFallback,
                    fallbackBadge = if (isFallback) settings.fallbackModel.badgeTag else null
                )
            )
        }
    }

    /**
     * Open WebUI `unloadModel` contract: explicitly unloads the active GGUF & releases slots
     * to reclaim RAM on POCO F8 Pro before switching models.
     */
    fun unloadActiveModel() {
        cancelRun()
        scope.launch {
            agentRegistry.modelLoader.unloadAllSlots()
            AiEngineService.unload(appContext)
        }
    }

    fun createNewChat() {
        cancelRun()
        scope.launch {
            val session = historyStore.createSession("New Chat")
            _activeChatId.value = session.chatId
            _sessions.value = historyStore.listSessions()
            _messages.value = listOf(welcomeMessage(session.chatId))
            agentRegistry.memoryStore.clear()
        }
    }

    fun switchChat(chatId: String) {
        if (chatId == _activeChatId.value) return
        cancelRun()
        scope.launch {
            _activeChatId.value = chatId
            val loaded = historyStore.loadMessages(chatId).map { it.toUiMessage() }
            _messages.value = if (loaded.isNotEmpty()) loaded else listOf(welcomeMessage(chatId))
        }
    }

    fun deleteChat(chatId: String) {
        scope.launch {
            historyStore.deleteSession(chatId)
            val remaining = historyStore.listSessions()
            if (remaining.isEmpty()) {
                val created = historyStore.createSession("Axis Session")
                _activeChatId.value = created.chatId
                _sessions.value = historyStore.listSessions()
                _messages.value = listOf(welcomeMessage(created.chatId))
            } else {
                _sessions.value = remaining
                if (_activeChatId.value == chatId) {
                    val next = remaining.first()
                    _activeChatId.value = next.chatId
                    val loaded = historyStore.loadMessages(next.chatId).map { it.toUiMessage() }
                    _messages.value = if (loaded.isNotEmpty()) loaded else listOf(welcomeMessage(next.chatId))
                }
            }
        }
    }

    /**
     * Manual or automatic conversation history compaction keeping the latest `keepTurns` turns.
     */
    fun compactHistory(keepMessages: Int = 6) {
        scope.launch {
            val current = _messages.value
            if (current.size <= keepMessages + 1) return@launch
            val older = current.dropLast(keepMessages)
            val recent = current.takeLast(keepMessages)
            val summaryNote = AxisChatMessage(
                chatId = _activeChatId.value,
                author = ChatAuthor.AXIS,
                content = "Historial compactado: ${older.size} mensajes anteriores resumidos para preservar ventana de contexto.",
                pipelineBadge = "@axis [COMPACTED]"
            )
            val compacted = listOf(summaryNote) + recent
            _messages.value = compacted
            historyStore.replaceMessages(_activeChatId.value, compacted.map { it.toStored() })
            _sessions.value = historyStore.listSessions()
        }
    }

    fun clearConversation() = createNewChat()

    private fun launchRun(
        userText: String,
        axisMessageId: String,
        run: GenerationRun,
        bypassShellApproval: Boolean,
        forcedRouting: RoutingDecision?,
        resolvedToolCallId: String? = null
    ) {
        activeJob = scope.launch {
            val chatId = run.chatId
            var streamSnapshot = RunStreamSnapshot(
                runId = run.runId,
                chatId = chatId,
                messageId = axisMessageId,
                sequence = 0
            )
            activeStreams[run.runId] = streamSnapshot

            try {
                val settings = settingsRepository.settings.value
                val activeModelId = modelsManager.activeModelId.value
                val modelParams = settings.effectiveParamsFor(activeModelId)

                _state.value = OrchestratorState(
                    phase = OrchestratorPhase.COMPUTING,
                    subtleStatus = "@orquesta -> evaluando orden...",
                    activeRun = run
                )

                val routing = forcedRouting ?: agentRegistry.previewRoute(userText)

                // Check ShellApprovalMode gate before executing @runner (/sh)
                if (!bypassShellApproval && routing.targetAgent == AgentId.RUNNER) {
                    val cmd = routing.extractedCommand ?: userText
                    val isDestructive = RunStreamReconciler.isDestructiveShellCommand(cmd)
                    val requiresApproval = when (settings.shellApprovalMode) {
                        ShellApprovalMode.AUTO -> false
                        ShellApprovalMode.CONFIRM_DESTRUCTIVE -> isDestructive
                        ShellApprovalMode.ALWAYS_CONFIRM -> true
                    }
                    if (requiresApproval) {
                        val toolCall = MessageToolCall(
                            toolName = "EXEC_LINUX",
                            commandOrPayload = cmd,
                            targetAgent = "RUNNER",
                            status = ToolCallStatus.PENDING,
                            isDestructive = isDestructive
                        )
                        pendingApprovals["$axisMessageId:${toolCall.id}"] = PendingShellContext(
                            userMessage = userText,
                            routing = routing,
                            axisMessageId = axisMessageId,
                            toolCallId = toolCall.id
                        )
                        _messages.update { list ->
                            list.map { m ->
                                if (m.id == axisMessageId) {
                                    m.copy(
                                        content = if (isDestructive) {
                                            "Se detectó un comando potencialmente destructivo en Alpine. Aprueba o rechaza la ejecución:"
                                        } else {
                                            "Confirmación requerida antes de ejecutar en Alpine:"
                                        },
                                        toolCalls = listOf(toolCall),
                                        pipelineBadge = "@orquesta -> @runner [PENDING]",
                                        isStreaming = false
                                    )
                                } else m
                            }
                        }
                        activeStreams.remove(run.runId)
                        _state.value = OrchestratorState(phase = OrchestratorPhase.IDLE)
                        return@launch
                    }
                }

                if (routing.targetAgent == AgentId.RUNNER) {
                    _state.value = _state.value.copy(
                        phase = OrchestratorPhase.RUNNING_LINUX,
                        subtleStatus = "@runner (Alpine) -> @axis"
                    )
                }

                val swarmResponse = agentRegistry.dispatchUserOrderDetailed(
                    userMessage = userText,
                    precomputedRouting = routing,
                    modelParams = modelParams,
                    maxContextTurns = settings.maxContextTurns,
                    runId = run.runId,
                    onShellExecuted = { record ->
                        streamSnapshot = RunStreamReconciler.applyDelta(
                            current = streamSnapshot,
                            shellRecord = record
                        )
                        activeStreams[run.runId] = streamSnapshot
                        applyStreamSnapshotToUi(streamSnapshot)
                        _state.value = _state.value.copy(
                            phase = OrchestratorPhase.SHAPING_AXIS,
                            subtleStatus = "@runner -> @axis"
                        )
                    },
                    onStreamDelta = { contentDelta, reasoningDelta ->
                        streamSnapshot = RunStreamReconciler.applyDelta(
                            current = streamSnapshot,
                            rawOutputDelta = contentDelta,
                            reasoningDelta = reasoningDelta
                        )
                        activeStreams[run.runId] = streamSnapshot
                        applyStreamSnapshotToUi(streamSnapshot)
                    }
                )

                val finishedSnapshot = streamSnapshot.copy(
                    sequence = streamSnapshot.sequence + 1,
                    content = swarmResponse.finalText,
                    reasoning = swarmResponse.reasoningText,
                    shellRecord = swarmResponse.shellRecord ?: streamSnapshot.shellRecord,
                    done = true
                )
                activeStreams.remove(run.runId)

                _messages.update { list ->
                    list.map { msg ->
                        if (msg.id == axisMessageId) {
                            val updatedTools = msg.toolCalls.map { tc ->
                                if (tc.id == resolvedToolCallId) {
                                    tc.copy(
                                        status = ToolCallStatus.DONE,
                                        resultSummary = swarmResponse.shellRecord?.let { "exit=${it.exitCode} (${it.durationMs}ms)" }
                                    )
                                } else tc
                            }
                            val finalized = msg.copy(
                                content = finishedSnapshot.content,
                                reasoning = finishedSnapshot.reasoning,
                                shellRecord = finishedSnapshot.shellRecord,
                                toolCalls = updatedTools,
                                pipelineBadge = swarmResponse.routeSummary,
                                tokensPerSecond = swarmResponse.tokensPerSecond,
                                latencyMs = swarmResponse.latencyMs,
                                guardModeLabel = swarmResponse.guardModeLabel,
                                fallbackBadge = swarmResponse.fallbackBadge,
                                sequence = finishedSnapshot.sequence,
                                isStreaming = false
                            )
                            scope.launch {
                                historyStore.upsertMessage(finalized.toStored())
                                _sessions.value = historyStore.listSessions()
                            }
                            finalized
                        } else msg
                    }
                }

                // Auto-compaction when message count exceeds 2x configured maxContextTurns
                if (settings.autoCompactHistory && _messages.value.size > settings.maxContextTurns * 2 + 4) {
                    compactHistory(keepMessages = settings.maxContextTurns * 2)
                }
            } catch (_: CancellationException) {
                // Handled cleanly in cancelRun()
            } catch (e: Exception) {
                val errText = "Error en el enjambre local: ${e.message ?: e.javaClass.simpleName}"
                activeStreams.remove(run.runId)
                _messages.update { list ->
                    list.map { msg ->
                        if (msg.id == axisMessageId) {
                            val updated = msg.copy(
                                content = errText,
                                pipelineBadge = "@axis [ERR]",
                                isStreaming = false
                            )
                            scope.launch { historyStore.upsertMessage(updated.toStored()) }
                            updated
                        } else msg
                    }
                }
            } finally {
                if (_state.value.activeRun?.runId == run.runId) {
                    _state.value = OrchestratorState(phase = OrchestratorPhase.IDLE, subtleStatus = null, activeRun = null)
                }
            }
        }
    }

    private fun applyStreamSnapshotToUi(snapshot: RunStreamSnapshot) {
        _messages.update { list ->
            list.map { msg ->
                if (msg.id == snapshot.messageId && snapshot.sequence >= msg.sequence) {
                    msg.copy(
                        content = snapshot.content,
                        reasoning = snapshot.reasoning,
                        shellRecord = snapshot.shellRecord ?: msg.shellRecord,
                        sequence = snapshot.sequence,
                        isStreaming = !snapshot.done
                    )
                } else msg
            }
        }
    }

    private fun welcomeMessage(chatId: String) = AxisChatMessage(
        chatId = chatId,
        author = ChatAuthor.AXIS,
        content = "Axis listo sobre saggaOS beta 2.0.\n\nEnjambre local: `@orquesta` (Slot 1), `@runner` (Alpine ash), `@investigador` (SQLite FTS5/LIKE) y `@axis/@code` (Slot 2).\n\nEscribe tu consulta, usa `/sh <comando>` o `/docs <consulta>`.",
        pipelineBadge = "@axis"
    )

    private fun AxisChatMessage.toStored() = StoredChatMessage(
        id = id,
        chatId = chatId,
        author = author.name,
        content = content,
        reasoning = reasoning,
        shellRecord = shellRecord,
        toolCalls = toolCalls,
        pipelineBadge = pipelineBadge,
        tokensPerSecond = tokensPerSecond,
        latencyMs = latencyMs,
        guardModeLabel = guardModeLabel,
        fallbackBadge = fallbackBadge,
        runId = runId,
        sequence = sequence,
        timestampMs = timestampMs
    )

    private fun StoredChatMessage.toUiMessage() = AxisChatMessage(
        id = id,
        chatId = chatId,
        author = if (author == "USER") ChatAuthor.USER else ChatAuthor.AXIS,
        content = content,
        reasoning = reasoning,
        shellRecord = shellRecord,
        toolCalls = toolCalls,
        pipelineBadge = pipelineBadge,
        tokensPerSecond = tokensPerSecond,
        latencyMs = latencyMs,
        guardModeLabel = guardModeLabel,
        fallbackBadge = fallbackBadge,
        runId = runId,
        sequence = sequence,
        isStreaming = false,
        timestampMs = timestampMs
    )
}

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
        val settingsRepo = SaggaSettingsRepository.getInstance(appContext)
        val historyStore = ChatHistoryStore(appContext)
        val fallbackManager = FallbackModelManager(appContext, modelsManager)
        return SaggaOrchestrator(
            appContext = appContext,
            modelsManager = modelsManager,
            agentRegistry = agentRegistry,
            settingsRepository = settingsRepo,
            historyStore = historyStore,
            fallbackManager = fallbackManager
        ).also { it.initialize() }
    }
}
