/*
 * SaggaOS beta 2.0 — Open WebUI Contracts, Backoff, Markdown, Fallback SHA-256 & Personalization Unit Tests
 */
package com.saggaos.core

import com.saggaos.app.core.models_manager.FallbackModelManager
import com.saggaos.app.ui.chat.MarkdownSegment
import com.saggaos.app.ui.chat.MarkdownSegmentParser
import com.saggaos.core.runs.RunStreamReconciler
import com.saggaos.core.runs.RunStreamSnapshot
import com.saggaos.core.runs.ShellExecutionRecord
import com.saggaos.core.settings.FallbackModelConfig
import com.saggaos.core.settings.ModelParams
import com.saggaos.core.settings.ModelPreset
import com.saggaos.core.settings.SaggaUserSettings
import com.saggaos.core.settings.ShellApprovalMode
import com.saggaos.core.system.BackoffReconnector
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OpenWebUiContractsTest {

    @Test
    fun streamReconcilerSplitsThinkAndRespectsMonotonicSequence() {
        val base = RunStreamSnapshot(runId = "run-1", chatId = "c1", messageId = "m1", sequence = 0)
        val s1 = RunStreamReconciler.applyDelta(base, rawOutputDelta = "<think>checking alpine</think>Done.")
        assertEquals(1, s1.sequence)
        assertEquals("checking alpine", s1.reasoning)
        assertEquals("Done.", s1.content)

        // Older snapshot must not overwrite newer sequence
        val stale = s1.copy(sequence = 0, content = "stale")
        val reconciled = RunStreamReconciler.reconcile(existing = s1, incoming = stale)
        assertEquals("Done.", reconciled.content)
        assertEquals(1, reconciled.sequence)

        // Destructive shell detection
        assertTrue(RunStreamReconciler.isDestructiveShellCommand("rm -rf /root/tmp"))
        assertFalse(RunStreamReconciler.isDestructiveShellCommand("uname -a && ls -la"))
    }

    @Test
    fun backoffReconnectorScalesFrom1sTo30sAndResets() {
        val backoff = BackoffReconnector(initialDelayMs = 1_000L, maxDelayMs = 30_000L)
        assertEquals(1_000L, backoff.nextDelayMs(applyJitter = false))
        assertEquals(2_000L, backoff.nextDelayMs(applyJitter = false))
        assertEquals(4_000L, backoff.nextDelayMs(applyJitter = false))
        assertEquals(8_000L, backoff.nextDelayMs(applyJitter = false))
        assertEquals(16_000L, backoff.nextDelayMs(applyJitter = false))
        assertEquals(30_000L, backoff.nextDelayMs(applyJitter = false))
        assertEquals(30_000L, backoff.nextDelayMs(applyJitter = false))

        backoff.reset()
        assertEquals(0, backoff.currentAttempt())
        assertEquals(1_000L, backoff.nextDelayMs(applyJitter = false))
    }

    @Test
    fun markdownSegmentParserHandlesCodeBlocksAndUnclosedStreamingFence() {
        val md = """
            Intro text
            ```sh
            #!/bin/sh
            echo ok
            ```
            Tail text
        """.trimIndent()
        val segments = MarkdownSegmentParser.parse(md)
        assertEquals(3, segments.size)
        assertTrue(segments[0] is MarkdownSegment.Prose)
        val code = segments[1] as MarkdownSegment.CodeBlock
        assertEquals("sh", code.language)
        assertTrue(code.code.contains("echo ok"))
        assertTrue(segments[2] is MarkdownSegment.Prose)

        // Unclosed fence while streaming must not crash or drop code
        val streaming = MarkdownSegmentParser.parse("```kotlin\nval x = 1")
        assertEquals(1, streaming.size)
        assertEquals("kotlin", (streaming[0] as MarkdownSegment.CodeBlock).language)
    }

    @Test
    fun personalizationSettingsRoundTripJsonAndModelOverrideResolution() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val original = SaggaUserSettings(
            globalModelParams = ModelParams.forPreset(ModelPreset.BALANCED),
            modelOverrides = mapOf("qwen_3_5/Qwen3-4B.gguf" to ModelParams.forPreset(ModelPreset.CODE_SHELL)),
            maxContextTurns = 10,
            shellApprovalMode = ShellApprovalMode.ALWAYS_CONFIRM,
            fallbackModel = FallbackModelConfig.GEMMA_ALTERNATIVE,
            adrenoVulkanFallback = true
        )
        val encoded = json.encodeToString(original)
        val decoded = json.decodeFromString<SaggaUserSettings>(encoded)
        assertEquals(original, decoded)
        assertTrue(decoded.effectiveParamsFor("qwen_3_5/Qwen3-4B.gguf").enableThinking)
        assertFalse(decoded.effectiveParamsFor("other/model.gguf").enableThinking)
    }

    @Test
    fun fallbackModelManagerValidatesGgufMagicAndSha256() {
        val temp = File.createTempFile("sagga_gguf_test", ".gguf")
        try {
            temp.writeBytes(byteArrayOf(0x47, 0x47, 0x55, 0x46, 0x01, 0x02))
            assertTrue(FallbackModelManager.hasValidGgufMagic(temp))
            val hash = FallbackModelManager.computeSha256(temp)
            assertEquals(64, hash.length)

            val shellRecord = ShellExecutionRecord("uname -a", "Linux aarch64", "", 0, 12L)
            assertTrue(shellRecord.isSuccess)
            assertEquals("Linux aarch64", shellRecord.combinedRawOutput())
        } finally {
            temp.delete()
        }
    }
}
