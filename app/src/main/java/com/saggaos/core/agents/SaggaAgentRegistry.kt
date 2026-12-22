/*
 * SaggaOS beta 2.0 — Core Agents: SaggaAgentRegistry
 * Single unified facade connecting ExternalModelLoader, AlpineProotLauncher,
 * ModeloGuardEngine, OrquestaRouter, InvestigadorDocsEngine, RunnerShellEngine,
 * SaggaTaskManager, and AxisDirectorEngine.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import android.content.Context
import com.saggaos.app.core.axis_persona.AxisMemoryStore
import com.saggaos.app.core.axis_persona.AxisPersonaLayer
import com.saggaos.core.models_manager.LocalCircuitBreaker
import com.saggaos.core.models_manager.ModeloGuardEngine
import com.saggaos.core.models_manager.ThermalRamMonitor
import com.saggaos.core.system.AlpineProotLauncher
import com.saggaos.core.system.ExternalModelLoader
import com.saggaos.core.system.SaggaForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Unified swarm facade for saggaOS beta 2.0.
 * Exposes [dispatchUserOrder] for the Agent/Axis tab so every user message passes through:
 *   @orquesta (Slot 1 / <1ms fallback)
 *     -> optional @runner (Alpine BusyBox ash, 0ms OK shortcut)
 *     -> optional @investigador (SQLite FTS5 + BM25 + RRF ~5ms shortcut)
 *     -> @axis / @code (Slot 2 fused director, sole voice to UI)
 */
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

    /**
     * Primary entry point mandated by saggaOS beta 2.0 spec.
     * Always returns a consolidated response spoken exclusively by @axis.
     */
    suspend fun dispatchUserOrder(userMessage: String): String =
        dispatchUserOrderDetailed(userMessage).finalText

    /**
     * Detailed entry point returning [SwarmResponse] including route badge and trace.
     */
    suspend fun dispatchUserOrderDetailed(
        userMessage: String,
        hiddenContext: Map<String, String> = emptyMap()
    ): SwarmResponse = withContext(Dispatchers.IO) {
        val trimmed = userMessage.trim()
        if (trimmed.isEmpty()) {
            return@withContext SwarmResponse(
                finalText = "Escribe una orden o comando `/sh <cmd>` para iniciar.",
                routeSummary = "@axis"
            )
        }

        val linuxHealthy = alpineLauncher.isHealthy()
        val routing = orquestaRouter.route(trimmed)

        // Pre-execute specialist agent when @orquesta routes directly to @runner or @investigador
        val precomputedObservation: String? = when (routing.targetAgent) {
            AgentId.RUNNER -> {
                val cmd = routing.extractedCommand ?: trimmed
                val report = runnerEngine.run(cmd)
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
                buildString {
                    appendLine("[FTS5 ${research.elapsedMs}ms | hits=${research.hits.size} | tokens=${research.totalTokens} | swap=${research.usedLlmSynthesis}]")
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
            linuxHealthy = linuxHealthy,
            maxTurns = AxisDirectorEngine.DEFAULT_MAX_TURNS
        ) { toolCall, ctxVars ->
            executeDelegatedTool(toolCall, ctxVars, linuxHealthy)
        }

        SaggaForegroundService.log(
            "[SWARM] Completed in ${response.turnsExecuted} turn(s) via ${response.routeSummary}"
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
