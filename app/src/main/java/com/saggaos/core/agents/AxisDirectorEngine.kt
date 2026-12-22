/*
 * SaggaOS beta 2.0 — Core Agents: AxisDirectorEngine
 * Fused @axis + @code director (ported from openai/swarm + shell_gpt + aider)
 * Features: run(maxTurns = 6) loop, hidden contextVariables, allowedTools validation,
 * handoff execution, <think>-free sole voice, persistent axis_memory.json, and CodePatchEngine.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import com.saggaos.app.core.axis_persona.AxisMemoryStore
import com.saggaos.app.core.axis_persona.AxisPersonaLayer
import com.saggaos.core.models_manager.ModeloGuardEngine
import com.saggaos.core.system.ExternalModelLoader
import com.saggaos.core.system.LoaderSlot
import com.saggaos.core.system.SaggaForegroundService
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

    /**
     * Executes the multi-turn Swarm loop (default maxTurns = 6).
     * [initialContextVariables] remain strictly hidden from the raw LLM prompt and are only
     * inspected/updated by Kotlin tool handlers.
     */
    suspend fun run(
        userOrder: String,
        routingDecision: RoutingDecision,
        initialContextVariables: Map<String, String> = emptyMap(),
        precomputedObservation: String? = null,
        linuxHealthy: Boolean = true,
        maxTurns: Int = DEFAULT_MAX_TURNS,
        onToolCall: SwarmToolHandler
    ): SwarmResponse {
        val contextVariables = initialContextVariables.toMutableMap()
        val trace = mutableListOf<SwarmMessage>()
        var currentAgent = AgentId.AXIS
        var currentProfile = AxisProfile.profile

        val scratchObservations = mutableListOf<String>()
        if (!precomputedObservation.isNullOrBlank()) {
            scratchObservations.add(precomputedObservation)
        }

        // Load persistent Axis memory (axis_memory.json)
        memoryStore.load()
        val memoryContext = memoryStore.buildCompactContext(maxTurns = 4)

        val allocation = guardEngine.evaluateAllocation(
            agentId = if (routingDecision.intent == RoutingIntent.CODING) AgentId.CODE else AgentId.AXIS,
            linuxEngineHealthy = linuxHealthy
        )
        val effectiveSlot = if (allocation.degraded) LoaderSlot.SLOT_1_FIXED else LoaderSlot.SLOT_2_DYNAMIC

        var turns = 0
        var finalVisibleText: String? = null

        while (turns < maxTurns) {
            turns++
            val turnPrompt = buildTurnPrompt(
                userOrder = userOrder,
                routingDecision = routingDecision,
                memoryContext = memoryContext,
                observations = scratchObservations
            )

            // If no LLM slot is currently booted, synthesize clean Axis response deterministically
            if (!modelLoader.isSlotReady(effectiveSlot)) {
                finalVisibleText = buildOfflineAxisResponse(
                    userOrder = userOrder,
                    routingDecision = routingDecision,
                    precomputedObservation = precomputedObservation,
                    loaderError = modelLoader.getLastLoadError()
                )
                break
            }

            val completion = modelLoader.complete(
                slot = effectiveSlot,
                systemPrompt = currentProfile.systemPrompt,
                userPrompt = turnPrompt,
                temperature = currentProfile.temperature,
                maxTokens = currentProfile.maxTokens
            )

            if (completion.isFailure) {
                val err = completion.exceptionOrNull()
                SaggaForegroundService.log("[AXIS:ERR] Slot completion failed: ${err?.message}")
                finalVisibleText = buildOfflineAxisResponse(
                    userOrder = userOrder,
                    routingDecision = routingDecision,
                    precomputedObservation = precomputedObservation,
                    loaderError = err?.message
                )
                break
            }
            val rawResponse = completion.getOrThrow()

            val parsedToolCall = extractToolCall(rawResponse)
            if (parsedToolCall != null) {
                // Enforce allowedTools whitelist strictly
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
                        AgentResult(
                            agentId = AgentId.AXIS,
                            success = true,
                            output = mem.ifBlank { "(memoria vacía)" }
                        )
                    }
                    AgentTool.WRITE_MEMORY -> {
                        val key = parsedToolCall.arguments["key"].orEmpty()
                        val value = parsedToolCall.arguments["value"].orEmpty()
                        if (key.isNotBlank()) contextVariables["mem:$key"] = value
                        AgentResult(
                            agentId = AgentId.AXIS,
                            success = true,
                            output = "Nota registrada en contexto de Axis ($key)."
                        )
                    }
                    AgentTool.GENERATE_CODE -> {
                        handleGenerateCodeTool(parsedToolCall, contextVariables)
                    }
                    else -> onToolCall(parsedToolCall, contextVariables)
                }

                scratchObservations.add("[${toolResult.agentId}] ${toolResult.output}")
                trace.add(
                    SwarmMessage(
                        sender = toolResult.agentId,
                        recipient = AgentId.AXIS,
                        content = toolResult.output
                    )
                )

                if (toolResult.handoffTo != null && toolResult.handoffTo != currentAgent) {
                    SaggaForegroundService.log("[AXIS] Handoff ${currentAgent} -> ${toolResult.handoffTo}")
                    currentAgent = AgentId.AXIS // Voice remains consolidated under @axis
                }
                continue
            }

            // Final user-facing response from Axis (strip <think> and model leaks)
            val shaped = personaLayer.shapeFinalResponse(rawResponse)
            finalVisibleText = if (routingDecision.intent == RoutingIntent.CODING) {
                enforceBusyBoxAndCodeHygiene(shaped)
            } else {
                shaped
            }
            break
        }

        val resolvedText = finalVisibleText
            ?: scratchObservations.lastOrNull()?.let { personaLayer.shapeFinalResponse(it) }
            ?: "No pude completar el ciclo dentro de $maxTurns turnos."

        // Persist conversation turn in Axis long-term memory (axis_memory.json)
        memoryStore.recordTurn(userOrder, resolvedText)

        val routeSummary = buildRouteBadge(routingDecision, allocation.degraded, trace)
        return SwarmResponse(
            finalText = resolvedText,
            activeAgent = AgentId.AXIS,
            routeSummary = routeSummary,
            turnsExecuted = turns,
            trace = trace,
            contextVariables = contextVariables.toMap()
        )
    }

    private fun handleGenerateCodeTool(
        toolCall: ToolCall,
        contextVariables: MutableMap<String, String>
    ): AgentResult {
        val targetPath = toolCall.arguments["path"] ?: contextVariables["active_file_path"]
        val patchContent = toolCall.arguments["patch"] ?: toolCall.arguments["code"].orEmpty()

        if (targetPath.isNullOrBlank()) {
            val cleaned = CodePatchEngine.stripMarkdownFences(patchContent)
            return AgentResult(
                agentId = AgentId.CODE,
                success = true,
                output = enforceBusyBoxAndCodeHygiene(cleaned)
            )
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
                AgentResult(
                    agentId = AgentId.CODE,
                    success = true,
                    output = "Archivo escrito correctamente: ${targetFile.absolutePath}"
                )
            }.getOrElse { err ->
                AgentResult(
                    agentId = AgentId.CODE,
                    success = false,
                    output = "No se pudo escribir ${targetFile.name}: ${err.message}"
                )
            }
        }
    }

    private fun buildTurnPrompt(
        userOrder: String,
        routingDecision: RoutingDecision,
        memoryContext: String,
        observations: List<String>
    ): String = buildString {
        if (memoryContext.isNotBlank()) {
            appendLine("=== MEMORIA DE AXIS ===")
            appendLine(memoryContext)
            appendLine()
        }
        appendLine("=== INTENCIÓN DETECTADA (@orquesta) ===")
        appendLine("intent=${routingDecision.intent}, confidence=${routingDecision.confidenceLevel}")
        if (routingDecision.intent == RoutingIntent.CODING) {
            appendLine("Modo @code activo (Slot 2 sin swap): entrega código limpio para BusyBox ash o bloques SEARCH/REPLACE.")
        }
        appendLine()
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
            val args = obj["arguments"]?.jsonObject?.mapValues { (_, v) ->
                v.jsonPrimitive.content
            }.orEmpty()
            ToolCall(tool = tool, arguments = args, targetAgent = targetAgent)
        }.getOrNull()
    }

    private fun enforceBusyBoxAndCodeHygiene(text: String): String {
        return text
            .replace("#!/bin/bash", "#!/bin/sh")
            .replace("#!/usr/bin/env bash", "#!/bin/sh")
    }

    private fun buildOfflineAxisResponse(
        userOrder: String,
        routingDecision: RoutingDecision,
        precomputedObservation: String?,
        loaderError: String?
    ): String {
        if (!precomputedObservation.isNullOrBlank()) {
            return buildString {
                appendLine(precomputedObservation.trim())
                appendLine()
                append("*(Procesado en modo determinista offline; inicia un modelo `.gguf` en **Models** para síntesis completa con @axis.)*")
            }
        }
        return personaLayer.shapeEngineUnavailable(
            reason = loaderError ?: "Slot 2 (@axis) y Slot 1 (@orquesta) en espera.",
            activeModelName = null
        ) + "\n\nRuta evaluada: `@orquesta (${routingDecision.intent})` -> `@axis`."
    }

    private fun buildRouteBadge(
        decision: RoutingDecision,
        degraded: Boolean,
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
        return hops.joinToString(" -> ") + if (degraded) " [EXPRESS]" else ""
    }

    companion object {
        const val DEFAULT_MAX_TURNS = 6
    }
}
