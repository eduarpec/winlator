/*
 * SaggaOS beta 2.0 — Core Agents: OrquestaJsonExtractor
 * Resilient JSON extractor tolerant to Markdown code fences and surrounding prose.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

object OrquestaJsonExtractor {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val FENCED_JSON_REGEX = Regex("""```(?:json)?\s*([\s\S]*?)```""", RegexOption.IGNORE_CASE)

    /**
     * Extracts the first valid balanced JSON object from raw LLM output
     * (ignoring markdown fences and any surrounding prose).
     */
    fun extractJsonObjectString(raw: String): String? {
        if (raw.isBlank()) return null

        val fenceMatch = FENCED_JSON_REGEX.find(raw)
        val candidateSource = fenceMatch?.groupValues?.getOrNull(1)?.trim() ?: raw.trim()

        val startIdx = candidateSource.indexOf('{')
        if (startIdx < 0) return null

        var depth = 0
        var inString = false
        var escaped = false

        for (i in startIdx until candidateSource.length) {
            val ch = candidateSource[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return candidateSource.substring(startIdx, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }

    fun parseRoutingDecision(raw: String): RoutingDecision? {
        val jsonStr = extractJsonObjectString(raw) ?: return null
        return runCatching {
            val obj: JsonObject = json.parseToJsonElement(jsonStr).jsonObject
            val intentStr = obj["intent"]?.jsonPrimitive?.contentOrNull?.uppercase(Locale.US) ?: "CHAT"
            val intent = when (intentStr) {
                "CODING", "CODE" -> RoutingIntent.CODING
                "SHELL_EXEC", "SHELL", "LINUX", "RUNNER" -> RoutingIntent.SHELL_EXEC
                "DOCS_RESEARCH", "RESEARCH", "DOCS", "INVESTIGADOR" -> RoutingIntent.DOCS_RESEARCH
                "MULTI_STEP_TASK", "TASK", "PLAN" -> RoutingIntent.MULTI_STEP_TASK
                else -> RoutingIntent.CHAT
            }

            val score = obj["confidenceScore"]?.jsonPrimitive?.floatOrNull
                ?: obj["confidence"]?.jsonPrimitive?.floatOrNull
                ?: 0.75f

            val targetStr = obj["targetAgent"]?.jsonPrimitive?.contentOrNull?.uppercase(Locale.US)
            val parsedTarget = when (targetStr) {
                "RUNNER" -> AgentId.RUNNER
                "INVESTIGADOR" -> AgentId.INVESTIGADOR
                "CODE", "AXIS" -> AgentId.AXIS // @code fused into @axis on Slot 2
                else -> AgentId.AXIS
            }

            RoutingDecision(
                intent = intent,
                targetAgent = parsedTarget,
                confidenceScore = score,
                extractedCommand = obj["extractedCommand"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                searchQuery = obj["searchQuery"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                rationale = obj["rationale"]?.jsonPrimitive?.contentOrNull.orEmpty()
            ).coerced()
        }.getOrNull()
    }
}
