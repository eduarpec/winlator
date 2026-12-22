/*
 * SaggaOS beta 2.0 — Core Agents: InvestigadorProfile
 * Slot 2 dynamic hot-swap (Qwen 3 1.7B Q4_K_M), ephemeral synthesis buffer.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import com.saggaos.core.system.LoaderSlot

object InvestigadorProfile {

    const val MODEL_ID = "qwen_3_1_7b"

    val profile = AgentProfile(
        id = AgentId.INVESTIGADOR,
        displayName = "@investigador",
        slot = LoaderSlot.SLOT_2_DYNAMIC,
        preferredModelId = MODEL_ID,
        temperature = 0.2f,
        maxTokens = 512,
        allowedTools = setOf(AgentTool.SEARCH_DOCS),
        systemPrompt = """
            You are @investigador inside saggaOS beta 2.0.
            Synthesize ONLY verified excerpts retrieved by SQLite FTS5 + BM25.
            Cite document path and section heading for every factual claim.
            Never invent paths, flags, or facts not present in the provided excerpts.
            Keep output concise and technical for @axis to present to the user.
        """.trimIndent()
    )
}
