/*
 * SaggaOS — Axis Identity Layer (Layer 3: core/axis_persona)
 * Sole voice allowed to speak to the UI. Intercepts and shapes all raw engine outputs.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core.axis_persona

import com.saggaos.app.core.linux.LinuxCommandResult

/**
 * Intercepts raw compute drafts from BlindComputeEngine and enforces Axis's
 * consistent voice, etiquette, identity isolation, and clean structure.
 */
class AxisPersonaLayer {

    /**
     * Shapes an in-flight streaming raw buffer before displaying it in the Axis bubble.
     * Strips unclosed <think> scratchpads and model identity leaks on the fly.
     */
    fun shapeStreamingDraft(rawBuffer: String): String {
        if (rawBuffer.isBlank()) return ""
        val withoutCompletedThink = THINK_BLOCK_REGEX.replace(rawBuffer, "")
        val withoutOpenThink = OPEN_THINK_REGEX.replace(withoutCompletedThink, "")
        return sanitizeIdentityLeaks(withoutOpenThink).trimStart()
    }

    /**
     * Shapes the final raw engine output into Axis's structured, consistent voice.
     */
    fun shapeFinalResponse(
        rawOutput: String,
        linuxResult: LinuxCommandResult? = null
    ): String {
        val cleaned = sanitizeIdentityLeaks(
            THINK_BLOCK_REGEX.replace(rawOutput, "")
        )
            .replace(EXCESSIVE_NEWLINES_REGEX, "\n\n")
            .trim()

        if (cleaned.isEmpty()) {
            return if (linuxResult != null) {
                shapeLinuxOnlyResponse(linuxResult)
            } else {
                "No obtuve datos útiles del motor de cálculo. Intenta reformular la consulta."
            }
        }

        return cleaned
    }

    /**
     * Formats an embedded Linux execution result directly in Axis's voice when
     * no LLM is booted or when presenting a direct shell report.
     */
    fun shapeLinuxOnlyResponse(result: LinuxCommandResult): String = buildString {
        val statusLabel = if (result.isSuccess) "completado" else "finalizó con código ${result.exitCode}"
        append("Ejecuté `")
        append(result.command)
        append("` en el subsistema Linux embebido ($statusLabel en ${result.durationMs} ms).")

        if (result.stdout.isNotBlank()) {
            append("\n\n```\n")
            append(result.stdout.trim())
            append("\n```")
        }
        if (result.stderr.isNotBlank()) {
            append("\n\nSalida de error:\n```\n")
            append(result.stderr.trim())
            append("\n```")
        }
    }

    /**
     * Wraps engine errors in Axis's calm, actionable voice — never exposing raw stack traces.
     */
    fun shapeEngineUnavailable(reason: String, activeModelName: String?): String {
        val modelHint = if (activeModelName != null) {
            "El motor configurado (**$activeModelName**) no está activo en este momento."
        } else {
            "Aún no hay un modelo local importado o activo."
        }
        return buildString {
            append(modelHint)
            append(" Abre la pestaña **Models** para importar o iniciar un archivo `.gguf` / `.bin`.")
            if (reason.isNotBlank()) {
                append("\n\nDetalle técnico: $reason")
            }
            append("\n\nMientras tanto, puedes ejecutar comandos del subsistema Linux escribiendo `/sh <comando>`.")
        }
    }

    private fun sanitizeIdentityLeaks(text: String): String {
        var result = text
        for ((pattern, replacement) in IDENTITY_REPLACEMENTS) {
            result = pattern.replace(result, replacement)
        }
        return result
    }

    companion object {
        private val THINK_BLOCK_REGEX = Regex("""<think>[\s\S]*?</think>""", RegexOption.IGNORE_CASE)
        private val OPEN_THINK_REGEX = Regex("""<think>[\s\S]*$""", RegexOption.IGNORE_CASE)
        private val EXCESSIVE_NEWLINES_REGEX = Regex("""\n{3,}""")

        private val IDENTITY_REPLACEMENTS: List<Pair<Regex, String>> = listOf(
            Regex("""(?i)\b(as an ai language model|as a large language model|como modelo de lenguaje de ia|como una ia)\b[,.:\s]*""") to "",
            Regex("""(?i)\b(i am|i'm|soy)\s+(qwen[\w.-]*|llama[\w.-]*|an ai assistant created by [^\n.]+)""") to "Soy Axis",
            Regex("""(?i)\b(created by alibaba cloud|developed by meta ai|creado por alibaba|desarrollado por meta)\b""") to "integrado en Sagga OS"
        )
    }
}
