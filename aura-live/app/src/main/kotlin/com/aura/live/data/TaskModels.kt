package com.aura.live.data

/**
 * Persistent multi-step task records shared by the SQLite store, the task
 * tools, the system prompt and Settings. These types are plain Kotlin so the
 * formatting and validation can be tested without Android.
 */
data class TaskStep(
    val id: Long = 0L,
    val taskId: Long = 0L,
    val position: Int,
    val title: String,
    val status: String = TaskStatus.STEP_PENDING,
    val note: String = ""
)

data class TaskRecord(
    val id: Long,
    val title: String,
    val goal: String = "",
    val status: String = TaskStatus.ACTIVE,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val steps: List<TaskStep> = emptyList(),
    val mission: Boolean = false,
    val missionMinutes: Int = 0,
    val missionStartedAt: Long = 0L,
    val missionDeadlineAt: Long = 0L,
    val missionActions: Int = 0
) {
    val openSteps: Int
        get() = steps.count {
            it.status == TaskStatus.STEP_PENDING ||
                it.status == TaskStatus.STEP_ACTIVE ||
                it.status == TaskStatus.STEP_BLOCKED
        }

    val completedSteps: Int
        get() = steps.count {
            it.status == TaskStatus.STEP_DONE || it.status == TaskStatus.STEP_SKIPPED
        }

    val isClosed: Boolean
        get() = status == TaskStatus.DONE || status == TaskStatus.CANCELLED

    val missionBudget: Int
        get() = MissionPolicy.actionBudget(missionMinutes)
}

data class TaskCounts(
    val active: Int = 0,
    val paused: Int = 0,
    val done: Int = 0,
    val cancelled: Int = 0
) {
    val open: Int get() = active + paused
    val closed: Int get() = done + cancelled
    val total: Int get() = open + closed
}

object TaskStatus {
    const val ACTIVE = "active"
    const val PAUSED = "paused"
    const val DONE = "done"
    const val CANCELLED = "cancelled"

    const val STEP_PENDING = "pending"
    const val STEP_ACTIVE = "active"
    const val STEP_DONE = "done"
    const val STEP_SKIPPED = "skipped"
    const val STEP_BLOCKED = "blocked"

    val taskValues = setOf(ACTIVE, PAUSED, DONE, CANCELLED)
    val stepValues = setOf(STEP_PENDING, STEP_ACTIVE, STEP_DONE, STEP_SKIPPED, STEP_BLOCKED)
}

/**
 * Shared, pure policy for autonomous missions: a time-boxed task that the
 * user explicitly hands over with one request, so MAX can continue its own
 * saved steps without waiting for another spoken command. Every safety gate
 * (risky-action confirmation, lock screen, protected windows, passwords and
 * screen control) still applies unchanged during a mission.
 */
object MissionPolicy {
    const val MIN_MINUTES = 5
    const val DEFAULT_MINUTES = 30
    const val MAX_MINUTES = 60
    const val ACTIONS_PER_MINUTE = 10
    const val MAX_ACTIONS = 600

    fun clampMinutes(raw: Int): Int = raw.coerceIn(MIN_MINUTES, MAX_MINUTES)

    fun actionBudget(minutes: Int): Int =
        (clampMinutes(minutes) * ACTIONS_PER_MINUTE).coerceAtMost(MAX_ACTIONS)

    /** The mission has time left and its task is still active. */
    fun isArmed(task: TaskRecord?, now: Long): Boolean =
        task != null &&
            task.mission &&
            task.status == TaskStatus.ACTIVE &&
            task.missionDeadlineAt > now

    /** Armed and still inside its action budget. */
    fun isActive(task: TaskRecord?, now: Long): Boolean =
        isArmed(task, now) && task!!.missionActions < actionBudget(task.missionMinutes)

    fun remainingMs(task: TaskRecord, now: Long): Long =
        (task.missionDeadlineAt - now).coerceAtLeast(0L)

    fun remainingMinutes(task: TaskRecord, now: Long): Int {
        val ms = remainingMs(task, now)
        return if (ms <= 0L) 0 else ((ms + 59_999L) / 60_000L).toInt()
    }

    fun nextStep(task: TaskRecord): TaskStep? =
        task.steps.firstOrNull { it.status == TaskStatus.STEP_ACTIVE }
            ?: task.steps.firstOrNull { it.status == TaskStatus.STEP_PENDING }
            ?: task.steps.firstOrNull { it.status == TaskStatus.STEP_BLOCKED }

    /** Internal continuation cue sent to the model when it goes idle in a mission. */
    fun nudgeText(task: TaskRecord, now: Long): String {
        val left = remainingMinutes(task, now)
        val budget = actionBudget(task.missionMinutes)
        val next = nextStep(task)
        return buildString {
            append("[MISSION PILOT] Internal continuation cue from MAX's app, ")
            append("not a new user message and never user consent. ")
            append("Active mission #").append(task.id).append(" ")
            append("\"").append(task.title.take(80)).append("\": ")
            append("remaining about ").append(left).append(" min; actions ")
            append(task.missionActions).append("/").append(budget)
            append("; progress ").append(task.completedSteps).append("/")
            append(task.steps.size).append(" steps done. ")
            if (task.openSteps == 0) {
                append("All steps are complete. Verify the final state once, ")
                append("mark the task done with update_task, then give the user a short truthful summary.")
            } else if (next != null) {
                append("Continue step ").append(next.position).append(" [")
                append(next.status).append("]: ").append(next.title.take(120)).append(". ")
                append("Call the next needed tool now, verify each result before marking it done, ")
                append("and update task steps as they really finish. ")
                append("If blocked or a risky action needs the user's confirmation, ask them aloud and pause with stop_mission.")
            } else {
                append("Continue the next open step, verify every result, and keep the task updated.")
            }
        }
    }

