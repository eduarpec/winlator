/*
 * SaggaOS — Derived from Winlator (https://github.com/brunodev85/winlator)
 * Original author: brunodev85
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.container

import android.content.Context
import com.saggaos.app.core.EnvVars
import com.saggaos.app.core.NativeProcessRunner
import com.saggaos.app.core.PosixFileUtils
import java.io.File

/**
 * Bridge to execute pure Linux ARM64 commands and interactive shells inside
 * filesDir/rootfs/alpine via libproot.so packaged in nativeLibraryDir (SELinux W^X safe).
 */
object ProotBridge {

    const val PROOT_LIB_NAME = "libproot.so"
    const val PROOT_LOADER_LIB_NAME = "libproot-loader.so"
    const val TALLOC_LIB_NAME = "libtalloc.so"
    const val DEFAULT_AI_ENDPOINT = "http://127.0.0.1:8080/v1"

    fun prootBinary(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, PROOT_LIB_NAME)

    fun isAvailable(context: Context): Boolean = prootBinary(context).isFile

    /**
     * Ensures Alpine ARM64 minirootfs is extracted into filesDir/rootfs/alpine on first boot.
     */
    suspend fun ensureRootFsReady(
        context: Context,
        onProgress: ((entryName: String, extractedBytes: Long) -> Unit)? = null
    ): Result<LinuxRootFs> {
        val rootFs = LinuxRootFs.alpine(context)
        if (rootFs.isInstalled()) {
            rootFs.ensureBaseDirectories()
            rootFs.writeDefaultResolvConf()
            return Result.success(rootFs)
        }
        return rootFs.installFromAsset(context, onProgress = onProgress).map { rootFs }
    }

    /**
     * Ensures versioned SONAME symlinks (e.g. libtalloc.so.2 -> libtalloc.so) exist inside
     * filesDir/native_compat_lib so Android's dynamic linker resolves proot dependencies cleanly.
     */
    private fun ensureCompatLibDir(context: Context): File {
        val compatDir = File(context.filesDir, "native_compat_lib")
        if (!compatDir.exists()) compatDir.mkdirs()

        val tallocSource = File(context.applicationInfo.nativeLibraryDir, TALLOC_LIB_NAME)
        if (tallocSource.isFile) {
            val versionedLink = File(compatDir, "libtalloc.so.2")
            PosixFileUtils.symlink(tallocSource, versionedLink)
        }
        return compatDir
    }

    fun buildEnv(
        context: Context,
        extraEnv: EnvVars? = null
    ): EnvVars {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val compatDir = ensureCompatLibDir(context)
        val tmpDir = File(context.cacheDir, "proot-tmp").apply { mkdirs() }

        val env = EnvVars()
            .put("LD_LIBRARY_PATH", "$nativeLibDir:${compatDir.absolutePath}")
            .put("PROOT_TMP_DIR", tmpDir.absolutePath)
            .put("PROOT_NO_SECCOMP", "1")
            .put("OPENAI_BASE_URL", DEFAULT_AI_ENDPOINT)
            .put("SAGGA_API_URL", DEFAULT_AI_ENDPOINT)

        val loader = File(nativeLibDir, PROOT_LOADER_LIB_NAME)
        if (loader.isFile) {
            env.put("PROOT_LOADER", loader.absolutePath)
        }

        if (extraEnv != null) {
            env.putAll(extraEnv)
        }
        return env
    }

    fun buildCommand(
        context: Context,
        rootFs: LinuxRootFs = LinuxRootFs.alpine(context),
        workDir: String = "/root",
        guestCommand: List<String> = listOf("/bin/sh", "-l")
    ): List<String> {
        val prootPath = prootBinary(context).absolutePath
        val cmd = mutableListOf(
            prootPath,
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
            "TERM=xterm-256color",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "OPENAI_BASE_URL=$DEFAULT_AI_ENDPOINT",
            "SAGGA_API_URL=$DEFAULT_AI_ENDPOINT"
        )
        cmd.addAll(guestCommand)
        return cmd
    }

    /**
     * Launches a one-shot command inside Alpine via NativeProcessRunner, streaming stdout/stderr.
     */
    fun runCommand(
        context: Context,
        runner: NativeProcessRunner,
        shellCommand: String,
        rootFs: LinuxRootFs = LinuxRootFs.alpine(context),
        onLine: ((String) -> Unit)? = null,
        onExit: ((Int) -> Unit)? = null
    ): NativeProcessRunner.RunningHandle {
        val command = buildCommand(
            context = context,
            rootFs = rootFs,
            guestCommand = listOf("/bin/sh", "-c", shellCommand)
        )
        return runner.launch(
            command = command,
            envVars = buildEnv(context),
            workingDir = rootFs.rootDir,
            tag = "PROOT",
            onLine = onLine,
            onExit = onExit
        )
    }

    /**
     * Installs python3, curl, bash, and ca-certificates inside Alpine so local AI agents
     * can consume http://127.0.0.1:8080/v1 natively.
     */
    fun bootstrapAlpineTools(
        context: Context,
        runner: NativeProcessRunner,
        onLine: ((String) -> Unit)? = null,
        onExit: ((Int) -> Unit)? = null
    ): NativeProcessRunner.RunningHandle = runCommand(
        context = context,
        runner = runner,
        shellCommand = "apk update && apk add --no-cache python3 curl bash ca-certificates",
        onLine = onLine,
        onExit = onExit
    )

    /**
     * Starts a persistent interactive shell process (stdin/stdout/stderr) for the SHELL UI tab.
     */
    fun startInteractiveShell(
        context: Context,
        rootFs: LinuxRootFs = LinuxRootFs.alpine(context),
        extraEnv: EnvVars? = null
    ): Process {
        val shellBin = if (File(rootFs.rootDir, "bin/bash").exists()) "/bin/bash" else "/bin/sh"
        val command = buildCommand(
            context = context,
            rootFs = rootFs,
            guestCommand = listOf(shellBin, "-i")
        )
        val builder = ProcessBuilder(command)
            .directory(rootFs.rootDir)
            .redirectErrorStream(true)
        buildEnv(context, extraEnv).applyTo(builder)
        return builder.start()
    }
}
