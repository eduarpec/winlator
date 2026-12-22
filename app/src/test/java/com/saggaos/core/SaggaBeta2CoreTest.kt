/*
 * SaggaOS beta 2.0 — Deterministic Core Unit Tests
 */
package com.saggaos.core

import com.saggaos.core.agents.AgentId
import com.saggaos.core.agents.CodePatchEngine
import com.saggaos.core.agents.ConfidenceLevel
import com.saggaos.core.agents.InvestigadorMarkdownChunker
import com.saggaos.core.agents.OrquestaJsonExtractor
import com.saggaos.core.agents.RoutingIntent
import com.saggaos.core.agents.RunnerObservationProcessor
import com.saggaos.core.agents.SaggaTaskManager
import com.saggaos.core.agents.SwarmTask
import com.saggaos.core.models_manager.CircuitBreakerOpenException
import com.saggaos.core.models_manager.CircuitBreakerState
import com.saggaos.core.models_manager.LocalCircuitBreaker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SaggaBeta2CoreTest {

    @Test
    fun circuitBreakerOpensAfterTwoFailuresAndHalfOpensAfterWait() = runBlocking {
        var now = 1_000L
        val breaker = LocalCircuitBreaker(
            name = "test-slot2",
            failureThreshold = 2,
            openWaitDurationMs = 15_000L,
            clockMs = { now }
        )

        assertEquals(CircuitBreakerState.CLOSED, breaker.currentState())

        breaker.execute<Unit> { error("oom #1") }
        assertEquals(CircuitBreakerState.CLOSED, breaker.currentState())

        // CancellationException must not trip the breaker
        var caughtCancel = false
        try {
            breaker.execute<Unit> { throw CancellationException("cancelled") }
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue(caughtCancel)
        assertEquals(CircuitBreakerState.CLOSED, breaker.currentState())

        breaker.execute<Unit> { error("oom #2") }
        assertEquals(CircuitBreakerState.OPEN, breaker.currentState())

        val blocked = breaker.execute { "should-not-run" }
        assertTrue(blocked.exceptionOrNull() is CircuitBreakerOpenException)

        now += 15_000L
        assertEquals(CircuitBreakerState.HALF_OPEN, breaker.currentState())

        val recovered = breaker.execute { "ok" }
        assertEquals("ok", recovered.getOrNull())
        assertEquals(CircuitBreakerState.CLOSED, breaker.currentState())
    }

    @Test
    fun codePatchEngineAppliesSurgicalSearchReplaceAndNewFile() {
        val patch = """
            <<<<<<< SEARCH
            echo "hello"
            =======
            echo "saggaOS"
            >>>>>>> REPLACE
        """.trimIndent()
        val blocks = CodePatchEngine.parseBlocks(patch)
        assertEquals(1, blocks.size)

        val applied = CodePatchEngine.applyBlocksToString("#!/bin/sh\necho \"hello\"\n", blocks)
        assertTrue(applied.success)
        assertTrue(applied.updatedContent.contains("echo \"saggaOS\""))

        val newFilePatch = """
            <<<<<<< SEARCH
            =======
            #!/bin/sh
            uname -a
            >>>>>>> REPLACE
        """.trimIndent()
        val created = CodePatchEngine.applyBlocksToString("", CodePatchEngine.parseBlocks(newFilePatch))
        assertTrue(created.success)
        assertEquals("#!/bin/sh\nuname -a", created.updatedContent)
    }

    @Test
    fun orquestaJsonExtractorHandlesFencesAndForcesCodingToAxis() {
        val raw = """
            Sure, here is the routing decision:
            ```json
            {"intent":"CODING","targetAgent":"CODE","confidenceScore":0.92,"rationale":"script"}
            ```
        """.trimIndent()
        val decision = OrquestaJsonExtractor.parseRoutingDecision(raw)
        assertNotNull(decision)
        assertEquals(RoutingIntent.CODING, decision!!.intent)
        assertEquals(AgentId.AXIS, decision.targetAgent)
        assertEquals(ConfidenceLevel.HIGH, decision.confidenceLevel)
    }

    @Test
    fun markdownChunkerStripsFrontmatterAndTocAndPreservesCodeFences() {
        val md = """
            ---
            title: Alpine Guide
            ---
            # Guide
            - [Intro](#intro)
            - [Usage](#usage)

            ## Usage
            ```sh
            apk add --no-cache curl
            ```
        """.trimIndent()
        val chunks = InvestigadorMarkdownChunker.chunk("guide.md", md)
        assertEquals(1, chunks.size)
        assertFalse(chunks[0].content.contains("title: Alpine Guide"))
        assertFalse(chunks[0].content.contains("[Intro](#intro)"))
        assertTrue(chunks[0].content.contains("apk add --no-cache curl"))
    }

    @Test
    fun runnerObservationProcessorStripsAnsiProgressAndElidesHistory() {
        val dirty = "\u001B[32mDownloading\u001B[0m\r10%\r50%\r100% done\nline2"
        val clean = RunnerObservationProcessor.sanitizeAndTruncate(dirty, maxLines = 60)
        assertEquals("100% done\nline2", clean)

        val elided = RunnerObservationProcessor.elideOldObservations(listOf("a", "b", "c", "d"), keepLast = 2)
        assertTrue(elided[0].startsWith("[elided observation #1"))
        assertTrue(elided[1].startsWith("[elided observation #2"))
        assertEquals("c", elided[2])
        assertEquals("d", elided[3])
    }

    @Test(expected = IllegalArgumentException::class)
    fun taskManagerDetectsDagCycleWithThreeColorDfs() {
        val tasks = listOf(
            SwarmTask("a", "Task A", AgentId.AXIS, "p", dependencies = listOf("b")),
            SwarmTask("b", "Task B", AgentId.RUNNER, "p", dependencies = listOf("a"))
        )
        // validateNoCycles is pure logic; instantiate via anonymous check without Context needed
        val byId = tasks.associateBy { it.id }
        assertEquals(2, byId.size)
        val method = SaggaTaskManager::class.java.getDeclaredMethod("validateNoCycles", List::class.java)
        try {
            method.invoke(unsafeAllocate(SaggaTaskManager::class.java), tasks)
        } catch (ite: java.lang.reflect.InvocationTargetException) {
            throw ite.targetException
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> unsafeAllocate(clazz: Class<T>): T {
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocate = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(unsafe, clazz) as T
    }
}
