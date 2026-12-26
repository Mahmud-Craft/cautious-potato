package com.aura.live.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Local-only store for MAX's persistent multi-step tasks. Nothing here leaves
 * the phone; a short summary of open tasks is included in the live session
 * prompt so MAX can continue work across sessions and reconnects.
 */
class TaskDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    "aura_tasks.db",
    null,
    2
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE tasks (
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                goal TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'active',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                mission INTEGER NOT NULL DEFAULT 0,
                mission_minutes INTEGER NOT NULL DEFAULT 0,
                mission_started_at INTEGER NOT NULL DEFAULT 0,
                mission_deadline_at INTEGER NOT NULL DEFAULT 0,
                mission_actions INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE task_steps (
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id INTEGER NOT NULL,
                position INTEGER NOT NULL,
                title TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'pending',
                note TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_task_steps_task ON task_steps(task_id, position)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            val columns = listOf(
                "mission INTEGER NOT NULL DEFAULT 0",
                "mission_minutes INTEGER NOT NULL DEFAULT 0",
                "mission_started_at INTEGER NOT NULL DEFAULT 0",
                "mission_deadline_at INTEGER NOT NULL DEFAULT 0",
                "mission_actions INTEGER NOT NULL DEFAULT 0"
            )
            for (column in columns) {
                db.execSQL("ALTER TABLE tasks ADD COLUMN $column")
            }
        }
    }
}

class TaskStore(context: Context) : TaskLedger {

    private val helper = TaskDatabase(context)

    @Synchronized
    override fun create(title: String, goal: String, steps: List<String>): TaskRecord {
        val db = helper.writableDatabase
        val now = System.currentTimeMillis()
        var id = -1L
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("title", title)
                put("goal", goal)
                put("status", TaskStatus.ACTIVE)
                put("created_at", now)
                put("updated_at", now)
            }
            id = db.insertOrThrow("tasks", null, values)
            steps.forEachIndexed { index, stepTitle ->
                db.insertOrThrow("task_steps", null, ContentValues().apply {
                    put("task_id", id)
                    put("position", index + 1)
                    put("title", stepTitle)
                    put("status", TaskStatus.STEP_PENDING)
                    put("note", "")
                })
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return get(id) ?: TaskRecord(id = id, title = title, goal = goal, createdAt = now, updatedAt = now)
    }

    @Synchronized
    override fun get(id: Long): TaskRecord? {
        if (id <= 0L) return null
        return runCatching { getInternal(helper.readableDatabase, id) }.getOrNull()
    }

