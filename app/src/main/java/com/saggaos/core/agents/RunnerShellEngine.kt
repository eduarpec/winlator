/*
 * SaggaOS beta 2.0 — Core Agents: RunnerShellEngine
 * Executes commands via AlpineProotLauncher.exec() and builds structured ShellExecutionRecord.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import com.saggaos.core.runs.ShellExecutionRecord
import com.saggaos.core.system.AlpineExecResult
import com.saggaos.core.system.AlpineProotLauncher
import com.saggaos.core.system.ExternalModelLoader
import com.saggaos.core.system.LoaderSlot
import com.saggaos.core.system.SaggaForegroundService

data class RunnerReport(
    val execResult: AlpineExecResult,
    val sanitizedOutput: String,
    val statusLine: String,
    val usedLlmDiagnosis: Boolean,
    val shellRecord: ShellExecutionRecord
)

class RunnerShellEngine(
    private val alpineLauncher: AlpineProotLauncher,
    private val modelLoader: ExternalModelLoader
) {
    private val history = ArrayDeque<String>()

    suspend fun run(
        command: String,
        workDir: String = "/root",
        timeoutMs: Long = AlpineProotLauncher.DEFAULT_TIMEOUT_MS
    ): RunnerReport {
        val result = alpineLauncher.exec(command = command, workDir = workDir, timeoutMs = timeoutMs)
        val cleanStdout = RunnerObservationProcessor.sanitizeAndTruncate(result.stdout, maxLines = 60)
        val cleanStderr = RunnerObservationProcessor.sanitizeAndTruncate(result.stderr, maxLines = 60)
        val cleanOutput = RunnerObservationProcessor.sanitizeAndTruncate(result.output, maxLines = 60)

        val record = ShellExecutionRecord(
            command = result.command,
            stdout = cleanStdout,
            stderr = cleanStderr,
            exitCode = result.exitCode,
            durationMs = result.durationMs,
            timedOut = result.timedOut
        )

        history.addLast("$ $command\n$cleanOutput")
        while (history.size > 12) history.removeFirst()

        // 0 ms deterministic shortcut when command succeeds cleanly
        if (result.exitCode == 0 && !result.timedOut) {
            val okLine = "ESTADO: OK | TIME: ${result.durationMs}ms | EXIT: 0"
            SaggaForegroundService.log("[RUNNER] $okLine")
            return RunnerReport(
                execResult = result,
                sanitizedOutput = cleanOutput,
                statusLine = okLine,
                usedLlmDiagnosis = false,
                shellRecord = record
            )
        }

        val elidedHistory = RunnerObservationProcessor.elideOldObservations(history.toList(), keepLast = 2)
        val diagnosisPrompt = buildString {
            appendLine("COMMAND: ${result.command}")
            appendLine("EXIT_CODE: ${result.exitCode}")
            appendLine("TIMED_OUT: ${result.timedOut}")
            appendLine("DURATION_MS: ${result.durationMs}")
            appendLine("RECENT_OBSERVATIONS:")
            appendLine(elidedHistory.joinToString("\n---\n"))
        }

        if (modelLoader.isSlotReady(LoaderSlot.SLOT_1_FIXED)) {
            val llmDiag = modelLoader.complete(
                slot = RunnerProfile.profile.slot,
                systemPrompt = RunnerProfile.profile.systemPrompt,
                userPrompt = diagnosisPrompt,
                temperature = RunnerProfile.profile.temperature,
                maxTokens = RunnerProfile.profile.maxTokens,
                enableThinking = false
            ).getOrNull()?.trim()

            if (!llmDiag.isNullOrBlank() && llmDiag.startsWith("ESTADO: ERROR")) {
                val singleLine = llmDiag.lineSequence().first().trim()
                SaggaForegroundService.log("[RUNNER] LLM diagnosis: $singleLine")
                return RunnerReport(
                    execResult = result,
                    sanitizedOutput = cleanOutput,
                    statusLine = singleLine,
                    usedLlmDiagnosis = true,
                    shellRecord = record
                )
            }
        }

        val fallbackLine = buildDeterministicErrorLine(result, cleanOutput)
        SaggaForegroundService.log("[RUNNER] Deterministic diagnosis: $fallbackLine")
        return RunnerReport(
            execResult = result,
            sanitizedOutput = cleanOutput,
            statusLine = fallbackLine,
            usedLlmDiagnosis = false,
            shellRecord = record
        )
    }

    fun getElidedHistory(keepLast: Int = 2): List<String> =
        RunnerObservationProcessor.elideOldObservations(history.toList(), keepLast = keepLast)

    private fun buildDeterministicErrorLine(result: AlpineExecResult, cleanOutput: String): String {
        val lineNum = LINE_NUMBER_REGEX.find(cleanOutput)?.groupValues?.getOrNull(1) ?: "N/A"
        val cause = when {
            result.timedOut -> "Tiempo de espera agotado (${result.durationMs}ms)"
            cleanOutput.contains("not found", ignoreCase = true) -> "Comando o archivo no encontrado en Alpine"
            cleanOutput.contains("Permission denied", ignoreCase = true) -> "Permiso denegado"
            cleanOutput.isNotBlank() -> cleanOutput.lineSequence().lastOrNull { it.isNotBlank() }?.take(90)
                ?: "Exit code ${result.exitCode}"
            else -> "Finalizó con código ${result.exitCode}"
        }
        val suggestedFix = when {
            result.timedOut -> "Verifica procesos colgados o usa un comando no interactivo"
            cleanOutput.contains("not found", ignoreCase = true) -> "Instala el paquete con 'apk add --no-cache <pkg>' o verifica la ruta en /bin/sh"
            cleanOutput.contains("Permission denied", ignoreCase = true) -> "Ajusta permisos con chmod o ejecuta dentro de /root"
            else -> "Revisa la sintaxis compatible con BusyBox ash (/bin/sh) y argumentos"
        }
        return "ESTADO: ERROR | CAUSA: $cause | LÍNEA: $lineNum | FIX SUGERIDO: $suggestedFix"
    }

    companion object {
        private val LINE_NUMBER_REGEX = Regex("""(?i)(?:line\s+|:\s*)(\d+)(?:\s*:|\b)""")
    }
}
