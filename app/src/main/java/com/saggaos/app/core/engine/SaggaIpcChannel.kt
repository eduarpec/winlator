/*
 * SaggaOS — Low-Latency Unix Domain Socket / In-Memory IPC Bus
 * Designed for zero-TCP internal communication between Engine -> Orchestrator -> Axis Persona
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core.engine

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets

/**
 * Token/frame envelope passed across the internal SaggaOS -> Axis bus.
 */
data class IpcFrame(
    val requestId: String,
    val sourceEngine: String,
    val type: FrameType,
    val payload: String
) {
    enum class FrameType {
        RAW_TOKEN,
        LINUX_OUTPUT,
        RAW_COMPLETE,
        ERROR
    }
}

/**
 * Low-latency in-memory reactive bus + optional Android AF_UNIX abstract LocalSocket bridge
 * so future Open Axis modules can connect over Unix Domain Sockets with zero TCP overhead.
 */
class SaggaIpcChannel(
    val socketName: String = DEFAULT_SOCKET_NAME
) {
    private val _frames = MutableSharedFlow<IpcFrame>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.SUSPEND
    )
    val frames: Flow<IpcFrame> = _frames.asSharedFlow()

    @Volatile
    private var serverSocket: LocalServerSocket? = null

    suspend fun emitInMemory(frame: IpcFrame) {
        _frames.emit(frame)
    }

    /**
     * Starts an abstract AF_UNIX LocalServerSocket listener for cross-component streaming.
     */
    fun startUnixSocketListener(onRawLine: (String) -> Unit): Boolean {
        return runCatching {
            if (serverSocket != null) return true
            val server = LocalServerSocket(socketName)
            serverSocket = server
            Thread({
                while (serverSocket != null) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    Thread {
                        runCatching {
                            BufferedReader(
                                InputStreamReader(client.inputStream, StandardCharsets.UTF_8)
                            ).use { reader ->
                                var line = reader.readLine()
                                while (line != null) {
                                    onRawLine(line)
                                    line = reader.readLine()
                                }
                            }
                        }
                        runCatching { client.close() }
                    }.start()
                }
            }, "SaggaIpcUdsListener").start()
            true
        }.getOrDefault(false)
    }

    suspend fun sendOverUnixSocket(line: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            LocalSocket().use { socket ->
                socket.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                BufferedWriter(
                    OutputStreamWriter(socket.outputStream, StandardCharsets.UTF_8)
                ).use { writer ->
                    writer.write(line)
                    writer.newLine()
                    writer.flush()
                }
            }
            true
        }.getOrDefault(false)
    }

    fun close() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    companion object {
        const val DEFAULT_SOCKET_NAME = "saggaos.axis.ipc"
    }
}
