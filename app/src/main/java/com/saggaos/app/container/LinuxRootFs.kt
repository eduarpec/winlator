/*
 * SaggaOS — Derived from Winlator (https://github.com/brunodev85/winlator)
 * Original author: brunodev85
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.container

import android.content.Context
import com.saggaos.app.core.PosixFileUtils
import com.saggaos.app.core.TarExtractor
import java.io.File

/**
 * Pure Linux ARM64 rootfs layout and installer derived from Winlator's RootFS / RootFSInstaller.
 * Targets Alpine Linux ARM64 extracted into filesDir/rootfs/alpine.
 */
class LinuxRootFs private constructor(val rootDir: File) {

    val metaDir: File get() = File(rootDir, ".saggaos")
    val versionFile: File get() = File(metaDir, ".rootfs_version")
    val tmpDir: File get() = File(rootDir, "tmp")
    val homeDir: File get() = File(rootDir, "root")
    val etcDir: File get() = File(rootDir, "etc")

    fun isInstalled(): Boolean = rootDir.isDirectory && versionFile.isFile

    fun installedVersion(): Int =
        PosixFileUtils.readString(versionFile)?.trim()?.toIntOrNull() ?: 0

    suspend fun installFromAsset(
        context: Context,
        assetName: String = DEFAULT_ALPINE_ASSET,
        version: Int = CURRENT_ROOTFS_VERSION,
        onProgress: ((entryName: String, extractedBytes: Long) -> Unit)? = null
    ): Result<Unit> {
        if (rootDir.exists()) {
            PosixFileUtils.deleteRecursively(rootDir)
        }
        rootDir.mkdirs()

        val extractResult = TarExtractor.extractAsset(
            context = context,
            assetPath = assetName,
            destinationDir = rootDir,
            compression = TarExtractor.Compression.AUTO,
            onEntryExtracted = onProgress
        )

        return extractResult.map {
            ensureBaseDirectories()
            writeDefaultResolvConf()
            PosixFileUtils.writeString(versionFile, version.toString())
        }
    }

    fun ensureBaseDirectories() {
        listOf(metaDir, tmpDir, homeDir, etcDir).forEach { dir ->
            if (!dir.exists()) dir.mkdirs()
            PosixFileUtils.chmod(dir, 0b111_111_001)
        }
    }

    fun writeDefaultResolvConf() {
        val resolv = File(etcDir, "resolv.conf")
        if (!resolv.exists()) {
            PosixFileUtils.writeString(
                resolv,
                "nameserver 1.1.1.1\nnameserver 8.8.8.8\n"
            )
        }
    }

    companion object {
        const val DEFAULT_ALPINE_ASSET = "alpine-minirootfs-aarch64.tar.gz"
        const val CURRENT_ROOTFS_VERSION = 1

        fun alpine(context: Context): LinuxRootFs {
            val dir = File(File(context.filesDir, "rootfs"), "alpine")
            return LinuxRootFs(dir)
        }
    }
}