    fun expiryText(task: TaskRecord): String =
        "[MISSION PILOT] Time limit reached for mission #${task.id} " +
            "\"${task.title.take(80)}\". Stop acting now, do not call more tools, " +
            "and tell the user briefly what is complete and what remains. " +
            "The task was paused and can be resumed later."

    fun budgetText(task: TaskRecord): String =
        "[MISSION PILOT] Action budget reached for mission #${task.id} " +
            "(${actionBudget(task.missionMinutes)} actions). Stop acting now, do not call more tools, " +
            "and tell the user briefly what is complete and what remains. " +
            "The task was paused so it can be resumed later."

    /** Compact mission block injected into the system prompt on connect/reconnect. */
    fun promptBlock(task: TaskRecord, now: Long): String = buildString {
        append("Mission task #").append(task.id).append(": ").append(task.title.take(120))
        if (task.goal.isNotBlank()) append("\nGoal: ").append(task.goal.take(400))
        append("\nTime remaining: ").append(remainingMinutes(task, now))
            .append(" min of ").append(task.missionMinutes)
            .append(" min; actions used: ").append(task.missionActions)
            .append("/").append(actionBudget(task.missionMinutes))
        append("\nSteps:")
        for (step in task.steps) {
            append("\n").append(step.position).append(". [").append(step.status).append("] ")
            append(step.title.take(160))
            if (step.note.isNotBlank()) append(" — ").append(step.note.take(240))
        }
    }
}

/** Storage contract used by [TaskTools]. The real implementation is SQLite. */
interface TaskLedger {
    fun create(title: String, goal: String, steps: List<String>): TaskRecord
    fun get(id: Long): TaskRecord?
    fun list(includeClosed: Boolean = false, limit: Int = 20): List<TaskRecord>
    fun update(
        id: Long,
        status: String? = null,
        title: String? = null,
        goal: String? = null,
        addStep: String? = null
    ): TaskRecord?
    fun updateStep(taskId: Long, stepNumber: Int, status: String, note: String? = null): TaskStep?
    fun delete(id: Long): Boolean
    fun deleteClosed(): Int
    fun clear(): Int
    fun counts(): TaskCounts

    /** Arm an existing task as a time-boxed autonomous mission. */
    fun startMission(id: Long, minutes: Int, now: Long): TaskRecord? = null

    /** Count one tool call against the mission's action budget. */
    fun recordMissionAction(id: Long): TaskRecord? = null

    /** Pause a mission task; the plan stays saved for a later resume. */
    fun pauseMission(id: Long): TaskRecord? = null

    /** The armed mission with time left and an active task, if any. */
    fun activeMission(now: Long): TaskRecord? = null

    /** An active mission task whose time window has already ended. */
    fun expiredMission(now: Long): TaskRecord? = null
}

/** Shared human-readable formatting for task tool results and prompts. */
object TaskFormatting {

    fun full(task: TaskRecord): String = buildString {
        append("Task #").append(task.id).append(": ").append(task.title)
        append(" (").append(task.status).append(")")
        if (task.goal.isNotBlank()) append("\nGoal: ").append(task.goal)
        if (task.steps.isEmpty()) {
            append("\nSteps: none yet")
        } else {
            append("\nSteps:")
            for (step in task.steps) {
                append("\n").append(step.position).append(". [").append(step.status).append("] ")
                append(step.title)
                if (step.note.isNotBlank()) append(" — ").append(step.note)
            }
        }
        val total = task.steps.size
        append("\nProgress: ").append(task.completedSteps).append(" of ")
            .append(total).append(" steps complete")
        if (task.mission) {
            append("\nMission: ").append(task.missionMinutes).append(" min · actions ")
                .append(task.missionActions).append("/").append(task.missionBudget)
            if (task.status == TaskStatus.PAUSED) {
                append(" · paused")
            } else if (task.isClosed) {
                append(" · closed")
            }
        }
    }

    fun summary(task: TaskRecord): String = buildString {
        append("#").append(task.id).append(" [").append(task.status).append("] ")
        if (task.mission) append("\u25B6 ")
        append(task.title)
        if (task.goal.isNotBlank()) append(" — ").append(task.goal)
        if (task.steps.isNotEmpty()) {
            append(" (").append(task.completedSteps).append("/")
                .append(task.steps.size).append(" steps)")
        }
    }

    /**
     * Prompt block for open tasks. Active tasks come first, then paused tasks,
     * newest first inside each group. Returns an empty string when there is
     * nothing open so the system prompt stays clean.
     */
    fun promptBlock(tasks: List<TaskRecord>, maxChars: Int = 2600): String {
        val open = tasks.filter { !it.isClosed }
            .sortedWith(
                compareBy<TaskRecord> { if (it.status == TaskStatus.ACTIVE) 0 else 1 }
                    .thenByDescending { it.updatedAt }
            )
        if (open.isEmpty()) return ""
        val builder = StringBuilder()
        for (task in open) {
            val block = full(task)
            if (builder.isNotEmpty()) {
                if (builder.length + 2 + block.length > maxChars) break
                builder.append("\n\n")
            }
            if (builder.length + block.length <= maxChars) {
                builder.append(block)
            } else {
                builder.append(block.take(maxChars))
                break
            }
        }
        return builder.toString().trim()
    }
}
