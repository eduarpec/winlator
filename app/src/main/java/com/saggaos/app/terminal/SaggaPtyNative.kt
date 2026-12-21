/*
 * SaggaOS — Lightweight Android ARM64 Pseudoterminal (PTY) JNI Bridge
 * Inspired by termux/termux-app
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.terminal

import android.os.ParcelFileDescriptor

/**
 * JNI wrapper around libsagga_pty.so (/dev/ptmx + fork/setsid/TIOCSCTTY/execve).
 * Loads gracefully so non-NDK local debug builds can fall back to standard pipes.
 */
object SaggaPtyNative {

    val isAvailable: Boolean = runCatching {
        System.loadLibrary("sagga_pty")
        true
    }.getOrDefault(false)

    /**
     * Spawns [cmd] attached to a new /dev/ptmx master/slave pseudoterminal.
     * Returns an IntArray of size 2: [masterFd, childPid], or null on failure.
     */
    external fun createSubprocess(
        cmd: String,
        cwd: String?,
        args: Array<String>,
        envp: Array<String>,
        rows: Int,
        cols: Int
    ): IntArray?

    external fun setPtyWindowSize(fd: Int, rows: Int, cols: Int)

    external fun waitFor(pid: Int): Int

    external fun closeFd(fd: Int)

    fun adoptFd(fd: Int): ParcelFileDescriptor = ParcelFileDescriptor.adoptFd(fd)
}
