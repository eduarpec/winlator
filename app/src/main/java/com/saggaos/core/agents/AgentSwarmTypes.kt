/*
 * SaggaOS beta 2.0 — Core Agents: AgentSwarmTypes
 * Extended with reasoning, ShellExecutionRecord, telemetry, and fallback guardrail metadata.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import com.saggaos.core.runs.ShellExecutionRecord
import com.saggaos.core.system.LoaderSlot
import kotlinx.serialization.Serializable

@Serializable
enum class AgentId {
    AXIS,
    ORQUESTA,
    INVESTIGADOR,
    CODE,
    RUNNER
}

@Serializable
enum class AgentTool {
    DELEGATE_TASK,
    READ_MEMORY,
    WRITE_MEMORY,
    SEARCH_DOCS,
    GENERATE_CODE,
    EXEC_LINUX
}

data class AgentProfile(
    val id: AgentId,
    val displayName: String,
    val slot: LoaderSlot,
    val preferredModelId: String,
    val temperature: Float,
    val maxTokens: Int,
    val allowedTools: Set<AgentTool>,
    val systemPrompt: String
)

@Serializable
data class ToolCall(
    val tool: AgentTool,
    val arguments: Map<String, String> = emptyMap(),
    val targetAgent: AgentId? = null
)

@Serializable
data class SwarmMessage(
    val sender: AgentId,
    val recipient: AgentId,
    val content: String,
    val toolCall: ToolCall? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

@Serializable
data class AgentResult(
    val agentId: AgentId,
    val success: Boolean,
    val output: String,
    val handoffTo: AgentId? = null,
    val metadata: Map<String, String> = emptyMap()
)

@Serializable
data class SwarmResponse(
    val finalText: String,
    val reasoningText: String = "",
    val shellRecord: ShellExecutionRecord? = null,
    val activeAgent: AgentId = AgentId.AXIS,
    val routeSummary: String = "Axis",
    val turnsExecuted: Int = 1,
    val tokensPerSecond: Float = 0f,
    val latencyMs: Long = 0L,
    val guardModeLabel: String = "NORMAL",
    val fallbackBadge: String? = null,
    val trace: List<SwarmMessage> = emptyList(),
    val contextVariables: Map<String, String> = emptyMap()
)