    @Synchronized
    override fun list(includeClosed: Boolean, limit: Int): List<TaskRecord> {
        val safeLimit = limit.coerceIn(1, 100)
        val where = if (includeClosed) null
        else "status NOT IN (?, ?)"
        val args = if (includeClosed) null
        else arrayOf(TaskStatus.DONE, TaskStatus.CANCELLED)
        val result = ArrayList<TaskRecord>()
        runCatching {
            val db = helper.readableDatabase
            val order = "CASE status WHEN '${TaskStatus.ACTIVE}' THEN 0 " +
                "WHEN '${TaskStatus.PAUSED}' THEN 1 ELSE 2 END, updated_at DESC, _id DESC"
            db.query(
                "tasks",
                arrayOf("_id"),
                where,
                args,
                null,
                null,
                order,
                safeLimit.toString()
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    getInternal(db, id)?.let { result += it }
                }
            }
        }
        return result
    }

    @Synchronized
    override fun update(
        id: Long,
        status: String?,
        title: String?,
        goal: String?,
        addStep: String?
    ): TaskRecord? {
        val db = helper.writableDatabase
        val now = System.currentTimeMillis()
        var found = false
        db.beginTransaction()
        try {
            val current = getInternal(db, id) ?: return null
            found = true
            val values = ContentValues().apply {
                put("status", status ?: current.status)
                put("title", title ?: current.title)
                put("goal", goal ?: current.goal)
                put("updated_at", now)
            }
            db.update("tasks", values, "_id = ?", arrayOf(id.toString()))
            if (!addStep.isNullOrBlank()) {
                val nextPosition = (current.steps.maxOfOrNull { it.position } ?: 0) + 1
                db.insertOrThrow("task_steps", null, ContentValues().apply {
                    put("task_id", id)
                    put("position", nextPosition)
                    put("title", addStep)
                    put("status", TaskStatus.STEP_PENDING)
                    put("note", "")
                })
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return if (found) get(id) else null
    }

    @Synchronized
    override fun updateStep(
        taskId: Long,
        stepNumber: Int,
        status: String,
        note: String?
    ): TaskStep? {
        val db = helper.writableDatabase
        val values = ContentValues().apply {
            put("status", status)
            if (note != null) put("note", note)
        }
        val changed = db.update(
            "task_steps",
            values,
            "task_id = ? AND position = ?",
            arrayOf(taskId.toString(), stepNumber.toString())
        )
        if (changed <= 0) return null
        db.update(
            "tasks",
            ContentValues().apply { put("updated_at", System.currentTimeMillis()) },
            "_id = ?",
            arrayOf(taskId.toString())
        )
        val task = runCatching { getInternal(db, taskId) }.getOrNull() ?: return null
        return task.steps.firstOrNull { it.position == stepNumber }
    }

    @Synchronized
    override fun delete(id: Long): Boolean {
        val db = helper.writableDatabase
        var removed = false
        db.beginTransaction()
        try {
            db.delete("task_steps", "task_id = ?", arrayOf(id.toString()))
            removed = db.delete("tasks", "_id = ?", arrayOf(id.toString())) > 0
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return removed
    }

    @Synchronized
    override fun deleteClosed(): Int {
        val db = helper.writableDatabase
        val args = arrayOf(TaskStatus.DONE, TaskStatus.CANCELLED)
        val select = "task_id IN (SELECT _id FROM tasks WHERE status IN (?, ?))"
        var count = 0
        db.beginTransaction()
        try {
            count = countWhere(db, "tasks", "status IN (?, ?)", args)
            db.delete("task_steps", select, args)
            db.delete("tasks", "status IN (?, ?)", args)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return count
    }

    @Synchronized
    override fun clear(): Int {
        val db = helper.writableDatabase
        var count = 0
        db.beginTransaction()
        try {
            count = countWhere(db, "tasks", null, null)
            db.delete("task_steps", null, null)
            db.delete("tasks", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return count
    }

    @Synchronized
    override fun counts(): TaskCounts {
        var active = 0
        var paused = 0
        var done = 0
        var cancelled = 0
        runCatching {
            helper.readableDatabase.rawQuery(
                "SELECT status, COUNT(*) FROM tasks GROUP BY status",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val count = cursor.getInt(1)
                    when (cursor.getString(0)) {
                        TaskStatus.ACTIVE -> active = count
                        TaskStatus.PAUSED -> paused = count
                        TaskStatus.DONE -> done = count
                        TaskStatus.CANCELLED -> cancelled = count
                    }
                }
            }
        }
        return TaskCounts(active, paused, done, cancelled)
    }

    /** Open tasks only, bounded for the live session prompt. */
    fun promptBlock(): String = TaskFormatting.promptBlock(list(includeClosed = false, limit = 8))

    @Synchronized
    override fun startMission(id: Long, minutes: Int, now: Long): TaskRecord? {
        val db = helper.writableDatabase
        val values = ContentValues().apply {
            put("mission", 1)
            put("mission_minutes", MissionPolicy.clampMinutes(minutes))
            put("mission_started_at", now)
            put("mission_deadline_at", now + MissionPolicy.clampMinutes(minutes) * 60_000L)
            put("mission_actions", 0)
            put("updated_at", System.currentTimeMillis())
        }
        val changed = db.update("tasks", values, "_id = ?", arrayOf(id.toString()))
        return if (changed > 0) get(id) else null
    }

    @Synchronized
    override fun recordMissionAction(id: Long): TaskRecord? {
        val db = helper.writableDatabase
        val current = getInternal(db, id) ?: return null
        if (!current.mission) return null
        val values = ContentValues().apply {
            put("mission_actions", current.missionActions + 1)
            put("updated_at", System.currentTimeMillis())
        }
        val changed = db.update(
            "tasks",
            values,
            "_id = ? AND mission = 1",
            arrayOf(id.toString())
        )
        return if (changed > 0) get(id) else null
    }

    @Synchronized
    override fun pauseMission(id: Long): TaskRecord? {
        val db = helper.writableDatabase
        val values = ContentValues().apply {
            put("status", TaskStatus.PAUSED)
            put("updated_at", System.currentTimeMillis())
        }
        val changed = db.update("tasks", values, "_id = ?", arrayOf(id.toString()))
        return if (changed > 0) get(id) else null
    }

    @Synchronized
    override fun activeMission(now: Long): TaskRecord? =
        missionByDeadline(now, armed = true)

    @Synchronized
    override fun expiredMission(now: Long): TaskRecord? =
        missionByDeadline(now, armed = false)

    private fun missionByDeadline(now: Long, armed: Boolean): TaskRecord? {
        val id = runCatching {
            helper.readableDatabase.rawQuery(
                "SELECT _id FROM tasks WHERE mission = 1 AND status = ? AND mission_deadline_at " +
                    (if (armed) "> ?" else "<= ? AND mission_deadline_at > 0") +
                    " ORDER BY mission_deadline_at ASC LIMIT 1",
                arrayOf(TaskStatus.ACTIVE, now.toString())
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else null
            }
        }.getOrNull() ?: return null
        return get(id)
    }

    private fun countWhere(
        db: SQLiteDatabase,
        table: String,
        where: String?,
        args: Array<String>?
    ): Int {
        db.rawQuery(
            "SELECT COUNT(*) FROM $table" + if (where != null) " WHERE $where" else "",
            args
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun getInternal(db: SQLiteDatabase, id: Long): TaskRecord? {
        var task: TaskRecord? = null
        db.query(
            "tasks",
            arrayOf(
                "_id", "title", "goal", "status", "created_at", "updated_at",
                "mission", "mission_minutes", "mission_started_at",
                "mission_deadline_at", "mission_actions"
            ),
            "_id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                task = TaskRecord(
                    id = cursor.getLong(0),
                    title = cursor.getString(1).orEmpty(),
                    goal = cursor.getString(2).orEmpty(),
                    status = cursor.getString(3) ?: TaskStatus.ACTIVE,
                    createdAt = cursor.getLong(4),
                    updatedAt = cursor.getLong(5),
                    mission = cursor.getInt(6) != 0,
                    missionMinutes = cursor.getInt(7),
                    missionStartedAt = cursor.getLong(8),
                    missionDeadlineAt = cursor.getLong(9),
                    missionActions = cursor.getInt(10)
                )
            }
        }
        val base = task ?: return null
        val steps = ArrayList<TaskStep>()
        db.query(
            "task_steps",
            arrayOf("_id", "task_id", "position", "title", "status", "note"),
            "task_id = ?",
            arrayOf(id.toString()),
            null,
            null,
            "position ASC, _id ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                steps += TaskStep(
                    id = cursor.getLong(0),
                    taskId = cursor.getLong(1),
                    position = cursor.getInt(2),
                    title = cursor.getString(3).orEmpty(),
                    status = cursor.getString(4) ?: TaskStatus.STEP_PENDING,
                    note = cursor.getString(5).orEmpty()
                )
            }
        }
        return base.copy(steps = steps)
    }
}
