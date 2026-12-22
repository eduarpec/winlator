/*
 * SaggaOS beta 2.0 — Core Agents: SaggaTaskManager
 * Ported from win4r/team-tasks (LINEAR & DAG execution, 3-color DFS cycle detection, JSON persistence)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
enum class TaskGraphMode {
    LINEAR,
    DAG
}

@Serializable
enum class TaskStatus {
    PENDING,
    IN_PROGRESS,
    DONE,
    FAILED,
    SKIPPED
}

@Serializable
data class SwarmTask(
    val id: String,
    val title: String,
    val assignedAgent: AgentId,
    val payload: String,
    val dependencies: List<String> = emptyList(),
    val status: TaskStatus = TaskStatus.PENDING,
    val cleanSummary: String = "",
    val updatedAtMs: Long = System.currentTimeMillis()
)

@Serializable
data class TaskProjectFile(
    val project: String,
    val mode: TaskGraphMode = TaskGraphMode.DAG,
    val tasks: List<SwarmTask> = emptyList()
)

data class ReadyTask(
    val task: SwarmTask,
    val depOutputs: Map<String, String>
)

/**
 * Persistent JSON task graph manager stored under <filesDir>/sagga_tasks/<project>.json.
 * Supports LINEAR and DAG modes, validates DAG acyclicity via 3-color DFS,
 * and supplies clean dependency summaries to ready tasks without raw log bloat.
 */
class SaggaTaskManager(private val context: Context) {

    private val tasksDir: File get() = File(context.filesDir, TASKS_DIR_NAME).apply { mkdirs() }
    private val mutex = Mutex()
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun createProject(
        project: String,
        mode: TaskGraphMode,
        tasks: List<SwarmTask>
    ): Result<TaskProjectFile> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val normalized = if (mode == TaskGraphMode.LINEAR) {
                    tasks.mapIndexed { idx, task ->
                        if (idx == 0) task.copy(dependencies = emptyList())
                        else task.copy(dependencies = listOf(tasks[idx - 1].id))
                    }
                } else {
                    tasks
                }

                validateNoCycles(normalized)
                val projectFile = TaskProjectFile(project = project, mode = mode, tasks = normalized)
                saveLocked(projectFile)
                projectFile
            }
        }
    }

    suspend fun loadProject(project: String): TaskProjectFile? = withContext(Dispatchers.IO) {
        mutex.withLock {
            loadLocked(project)
        }
    }

    suspend fun addTask(project: String, task: SwarmTask): Result<TaskProjectFile> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val existing = loadLocked(project) ?: TaskProjectFile(project = project)
                val updatedTasks = existing.tasks.filterNot { it.id == task.id } + task
                validateNoCycles(updatedTasks)
                val next = existing.copy(tasks = updatedTasks)
                saveLocked(next)
                next
            }
        }
    }

    suspend fun updateTaskStatus(
        project: String,
        taskId: String,
        status: TaskStatus,
        cleanSummary: String = ""
    ): Result<TaskProjectFile> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val existing = loadLocked(project)
                    ?: error("Task project '$project' does not exist.")
                val now = System.currentTimeMillis()
                val updatedTasks = existing.tasks.map { t ->
                    if (t.id == taskId) {
                        t.copy(
                            status = status,
                            cleanSummary = cleanSummary.ifBlank { t.cleanSummary },
                            updatedAtMs = now
                        )
                    } else {
                        t
                    }
                }
                val next = existing.copy(tasks = updatedTasks)
                saveLocked(next)
                next
            }
        }
    }

    /**
     * Returns all PENDING tasks whose dependencies are all DONE, bundled with
     * clean summaries (depOutputs) from each completed dependency.
     */
    suspend fun getReadyTasks(project: String): List<ReadyTask> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val graph = loadLocked(project) ?: return@withContext emptyList()
            val byId = graph.tasks.associateBy { it.id }

            if (graph.mode == TaskGraphMode.LINEAR) {
                val firstPending = graph.tasks.firstOrNull { it.status == TaskStatus.PENDING }
                    ?: return@withContext emptyList()
                val blocker = graph.tasks.takeWhile { it.id != firstPending.id }
                    .any { it.status == TaskStatus.IN_PROGRESS || it.status == TaskStatus.FAILED }
                if (blocker) return@withContext emptyList()

                val depOutputs = firstPending.dependencies.mapNotNull { depId ->
                    byId[depId]?.takeIf { it.status == TaskStatus.DONE }?.let { depId to it.cleanSummary }
                }.toMap()
                return@withContext listOf(ReadyTask(firstPending, depOutputs))
            }

            graph.tasks
                .filter { it.status == TaskStatus.PENDING }
                .filter { task ->
                    task.dependencies.all { depId ->
                        val dep = byId[depId]
                        dep != null && (dep.status == TaskStatus.DONE || dep.status == TaskStatus.SKIPPED)
                    }
                }
                .map { task ->
                    val depOutputs = task.dependencies.mapNotNull { depId ->
                        byId[depId]?.let { dep ->
                            if (dep.cleanSummary.isNotBlank()) depId to dep.cleanSummary else null
                        }
                    }.toMap()
                    ReadyTask(task = task, depOutputs = depOutputs)
                }
        }
    }

    /**
     * 3-color DFS cycle detection (WHITE=0 unvisited, GRAY=1 visiting, BLACK=2 done).
     * Throws IllegalArgumentException if a cycle or unknown dependency exists.
     */
    fun validateNoCycles(tasks: List<SwarmTask>) {
        val byId = tasks.associateBy { it.id }
        val color = HashMap<String, Int>(tasks.size)

        fun dfs(taskId: String, stack: MutableList<String>) {
            color[taskId] = GRAY
            stack.add(taskId)

            val task = byId[taskId]
            if (task != null) {
                for (depId in task.dependencies) {
                    if (!byId.containsKey(depId)) {
                        throw IllegalArgumentException("Task '$taskId' depends on unknown task '$depId'")
                    }
                    when (color[depId] ?: WHITE) {
                        GRAY -> {
                            val cyclePath = (stack.dropWhile { it != depId } + depId).joinToString(" -> ")
                            throw IllegalArgumentException("Cycle detected in task DAG: $cyclePath")
                        }
                        WHITE -> dfs(depId, stack)
                    }
                }
            }

            stack.removeAt(stack.lastIndex)
            color[taskId] = BLACK
        }

        for (task in tasks) {
            if ((color[task.id] ?: WHITE) == WHITE) {
                dfs(task.id, mutableListOf())
            }
        }
    }

    private fun projectFileFor(project: String): File {
        val safeName = project.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "default" }
        return File(tasksDir, "$safeName.json")
    }

    private fun loadLocked(project: String): TaskProjectFile? {
        val file = projectFileFor(project)
        if (!file.isFile) return null
        return runCatching {
            json.decodeFromString<TaskProjectFile>(file.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    private fun saveLocked(projectFile: TaskProjectFile) {
        val file = projectFileFor(projectFile.project)
        file.parentFile?.mkdirs()
        file.writeText(json.encodeToString(projectFile), Charsets.UTF_8)
    }

    companion object {
        private const val TASKS_DIR_NAME = "sagga_tasks"
        private const val WHITE = 0
        private const val GRAY = 1
        private const val BLACK = 2
    }
}
