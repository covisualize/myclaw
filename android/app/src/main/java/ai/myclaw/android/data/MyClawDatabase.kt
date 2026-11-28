package ai.myclaw.android.data

import ai.myclaw.android.model.ChatMessage
import ai.myclaw.android.model.CronJobRecord
import ai.myclaw.android.model.MemoryRecord
import ai.myclaw.android.model.SessionRecord
import ai.myclaw.android.model.SessionSearchHit
import ai.myclaw.android.model.SubagentRunRecord
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.time.Instant
import java.util.UUID

/**
 * On-device SQLite WAL + FTS4 store.
 * Uses synchronous write transactions and universal Android SQLite FTS4 tables
 * (`messages_fts` and `memories_fts`) for offline cross-session recall.
 */
class MyClawDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "myclaw_phone.db", null, 1) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS sessions (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                model TEXT NOT NULL,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS messages (
                id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
                seq INTEGER NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                tool_calls_json TEXT,
                tool_call_id TEXT,
                tool_name TEXT,
                created_at TEXT NOT NULL,
                UNIQUE(session_id, seq)
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts4(
                message_id,
                session_id,
                role,
                content
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memories (
                id TEXT PRIMARY KEY,
                category TEXT NOT NULL,
                content TEXT NOT NULL,
                importance INTEGER NOT NULL DEFAULT 3,
                updated_at TEXT NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts4(
                memory_id,
                category,
                content
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS skills_meta (
                name TEXT PRIMARY KEY,
                description TEXT NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                origin TEXT NOT NULL DEFAULT 'bundled',
                usage_count INTEGER NOT NULL DEFAULT 0,
                updated_at TEXT NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS cron_jobs (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                interval_minutes INTEGER NOT NULL,
                prompt TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                last_status TEXT,
                last_output TEXT,
                updated_at TEXT NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS subagent_runs (
                id TEXT PRIMARY KEY,
                parent_session_id TEXT NOT NULL,
                role TEXT NOT NULL,
                task TEXT NOT NULL,
                status TEXT NOT NULL,
                result TEXT,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS approval_rules (
                rule_key TEXT PRIMARY KEY,
                created_at TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    private fun <T> inSyncWriteTx(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        return try {
            val res = block(db)
            db.setTransactionSuccessful()
            res
        } finally {
            db.endTransaction()
        }
    }

    fun ensureDefaultSession(defaultModel: String): SessionRecord {
        val existing = listSessions(1).firstOrNull()
        if (existing != null) return existing
        return createSession("Personal Assistant", defaultModel)
    }

    fun createSession(title: String, model: String, explicitId: String? = null): SessionRecord {
        val id = explicitId ?: "sess_${UUID.randomUUID().toString().take(8)}"
        val now = Instant.now().toString()
        val cleanTitle = title.trim().ifBlank { "New Conversation" }
        inSyncWriteTx { db ->
            val cv = ContentValues().apply {
                put("id", id)
                put("title", cleanTitle)
                put("model", model)
                put("created_at", now)
                put("updated_at", now)
            }
            db.insertWithOnConflict("sessions", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
        return SessionRecord(id, cleanTitle, model, now, now, 0)
    }

    fun listSessions(limit: Int = 30): List<SessionRecord> {
        val out = mutableListOf<SessionRecord>()
        readableDatabase.rawQuery(
            """
            SELECT s.id, s.title, s.model, s.created_at, s.updated_at,
                   (SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id) AS cnt
            FROM sessions s
            WHERE s.id NOT LIKE 'sub_%' AND s.id NOT LIKE 'cron_%'
            ORDER BY s.updated_at DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out += SessionRecord(
                    id = c.getString(0),
                    title = c.getString(1),
                    model = c.getString(2),
                    createdAt = c.getString(3),
                    updatedAt = c.getString(4),
                    messageCount = c.getInt(5)
                )
            }
        }
        return out
    }

    fun appendMessage(
        sessionId: String,
        role: String,
        content: String,
        toolCallsJson: String? = null,
        toolCallId: String? = null,
        toolName: String? = null
    ): ChatMessage {
        val id = "msg_${UUID.randomUUID()}"
        val now = Instant.now().toString()
        var seq = 1

        inSyncWriteTx { db ->
            db.rawQuery(
                "SELECT COALESCE(MAX(seq), 0) + 1 FROM messages WHERE session_id = ?",
                arrayOf(sessionId)
            ).use { c ->
                if (c.moveToFirst()) seq = c.getInt(0)
            }

            val cv = ContentValues().apply {
                put("id", id)
                put("session_id", sessionId)
                put("seq", seq)
                put("role", role)
                put("content", content)
                put("tool_calls_json", toolCallsJson)
                put("tool_call_id", toolCallId)
                put("tool_name", toolName)
                put("created_at", now)
            }
            db.insertOrThrow("messages", null, cv)

            if (content.isNotBlank() && (role == "user" || role == "assistant")) {
                val fts = ContentValues().apply {
                    put("message_id", id)
                    put("session_id", sessionId)
                    put("role", role)
                    put("content", content)
                }
                db.insert("messages_fts", null, fts)
            }

            if (role == "user" && seq <= 2) {
                val updateTitle = ContentValues().apply {
                    put("title", content.replace(Regex("\\s+"), " ").trim().take(48).ifBlank { "Conversation" })
                    put("updated_at", now)
                }
                db.update(
                    "sessions",
                    updateTitle,
                    "id = ? AND (title = 'New Conversation' OR title = 'Personal Assistant')",
                    arrayOf(sessionId)
                )
            }

            val touch = ContentValues().apply { put("updated_at", now) }
            db.update("sessions", touch, "id = ?", arrayOf(sessionId))
        }

        return ChatMessage(id, sessionId, seq, role, content, toolCallsJson, toolCallId, toolName, now)
    }

    fun getMessages(sessionId: String): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            """
            SELECT id, session_id, seq, role, content, tool_calls_json, tool_call_id, tool_name, created_at
            FROM messages
            WHERE session_id = ?
            ORDER BY seq ASC
            """.trimIndent(),
            arrayOf(sessionId)
        ).use { c ->
            while (c.moveToNext()) {
                out += ChatMessage(
                    id = c.getString(0),
                    sessionId = c.getString(1),
                    seq = c.getInt(2),
                    role = c.getString(3),
                    content = c.getString(4),
                    toolCallsJson = if (c.isNull(5)) null else c.getString(5),
                    toolCallId = if (c.isNull(6)) null else c.getString(6),
                    toolName = if (c.isNull(7)) null else c.getString(7),
                    createdAt = c.getString(8)
                )
            }
        }
        return out
    }

    fun searchSessionsFts(rawQuery: String, limit: Int = 12): List<SessionSearchHit> {
        val q = sanitizeFtsQuery(rawQuery)
        if (q.isBlank()) return emptyList()
        val out = mutableListOf<SessionSearchHit>()
        readableDatabase.rawQuery(
            """
            SELECT f.session_id, COALESCE(s.title, f.session_id), f.role, snippet(messages_fts, '[', ']', '…')
            FROM messages_fts f
            LEFT JOIN sessions s ON s.id = f.session_id
            WHERE messages_fts MATCH ?
            LIMIT ?
            """.trimIndent(),
            arrayOf(q, limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out += SessionSearchHit(
                    sessionId = c.getString(0),
                    sessionTitle = c.getString(1),
                    role = c.getString(2),
                    snippet = c.getString(3)
                )
            }
        }
        return out
    }

    fun storeMemory(category: String, content: String, importance: Int = 4): MemoryRecord {
        val id = "mem_${UUID.randomUUID().toString().take(8)}"
        val now = Instant.now().toString()
        val imp = importance.coerceIn(1, 5)
        inSyncWriteTx { db ->
            val cv = ContentValues().apply {
                put("id", id)
                put("category", category.trim().ifBlank { "note" })
                put("content", content.trim())
                put("importance", imp)
                put("updated_at", now)
            }
            db.insertWithOnConflict("memories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

            val fts = ContentValues().apply {
                put("memory_id", id)
                put("category", category.trim())
                put("content", content.trim())
            }
            db.insert("memories_fts", null, fts)
        }
        return MemoryRecord(id, category.trim(), content.trim(), imp, now)
    }

    fun searchMemories(rawQuery: String? = null, limit: Int = 25): List<MemoryRecord> {
        val out = mutableListOf<MemoryRecord>()
        val trimmed = rawQuery?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            readableDatabase.rawQuery(
                "SELECT id, category, content, importance, updated_at FROM memories ORDER BY importance DESC, updated_at DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    out += MemoryRecord(c.getString(0), c.getString(1), c.getString(2), c.getInt(3), c.getString(4))
                }
            }
            return out
        }

        val q = sanitizeFtsQuery(trimmed)
        if (q.isBlank()) return emptyList()
        readableDatabase.rawQuery(
            """
            SELECT m.id, m.category, m.content, m.importance, m.updated_at
            FROM memories_fts f
            JOIN memories m ON m.id = f.memory_id
            WHERE memories_fts MATCH ?
            ORDER BY m.importance DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(q, limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out += MemoryRecord(c.getString(0), c.getString(1), c.getString(2), c.getInt(3), c.getString(4))
            }
        }
        return out
    }

    fun deleteMemory(id: String) {
        inSyncWriteTx { db ->
            db.delete("memories_fts", "memory_id = ?", arrayOf(id))
            db.delete("memories", "id = ?", arrayOf(id))
        }
    }

    fun upsertSkillMeta(name: String, description: String, origin: String, bumpVersion: Boolean) {
        val now = Instant.now().toString()
        inSyncWriteTx { db ->
            var nextVer = 1
            var usage = 0
            db.rawQuery("SELECT version, usage_count FROM skills_meta WHERE name = ?", arrayOf(name)).use { c ->
                if (c.moveToFirst()) {
                    nextVer = if (bumpVersion) c.getInt(0) + 1 else c.getInt(0)
                    usage = c.getInt(1)
                }
            }
            val cv = ContentValues().apply {
                put("name", name)
                put("description", description)
                put("version", nextVer)
                put("origin", origin)
                put("usage_count", usage)
                put("updated_at", now)
            }
            db.insertWithOnConflict("skills_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun incrementSkillUsage(name: String) {
        val now = Instant.now().toString()
        inSyncWriteTx { db ->
            db.execSQL(
                "UPDATE skills_meta SET usage_count = usage_count + 1, updated_at = ? WHERE name = ?",
                arrayOf(now, name)
            )
        }
    }

    fun getSkillsMetaMap(): Map<String, Triple<Int, String, Int>> {
        val map = mutableMapOf<String, Triple<Int, String, Int>>()
        readableDatabase.rawQuery("SELECT name, version, origin, usage_count FROM skills_meta", emptyArray()).use { c ->
            while (c.moveToNext()) {
                map[c.getString(0)] = Triple(c.getInt(1), c.getString(2), c.getInt(3))
            }
        }
        return map
    }

    fun createCronJob(name: String, intervalMinutes: Long, prompt: String): CronJobRecord {
        val id = "cron_${UUID.randomUUID().toString().take(8)}"
        val now = Instant.now().toString()
        val mins = intervalMinutes.coerceAtLeast(15L)
        inSyncWriteTx { db ->
            val cv = ContentValues().apply {
                put("id", id)
                put("name", name.trim().ifBlank { "Phone Automation" })
                put("interval_minutes", mins)
                put("prompt", prompt.trim())
                put("enabled", 1)
                put("updated_at", now)
            }
            db.insertOrThrow("cron_jobs", null, cv)
        }
        return CronJobRecord(id, name.trim(), mins, prompt.trim(), true, null, null, now)
    }

    fun listCronJobs(): List<CronJobRecord> {
        val out = mutableListOf<CronJobRecord>()
        readableDatabase.rawQuery(
            "SELECT id, name, interval_minutes, prompt, enabled, last_status, last_output, updated_at FROM cron_jobs ORDER BY updated_at DESC",
            emptyArray()
        ).use { c ->
            while (c.moveToNext()) {
                out += CronJobRecord(
                    id = c.getString(0),
                    name = c.getString(1),
                    intervalMinutes = c.getLong(2),
                    prompt = c.getString(3),
                    enabled = c.getInt(4) == 1,
                    lastStatus = if (c.isNull(5)) null else c.getString(5),
                    lastOutput = if (c.isNull(6)) null else c.getString(6),
                    updatedAt = c.getString(7)
                )
            }
        }
        return out
    }

    fun updateCronJobResult(id: String, status: String, output: String) {
        val now = Instant.now().toString()
        inSyncWriteTx { db ->
            val cv = ContentValues().apply {
                put("last_status", status)
                put("last_output", output.take(2000))
                put("updated_at", now)
            }
            db.update("cron_jobs", cv, "id = ?", arrayOf(id))
        }
    }

    fun setCronJobEnabled(id: String, enabled: Boolean) {
        val now = Instant.now().toString()
        inSyncWriteTx { db ->
            val cv = ContentValues().apply {
                put("enabled", if (enabled) 1 else 0)
                put("updated_at", now)
            }
            db.update("cron_jobs", cv, "id = ?", arrayOf(id))
        }
    }

    fun deleteCronJob(id: String) {
        inSyncWriteTx { db -> db.delete("cron_jobs", "id = ?", arrayOf(id)) }
    }

    fun recordSubagentStart(parentSessionId: String, role: String, task: String): String {
        val id = "sub_${UUID.randomUUID().toString().take(8)}"
        val now = Instant.now().toString()
        inSyncWriteTx { db ->
            val cv = ContentValues().apply {
                put("id", id)
                put("parent_session_id", parentSessionId)
                put("role", role)
                put("task", task)
                put("status", "running")
                put("duration_ms", 0L)
                put("created_at", now)
            }
            db.insertOrThrow("subagent_runs", null, cv)
        }
        return id
    }

    fun completeSubagentRun(id: String, status: String, result: String, durationMs: Long) {
        inSyncWriteTx { db ->
            val cv = ContentValues().apply {
                put("status", status)
                put("result", result.take(3000))
                put("duration_ms", durationMs)
            }
            db.update("subagent_runs", cv, "id = ?", arrayOf(id))
        }
    }

    fun listSubagentRuns(limit: Int = 20): List<SubagentRunRecord> {
        val out = mutableListOf<SubagentRunRecord>()
        readableDatabase.rawQuery(
            "SELECT id, parent_session_id, role, task, status, result, duration_ms, created_at FROM subagent_runs ORDER BY created_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out += SubagentRunRecord(
                    id = c.getString(0),
                    parentSessionId = c.getString(1),
                    role = c.getString(2),
                    task = c.getString(3),
                    status = c.getString(4),
                    result = if (c.isNull(5)) null else c.getString(5),
                    durationMs = c.getLong(6),
                    createdAt = c.getString(7)
                )
            }
        }
        return out
    }

    fun hasApprovalRule(ruleKey: String): Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM approval_rules WHERE rule_key = ?", arrayOf(ruleKey)).use { c ->
            return c.moveToFirst()
        }
    }

    fun addApprovalRule(ruleKey: String) {
        val now = Instant.now().toString()
        inSyncWriteTx { db ->
            val cv = ContentValues().apply {
                put("rule_key", ruleKey)
                put("created_at", now)
            }
            db.insertWithOnConflict("approval_rules", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    companion object {
        fun sanitizeFtsQuery(raw: String): String {
            return raw
                .replace(Regex("[^\\p{L}\\p{N}_-]+"), " ")
                .trim()
                .split(Regex("\\s+"))
                .filter { it.isNotBlank() }
                .joinToString(" OR ") { "${it}*" }
        }
    }
}
