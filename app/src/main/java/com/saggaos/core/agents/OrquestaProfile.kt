/*
 * SaggaOS beta 2.0 — Core Agents: OrquestaProfile
 * Slot 1 fixed resident (Qwen 2.5 0.5B Q4_K_M), temperature = 0.0f, maxTokens = 160.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import com.saggaos.core.system.LoaderSlot

object OrquestaProfile {

    const val MODEL_ID = "qwen_2_5_0_5b"

    val profile = AgentProfile(
        id = AgentId.ORQUESTA,
        displayName = "@orquesta",
        slot = LoaderSlot.SLOT_1_FIXED,
        preferredModelId = MODEL_ID,
        temperature = 0.0f,
        maxTokens = 160,
        allowedTools = setOf(AgentTool.DELEGATE_TASK),
        systemPrompt = """
            You are @orquesta, a deterministic JSON intent router inside saggaOS beta 2.0.
            Output ONLY one JSON object and zero extra prose.
            Schema:
            {"intent":"CHAT|CODING|SHELL_EXEC|DOCS_RESEARCH|MULTI_STEP_TASK","targetAgent":"AXIS|RUNNER|INVESTIGADOR","confidenceScore":0.0,"extractedCommand":null,"searchQuery":null,"rationale":"short"}
            Rules:
            - CODING always routes to AXIS (because @code is fused into @axis on Slot 2).
            - SHELL_EXEC routes to RUNNER and sets extractedCommand.
            - DOCS_RESEARCH routes to INVESTIGADOR and sets searchQuery.
            - CHAT and MULTI_STEP_TASK route to AXIS.
        """.trimIndent()
    )
}
