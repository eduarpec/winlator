/*
 * SaggaOS beta 2.0 — Core Agents: SaggaAgentRegistry
 * Single unified facade supporting streaming deltas, runId cancellation, structured /sh records,
 * ModelParams personalization, and explicit tool-call approval gates.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import android.content.Context
import com.saggaos.app.core.axis_persona.AxisMemoryStore
import com.saggaos.app.core.axis_persona.AxisPersonaLayer
import com.saggaos.core.models_manager.LocalCircuitBreaker
import com.saggaos.core.models_manager.ModeloGuardEngine
import com.saggaos.core.models_manager.ThermalRamMonitor
import com.saggaos.core.runs.ShellExecutionRecord
import com.saggaos.core.settings.ModelParams
import com.saggaos.core.system.AlpineProotLauncher
import com.saggaos.core.system.ExternalModelLoader
import com.saggaos.core.system.SaggaForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SaggaAgentRegistry(private val appContext: Context) {

    val modelLoader: ExternalModelLoader = ExternalModelLoader(appContext)
    val alpineLauncher: AlpineProotLauncher = AlpineProotLauncher(appContext)
    val thermalRamMonitor: ThermalRamMonitor = ThermalRamMonitor(appContext)
    val slot2Breaker: LocalCircuitBreaker = LocalCircuitBreaker("slot2-hotswap")
    val guardEngine: ModeloGuardEngine = ModeloGuardEngine(thermalRamMonitor, slot2Breaker)

    val taskManager: SaggaTaskManager = SaggaTaskManager(appContext)
    val memoryStore: AxisMemoryStore = AxisMemoryStore(appContext)
    val personaLayer: AxisPersonaLayer = AxisPersonaLayer()

    val orquestaRouter: OrquestaRouter = OrquestaRouter(modelLoader)
    val investigadorEngine: InvestigadorDocsEngine = InvestigadorDocsEngine(
        context = appContext,
        modelLoader = modelLoader,
        guardEngine = guardEngine
    )
    val runnerEngine: RunnerShellEngine = RunnerShellEngine(
        alpineLauncher = alpineLauncher,
        modelLoader = modelLoader
    )
    val axisDirector: AxisDirectorEngine = AxisDirectorEngine(
        modelLoader = modelLoader,
        guardEngine = guardEngine,
        memoryStore = memoryStore,
        personaLayer = personaLayer
    )

    suspend fun dispatchUserOrder(userMessage: String): String =
        dispatchUserOrderDetailed(userMessage).finalText

    /**
     * Evaluates the routing decision via @orquesta without running the specialist yet
     * (used by SaggaOrchestrator to enforce ShellApprovalMode before running `/sh`).
     */
    suspend fun previewRoute(userMessage: String): RoutingDecision =
        orquestaRouter.route(userMessage.trim())

    suspend fun dispatchUserOrderDetailed(
        userMessage: String,
        precomputedRouting: RoutingDecision? = null,
        hiddenContext: Map<String, String> = emptyMap(),
        modelParams: ModelParams = ModelParams(),
        maxContextTurns: Int = 4,
        runId: String? = null,
        onShellExecuted: (suspend (ShellExecutionRecord) -> Unit)? = null,
        onStreamDelta: (suspend (contentDelta: String, reasoningDelta: String) -> Unit)? = null
    ): SwarmResponse = withContext(Dispatchers.IO) {
        val trimmed = userMessage.trim()
        if (trimmed.isEmpty()) {
            return@withContext SwarmResponse(
                finalText = "Escribe una orden o comando `/sh <cmd>` para iniciar.",
                routeSummary = "@axis"
            )
        }

        val linuxHealthy = alpineLauncher.isHealthy()
        val routing = precomputedRouting ?: orquestaRouter.route(trimmed)

        var capturedShellRecord: ShellExecutionRecord? = null
        val precomputedObservation: String? = when (routing.targetAgent) {
            AgentId.RUNNER -> {
                val cmd = routing.extractedCommand ?: trimmed
                val report = runnerEngine.run(cmd)
                capturedShellRecord = report.shellRecord
                onShellExecuted?.invoke(report.shellRecord)
                buildString {
                    appendLine(report.statusLine)
                    if (report.sanitizedOutput.isNotBlank()) {
                        appendLine("```")
                        appendLine(report.sanitizedOutput)
                        append("```")
                    }
                }.trim()
            }

            AgentId.INVESTIGADOR -> {
                val query = routing.searchQuery ?: trimmed
                val research = investigadorEngine.research(
                    query = query,
                    requireMultiDocSynthesis = trimmed.contains("compara", true) ||
                        trimmed.contains("resume", true),
                    linuxHealthy = linuxHealthy
                )
                val engineTag = if (research.usedLikeFallback) "LIKE" else "FTS5"
                buildString {
                    appendLine("[$engineTag ${research.elapsedMs}ms | hits=${research.hits.size} | tokens=${research.totalTokens} | swap=${research.usedLlmSynthesis}]")
                    append(research.summary)
                }.trim()
            }

            else -> null
        }

        val response = axisDirector.run(
            userOrder = trimmed,
            routingDecision = routing,
            initialContextVariables = hiddenContext + mapOf(
                "linux_healthy" to linuxHealthy.toString(),
                "intent" to routing.intent.name
            ),
            precomputedObservation = precomputedObservation,
            shellRecord = capturedShellRecord,
            modelParams = modelParams,
            maxContextTurns = maxContextTurns,
            runId = runId,
            linuxHealthy = linuxHealthy,
            maxTurns = AxisDirectorEngine.DEFAULT_MAX_TURNS,
            onStreamDelta = onStreamDelta
        ) { toolCall, ctxVars ->
            executeDelegatedTool(toolCall, ctxVars, linuxHealthy)
        }

        SaggaForegroundService.log(
            "[SWARM] Completed in ${response.turnsExecuted} turn(s) via ${response.routeSummary} (${response.latencyMs}ms)"
        )
        response
    }

    private suspend fun executeDelegatedTool(
        toolCall: ToolCall,
        ctxVars: MutableMap<String, String>,
        linuxHealthy: Boolean
    ): AgentResult {
        return when (toolCall.tool) {
            AgentTool.EXEC_LINUX -> {
                val cmd = toolCall.arguments["command"].orEmpty()
                val report = runnerEngine.run(cmd)
                ctxVars["last_exit_code"] = report.execResult.exitCode.toString()
                AgentResult(
                    agentId = AgentId.RUNNER,
                    success = report.execResult.isSuccess,
                    output = "${report.statusLine}\n${report.sanitizedOutput}".trim(),
                    handoffTo = AgentId.AXIS
                )
            }

            AgentTool.SEARCH_DOCS -> {
                val q = toolCall.arguments["query"].orEmpty()
                val res = investigadorEngine.research(query = q, linuxHealthy = linuxHealthy)
                AgentResult(
                    agentId = AgentId.INVESTIGADOR,
                    success = res.hits.isNotEmpty(),
                    output = res.summary,
                    handoffTo = AgentId.AXIS
                )
            }

            AgentTool.DELEGATE_TASK -> {
                when (toolCall.targetAgent) {
                    AgentId.RUNNER -> {
                        val cmd = toolCall.arguments["command"] ?: toolCall.arguments["payload"].orEmpty()
                        val report = runnerEngine.run(cmd)
                        AgentResult(
                            agentId = AgentId.RUNNER,
                            success = report.execResult.isSuccess,
                            output = "${report.statusLine}\n${report.sanitizedOutput}".trim(),
                            handoffTo = AgentId.AXIS
                        )
                    }
                    AgentId.INVESTIGADOR -> {
                        val query = toolCall.arguments["query"] ?: toolCall.arguments["payload"].orEmpty()
                        val res = investigadorEngine.research(query = query, linuxHealthy = linuxHealthy)
                        AgentResult(
                            agentId = AgentId.INVESTIGADOR,
                            success = res.hits.isNotEmpty(),
                            output = res.summary,
                            handoffTo = AgentId.AXIS
                        )
                    }
                    else -> {
                        val taskTitle = toolCall.arguments["title"] ?: "swarm-task"
                        val payload = toolCall.arguments["payload"].orEmpty()
                        val task = SwarmTask(
                            id = "t_${System.currentTimeMillis()}",
                            title = taskTitle,
                            assignedAgent = toolCall.targetAgent ?: AgentId.AXIS,
                            payload = payload,
                            status = TaskStatus.DONE,
                            cleanSummary = payload.take(240)
                        )
                        taskManager.addTask("active_session", task)
                        AgentResult(
                            agentId = AgentId.AXIS,
                            success = true,
                            output = "Tarea '$taskTitle' registrada en SaggaTaskManager.",
                            handoffTo = AgentId.AXIS
                        )
                    }
                }
            }

            else -> AgentResult(
                agentId = AgentId.AXIS,
                success = false,
                output = "Tool ${toolCall.tool} handled directly by AxisDirectorEngine."
            )
        }
    }

    companion object {
        @Volatile
        private var instance: SaggaAgentRegistry? = null

        fun getInstance(context: Context): SaggaAgentRegistry {
            return instance ?: synchronized(this) {
                instance ?: SaggaAgentRegistry(context.applicationContext).also { instance = it }
            }
        }
    }
}
