/*
 * SaggaOS beta 2.0 — Core Agents: OrquestaRouter
 * Routes user orders via Slot 1 LLM (Qwen 2.5 0.5B) with < 1ms deterministic keyword fallback.
 * Coding intents dispatch straight to @axis (fused @axis + @code, zero swap).
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import com.saggaos.core.system.ExternalModelLoader
import com.saggaos.core.system.LoaderSlot
import com.saggaos.core.system.SaggaForegroundService
import java.util.Locale

class OrquestaRouter(
    private val modelLoader: ExternalModelLoader
) {
    /**
     * Routes [userMessage] using fast explicit prefixes first, then Slot 1 LLM if available,
     * falling back deterministically in < 1 ms if Slot 1 is offline or output is malformed.
     */
    suspend fun route(userMessage: String): RoutingDecision {
        val trimmed = userMessage.trim()

        // Immediate deterministic prefix shortcuts (< 1 ms)
        extractExplicitShellPrefix(trimmed)?.let { cmd ->
            return RoutingDecision(
                intent = RoutingIntent.SHELL_EXEC,
                targetAgent = AgentId.RUNNER,
                confidenceScore = 0.99f,
                extractedCommand = cmd,
                rationale = "Explicit shell prefix"
            ).coerced()
        }

        extractExplicitDocsPrefix(trimmed)?.let { query ->
            return RoutingDecision(
                intent = RoutingIntent.DOCS_RESEARCH,
                targetAgent = AgentId.INVESTIGADOR,
                confidenceScore = 0.99f,
                searchQuery = query,
                rationale = "Explicit docs research prefix"
            ).coerced()
        }

        // Try Slot 1 resident Qwen 2.5 0.5B if ready
        if (modelLoader.isSlotReady(LoaderSlot.SLOT_1_FIXED)) {
            val llmResult = modelLoader.complete(
                slot = OrquestaProfile.profile.slot,
                systemPrompt = OrquestaProfile.profile.systemPrompt,
                userPrompt = trimmed,
                temperature = OrquestaProfile.profile.temperature,
                maxTokens = OrquestaProfile.profile.maxTokens
            )
            val parsed = llmResult.getOrNull()?.let { OrquestaJsonExtractor.parseRoutingDecision(it) }
            if (parsed != null && parsed.confidenceLevel != ConfidenceLevel.LOW) {
                SaggaForegroundService.log(
                    "[ORQUESTA] LLM route -> ${parsed.intent} / ${parsed.targetAgent} (${parsed.confidenceLevel})"
                )
                return parsed
            }
        }

        // Deterministic < 1 ms keyword fallback
        val fallback = deterministicKeywordRoute(trimmed)
        SaggaForegroundService.log(
            "[ORQUESTA] Deterministic route -> ${fallback.intent} / ${fallback.targetAgent} (${fallback.confidenceLevel})"
        )
        return fallback
    }

    /**
     * Pure deterministic keyword router (< 1 ms, 0 MB LLM).
     */
    fun deterministicKeywordRoute(text: String): RoutingDecision {
        val lower = text.lowercase(Locale.US)

        if (SHELL_KEYWORDS.any { lower.contains(it) }) {
            val guessedCmd = extractInlineCommand(text)
            return RoutingDecision(
                intent = RoutingIntent.SHELL_EXEC,
                targetAgent = AgentId.RUNNER,
                confidenceScore = 0.85f,
                extractedCommand = guessedCmd,
                rationale = "Keyword fallback: shell execution"
            ).coerced()
        }

        if (DOCS_KEYWORDS.any { lower.contains(it) }) {
            return RoutingDecision(
                intent = RoutingIntent.DOCS_RESEARCH,
                targetAgent = AgentId.INVESTIGADOR,
                confidenceScore = 0.82f,
                searchQuery = text,
                rationale = "Keyword fallback: local docs search"
            ).coerced()
        }

        if (CODING_KEYWORDS.any { lower.contains(it) }) {
            // Coding always dispatches directly to @axis (@code fused on Slot 2, 0 swap)
            return RoutingDecision(
                intent = RoutingIntent.CODING,
                targetAgent = AgentId.AXIS,
                confidenceScore = 0.88f,
                rationale = "Keyword fallback: coding -> fused @axis/@code"
            ).coerced()
        }

        return RoutingDecision(
            intent = RoutingIntent.CHAT,
            targetAgent = AgentId.AXIS,
            confidenceScore = 0.75f,
            rationale = "Default route -> @axis"
        ).coerced()
    }

    private fun extractExplicitShellPrefix(text: String): String? = when {
        text.startsWith("/sh ", true) -> text.substring(4).trim().takeIf { it.isNotEmpty() }
        text.startsWith("/linux ", true) -> text.substring(7).trim().takeIf { it.isNotEmpty() }
        text.startsWith("/run ", true) -> text.substring(5).trim().takeIf { it.isNotEmpty() }
        else -> null
    }

    private fun extractExplicitDocsPrefix(text: String): String? = when {
        text.startsWith("/docs ", true) -> text.substring(6).trim().takeIf { it.isNotEmpty() }
        text.startsWith("/search ", true) -> text.substring(8).trim().takeIf { it.isNotEmpty() }
        else -> null
    }

    private fun extractInlineCommand(text: String): String {
        val backtick = Regex("""`([^`]+)`""").find(text)?.groupValues?.getOrNull(1)?.trim()
        if (!backtick.isNullOrBlank()) return backtick
        return text
            .replace(Regex("""(?i)^(ejecuta|corre|run|exec|linux|alpine)\s+"""), "")
            .trim()
            .ifBlank { "uname -a" }
    }

    companion object {
        private val SHELL_KEYWORDS = listOf(
            "ejecuta ", "corre comando", "en alpine", "apk add", "apk update",
            "ls -", "uname ", "cat /", "df -h", "free -m", "ps aux", "run command"
        )
        private val DOCS_KEYWORDS = listOf(
            "busca en docs", "buscar en documentos", "search docs", "documentación local",
            "indexar documento", "investiga en mis archivos", "fts5"
        )
        private val CODING_KEYWORDS = listOf(
            "código", "codigo", "script", "refactor", "patch", "search/replace",
            "kotlin", "python", "dockerfile", "shell script", "arregla el bug",
            "escribe una función", "implementa ", "genera código"
        )
    }
}
