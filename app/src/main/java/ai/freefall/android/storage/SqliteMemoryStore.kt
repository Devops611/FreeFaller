package ai.freefall.android.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Persistent SQLite + FTS4 trajectory & app-quirk memory store.
 */
class SqliteMemoryStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION),
    MemoryStore {

    private val json = Json { ignoreUnknownKeys = true }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS trajectories (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                task TEXT NOT NULL,
                package_name TEXT NOT NULL,
                summary TEXT NOT NULL,
                steps_json TEXT NOT NULL,
                timestamp_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS trajectories_fts USING fts4(
                content="trajectories",
                task,
                package_name,
                summary
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS trajectories_fts")
        db.execSQL("DROP TABLE IF EXISTS trajectories")
        onCreate(db)
    }

    override fun recordTrajectory(task: String, packageName: String, summary: String, steps: List<String>) {
        if (task.isBlank() || steps.isEmpty()) return
        val db = writableDatabase
        val now = System.currentTimeMillis()
        val stepsJson = json.encodeToString(steps.take(12))
        val values = ContentValues().apply {
            put("task", task.trim())
            put("package_name", packageName.trim())
            put("summary", summary.trim())
            put("steps_json", stepsJson)
            put("timestamp_ms", now)
        }
        db.beginTransaction()
        try {
            val rowId = db.insert("trajectories", null, values)
            if (rowId > 0) {
                val fts = ContentValues().apply {
                    put("docid", rowId)
                    put("task", task.trim())
                    put("package_name", packageName.trim())
                    put("summary", summary.trim())
                }
                db.insert("trajectories_fts", null, fts)
            }
            db.execSQL(
                "DELETE FROM trajectories WHERE id NOT IN (SELECT id FROM trajectories ORDER BY timestamp_ms DESC LIMIT $MAX_ROWS)"
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun recallRelevant(query: String, packageName: String, limit: Int): List<TrajectoryMemory> {
        val tokens = query.lowercase()
            .split(Regex("""\W+"""))
            .filter { it.length >= 2 }
            .distinct()
            .take(6)
        val db = readableDatabase
        val results = mutableListOf<TrajectoryMemory>()

        if (tokens.isNotEmpty()) {
            val ftsQuery = tokens.joinToString(" OR ") { "$it*" }
            runCatching {
                db.rawQuery(
                    """
                    SELECT t.id, t.task, t.package_name, t.summary, t.steps_json, t.timestamp_ms
                    FROM trajectories t
                    JOIN trajectories_fts f ON t.id = f.docid
                    WHERE trajectories_fts MATCH ?
                    ORDER BY t.timestamp_ms DESC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(ftsQuery, limit.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        results.add(readRow(c))
                    }
                }
            }
        }

        if (results.size < limit && packageName.isNotBlank()) {
            db.rawQuery(
                """
                SELECT id, task, package_name, summary, steps_json, timestamp_ms
                FROM trajectories
                WHERE package_name = ?
                ORDER BY timestamp_ms DESC
                LIMIT ?
                """.trimIndent(),
                arrayOf(packageName.trim(), limit.toString())
            ).use { c ->
                val seen = results.map { it.id }.toMutableSet()
                while (c.moveToNext() && results.size < limit) {
                    val row = readRow(c)
                    if (seen.add(row.id)) results.add(row)
                }
            }
        }
        return results
    }

    override fun count(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM trajectories", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    override fun clear() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("trajectories", null, null)
            db.delete("trajectories_fts", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun readRow(c: android.database.Cursor): TrajectoryMemory {
        val stepsJson = c.getString(4)
        val steps = runCatching { json.decodeFromString<List<String>>(stepsJson) }.getOrDefault(emptyList())
        return TrajectoryMemory(
            id = c.getLong(0),
            task = c.getString(1),
            packageName = c.getString(2),
            summary = c.getString(3),
            steps = steps,
            timestampMs = c.getLong(5)
        )
    }

    companion object {
        private const val DB_NAME = "moboperator_memory.db"
        private const val DB_VERSION = 1
        private const val MAX_ROWS = 500
    }
}
