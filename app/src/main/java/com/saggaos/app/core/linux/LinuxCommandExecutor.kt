/*
 * SaggaOS — Embedded Linux ARM64 Synchronous Command Executor (No External Termux)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core.linux

import android.content.Context
import com.saggaos.app.container.ProotBridge
import com.saggaos.app.service.AiEngineRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class LinuxCommandResult(
    val command: String,
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val durationMs: Long
) {
    val isSuccess: Boolean get() = exitCode == 0

    fun toRawSummary(): String = buildString {
        appendLine("command: $command")
        appendLine("exit_code: $exitCode")
        appendLine("duration_ms: $durationMs")
        if (stdout.isNotBlank()) {
            appendLine("stdout:")
            appendLine(stdout.trim())
        }
        if (stderr.isNotBlank()) {
            appendLine("stderr:")
            appendLine(stderr.trim())
        }
    }.trim()
}

/**
 * Executes commands synchronously inside SaggaOS's embedded Alpine ARM64 rootfs
 * via libproot.so, returning captured stdout/stderr to the Orchestrator reasoning cycle.
 */
class LinuxCommandExecutor(private val context: Context) {

    suspend fun executeSync(
        shellCommand: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): LinuxCommandResult = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val rootFs = ProotBridge.ensureRootFsReady(context).getOrElse { err ->
            return@withContext LinuxCommandResult(
                command = shellCommand,
                exitCode = -1,
                stdout = "",
                stderr = "Alpine rootfs unavailable: ${err.javaClass.simpleName}: ${err.message}",
                durationMs = System.currentTimeMillis() - startMs
            )
        }

        if (!ProotBridge.isAvailable(context)) {
            return@withContext LinuxCommandResult(
                command = shellCommand,
                exitCode = -1,
                stdout = "",
                stderr = "Embedded libproot.so binary not present in nativeLibraryDir.",
                durationMs = System.currentTimeMillis() - startMs
            )
        }

        val cmd = ProotBridge.buildCommand(
            context = context,
            rootFs = rootFs,
            guestCommand = listOf("/bin/sh", "-c", shellCommand)
        )
        val env = ProotBridge.buildEnv(context)

        AiEngineRepository.appendLog("[LINUX:SYNC] $shellCommand")

        runCatching {
            val builder = ProcessBuilder(cmd).directory(rootFs.rootDir)
            env.applyTo(builder)
            val process = builder.start()

            val stdoutBuilder = StringBuilder()
            val stderrBuilder = StringBuilder()

            val outThread = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            if (stdoutBuilder.length < MAX_CAPTURE_CHARS) {
                                stdoutBuilder.appendLine(line)
                            }
                            line = reader.readLine()
                        }
                    }
                }
            }.apply { start() }

            val errThread = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(process.errorStream)).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            if (stderrBuilder.length < MAX_CAPTURE_CHARS) {
                                stderrBuilder.appendLine(line)
                            }
                            line = reader.readLine()
                        }
                    }
                }
            }.apply { start() }

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
            }
            outThread.join(1000L)
            errThread.join(1000L)

            val code = if (finished) process.exitValue() else 124
            val duration = System.currentTimeMillis() - startMs
            if (!finished) {
                stderrBuilder.appendLine("Command timed out after ${timeoutMs}ms")
            }

            LinuxCommandResult(
                command = shellCommand,
                exitCode = code,
                stdout = stdoutBuilder.toString().trimEnd(),
                stderr = stderrBuilder.toString().trimEnd(),
                durationMs = duration
            )
        }.getOrElse { err ->
            LinuxCommandResult(
                command = shellCommand,
                exitCode = -1,
                stdout = "",
                stderr = "${err.javaClass.simpleName}: ${err.message}",
                durationMs = System.currentTimeMillis() - startMs
            )
        }
    }

    companion object {
        private const val DEFAULT_TIMEOUT_MS = 15_000L
        private const val MAX_CAPTURE_CHARS = 16_384
    }
}
