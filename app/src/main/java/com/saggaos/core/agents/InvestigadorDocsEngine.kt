/*
 * SaggaOS beta 2.0 — Core Agents: InvestigadorDocsEngine
 * Ported from local-docs-mcp + tobi/qmd (Android native SQLite FTS5 + WAL + BM25 + RRF)
 * Zero embedding models in RAM. Pure Kotlin ~5ms FTS5 shortcut before optional Slot 2 swap.
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.saggaos.core.models_manager.ModeloGuardEngine
import com.saggaos.core.system.ExternalModelLoader
import com.saggaos.core.system.LoaderSlot
import com.saggaos.core.system.SaggaForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

data class RetrievedDocHit(
    val rowId: Long,
    val docPath: String,
    val chunkIndex: Int,
    val heading: String,
    val content: String,
    val score: Double,
    val estimatedTokens: Int
)

data class ResearchResult(
    val query: String,
    val ftsQuery: String,
    val hits: List<RetrievedDocHit>,
    val totalTokens: Int,
    val usedLlmSynthesis: Boolean,
    val summary: String,
    val elapsedMs: Long
)

/**
 * Local document search engine backed by Android's native SQLite FTS5 (WAL mode, triggers,
 * weighted BM25, 50% top-score cutoff, adjacent chunk merge, token budget, and RRF).
 */
