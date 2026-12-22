/*
 * SaggaOS beta 2.0 — Core Agents: CodePatchEngine
 * Surgical SEARCH/REPLACE block parser & applier (aider-inspired) + stripMarkdownFences()
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import java.io.File

data class SearchReplaceBlock(
    val filePath: String?,
    val search: String,
    val replace: String
)

data class PatchApplyResult(
    val success: Boolean,
    val updatedContent: String,
    val blocksApplied: Int,
    val errorMessage: String? = null
)

/**
 * Parses and applies surgical `<<<<<<< SEARCH / ======= / >>>>>>> REPLACE` blocks.
 * - Empty SEARCH section creates/overwrites a new file cleanly.
 * - Non-empty SEARCH section requires an exact match before replacing.
 */
object CodePatchEngine {

    private const val SEARCH_MARKER = "<<<<<<< SEARCH"
    private const val DIVIDER_MARKER = "======="
    private const val REPLACE_MARKER = ">>>>>>> REPLACE"

    private val FENCE_LINE_REGEX = Regex("""^\s*```[a-zA-Z0-9_+-]*\s*$""")

    fun stripMarkdownFences(raw: String): String {
        val lines = raw.lines()
        val filtered = lines.filterNot { FENCE_LINE_REGEX.matches(it) }
        return filtered.joinToString("\n").trim()
    }

    fun parseBlocks(rawText: String): List<SearchReplaceBlock> {
        val lines = rawText.replace("\r\n", "\n").lines()
        val blocks = mutableListOf<SearchReplaceBlock>()

        var i = 0
        var pendingPath: String? = null

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()

            // Optional file path header directly above a SEARCH block (e.g. "FILE: path/to/file.sh")
            if (trimmed.startsWith("FILE:", ignoreCase = true)) {
                pendingPath = trimmed.substringAfter(":").trim().trim('`', '"', '\'')
                i++
                continue
            }

            if (trimmed == SEARCH_MARKER) {
                val searchLines = mutableListOf<String>()
                i++
                while (i < lines.size && lines[i].trim() != DIVIDER_MARKER) {
                    searchLines.add(lines[i])
                    i++
                }
                if (i >= lines.size) break // Unterminated block

                val replaceLines = mutableListOf<String>()
                i++ // Skip =======
                while (i < lines.size && lines[i].trim() != REPLACE_MARKER) {
                    replaceLines.add(lines[i])
                    i++
                }
                if (i >= lines.size) break // Unterminated block

                blocks.add(
                    SearchReplaceBlock(
                        filePath = pendingPath,
                        search = searchLines.joinToString("\n"),
                        replace = replaceLines.joinToString("\n")
                    )
                )
                pendingPath = null
            }
            i++
        }
        return blocks
    }

    fun applyBlocksToString(
        originalContent: String,
        blocks: List<SearchReplaceBlock>
    ): PatchApplyResult {
        if (blocks.isEmpty()) {
            return PatchApplyResult(
                success = false,
                updatedContent = originalContent,
                blocksApplied = 0,
                errorMessage = "No SEARCH/REPLACE blocks found."
            )
        }

        var content = originalContent.replace("\r\n", "\n")
        var applied = 0

        for ((index, block) in blocks.withIndex()) {
            if (block.search.isEmpty()) {
                // Empty SEARCH section = create/write full file content
                content = block.replace
                applied++
                continue
            }

            val firstIdx = content.indexOf(block.search)
            if (firstIdx < 0) {
                return PatchApplyResult(
                    success = false,
                    updatedContent = originalContent,
                    blocksApplied = applied,
                    errorMessage = "Exact SEARCH match not found for block #${index + 1}."
                )
            }

            val secondIdx = content.indexOf(block.search, firstIdx + 1)
            if (secondIdx >= 0) {
                return PatchApplyResult(
                    success = false,
                    updatedContent = originalContent,
                    blocksApplied = applied,
                    errorMessage = "Ambiguous SEARCH match (multiple occurrences) for block #${index + 1}."
                )
            }

            content = buildString {
                append(content, 0, firstIdx)
                append(block.replace)
                append(content, firstIdx + block.search.length, content.length)
            }
            applied++
        }

        return PatchApplyResult(
            success = true,
            updatedContent = content,
            blocksApplied = applied
        )
    }

    fun applyToFile(targetFile: File, rawPatchText: String): PatchApplyResult {
        val blocks = parseBlocks(rawPatchText)
        val existing = if (targetFile.isFile) targetFile.readText(Charsets.UTF_8) else ""
        val result = applyBlocksToString(existing, blocks)
        if (result.success) {
            targetFile.parentFile?.mkdirs()
            targetFile.writeText(result.updatedContent, Charsets.UTF_8)
        }
        return result
    }
}
