/*
 * SaggaOS beta 2.0 — Run Lifecycle, Stream Reconciliation & Tool Call Contracts
 * Adapted from Open WebUI (runs.py, apply_response_streams, resolve_chat_message_tool_call)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.runs

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
enum class ToolCallStatus {
    PENDING,
    APPROVED,
    REJECTED,
    DONE
}

@Serializable
data class MessageToolCall(
    val id: String = UUID.randomUUID().toString().take(8),
    val toolName: String,
    val commandOrPayload: String,
    val targetAgent: String = "RUNNER",
    val status: ToolCallStatus = ToolCallStatus.PENDING,
    val isDestructive: Boolean = false,
    val resultSummary: String? = null
)

@Serializable
data class ShellExecutionRecord(
    val command: String,
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val durationMs: Long,
    val timedOut: Boolean = false
) {
    val isSuccess: Boolean get() = exitCode == 0 && !timedOut

    fun combinedRawOutput(): String = buildString {
        if (stdout.isNotBlank()) append(stdout.trimEnd())
        if (stderr.isNotBlank()) {
            if (isNotEmpty()) append("\n--- stderr ---\n")
            append(stderr.trimEnd())
        }
    }
}

@Serializable
data class GenerationRun(
    val runId: String = UUID.randomUUID().toString().take(12),
    val chatId: String,
    val messageId: String,
    val sequence: Int = 0,
    val startedAt: Long = System.currentTimeMillis(),
    val endedAt: Long? = null,
    val done: Boolean = false,
    val cancelled: Boolean = false
) {
    val latencyMs: Long
        get() = ((endedAt ?: System.currentTimeMillis()) - startedAt).coerceAtLeast(0L)
}

@Serializable
data class RunStreamSnapshot(
    val runId: String,
    val chatId: String,
    val messageId: String,
    val sequence: Int,
    val content: String = "",
    val output: String = "",
    val reasoning: String = "",
    val shellRecord: ShellExecutionRecord? = null,
    val done: Boolean = false
)

/**
 * Deterministic stream reconciler (Open WebUI `apply_response_streams` pattern).
 * Ensures tab switching or activity re-entry reconstructs exact in-flight
 * `content`, `output`, `reasoning`, and monotonic `sequence` without losing tokens.
 */
object RunStreamReconciler {

    private val THINK_CLOSED_REGEX = Regex("""<think>([\s\S]*?)</think>""", RegexOption.IGNORE_CASE)
    private val THINK_OPEN_REGEX = Regex("""<think>([\s\S]*)$""", RegexOption.IGNORE_CASE)

    data class SplitReasoning(
        val visibleContent: String,
        val reasoning: String
    )

    fun splitThinkBlocks(raw: String, extraReasoning: String = ""): SplitReasoning {
        val reasoningParts = mutableListOf<String>()
        if (extraReasoning.isNotBlank()) reasoningParts.add(extraReasoning.trim())

        var working = raw
        THINK_CLOSED_REGEX.findAll(working).forEach { m ->
            val thought = m.groupValues[1].trim()
            if (thought.isNotEmpty()) reasoningParts.add(thought)
        }
        working = THINK_CLOSED_REGEX.replace(working, "")

        val openMatch = THINK_OPEN_REGEX.find(working)
        if (openMatch != null) {
            val openThought = openMatch.groupValues[1].trim()
            if (openThought.isNotEmpty()) reasoningParts.add(openThought)
            working = THINK_OPEN_REGEX.replace(working, "")
        }

        return SplitReasoning(
            visibleContent = working.trimStart(),
            reasoning = reasoningParts.joinToString("\n\n").trim()
        )
    }

    fun applyDelta(
        current: RunStreamSnapshot,
        rawOutputDelta: String = "",
        reasoningDelta: String = "",
        shellRecord: ShellExecutionRecord? = current.shellRecord,
        markDone: Boolean = false
    ): RunStreamSnapshot {
        val nextOutput = current.output + rawOutputDelta
        val combinedReasoning = buildString {
            if (current.reasoning.isNotBlank()) append(current.reasoning)
            if (reasoningDelta.isNotBlank()) {
                if (isNotEmpty() && !endsWith("\n")) append("")
                append(reasoningDelta)
            }
        }
        val split = splitThinkBlocks(nextOutput, extraReasoning = combinedReasoning)
        return current.copy(
            sequence = current.sequence + 1,
            output = nextOutput,
            content = split.visibleContent,
            reasoning = split.reasoning,
            shellRecord = shellRecord,
            done = markDone || current.done
        )
    }

    /**
     * Reconciles a newer stream snapshot onto a stored snapshot only when `incoming.sequence >= existing.sequence`.
     */
    fun reconcile(existing: RunStreamSnapshot?, incoming: RunStreamSnapshot): RunStreamSnapshot {
        if (existing == null) return incoming
        if (incoming.runId != existing.runId) return incoming
        return if (incoming.sequence >= existing.sequence) incoming else existing
    }

    /**
     * Heuristic detector for destructive shell commands used by `ShellApprovalMode.CONFIRM_DESTRUCTIVE`.
     */
    fun isDestructiveShellCommand(command: String): Boolean {
        val lower = command.lowercase()
        val patterns = listOf(
            "rm -rf", "rm -fr", "rm -r", "mkfs", "dd if=", "chmod -r 777",
            "chown -r", "> /dev/", "apk del", "kill -9", "killall", "reboot",
            "shutdown", "mv /", "truncate ", "shred "
        )
        return patterns.any { lower.contains(it) }
    }
}
