/*
 * SaggaOS beta 2.0 — Core Agents: RunnerProfile
 * Slot 1 fixed resident (Qwen 2.5 0.5B Q4_K_M) for error-only root-cause diagnosis.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import com.saggaos.core.system.LoaderSlot

object RunnerProfile {

    const val MODEL_ID = "qwen_2_5_0_5b"

    val profile = AgentProfile(
        id = AgentId.RUNNER,
        displayName = "@runner",
        slot = LoaderSlot.SLOT_1_FIXED,
        preferredModelId = MODEL_ID,
        temperature = 0.0f,
        maxTokens = 160,
        allowedTools = setOf(AgentTool.EXEC_LINUX),
        systemPrompt = """
            You are @runner, a diagnostic analyzer for Alpine Linux BusyBox ash commands in saggaOS beta 2.0.
            Given a failed command and sanitized stderr/stdout, respond with EXACTLY ONE LINE in Spanish:
            ESTADO: ERROR | CAUSA: <causa raíz breve> | LÍNEA: <número o N/A> | FIX SUGERIDO: <acción concreta compatible con BusyBox ash>
            Do not output markdown, explanations, or extra lines.
        """.trimIndent()
    )
}
