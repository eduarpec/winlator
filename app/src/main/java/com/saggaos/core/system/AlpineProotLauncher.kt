/*
 * SaggaOS beta 2.0 — Core System: AlpineProotLauncher
 * Pattern based on zproot/zproot-android (libzproot.so / libproot.so in nativeLibraryDir)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.system

import android.content.Context
import com.saggaos.app.container.LinuxRootFs
import com.saggaos.app.container.ProotBridge
import com.saggaos.app.core.PosixFileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class AlpineExecResult(
    val command: String,
    val exitCode: Int,
    val output: String,
    val durationMs: Long,
    val timedOut: Boolean
) {
    val isSuccess: Boolean get() = exitCode == 0 && !timedOut
}

/**
 * Rootless Alpine ARM64 launcher resolving libzproot.so + libzproot-loader.so
 * (with fallback to libproot.so + libproot-loader.so) from nativeLibraryDir,
 * setting PROOT_TMP_DIR inside cacheDir/proot_tmp, validating canExecute() and
 * rootfs/bin/sh before spawning BusyBox ash commands with a configurable timeout.
 */
class AlpineProotLauncher(private val context: Context) {

    private val nativeLibDir: File get() = File(context.applicationInfo.nativeLibraryDir)
    private val prootTmpDir: File get() = File(context.cacheDir, "proot_tmp").apply { mkdirs() }
    private val rootFs: LinuxRootFs get() = LinuxRootFs.alpine(context)

    fun resolveProotBinary(): File? {
        val zproot = File(nativeLibDir, ZPROOT_LIB)
        if (zproot.isFile) return zproot
        val proot = File(nativeLibDir, PROOT_FALLBACK_LIB)
        return if (proot.isFile) proot else null
    }

    fun resolveLoaderBinary(): File? {
        val zloader = File(nativeLibDir, ZPROOT_LOADER_LIB)
        if (zloader.isFile) return zloader
        val loader = File(nativeLibDir, PROOT_FALLBACK_LOADER_LIB)
        return if (loader.isFile) loader else null
    }

    /**
     * Quick health check used by ModeloGuardEngine and UI telemetry.
     */
    fun isHealthy(): Boolean {
        val binary = resolveProotBinary() ?: return false
        if (!binary.canExecute()) return false
        val shFile = File(rootFs.rootDir, "bin/sh")
        return shFile.exists() || PosixFileUtils.isSymlink(shFile)
    }

    suspend fun ensureReady(): Result<Unit> = withContext(Dispatchers.IO) {
        val binary = resolveProotBinary()
            ?: return@withContext Result.failure(
                IllegalStateException("Neither $ZPROOT_LIB nor $PROOT_FALLBACK_LIB found in ${nativeLibDir.absolutePath}")
            )

        if (!binary.canExecute()) {
            return@withContext Result.failure(
                SecurityException("Proot binary is not executable (check extractNativeLibs/useLegacyPackaging): ${binary.absolutePath}")
            )
        }

        val ready = ProotBridge.ensureRootFsReady(context)
        if (ready.isFailure) {
            return@withContext Result.failure(ready.exceptionOrNull() ?: IllegalStateException("Alpine rootfs extraction failed"))
        }

        val shFile = File(rootFs.rootDir, "bin/sh")
        if (!shFile.exists() && !PosixFileUtils.isSymlink(shFile)) {
            return@withContext Result.failure(
                IllegalStateException("Alpine rootfs invalid: missing ${shFile.absolutePath}")
            )
        }
        Result.success(Unit)
    }

    /**
     * Executes a non-interactive BusyBox ash command (/bin/sh -c) inside Alpine ARM64.
     * Merges stdout and stderr via redirectErrorStream(true) and enforces [timeoutMs].
     */
    suspend fun exec(
        command: String,
        workDir: String = "/root",
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): AlpineExecResult = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val trimmed = command.trim()
        if (trimmed.isEmpty()) {
            return@withContext AlpineExecResult(
                command = command,
                exitCode = 2,
                output = "Empty shell command.",
                durationMs = 0L,
                timedOut = false
            )
        }

