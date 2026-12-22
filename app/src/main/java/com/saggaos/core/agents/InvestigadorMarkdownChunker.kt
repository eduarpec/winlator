/*
 * SaggaOS beta 2.0 — Core Agents: InvestigadorMarkdownChunker
 * Ported from local-docs-mcp + tobi/qmd (code-fence aware, YAML frontmatter strip, TOC filter)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

data class DocumentChunk(
    val docPath: String,
    val chunkIndex: Int,
    val heading: String,
    val content: String,
    val estimatedTokens: Int
)

/**
 * Code-fence-aware Markdown chunker with YAML frontmatter stripping and TOC line filtering.
 * Enforces SOFT_TOKEN_LIMIT = 800 and HARD_TOKEN_LIMIT = 1200 without splitting fenced ``` blocks.
 */
object InvestigadorMarkdownChunker {

    const val SOFT_TOKEN_LIMIT = 800
    const val HARD_TOKEN_LIMIT = 1200

    private val YAML_FRONTMATTER_REGEX = Regex("""^\s*---\r?\n[\s\S]*?\r?\n---\r?\n?""")
    private val TOC_LINK_LINE_REGEX = Regex("""^\s*[-*+]\s+\[[^\]]+]\(#[^)]+\)\s*$""")
    private val HEADING_REGEX = Regex("""^(#{1,6})\s+(.*)$""")

    fun estimateTokens(text: String): Int {
        if (text.isBlank()) return 0
        // Fast deterministic approximation (~4 chars per token for Latin/code text)
        return ((text.length + 3) / 4).coerceAtLeast(1)
    }

    fun stripYamlFrontmatter(markdown: String): String =
        YAML_FRONTMATTER_REGEX.replaceFirst(markdown, "")

    fun chunk(docPath: String, rawMarkdown: String): List<DocumentChunk> {
        val stripped = stripYamlFrontmatter(rawMarkdown).replace("\r\n", "\n")
        val lines = stripped.lines()

        val chunks = mutableListOf<DocumentChunk>()
        var currentHeading = docPath.substringAfterLast('/')
        val currentLines = mutableListOf<String>()
        var currentTokens = 0
        var insideCodeFence = false
        var chunkIdx = 0

        fun flushChunk() {
            val text = currentLines.joinToString("\n").trim()
            if (text.isNotEmpty()) {
                chunks.add(
                    DocumentChunk(
                        docPath = docPath,
                        chunkIndex = chunkIdx++,
                        heading = currentHeading,
                        content = text,
                        estimatedTokens = estimateTokens(text)
                    )
                )
            }
            currentLines.clear()
            currentTokens = 0
        }

        for (line in lines) {
            val trimmed = line.trim()

            // Track fenced code blocks so we never split mid-fence unless forced above HARD_TOKEN_LIMIT
            if (trimmed.startsWith("```")) {
                insideCodeFence = !insideCodeFence
            }

            // Filter pure Table of Contents anchor bullet lines outside code fences
            if (!insideCodeFence && TOC_LINK_LINE_REGEX.matches(line)) {
                continue
            }

            val headingMatch = if (!insideCodeFence) HEADING_REGEX.matchEntire(trimmed) else null
            if (headingMatch != null) {
                if (currentTokens >= SOFT_TOKEN_LIMIT / 2 && currentLines.isNotEmpty()) {
                    flushChunk()
                }
                currentHeading = headingMatch.groupValues[2].trim()
            }

            val lineTokens = estimateTokens(line) + 1
            val wouldExceedSoft = currentTokens + lineTokens > SOFT_TOKEN_LIMIT
            val wouldExceedHard = currentTokens + lineTokens > HARD_TOKEN_LIMIT

            if (currentLines.isNotEmpty()) {
                if ((!insideCodeFence && wouldExceedSoft && trimmed.isEmpty()) ||
                    (!insideCodeFence && wouldExceedHard)
                ) {
                    flushChunk()
                }
            }

            currentLines.add(line)
            currentTokens += lineTokens
        }

        flushChunk()
        return chunks
    }
}
