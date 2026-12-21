/*
 * SaggaOS — Derived from Winlator (https://github.com/brunodev85/winlator)
 * Original author: brunodev85
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.core

import android.system.ErrnoException
import android.system.Os
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * POSIX filesystem utilities preserved and adapted from Winlator's FileUtils
 * for pure Linux ARM64 rootfs management without root privileges.
 */
object PosixFileUtils {

    fun symlink(target: String, linkPath: String): Boolean {
        return try {
            val linkFile = File(linkPath)
            linkFile.parentFile?.mkdirs()
            if (linkFile.exists() || isSymlink(linkFile)) {
                linkFile.delete()
            }
            Os.symlink(target, linkPath)
            true
        } catch (_: ErrnoException) {
            false
        }
    }

    fun symlink(target: File, linkFile: File): Boolean =
        symlink(target.absolutePath, linkFile.absolutePath)

    fun isSymlink(file: File): Boolean {
        return try {
            Files.isSymbolicLink(file.toPath())
        } catch (_: Exception) {
            false
        }
    }

    fun readSymlink(file: File): String? {
        return try {
            Os.readlink(file.absolutePath)
        } catch (_: ErrnoException) {
            null
        }
    }

    fun chmod(file: File, mode: Int): Boolean {
        return try {
            Os.chmod(file.absolutePath, mode)
            true
        } catch (_: ErrnoException) {
            false
        }
    }

    fun deleteRecursively(target: File?): Boolean {
        if (target == null) return false
        if (target.isDirectory && !isSymlink(target)) {
            target.listFiles()?.forEach { child ->
                if (!deleteRecursively(child)) return false
            }
        }
        return if (target.exists() || isSymlink(target)) target.delete() else true
    }

    fun readString(file: File): String? {
        return try {
            if (!file.isFile) null else file.readText(StandardCharsets.UTF_8)
        } catch (_: IOException) {
            null
        }
    }

    fun writeString(file: File, content: String): Boolean {
        return try {
            file.parentFile?.mkdirs()
            file.writeText(content, StandardCharsets.UTF_8)
            true
        } catch (_: IOException) {
            false
        }
    }
}