class InvestigadorDocsEngine(
    context: Context,
    private val modelLoader: ExternalModelLoader,
    private val guardEngine: ModeloGuardEngine
) {
    private val dbHelper = DocsFtsDbHelper(context.applicationContext)

    suspend fun indexMarkdownDocument(docPath: String, markdown: String): Int = withContext(Dispatchers.IO) {
        val chunks = InvestigadorMarkdownChunker.chunk(docPath, markdown)
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.delete(TABLE_DOCS, "doc_path = ?", arrayOf(docPath))
            for (chunk in chunks) {
                val values = ContentValues().apply {
                    put("doc_path", chunk.docPath)
                    put("chunk_index", chunk.chunkIndex)
                    put("heading", chunk.heading)
                    put("content", chunk.content)
                    put("est_tokens", chunk.estimatedTokens)
                }
                db.insertOrThrow(TABLE_DOCS, null, values)
            }
            db.setTransactionSuccessful()
            SaggaForegroundService.log("[INVESTIGADOR] Indexed $docPath (${chunks.size} chunks)")
            chunks.size
        } finally {
            db.endTransaction()
        }
    }

    suspend fun indexDirectory(directory: File): Int = withContext(Dispatchers.IO) {
        if (!directory.isDirectory) return@withContext 0
        var count = 0
        directory.walkTopDown()
            .filter { it.isFile && (it.extension.equals("md", true) || it.extension.equals("txt", true)) }
            .forEach { file ->
                val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach
                count += indexMarkdownDocument(file.absolutePath, text)
            }
        count
    }

    /**
     * Escapes Alpine paths (/etc/apk/repositories) and CLI flags (-la, --no-cache)
     * as FTS5 phrase literals so FTS5 syntax never misinterprets '-' as NOT or '/' as invalid.
     */
    fun buildFts5Query(rawQuery: String): String {
        val tokens = rawQuery.trim()
            .split(Regex("""\s+"""))
            .map { it.trim().trim(',', ';', '(', ')', '[', ']') }
            .filter { it.length >= 2 }
            .distinct()

        if (tokens.isEmpty()) return ""

        return tokens.joinToString(" OR ") { token ->
            val escaped = token.replace("\"", "\"\"")
            val needsQuote = token.startsWith("-") ||
                token.contains("/") ||
                token.contains(".") ||
                token.contains(":") ||
                token.contains("-") ||
                token.equals("AND", true) ||
                token.equals("OR", true) ||
                token.equals("NOT", true) ||
                token.equals("NEAR", true)
            if (needsQuote) "\"$escaped\"" else escaped
        }
    }

    /**
     * Runs FTS5 + weighted BM25 (5.0 doc_path, 10.0 heading, 1.0 content),
     * filters >= 50% of top score, merges adjacent chunks from the same document,
     * and applies Reciprocal Rank Fusion (k = 60) across BM25 and exact-heading rankings.
     */
    suspend fun searchFts5(
        rawQuery: String,
        limit: Int = 16,
        tokenBudget: Int = DEFAULT_TOKEN_BUDGET
    ): List<RetrievedDocHit> = withContext(Dispatchers.IO) {
        val ftsQuery = buildFts5Query(rawQuery)
        if (ftsQuery.isEmpty()) return@withContext emptyList()

        val db = dbHelper.readableDatabase
        val bm25Hits = mutableListOf<RetrievedDocHit>()

        // Note: SQLite bm25() returns negative values where more negative = better match.
        val sql = """
            SELECT d.id, d.doc_path, d.chunk_index, d.heading, d.content, d.est_tokens,
                   bm25(docs_fts, 5.0, 10.0, 1.0) AS rank_score
            FROM docs_fts
            JOIN $TABLE_DOCS d ON d.id = docs_fts.rowid
            WHERE docs_fts MATCH ?
            ORDER BY rank_score ASC
            LIMIT ?
        """.trimIndent()

        runCatching {
            db.rawQuery(sql, arrayOf(ftsQuery, limit.toString())).use { cursor ->
                while (cursor.moveToNext()) {
                    val rawBm25 = cursor.getDouble(6)
                    val positiveScore = abs(rawBm25).coerceAtLeast(0.0001)
                    bm25Hits.add(
                        RetrievedDocHit(
                            rowId = cursor.getLong(0),
                            docPath = cursor.getString(1),
                            chunkIndex = cursor.getInt(2),
                            heading = cursor.getString(3),
                            content = cursor.getString(4),
                            score = positiveScore,
                            estimatedTokens = cursor.getInt(5)
                        )
                    )
                }
            }
        }.onFailure { err ->
            SaggaForegroundService.log("[INVESTIGADOR:ERR] FTS5 query failed: ${err.message}")
        }

        if (bm25Hits.isEmpty()) return@withContext emptyList()

        // Filter >= 50% of top BM25 score
        val bestScore = bm25Hits.maxOf { it.score }
        val filtered = bm25Hits.filter { it.score >= bestScore * 0.50 }

        // Secondary rank list favoring heading matches, fused via Reciprocal Rank Fusion (k = 60)
        val headingRanked = filtered.sortedByDescending { hit ->
            val qLower = rawQuery.lowercase()
            val hMatch = if (hit.heading.lowercase().contains(qLower)) 2.0 else 0.0
            hit.score + hMatch
        }
        val fused = reciprocalRankFusion(listOf(filtered, headingRanked), k = RRF_K)
        val merged = mergeAdjacentChunks(fused)
        applyTokenBudget(merged, tokenBudget)
    }

    /**
     * Pure Kotlin Reciprocal Rank Fusion (k = 60).
     */
    fun reciprocalRankFusion(
        rankedLists: List<List<RetrievedDocHit>>,
        k: Int = RRF_K
    ): List<RetrievedDocHit> {
        val scoreById = HashMap<Long, Double>()
        val hitById = HashMap<Long, RetrievedDocHit>()

        for (list in rankedLists) {
            list.forEachIndexed { idx, hit ->
                val rank = idx + 1
                scoreById[hit.rowId] = (scoreById[hit.rowId] ?: 0.0) + (1.0 / (k + rank))
                hitById.putIfAbsent(hit.rowId, hit)
            }
        }

        return scoreById.entries
            .sortedByDescending { it.value }
            .mapNotNull { (id, rrfScore) -> hitById[id]?.copy(score = rrfScore) }
    }

    /**
     * Merges consecutive chunk indices belonging to the same docPath into contiguous excerpts.
     */
    fun mergeAdjacentChunks(hits: List<RetrievedDocHit>): List<RetrievedDocHit> {
        if (hits.size <= 1) return hits
        val grouped = hits.groupBy { it.docPath }
        val merged = mutableListOf<RetrievedDocHit>()

        for ((_, docHits) in grouped) {
            val sorted = docHits.sortedBy { it.chunkIndex }
            var current = sorted.first()
            for (i in 1 until sorted.size) {
                val next = sorted[i]
                if (next.chunkIndex == current.chunkIndex + 1) {
                    val combinedContent = "${current.content}\n\n${next.content}"
                    current = current.copy(
                        chunkIndex = next.chunkIndex,
                        content = combinedContent,
                        score = maxOf(current.score, next.score),
                        estimatedTokens = InvestigadorMarkdownChunker.estimateTokens(combinedContent)
                    )
                } else {
                    merged.add(current)
                    current = next
                }
            }
            merged.add(current)
        }

        return merged.sortedByDescending { it.score }
    }

    fun applyTokenBudget(
        hits: List<RetrievedDocHit>,
        tokenBudget: Int = DEFAULT_TOKEN_BUDGET
    ): List<RetrievedDocHit> {
        val selected = mutableListOf<RetrievedDocHit>()
        var usedTokens = 0
        for (hit in hits) {
            if (usedTokens + hit.estimatedTokens > tokenBudget && selected.isNotEmpty()) break
            selected.add(hit)
            usedTokens += hit.estimatedTokens
        }
        return selected
    }

    /**
     * Executes FTS5 shortcut (~5ms) first; only requests Slot 2 synthesis (Qwen 3 1.7B)
     * when retrieved volume exceeds [tokenBudget] or multi-document synthesis is required.
     * Uses an ephemeral prompt buffer that never pollutes Axis's persistent memory.
     */
    suspend fun research(
        query: String,
        requireMultiDocSynthesis: Boolean = false,
        tokenBudget: Int = DEFAULT_TOKEN_BUDGET,
        linuxHealthy: Boolean = true
    ): ResearchResult {
        val startMs = System.currentTimeMillis()
        val ftsQuery = buildFts5Query(query)
        val rawHits = searchFts5(query, limit = 16, tokenBudget = tokenBudget * 2)

        if (rawHits.isEmpty()) {
            return ResearchResult(
                query = query,
                ftsQuery = ftsQuery,
                hits = emptyList(),
                totalTokens = 0,
                usedLlmSynthesis = false,
                summary = "No se encontraron fragmentos indexados en SQLite FTS5 para: $query",
                elapsedMs = System.currentTimeMillis() - startMs
            )
        }

        val totalVolumeTokens = rawHits.sumOf { it.estimatedTokens }
        val distinctDocs = rawHits.map { it.docPath }.distinct().size
        val needsLlmSwap = totalVolumeTokens > tokenBudget || (requireMultiDocSynthesis && distinctDocs > 1)
        val budgetedHits = applyTokenBudget(rawHits, tokenBudget)

        val ftsExcerptText = budgetedHits.joinToString("\n\n---\n\n") { hit ->
            "[${hit.docPath} :: ${hit.heading}]\n${hit.content}"
        }

        if (!needsLlmSwap) {
            val elapsed = System.currentTimeMillis() - startMs
            SaggaForegroundService.log(
                "[INVESTIGADOR] FTS5 shortcut (${elapsed}ms, ${budgetedHits.size} hits, ${budgetedHits.sumOf { it.estimatedTokens }} tok, 0 swap)"
            )
            return ResearchResult(
                query = query,
                ftsQuery = ftsQuery,
                hits = budgetedHits,
                totalTokens = budgetedHits.sumOf { it.estimatedTokens },
                usedLlmSynthesis = false,
                summary = ftsExcerptText,
                elapsedMs = elapsed
            )
        }

        // Ephemeral Slot 2 synthesis guarded by ModeloGuardEngine
        val allocation = guardEngine.evaluateAllocation(
            agentId = AgentId.INVESTIGADOR,
            linuxEngineHealthy = linuxHealthy
        )
        val targetSlot = if (allocation.degraded) LoaderSlot.SLOT_1_FIXED else LoaderSlot.SLOT_2_DYNAMIC

        if (!modelLoader.isSlotReady(targetSlot)) {
            return ResearchResult(
                query = query,
                ftsQuery = ftsQuery,
                hits = budgetedHits,
                totalTokens = budgetedHits.sumOf { it.estimatedTokens },
                usedLlmSynthesis = false,
                summary = ftsExcerptText,
                elapsedMs = System.currentTimeMillis() - startMs
            )
        }

        val ephemeralPrompt = "Consulta: $query\n\nFragmentos FTS5:\n$ftsExcerptText"
        val synth = guardEngine.executeProtectedSwap {
            modelLoader.complete(
                slot = targetSlot,
                systemPrompt = InvestigadorProfile.profile.systemPrompt,
                userPrompt = ephemeralPrompt,
                temperature = InvestigadorProfile.profile.temperature,
                maxTokens = InvestigadorProfile.profile.maxTokens
            ).getOrThrow()
        }

        val finalSummary = synth.getOrNull()?.takeIf { it.isNotBlank() } ?: ftsExcerptText
        return ResearchResult(
            query = query,
            ftsQuery = ftsQuery,
            hits = budgetedHits,
            totalTokens = budgetedHits.sumOf { it.estimatedTokens },
            usedLlmSynthesis = synth.isSuccess,
            summary = finalSummary,
            elapsedMs = System.currentTimeMillis() - startMs
        )
    }

    private class DocsFtsDbHelper(context: Context) :
        SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_DOCS (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    doc_path TEXT NOT NULL,
                    chunk_index INTEGER NOT NULL,
                    heading TEXT NOT NULL,
                    content TEXT NOT NULL,
                    est_tokens INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_docs_path ON $TABLE_DOCS(doc_path)")

            db.execSQL(
                """
                CREATE VIRTUAL TABLE IF NOT EXISTS docs_fts USING fts5(
                    doc_path,
                    heading,
                    content,
                    content='$TABLE_DOCS',
                    content_rowid='id',
                    tokenize='unicode61'
                )
                """.trimIndent()
            )

            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS docs_ai AFTER INSERT ON $TABLE_DOCS BEGIN
                    INSERT INTO docs_fts(rowid, doc_path, heading, content)
                    VALUES (new.id, new.doc_path, new.heading, new.content);
                END
                """.trimIndent()
            )

            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS docs_ad AFTER DELETE ON $TABLE_DOCS BEGIN
                    INSERT INTO docs_fts(docs_fts, rowid, doc_path, heading, content)
                    VALUES ('delete', old.id, old.doc_path, old.heading, old.content);
                END
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TRIGGER IF EXISTS docs_ai")
            db.execSQL("DROP TRIGGER IF EXISTS docs_ad")
            db.execSQL("DROP TABLE IF EXISTS docs_fts")
            db.execSQL("DROP TABLE IF EXISTS $TABLE_DOCS")
            onCreate(db)
        }
    }

    companion object {
        private const val DB_NAME = "sagga_docs_fts5.db"
        private const val DB_VERSION = 1
        private const val TABLE_DOCS = "docs_chunks"
        const val DEFAULT_TOKEN_BUDGET = 1400
        const val RRF_K = 60
    }
}
