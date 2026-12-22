/*
 * SaggaOS beta 2.0 — Core Agents: OrquestaSchemas
 * Ported from mcp-agent + Multi-AI-Agent-System
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import kotlinx.serialization.Serializable

@Serializable
enum class RoutingIntent {
    CHAT,
    CODING,
    SHELL_EXEC,
    DOCS_RESEARCH,
    MULTI_STEP_TASK
}

@Serializable
enum class ConfidenceLevel {
    LOW,
    MEDIUM,
    HIGH;

    companion object {
        fun fromScore(score: Float): ConfidenceLevel = when {
            score >= 0.80f -> HIGH
            score >= 0.50f -> MEDIUM
            else -> LOW
        }
    }
}

@Serializable
data class RoutingDecision(
    val intent: RoutingIntent = RoutingIntent.CHAT,
    val targetAgent: AgentId = AgentId.AXIS,
    val confidenceScore: Float = 0.7f,
    val confidenceLevel: ConfidenceLevel = ConfidenceLevel.fromScore(confidenceScore),
    val extractedCommand: String? = null,
    val searchQuery: String? = null,
    val rationale: String = ""
) {
    /**
     * Normalizes confidence bounds and guarantees coding intents route directly to AXIS
     * (fused @axis + @code on Slot 2, zero extra hot-swap).
     */
    fun coerced(): RoutingDecision {
        val clamped = confidenceScore.coerceIn(0.0f, 1.0f)
        val coercedLevel = ConfidenceLevel.fromScore(clamped)
        val coercedTarget = when (intent) {
            RoutingIntent.CODING, RoutingIntent.CHAT, RoutingIntent.MULTI_STEP_TASK -> AgentId.AXIS
            RoutingIntent.SHELL_EXEC -> AgentId.RUNNER
            RoutingIntent.DOCS_RESEARCH -> AgentId.INVESTIGADOR
        }
        return copy(
            targetAgent = coercedTarget,
            confidenceScore = clamped,
            confidenceLevel = coercedLevel
        )
    }
}
