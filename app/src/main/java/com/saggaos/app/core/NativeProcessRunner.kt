/*
 * SaggaOS — Derived from Winlator (https://github.com/brunodev85/winlator)
 * Original author: brunodev85
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core

import android.content.Context
import android.os.Process as AndroidProcess
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Scanner

/**
 * Native process launcher and real-time stdout/stderr stream manager,
 * refactored from Winlator's ProcessHelper for SELinux W^X compliance
 * (executing binaries packaged in nativeLibraryDir as lib*.so).
 */
class NativeProcessRunner(
    private val scope: CoroutineScope,
    private val maxLogLines: Int = 500
) {
    data class RunningHandle(
        val process: java.lang.Process,
        val pid: Int,
        val logJobs: List<Job>
    )

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    fun appendLog(line: String) {
        _logs.update { current ->
            val next = current + line
            if (next.size > maxLogLines) next.takeLast(maxLogLines) else next
        }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    /**
     * Resolves an executable packaged in jniLibs/arm64-v8a/ (e.g. "libllama_server.so", "libproot.so").
     */
    fun resolveNativeBinary(context: Context, libraryFileName: String): File =
        File(context.applicationInfo.nativeLibraryDir, libraryFileName)

    fun launch(
        command: List<String>,
        envVars: EnvVars = EnvVars(),
        workingDir: File? = null,
        tag: String = "PROC",
        onLine: ((String) -> Unit)? = null,
        onExit: ((Int) -> Unit)? = null
    ): RunningHandle {
        val builder = ProcessBuilder(command)
            .redirectErrorStream(false)
        if (workingDir != null && workingDir.isDirectory) {
            builder.directory(workingDir)
        }
        envVars.applyTo(builder)

        val process = builder.start()
        val pid = extractPid(process)

        val stdoutJob = streamPipe(process.inputStream, "[$tag] ", onLine)
        val stderrJob = streamPipe(process.errorStream, "[$tag:ERR] ", onLine)

        val waitJob = scope.launch(Dispatchers.IO) {
            val exitCode = runCatching { process.waitFor() }.getOrDefault(-1)
            appendLog("[$tag] Process exited with code $exitCode")
            onExit?.invoke(exitCode)
        }

        return RunningHandle(
            process = process,
            pid = pid,
            logJobs = listOf(stdoutJob, stderrJob, waitJob)
        )
    }

    fun terminate(handle: RunningHandle?) {
        if (handle == null) return
        if (handle.pid > 0) {
            runCatching { AndroidProcess.sendSignal(handle.pid, OsConstants.SIGTERM) }
        }
        runCatching { handle.process.destroy() }
        if (handle.process.isAlive) {
            if (handle.pid > 0) {
                runCatching { AndroidProcess.sendSignal(handle.pid, OsConstants.SIGKILL) }
            }
            runCatching { handle.process.destroyForcibly() }
        }
        handle.logJobs.forEach { it.cancel() }
    }

    private fun streamPipe(
        inputStream: InputStream,
        prefix: String,
        onLine: ((String) -> Unit)?
    ): Job = scope.launch(Dispatchers.IO) {
        runCatching {
            BufferedReader(InputStreamReader(inputStream)).use { reader ->
                var line: String? = reader.readLine()
                while (line != null) {
                    val formatted = "$prefix$line"
                    appendLog(formatted)
                    onLine?.invoke(line)
                    line = reader.readLine()
                }
            }
        }
    }

    companion object {
        fun extractPid(process: java.lang.Process): Int {
            return runCatching {
                val field = process.javaClass.getDeclaredField("pid")
                field.isAccessible = true
                field.getInt(process)
            }.getOrDefault(-1)
        }

        fun getProcessRssBytes(pid: Int): Long {
            if (pid <= 0) return 0L
            return runCatching {
                Scanner(FileInputStream("/proc/$pid/statm")).use { scanner ->
                    if (!scanner.hasNextLong()) return@use 0L
                    scanner.nextLong() // vmSize
                    val residentPages = if (scanner.hasNextLong()) scanner.nextLong() else 0L
                    residentPages * Os.sysconf(OsConstants._SC_PAGESIZE)
                }
            }.getOrDefault(0L)
        }
    }
}
