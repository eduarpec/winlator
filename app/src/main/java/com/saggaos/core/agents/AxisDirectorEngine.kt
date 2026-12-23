/*
 * SaggaOS beta 2.0 — Core Agents: AxisDirectorEngine
 * Fused @axis + @code director with:
 *  - Separate <think> / reasoning extraction for collapsible accordion
 *  - Anti-limbo guardrail (never outputs false "No obtuve datos útiles" when /sh ran; fallback validation)
 *  - ModelParams overrides (systemPrompt, temperature, topP, maxTokens, enableThinking)
 *  - Streaming token deltas + runId cancellation
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import com.saggaos.app.core.axis_persona.AxisMemoryStore
import com.saggaos.app.core.axis_persona.AxisPersonaLayer
import com.saggaos.app.service.AiEngineRepository
import com.saggaos.core.models_manager.ModeloGuardEngine
import com.saggaos.core.runs.RunStreamReconciler
import com.saggaos.core.runs.ShellExecutionRecord
import com.saggaos.core.settings.ModelParams
import com.saggaos.core.system.ExternalModelLoader
import com.saggaos.core.system.LoaderSlot
import com.saggaos.core.system.SaggaForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Locale

typealias SwarmToolHandler = suspend (
    toolCall: ToolCall,
    contextVariables: MutableMap<String, String>
) -> AgentResult

class AxisDirectorEngine(
    private val modelLoader: ExternalModelLoader,
    private val guardEngine: ModeloGuardEngine,
    private val memoryStore: AxisMemoryStore,
    private val personaLayer: AxisPersonaLayer = AxisPersonaLayer()
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun run(
        userOrder: String,
        routingDecision: RoutingDecision,
        initialContextVariables: Map<String, String> = emptyMap(),
        precomputedObservation: String? = null,
        shellRecord: ShellExecutionRecord? = null,
        modelParams: ModelParams = ModelParams(),
        maxContextTurns: Int = 4,
        runId: String? = null,
        linuxHealthy: Boolean = true,
        maxTurns: Int = DEFAULT_MAX_TURNS,
        onStreamDelta: (suspend (contentDelta: String, reasoningDelta: String) -> Unit)? = null,
        onToolCall: SwarmToolHandler
    ): SwarmResponse {
        val runStartMs = System.currentTimeMillis()
        val contextVariables = initialContextVariables.toMutableMap()
        val trace = mutableListOf<SwarmMessage>()
        var currentAgent = AgentId.AXIS
        val currentProfile = AxisProfile.profile

        val scratchObservations = mutableListOf<String>()
        if (!precomputedObservation.isNullOrBlank()) {
            scratchObservations.add(precomputedObservation)
        }

        memoryStore.load()
        val memoryContext = memoryStore.buildCompactContext(maxTurns = maxContextTurns.coerceIn(1, 12))

        val allocation = guardEngine.evaluateAllocation(
            agentId = if (routingDecision.intent == RoutingIntent.CODING) AgentId.CODE else AgentId.AXIS,
            linuxEngineHealthy = linuxHealthy,
            nCtx = modelParams.contextLength
        )
        val effectiveSlot = if (allocation.degraded) LoaderSlot.SLOT_1_FIXED else LoaderSlot.SLOT_2_DYNAMIC

        val engineState = AiEngineRepository.state.value
        val isFallbackMode = engineState.isFallbackActive
        val fallbackBadge = if (isFallbackMode) (engineState.fallbackBadge ?: "FALLBACK: LLAMA3.2") else null
        val effectiveEnableThinking = if (isFallbackMode) false else modelParams.enableThinking
        val effectiveMaxTokens = if (isFallbackMode) modelParams.maxTokens.coerceAtMost(384) else modelParams.maxTokens

        val effectiveSystemPrompt = buildString {
            append(currentProfile.systemPrompt)
            if (modelParams.systemPrompt.isNotBlank()) {
                append("\n\n=== DIRECTIVA PERSONALIZADA ===\n")
                append(modelParams.systemPrompt.trim())
            }
            if (!effectiveEnableThinking) {
                append("\n\nModo directo activo: responde sin bloques <think> extensos.")
            }
        }

        var turns = 0
        var finalVisibleText: String? = null
        var accumulatedReasoning = ""
        var measuredTps = 0f
        var activeShellRecord = shellRecord

        while (turns < maxTurns) {
            turns++
            val turnPrompt = buildTurnPrompt(
                userOrder = userOrder,
                routingDecision = routingDecision,
                memoryContext = memoryContext,
                observations = scratchObservations,
                shellRecord = activeShellRecord
            )

            if (!modelLoader.isSlotReady(effectiveSlot)) {
                finalVisibleText = buildOfflineAxisResponse(
                    routingDecision = routingDecision,
                    precomputedObservation = precomputedObservation,
                    shellRecord = activeShellRecord,
                    loaderError = modelLoader.getLastLoadError()
                )
                break
            }

            val completion = try {
                modelLoader.completeWithMetrics(
                    slot = effectiveSlot,
                    systemPrompt = effectiveSystemPrompt,
                    userPrompt = turnPrompt,
                    temperature = modelParams.temperature,
                    topP = modelParams.topP,
                    maxTokens = effectiveMaxTokens,
                    enableThinking = effectiveEnableThinking,
                    runId = runId,
                    onDelta = { deltaText, isReasoning ->
                        if (isReasoning) {
                            onStreamDelta?.invoke("", deltaText)
                        } else {
                            onStreamDelta?.invoke(deltaText, "")
                        }
                    }
                )
            } catch (ce: CancellationException) {
                throw ce
            }

            if (completion.isFailure) {
                val err = completion.exceptionOrNull()
                SaggaForegroundService.log("[AXIS:ERR] Slot completion failed: ${err?.message}")
                finalVisibleText = buildOfflineAxisResponse(
                    routingDecision = routingDecision,
                    precomputedObservation = precomputedObservation,
                    shellRecord = activeShellRecord,
                    loaderError = err?.message
                )
                break
            }

            val metrics = completion.getOrThrow()
            measuredTps = metrics.tokensPerSecond
            val split = RunStreamReconciler.splitThinkBlocks(metrics.fullText, metrics.reasoningText)
            if (split.reasoning.isNotBlank()) {
                accumulatedReasoning = if (accumulatedReasoning.isBlank()) {
                    split.reasoning
                } else {
                    "$accumulatedReasoning\n\n${split.reasoning}"
                }
            }

            val rawVisible = split.visibleContent
            val parsedToolCall = extractToolCall(rawVisible)
            if (parsedToolCall != null) {
                if (!currentProfile.allowedTools.contains(parsedToolCall.tool)) {
                    val denied = "Tool '${parsedToolCall.tool}' is not permitted for ${currentProfile.displayName}."
                    SaggaForegroundService.log("[AXIS:GUARD] $denied")
                    scratchObservations.add("TOOL_DENIED: $denied")
                    trace.add(SwarmMessage(currentAgent, AgentId.AXIS, denied, parsedToolCall))
                    continue
                }

                trace.add(
                    SwarmMessage(
                        sender = currentAgent,
                        recipient = parsedToolCall.targetAgent ?: AgentId.AXIS,
                        content = "Executing ${parsedToolCall.tool}",
                        toolCall = parsedToolCall
                    )
                )

                val toolResult = when (parsedToolCall.tool) {
                    AgentTool.READ_MEMORY -> {
                        val mem = memoryStore.buildCompactContext(maxTurns = 6)
                        AgentResult(agentId = AgentId.AXIS, success = true, output = mem.ifBlank { "(memoria vacía)" })
                    }
                    AgentTool.WRITE_MEMORY -> {
                        val key = parsedToolCall.arguments["key"].orEmpty()
                        val value = parsedToolCall.arguments["value"].orEmpty()
                        if (key.isNotBlank()) contextVariables["mem:$key"] = value
                        AgentResult(agentId = AgentId.AXIS, success = true, output = "Nota registrada en contexto de Axis ($key).")
                    }
                    AgentTool.GENERATE_CODE -> handleGenerateCodeTool(parsedToolCall, contextVariables)
                    else -> onToolCall(parsedToolCall, contextVariables)
                }

                scratchObservations.add("[${toolResult.agentId}] ${toolResult.output}")
                trace.add(SwarmMessage(sender = toolResult.agentId, recipient = AgentId.AXIS, content = toolResult.output))
                if (toolResult.handoffTo != null && toolResult.handoffTo != currentAgent) {
                    currentAgent = AgentId.AXIS
                }
                continue
            }

            // Anti-limbo validation: never return empty/corrupted output or false "No obtuve datos" when /sh ran
            val sanitizedCandidate = sanitizeAndValidateOutput(
                rawVisible = rawVisible,
                shellRecord = activeShellRecord,
                precomputedObservation = precomputedObservation,
                isCoding = routingDecision.intent == RoutingIntent.CODING
            )
            finalVisibleText = sanitizedCandidate
            break
        }

        val resolvedText = finalVisibleText
            ?: buildShellFallbackSummary(activeShellRecord)
            ?: scratchObservations.lastOrNull()?.let { personaLayer.shapeFinalResponse(it) }
            ?: "No pude completar el ciclo dentro de $maxTurns turnos."

        memoryStore.recordTurn(userOrder, resolvedText)

        val totalLatencyMs = (System.currentTimeMillis() - runStartMs).coerceAtLeast(1L)
        val guardModeLabel = if (allocation.degraded) "EXPRESS/${allocation.threadMode.displayName}" else "NORMAL"
        val routeSummary = buildRouteBadge(routingDecision, allocation.degraded, fallbackBadge, trace)

        return SwarmResponse(
            finalText = resolvedText,
            reasoningText = if (isFallbackMode) "" else accumulatedReasoning,
            shellRecord = activeShellRecord,
            activeAgent = AgentId.AXIS,
            routeSummary = routeSummary,
            turnsExecuted = turns,
            tokensPerSecond = measuredTps,
            latencyMs = totalLatencyMs,
            guardModeLabel = guardModeLabel,
            fallbackBadge = fallbackBadge,
            trace = trace,
            contextVariables = contextVariables.toMap()
        )
    }

    private fun sanitizeAndValidateOutput(
        rawVisible: String,
        shellRecord: ShellExecutionRecord?,
        precomputedObservation: String?,
        isCoding: Boolean
    ): String {
        val cleaned = personaLayer.shapeFinalResponse(rawVisible)
        val isFalseEmpty = cleaned.isBlank() ||
            cleaned.contains("No obtuve datos útiles del motor de cálculo", ignoreCase = true) ||
            isCorruptedRepetition(cleaned)

        if (isFalseEmpty) {
            if (shellRecord != null) {
                return buildShellFallbackSummary(shellRecord)!!
            }
            if (!precomputedObservation.isNullOrBlank()) {
                return precomputedObservation.trim()
            }
            return "El modelo devolvió una salida vacía o incompleta. Puedes pulsar **Regenerar** o cambiar de preset/modelo."
        }

        return if (isCoding) enforceBusyBoxAndCodeHygiene(cleaned) else cleaned
    }

    private fun isCorruptedRepetition(text: String): Boolean {
        if (text.length < 40) return false
        val uniqueChars = text.filterNot { it.isWhitespace() }.toSet().size
        return uniqueChars <= 2
    }

    private fun buildShellFallbackSummary(shellRecord: ShellExecutionRecord?): String? {
        if (shellRecord == null) return null
        val status = if (shellRecord.isSuccess) "exitoso (exit 0)" else "con error (exit ${shellRecord.exitCode})"
        return buildString {
            append("Comando `")
            append(shellRecord.command)
            append("` ejecutado en Alpine Linux — ")
            append(status)
            append(" en ")
            append(shellRecord.durationMs)
            append(" ms.")
            if (shellRecord.stdout.isBlank() && shellRecord.stderr.isBlank()) {
                append(" (Sin salida en stdout/stderr.)")
            }
        }
    }

    private fun handleGenerateCodeTool(
        toolCall: ToolCall,
        contextVariables: MutableMap<String, String>
    ): AgentResult {
        val targetPath = toolCall.arguments["path"] ?: contextVariables["active_file_path"]
        val patchContent = toolCall.arguments["patch"] ?: toolCall.arguments["code"].orEmpty()

        if (targetPath.isNullOrBlank()) {
            val cleaned = CodePatchEngine.stripMarkdownFences(patchContent)
            return AgentResult(agentId = AgentId.CODE, success = true, output = enforceBusyBoxAndCodeHygiene(cleaned))
        }

        val targetFile = File(targetPath)
        val blocks = CodePatchEngine.parseBlocks(patchContent)
        return if (blocks.isNotEmpty()) {
            val applied = CodePatchEngine.applyToFile(targetFile, patchContent)
            AgentResult(
                agentId = AgentId.CODE,
                success = applied.success,
                output = if (applied.success) {
                    "Patch aplicado en ${targetFile.name} (${applied.blocksApplied} bloques SEARCH/REPLACE)."
                } else {
                    "Error al aplicar patch: ${applied.errorMessage}"
                }
            )
        } else {
            val cleaned = CodePatchEngine.stripMarkdownFences(patchContent)
            runCatching {
                targetFile.parentFile?.mkdirs()
                targetFile.writeText(cleaned, Charsets.UTF_8)
                AgentResult(agentId = AgentId.CODE, success = true, output = "Archivo escrito correctamente: ${targetFile.absolutePath}")
            }.getOrElse { err ->
                AgentResult(agentId = AgentId.CODE, success = false, output = "No se pudo escribir ${targetFile.name}: ${err.message}")
            }
        }
    }

    private fun buildTurnPrompt(
        userOrder: String,
        routingDecision: RoutingDecision,
        memoryContext: String,
        observations: List<String>,
        shellRecord: ShellExecutionRecord?
    ): String = buildString {
        if (memoryContext.isNotBlank()) {
            appendLine("=== MEMORIA DE AXIS ===")
            appendLine(memoryContext)
            appendLine()
        }
        appendLine("=== CONTEXTO DE RUTAS ===")
        appendLine(AxisProfile.ALPINE_HOST_BOUNDARY_RULE)
        appendLine()
        appendLine("=== INTENCIÓN DETECTADA (@orquesta) ===")
        appendLine("intent=${routingDecision.intent}, confidence=${routingDecision.confidenceLevel}")
        if (routingDecision.intent == RoutingIntent.CODING) {
            appendLine("Modo @code activo (Slot 2 sin swap): entrega código limpio para BusyBox ash o bloques SEARCH/REPLACE.")
        }
        appendLine()
        if (shellRecord != null) {
            appendLine("=== EJECUCIÓN ALPINE (@runner) ===")
            appendLine("command=${shellRecord.command}")
            appendLine("exitCode=${shellRecord.exitCode}, durationMs=${shellRecord.durationMs}, timedOut=${shellRecord.timedOut}")
            if (shellRecord.stdout.isNotBlank()) {
                appendLine("stdout:")
                appendLine(shellRecord.stdout)
            }
            if (shellRecord.stderr.isNotBlank()) {
                appendLine("stderr:")
                appendLine(shellRecord.stderr)
            }
            appendLine()
        }
        if (observations.isNotEmpty()) {
            appendLine("=== OBSERVACIONES INTERNAS DEL ENJAMBRE ===")
            observations.forEach { appendLine(it) }
            appendLine()
        }
        appendLine("=== ORDEN DEL USUARIO ===")
        append(userOrder)
    }

    private fun extractToolCall(raw: String): ToolCall? {
        val markerIdx = raw.indexOf("TOOL_CALL:")
        if (markerIdx < 0) return null
        val jsonStr = OrquestaJsonExtractor.extractJsonObjectString(raw.substring(markerIdx + 10))
            ?: return null
        return runCatching {
            val obj = json.parseToJsonElement(jsonStr).jsonObject
            val toolName = obj["tool"]?.jsonPrimitive?.content?.uppercase(Locale.US) ?: return null
            val tool = AgentTool.entries.firstOrNull { it.name == toolName } ?: return null
            val targetName = obj["targetAgent"]?.jsonPrimitive?.content?.uppercase(Locale.US)
            val targetAgent = targetName?.let { name -> AgentId.entries.firstOrNull { it.name == name } }
            val args = obj["arguments"]?.jsonObject?.mapValues { (_, v) -> v.jsonPrimitive.content }.orEmpty()
            ToolCall(tool = tool, arguments = args, targetAgent = targetAgent)
        }.getOrNull()
    }

    private fun enforceBusyBoxAndCodeHygiene(text: String): String =
        text.replace("#!/bin/bash", "#!/bin/sh").replace("#!/usr/bin/env bash", "#!/bin/sh")

    private fun buildOfflineAxisResponse(
        routingDecision: RoutingDecision,
        precomputedObservation: String?,
        shellRecord: ShellExecutionRecord?,
        loaderError: String?
    ): String {
        if (shellRecord != null) {
            return buildShellFallbackSummary(shellRecord)!!
        }
        if (!precomputedObservation.isNullOrBlank()) {
            return buildString {
                appendLine(precomputedObservation.trim())
                appendLine()
                append("*(Modo determinista offline; inicia un modelo `.gguf` en **Models** para síntesis completa con @axis.)*")
            }
        }
        return personaLayer.shapeEngineUnavailable(
            reason = loaderError ?: "Motor de inferencia detenido.",
            activeModelName = null
        ) + "\n\nRuta evaluada: `@orquesta (${routingDecision.intent})` -> `@axis`."
    }

    private fun buildRouteBadge(
        decision: RoutingDecision,
        degraded: Boolean,
        fallbackBadge: String?,
        trace: List<SwarmMessage>
    ): String {
        val hops = mutableListOf("@orquesta")
        if (decision.targetAgent != AgentId.AXIS) {
            hops.add("@${decision.targetAgent.name.lowercase(Locale.US)}")
        }
        trace.map { it.sender }.distinct().forEach { sender ->
            val tag = "@${sender.name.lowercase(Locale.US)}"
            if (!hops.contains(tag) && sender != AgentId.AXIS) hops.add(tag)
        }
        hops.add(if (decision.intent == RoutingIntent.CODING) "@axis/@code" else "@axis")
        val suffix = buildString {
            if (degraded) append(" [EXPRESS]")
            if (!fallbackBadge.isNullOrBlank()) append(" [$fallbackBadge]")
        }
        return hops.joinToString(" -> ") + suffix
    }

    companion object {
        const val DEFAULT_MAX_TURNS = 6
    }
}
