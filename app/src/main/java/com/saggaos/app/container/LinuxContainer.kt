/*
 * SaggaOS — Derived from Winlator (https://github.com/brunodev85/winlator)
 * Original author: brunodev85
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.app.container

import android.content.Context
import com.saggaos.app.core.EnvVars
import com.saggaos.app.core.PosixFileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Pure Linux ARM64 container configuration derived from Winlator's Container,
 * stripped of all Windows/Wine/X11/Box64/DXVK fields.
 */
data class LinuxContainer(
    val id: Int,
    val name: String,
    val rootDir: File,
    val workDir: String = "/root",
    val envVars: String = DEFAULT_ENV_VARS,
    val aiEndpointUrl: String = DEFAULT_AI_ENDPOINT
) {
    val configFile: File get() = File(rootDir, CONFIG_FILE_NAME)

    fun toEnvVars(): EnvVars {
        val vars = EnvVars(envVars)
        vars.put("OPENAI_BASE_URL", aiEndpointUrl)
        vars.put("SAGGA_API_URL", aiEndpointUrl)
        return vars
    }

    fun save(): Boolean {
        val json = JSONObject().apply {
            put("id", id)
            put("name", name)
            put("workDir", workDir)
            put("envVars", envVars)
            put("aiEndpointUrl", aiEndpointUrl)
        }
        return PosixFileUtils.writeString(configFile, json.toString(2))
    }

    companion object {
        const val CONFIG_FILE_NAME = ".saggaos-container.json"
        const val DEFAULT_AI_ENDPOINT = "http://127.0.0.1:8080/v1"
        const val DEFAULT_ENV_VARS =
            "HOME=/root TERM=xterm-256color PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

        fun fromConfigFile(dir: File): LinuxContainer? {
            val raw = PosixFileUtils.readString(File(dir, CONFIG_FILE_NAME)) ?: return null
            return runCatching {
                val json = JSONObject(raw)
                LinuxContainer(
                    id = json.getInt("id"),
                    name = json.optString("name", "alpine-${json.getInt("id")}"),
                    rootDir = dir,
                    workDir = json.optString("workDir", "/root"),
                    envVars = json.optString("envVars", DEFAULT_ENV_VARS),
                    aiEndpointUrl = json.optString("aiEndpointUrl", DEFAULT_AI_ENDPOINT)
                )
            }.getOrNull()
        }
    }
}

/**
 * Manages isolated Linux ARM64 container workspaces under filesDir/containers,
 * refactored from Winlator's ContainerManager using Coroutines + StateFlow.
 */
class ContainerManager(private val context: Context) {

    private val containersRoot = File(context.filesDir, "containers")
    private val _containers = MutableStateFlow<List<LinuxContainer>>(emptyList())
    val containers: StateFlow<List<LinuxContainer>> = _containers.asStateFlow()

    suspend fun reload() = withContext(Dispatchers.IO) {
        if (!containersRoot.exists()) containersRoot.mkdirs()
        val loaded = containersRoot.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("container-") }
            ?.mapNotNull { LinuxContainer.fromConfigFile(it) }
            ?.sortedBy { it.id }
            .orEmpty()
        _containers.value = loaded
    }

    suspend fun createContainer(name: String): LinuxContainer = withContext(Dispatchers.IO) {
        if (!containersRoot.exists()) containersRoot.mkdirs()
        val nextId = (_containers.value.maxOfOrNull { it.id } ?: 0) + 1
        val dir = File(containersRoot, "container-$nextId")
        dir.mkdirs()
        val container = LinuxContainer(
            id = nextId,
            name = name.ifBlank { "Alpine-$nextId" },
            rootDir = dir
        )
        container.save()
        reload()
        container
    }

    suspend fun removeContainer(container: LinuxContainer): Boolean = withContext(Dispatchers.IO) {
        val deleted = PosixFileUtils.deleteRecursively(container.rootDir)
        if (deleted) reload()
        deleted
    }
}
