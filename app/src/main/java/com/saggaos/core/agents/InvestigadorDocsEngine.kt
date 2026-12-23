/*
 * SaggaOS beta 2.0 — Core Agents: InvestigadorDocsEngine
 * Android native SQLite FTS5 + WAL + BM25 + RRF with automatic parameterized LIKE/token
 * degradation when Android SQLite lacks the `fts5` module (`no such module: fts5`).
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.agents

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import com.saggaos.core.models_manager.ModeloGuardEngine
import com.saggaos.core.system.ExternalModelLoader
import com.saggaos.core.system.LoaderSlot
import com.saggaos.core.system.SaggaForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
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
    val usedLikeFallback: Boolean,
    val summary: String,
    val elapsedMs: Long
)

class InvestigadorDocsEngine(
    context: Context,
    private val modelLoader: ExternalModelLoader,
    private val guardEngine: ModeloGuardEngine
) {
    private val dbHelper = DocsFtsDbHelper(context.applicationContext)

    @Volatile
    var fts5Available: Boolean = true
        private set

    suspend fun indexMarkdownDocument(docPath: String, markdown: String): Int = withContext(Dispatchers.IO) {
        val chunks = InvestigadorMarkdownChunker.chunk(docPath, markdown)
        val db = dbHelper.writableDatabase
        fts5Available = dbHelper.isFts5Ready(db)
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
            SaggaForegroundService.log(
                "[INVESTIGADOR] Indexed $docPath (${chunks.size} chunks, fts5=$fts5Available)"
            )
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

    fun buildFts5Query(rawQuery: String): String {
        val tokens = tokenizeQuery(rawQuery)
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

    fun tokenizeQuery(rawQuery: String): List<String> =
        rawQuery.trim()
            .split(Regex("""\s+"""))
            .map { it.trim().trim(',', ';', '(', ')', '[', ']') }
            .filter { it.length >= 2 }
            .distinct()

    /**
     * Runs FTS5 + BM25 if available, or seamlessly degrades to parameterized LIKE + token scoring
     * when Android SQLite throws `no such module: fts5`.
     */
    suspend fun searchFts5(
        rawQuery: String,
        limit: Int = 16,
        tokenBudget: Int = DEFAULT_TOKEN_BUDGET
    ): List<RetrievedDocHit> = withContext(Dispatchers.IO) {
        val tokens = tokenizeQuery(rawQuery)
        if (tokens.isEmpty()) return@withContext emptyList()

        val db = dbHelper.readableDatabase
        fts5Available = dbHelper.isFts5Ready(db)

        val initialHits = if (fts5Available) {
            val ftsQuery = buildFts5Query(rawQuery)
            val ftsHits = queryFts5Internal(db, ftsQuery, limit)
            if (ftsHits != null) {
                ftsHits
            } else {
                // FTS5 failed at query time -> degrade seamlessly to parameterized LIKE
                fts5Available = false
                queryLikeFallbackInternal(db, tokens, limit)
            }
        } else {
            queryLikeFallbackInternal(db, tokens, limit)
        }

        if (initialHits.isEmpty()) return@withContext emptyList()

        val bestScore = initialHits.maxOf { it.score }
        val filtered = initialHits.filter { it.score >= bestScore * 0.50 }

        val headingRanked = filtered.sortedByDescending { hit ->
            val qLower = rawQuery.lowercase(Locale.US)
            val hMatch = if (hit.heading.lowercase(Locale.US).contains(qLower)) 2.0 else 0.0
            hit.score + hMatch
        }
        val fused = reciprocalRankFusion(listOf(filtered, headingRanked), k = RRF_K)
        val merged = mergeAdjacentChunks(fused)
        applyTokenBudget(merged, tokenBudget)
    }

    private fun queryFts5Internal(
        db: SQLiteDatabase,
        ftsQuery: String,
        limit: Int
    ): List<RetrievedDocHit>? {
        val hits = mutableListOf<RetrievedDocHit>()
        val sql = """
            SELECT d.id, d.doc_path, d.chunk_index, d.heading, d.content, d.est_tokens,
                   bm25(docs_fts, 5.0, 10.0, 1.0) AS rank_score
            FROM docs_fts
            JOIN $TABLE_DOCS d ON d.id = docs_fts.rowid
            WHERE docs_fts MATCH ?
            ORDER BY rank_score ASC
            LIMIT ?
        """.trimIndent()

        return try {
            db.rawQuery(sql, arrayOf(ftsQuery, limit.toString())).use { cursor ->
                while (cursor.moveToNext()) {
                    val rawBm25 = cursor.getDouble(6)
                    hits.add(
                        RetrievedDocHit(
                            rowId = cursor.getLong(0),
                            docPath = cursor.getString(1),
                            chunkIndex = cursor.getInt(2),
                            heading = cursor.getString(3),
                            content = cursor.getString(4),
                            score = abs(rawBm25).coerceAtLeast(0.0001),
                            estimatedTokens = cursor.getInt(5)
                        )
                    )
                }
            }
            hits
        } catch (e: SQLiteException) {
            SaggaForegroundService.log(
                "[INVESTIGADOR] FTS5 unavailable (${e.message}), degrading to parameterized LIKE search"
            )
            null
        }
    }

    /**
     * Safe parameterized LIKE fallback when `fts5` is unavailable in the device's SQLite build.
     */
    private fun queryLikeFallbackInternal(
        db: SQLiteDatabase,
        tokens: List<String>,
        limit: Int
    ): List<RetrievedDocHit> {
        val cappedTokens = tokens.take(8)
        if (cappedTokens.isEmpty()) return emptyList()

        val whereClauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        for (tok in cappedTokens) {
            val escaped = tok.lowercase(Locale.US)
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
            val pattern = "%$escaped%"
            whereClauses.add("(LOWER(doc_path) LIKE ? ESCAPE '\\' OR LOWER(heading) LIKE ? ESCAPE '\\' OR LOWER(content) LIKE ? ESCAPE '\\')")
            args.add(pattern)
            args.add(pattern)
            args.add(pattern)
        }
        args.add((limit * 3).toString())

        val sql = """
            SELECT id, doc_path, chunk_index, heading, content, est_tokens
            FROM $TABLE_DOCS
            WHERE ${whereClauses.joinToString(" OR ")}
            LIMIT ?
        """.trimIndent()

        val scored = mutableListOf<RetrievedDocHit>()
        runCatching {
            db.rawQuery(sql, args.toTypedArray()).use { c ->
                while (c.moveToNext()) {
                    val docPath = c.getString(1)
                    val heading = c.getString(3)
                    val content = c.getString(4)
                    val score = scoreLikeHit(docPath, heading, content, cappedTokens)
                    if (score > 0.0) {
                        scored.add(
                            RetrievedDocHit(
                                rowId = c.getLong(0),
                                docPath = docPath,
                                chunkIndex = c.getInt(2),
                                heading = heading,
                                content = content,
                                score = score,
                                estimatedTokens = c.getInt(5)
                            )
                        )
                    }
                }
            }
        }.onFailure { err ->
            SaggaForegroundService.log("[INVESTIGADOR:ERR] LIKE fallback query failed: ${err.message}")
        }

        return scored.sortedByDescending { it.score }.take(limit)
    }

    fun scoreLikeHit(
        docPath: String,
        heading: String,
        content: String,
        tokens: List<String>
    ): Double {
        val pLow = docPath.lowercase(Locale.US)
        val hLow = heading.lowercase(Locale.US)
        val cLow = content.lowercase(Locale.US)
        var score = 0.0
        for (tok in tokens) {
            val t = tok.lowercase(Locale.US)
            if (hLow.contains(t)) score += 10.0
            if (pLow.contains(t)) score += 5.0
            if (cLow.contains(t)) score += 1.5
        }
        return score
    }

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

    suspend fun research(
        query: String,
        requireMultiDocSynthesis: Boolean = false,
        tokenBudget: Int = DEFAULT_TOKEN_BUDGET,
        linuxHealthy: Boolean = true
    ): ResearchResult {
        val startMs = System.currentTimeMillis()
        val ftsQuery = buildFts5Query(query)
        val rawHits = searchFts5(query, limit = 16, tokenBudget = tokenBudget * 2)
        val usedLike = !fts5Available

        if (rawHits.isEmpty()) {
            val modeLabel = if (usedLike) "SQLite LIKE fallback" else "SQLite FTS5"
            return ResearchResult(
                query = query,
                ftsQuery = ftsQuery,
                hits = emptyList(),
                totalTokens = 0,
                usedLlmSynthesis = false,
                usedLikeFallback = usedLike,
                summary = "No se encontraron fragmentos indexados en $modeLabel para: $query",
                elapsedMs = System.currentTimeMillis() - startMs
            )
        }

        val totalVolumeTokens = rawHits.sumOf { it.estimatedTokens }
        val distinctDocs = rawHits.map { it.docPath }.distinct().size
        val needsLlmSwap = totalVolumeTokens > tokenBudget || (requireMultiDocSynthesis && distinctDocs > 1)
        val budgetedHits = applyTokenBudget(rawHits, tokenBudget)

        val excerptText = budgetedHits.joinToString("\n\n---\n\n") { hit ->
            "[${hit.docPath} :: ${hit.heading}]\n${hit.content}"
        }

        if (!needsLlmSwap) {
            val elapsed = System.currentTimeMillis() - startMs
            SaggaForegroundService.log(
                "[INVESTIGADOR] ${if (usedLike) "LIKE" else "FTS5"} shortcut (${elapsed}ms, ${budgetedHits.size} hits, ${budgetedHits.sumOf { it.estimatedTokens }} tok, 0 swap)"
            )
            return ResearchResult(
                query = query,
                ftsQuery = ftsQuery,
                hits = budgetedHits,
                totalTokens = budgetedHits.sumOf { it.estimatedTokens },
                usedLlmSynthesis = false,
                usedLikeFallback = usedLike,
                summary = excerptText,
                elapsedMs = elapsed
            )
        }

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
                usedLikeFallback = usedLike,
                summary = excerptText,
                elapsedMs = System.currentTimeMillis() - startMs
            )
        }

        val ephemeralPrompt = "Consulta: $query\n\nFragmentos locales:\n$excerptText"
        val synth = guardEngine.executeProtectedSwap {
            modelLoader.complete(
                slot = targetSlot,
                systemPrompt = InvestigadorProfile.profile.systemPrompt,
                userPrompt = ephemeralPrompt,
                temperature = InvestigadorProfile.profile.temperature,
                maxTokens = InvestigadorProfile.profile.maxTokens,
                enableThinking = false
            ).getOrThrow()
        }

        val finalSummary = synth.getOrNull()?.takeIf { it.isNotBlank() } ?: excerptText
        return ResearchResult(
            query = query,
            ftsQuery = ftsQuery,
            hits = budgetedHits,
            totalTokens = budgetedHits.sumOf { it.estimatedTokens },
            usedLlmSynthesis = synth.isSuccess,
            usedLikeFallback = usedLike,
            summary = finalSummary,
            elapsedMs = System.currentTimeMillis() - startMs
        )
    }

    private class DocsFtsDbHelper(context: Context) :
        SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

        @Volatile
        private var fts5Ready: Boolean? = null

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

            fts5Ready = tryInitFts5Objects(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            runCatching { db.execSQL("DROP TRIGGER IF EXISTS docs_ai") }
            runCatching { db.execSQL("DROP TRIGGER IF EXISTS docs_ad") }
            runCatching { db.execSQL("DROP TABLE IF EXISTS docs_fts") }
            db.execSQL("DROP TABLE IF EXISTS $TABLE_DOCS")
            onCreate(db)
        }

        fun isFts5Ready(db: SQLiteDatabase): Boolean {
            fts5Ready?.let { return it }
            val exists = runCatching {
                db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table' AND name='docs_fts'",
                    null
                ).use { c -> c.moveToFirst() }
            }.getOrDefault(false)
            val ready = if (exists) true else tryInitFts5Objects(db)
            fts5Ready = ready
            return ready
        }

        private fun tryInitFts5Objects(db: SQLiteDatabase): Boolean {
            return try {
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
                true
            } catch (e: SQLiteException) {
                runCatching { db.execSQL("DROP TRIGGER IF EXISTS docs_ai") }
                runCatching { db.execSQL("DROP TRIGGER IF EXISTS docs_ad") }
                runCatching { db.execSQL("DROP TABLE IF EXISTS docs_fts") }
                SaggaForegroundService.log(
                    "[INVESTIGADOR] SQLite FTS5 module missing (${e.message}); using LIKE/token fallback"
                )
                false
            }
        }
    }

    companion object {
        private const val DB_NAME = "sagga_docs_fts5.db"
        private const val DB_VERSION = 2
        private const val TABLE_DOCS = "docs_chunks"
        const val DEFAULT_TOKEN_BUDGET = 1400
        const val RRF_K = 60
    }
}
