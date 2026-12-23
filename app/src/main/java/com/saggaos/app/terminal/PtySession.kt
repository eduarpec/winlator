/*
 * SaggaOS beta 2.0 — Alpine ARM64 Interactive PTY Session Manager
 * Includes exponential backoff reconnection (1s -> 30s) on unexpected stream disconnects.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.terminal

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.Process as AndroidProcess
import android.system.OsConstants
import com.saggaos.app.container.ProotBridge
import com.saggaos.app.service.AiEngineRepository
import com.saggaos.core.system.BackoffReconnector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

enum class ShellState {
    IDLE,
    EXTRACTING_ROOTFS,
    RUNNING_PTY,
    RUNNING_PIPE,
    RECONNECTING,
    ERROR
}

class PtySession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val maxLines: Int = 400
) {
    private val _state = MutableStateFlow(ShellState.IDLE)
    val state: StateFlow<ShellState> = _state.asStateFlow()

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    private val reconnector = BackoffReconnector(initialDelayMs = 1_000L, maxDelayMs = 30_000L)

    @Volatile
    private var manualStopRequested: Boolean = false
    private var lastRows: Int = 30
    private var lastCols: Int = 80

    private var ptyPfd: ParcelFileDescriptor? = null
    private var ptyPid: Int = -1
    private var fallbackProcess: Process? = null
    private var stdinStream: OutputStream? = null
    private var readerJob: Job? = null
    private var waitJob: Job? = null
    private var reconnectJob: Job? = null
    private var partialLine = StringBuilder()

    fun start(rows: Int = 30, cols: Int = 80) {
        lastRows = rows
        lastCols = cols
        stopInternal(manual = false)
        manualStopRequested = false
        reconnector.reset()
        launchSession(rows, cols)
    }

    private fun launchSession(rows: Int, cols: Int) {
        scope.launch(Dispatchers.IO) {
            appendLine("\u001B[32m[SaggaOS]\u001B[0m Initializing Alpine ARM64 rootfs...")
            _state.value = ShellState.EXTRACTING_ROOTFS

            val rootFsResult = ProotBridge.ensureRootFsReady(context)
            val rootFs = rootFsResult.getOrElse { err ->
                val detail = "${err.javaClass.simpleName}: ${err.message}"
                val msg = "Failed to extract Alpine rootfs ($detail)"
                appendLine("\u001B[31m[ERR]\u001B[0m $msg")
                AiEngineRepository.appendLog("[PROOT:ERR] $msg")
                _state.value = ShellState.ERROR
                return@launch
            }

            if (!ProotBridge.isAvailable(context)) {
                val msg = "libproot.so not found in nativeLibraryDir. Run scripts/fetch_proot_android.sh."
                appendLine("\u001B[31m[ERR]\u001B[0m $msg")
                AiEngineRepository.appendLog("[PROOT:ERR] $msg")
                _state.value = ShellState.ERROR
                return@launch
            }

            val cmd = ProotBridge.buildCommand(
                context = context,
                rootFs = rootFs,
                guestCommand = listOf("/bin/sh", "-i")
            )
            val env = ProotBridge.buildEnv(context)

            if (SaggaPtyNative.isAvailable) {
                val pair = SaggaPtyNative.createSubprocess(
                    cmd = cmd.first(),
                    cwd = rootFs.rootDir.absolutePath,
                    args = cmd.toTypedArray(),
                    envp = env.toStringArray(),
                    rows = rows,
                    cols = cols
                )
                if (pair != null && pair.size == 2 && pair[0] >= 0 && pair[1] > 0) {
                    val masterFd = pair[0]
                    ptyPid = pair[1]
                    val pfd = SaggaPtyNative.adoptFd(masterFd)
                    ptyPfd = pfd
                    stdinStream = FileOutputStream(pfd.fileDescriptor)
                    reconnector.reset()
                    _state.value = ShellState.RUNNING_PTY
                    appendLine("\u001B[32m[PTY]\u001B[0m Alpine ARM64 shell online (pid=$ptyPid, /dev/ptmx).")
                    AiEngineRepository.appendLog("[PROOT] Interactive PTY session started (pid=$ptyPid)")
                    startReader(FileInputStream(pfd.fileDescriptor))
                    waitJob = scope.launch(Dispatchers.IO) {
                        val code = SaggaPtyNative.waitFor(ptyPid)
                        appendLine("\u001B[33m[PTY]\u001B[0m Session exited (code=$code)")
                        handleUnexpectedDisconnect(code)
                    }
                    return@launch
                }
            }

            runCatching {
                val proc = ProotBridge.startInteractiveShell(context, rootFs)
                fallbackProcess = proc
                stdinStream = proc.outputStream
                reconnector.reset()
                _state.value = ShellState.RUNNING_PIPE
                appendLine("\u001B[33m[PIPE]\u001B[0m Alpine ARM64 shell online (pipe fallback).")
                AiEngineRepository.appendLog("[PROOT] Interactive pipe shell started")
                startReader(proc.inputStream)
                waitJob = scope.launch(Dispatchers.IO) {
                    val code = runCatching { proc.waitFor() }.getOrDefault(-1)
                    appendLine("\u001B[33m[PIPE]\u001B[0m Session exited (code=$code)")
                    handleUnexpectedDisconnect(code)
                }
            }.onFailure { err ->
                val msg = "Failed to launch Alpine shell: ${err.message}"
                appendLine("\u001B[31m[ERR]\u001B[0m $msg")
                AiEngineRepository.appendLog("[PROOT:ERR] $msg")
                _state.value = ShellState.ERROR
                scheduleReconnect()
            }
        }
    }

    private fun handleUnexpectedDisconnect(exitCode: Int) {
        if (manualStopRequested) {
            _state.value = ShellState.IDLE
            return
        }
        if (exitCode == 0) {
            _state.value = ShellState.IDLE
            return
        }
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (manualStopRequested) return
        reconnectJob?.cancel()
        val delayMs = reconnector.nextDelayMs(applyJitter = true)
        val attempt = reconnector.currentAttempt()
        _state.value = ShellState.RECONNECTING
        appendLine("\u001B[33m[BACKOFF]\u001B[0m Reconnecting Alpine shell in ${delayMs / 1000.0}s (attempt #$attempt)...")
        reconnectJob = scope.launch(Dispatchers.IO) {
            delay(delayMs)
            if (!manualStopRequested) {
                launchSession(lastRows, lastCols)
            }
        }
    }

    fun sendLine(command: String) {
        sendRawBytes("$command\n".toByteArray(StandardCharsets.UTF_8))
    }

    fun sendRawBytes(bytes: ByteArray) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                stdinStream?.write(bytes)
                stdinStream?.flush()
            }
        }
    }

    fun sendCtrlC() {
        if (_state.value == ShellState.RUNNING_PTY) {
            sendRawBytes(byteArrayOf(0x03))
        } else if (ptyPid > 0) {
            runCatching { AndroidProcess.sendSignal(ptyPid, OsConstants.SIGINT) }
        }
    }

    fun resize(rows: Int, cols: Int) {
        lastRows = rows
        lastCols = cols
        val fd = ptyPfd?.fd ?: return
        if (SaggaPtyNative.isAvailable && fd >= 0) {
            SaggaPtyNative.setPtyWindowSize(fd, rows, cols)
        }
    }

    fun clearOutput() {
        partialLine.clear()
        _lines.value = emptyList()
    }

    fun stop() = stopInternal(manual = true)

    private fun stopInternal(manual: Boolean) {
        manualStopRequested = manual
        reconnectJob?.cancel()
        reconnectJob = null
        readerJob?.cancel()
        readerJob = null
        waitJob?.cancel()
        waitJob = null

        if (ptyPid > 0) {
            runCatching { AndroidProcess.sendSignal(ptyPid, OsConstants.SIGTERM) }
            ptyPid = -1
        }
        runCatching { stdinStream?.close() }
        stdinStream = null

        runCatching { ptyPfd?.close() }
        ptyPfd = null

        runCatching { fallbackProcess?.destroyForcibly() }
        fallbackProcess = null

        _state.value = ShellState.IDLE
    }

    private fun startReader(input: InputStream) {
        readerJob?.cancel()
        readerJob = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(4096)
            runCatching {
                while (true) {
                    val count = input.read(buffer)
                    if (count <= 0) break
                    val chunk = String(buffer, 0, count, StandardCharsets.UTF_8)
                    processChunk(chunk)
                }
            }
        }
    }

    private fun processChunk(chunk: String) {
        for (ch in chunk) {
            when (ch) {
                '\r' -> Unit
                '\n' -> {
                    appendLine(partialLine.toString())
                    partialLine.clear()
                }
                else -> partialLine.append(ch)
            }
        }
        if (partialLine.isNotEmpty()) {
            val preview = partialLine.toString()
            _lines.update { current ->
                if (current.isEmpty()) listOf(preview)
                else current.dropLast(1) + preview
            }
        }
    }

    private fun appendLine(line: String) {
        _lines.update { current ->
            val next = current + line
            if (next.size > maxLines) next.takeLast(maxLines) else next
        }
    }
}
