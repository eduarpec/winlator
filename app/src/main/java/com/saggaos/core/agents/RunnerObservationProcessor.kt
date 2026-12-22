/*
 * SaggaOS beta 2.0 — Core Agents: RunnerObservationProcessor
 * Ported from shell_gpt + SWE-agent (ANSI & carriage-return scrubber + observation elision)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

object RunnerObservationProcessor {

    private val ANSI_CSI_REGEX = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]""")
    private val ANSI_OSC_REGEX = Regex("""\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)""")
    private val CONTROL_CHARS_REGEX = Regex("""[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]""")

    /**
     * Strips ANSI color/cursor sequences, collapses carriage-return (`\r`) progress bar updates
     * to their final rendered frame, and truncates cleanly to [maxLines] (default 60).
     */
    fun sanitizeAndTruncate(rawOutput: String, maxLines: Int = 60): String {
        if (rawOutput.isEmpty()) return ""

        val noOsc = ANSI_OSC_REGEX.replace(rawOutput, "")
        val noAnsi = ANSI_CSI_REGEX.replace(noOsc, "")
        val normalized = noAnsi.replace("\r\n", "\n")

        val cleanLines = normalized.split('\n').map { line ->
            // Simulate terminal carriage return: keep only the final overwrite after '\r'
            val afterCr = if (line.contains('\r')) {
                line.substringAfterLast('\r')
            } else {
                line
            }
            CONTROL_CHARS_REGEX.replace(afterCr, "")
        }

        if (cleanLines.size <= maxLines) {
            return cleanLines.joinToString("\n").trimEnd()
        }

        val headCount = (maxLines / 3).coerceAtLeast(1)
        val tailCount = (maxLines - headCount - 1).coerceAtLeast(1)
        val omitted = cleanLines.size - headCount - tailCount

        return buildString {
            append(cleanLines.take(headCount).joinToString("\n"))
            append("\n... [elided $omitted lines] ...\n")
            append(cleanLines.takeLast(tailCount).joinToString("\n"))
        }.trimEnd()
    }

    /**
     * Keeps the last [keepLast] (default 2) shell observations in full while replacing older
     * observations with compact 1-line tombstones to protect context window budget.
     */
    fun elideOldObservations(
        observations: List<String>,
        keepLast: Int = 2
    ): List<String> {
        if (observations.size <= keepLast) return observations
        val cutoff = observations.size - keepLast
        return observations.mapIndexed { idx, obs ->
            if (idx < cutoff) {
                val lineCount = obs.lines().size
                val preview = obs.lineSequence().firstOrNull()?.take(80).orEmpty()
                "[elided observation #${idx + 1} ($lineCount lines): $preview]"
            } else {
                obs
            }
        }
    }
}