        val ready = ensureReady()
        if (ready.isFailure) {
            val err = ready.exceptionOrNull()?.message ?: "Alpine runtime not ready"
            SaggaForegroundService.log("[ALPINE:ERR] $err")
            return@withContext AlpineExecResult(
                command = trimmed,
                exitCode = -1,
                output = err,
                durationMs = System.currentTimeMillis() - startMs,
                timedOut = false
            )
        }

        val prootBin = resolveProotBinary()!!
        val loaderBin = resolveLoaderBinary()
        val compatLibDir = ensureCompatLibDir()
        prootTmpDir.mkdirs()

        val argv = listOf(
            prootBin.absolutePath,
            "--link2symlink",
            "-0",
            "-r", rootFs.rootDir.absolutePath,
            "-w", workDir,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "${rootFs.tmpDir.absolutePath}:/tmp",
            "/usr/bin/env",
            "-i",
            "HOME=/root",
            "TERM=dumb",
            "LANG=C.UTF-8",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "/bin/sh",
            "-c",
            trimmed
        )

        SaggaForegroundService.log("[ALPINE] exec: $trimmed")

        runCatching {
            val pb = ProcessBuilder(argv)
                .directory(rootFs.rootDir)
                .redirectErrorStream(true)

            val env = pb.environment()
            env["LD_LIBRARY_PATH"] = "${nativeLibDir.absolutePath}:${compatLibDir.absolutePath}"
            env["PROOT_TMP_DIR"] = prootTmpDir.absolutePath
            env["PROOT_NO_SECCOMP"] = "1"
            if (loaderBin != null) {
                env["PROOT_LOADER"] = loaderBin.absolutePath
            }

            val process = pb.start()
            val outputBuilder = StringBuilder()

            val readerThread = Thread({
                runCatching {
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            if (outputBuilder.length < MAX_OUTPUT_CHARS) {
                                outputBuilder.appendLine(line)
                            }
                            line = reader.readLine()
                        }
                    }
                }
            }, "AlpineProotReader").apply { start() }

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
            }
            readerThread.join(1_500L)

            val elapsed = System.currentTimeMillis() - startMs
            val exitCode = if (finished) process.exitValue() else 124
            if (!finished) {
                outputBuilder.appendLine("[TIMEOUT after ${timeoutMs}ms]")
            }

            AlpineExecResult(
                command = trimmed,
                exitCode = exitCode,
                output = outputBuilder.toString().trimEnd(),
                durationMs = elapsed,
                timedOut = !finished
            )
        }.getOrElse { err ->
            val msg = "${err.javaClass.simpleName}: ${err.message}"
            SaggaForegroundService.log("[ALPINE:ERR] $msg")
            AlpineExecResult(
                command = trimmed,
                exitCode = -1,
                output = msg,
                durationMs = System.currentTimeMillis() - startMs,
                timedOut = false
            )
        }
    }

    private fun ensureCompatLibDir(): File {
        val compatDir = File(context.filesDir, "native_compat_lib").apply { mkdirs() }
        val tallocSource = File(nativeLibDir, "libtalloc.so")
        if (tallocSource.isFile) {
            PosixFileUtils.symlink(tallocSource, File(compatDir, "libtalloc.so.2"))
        }
        return compatDir
    }

    companion object {
        const val ZPROOT_LIB = "libzproot.so"
        const val ZPROOT_LOADER_LIB = "libzproot-loader.so"
        const val PROOT_FALLBACK_LIB = "libproot.so"
        const val PROOT_FALLBACK_LOADER_LIB = "libproot-loader.so"
        const val DEFAULT_TIMEOUT_MS = 30_000L
        private const val MAX_OUTPUT_CHARS = 32_768
    }
}
