package com.aura.live.data

import com.aura.live.live.ToolCall
import org.json.JSONArray
import org.json.JSONObject

/**
 * The persistent planning tools. `plan_task`, `update_task_step`, `update_task`
 * and `task_status` maintain the local task ledger; `start_mission`,
 * `mission_status` and `stop_mission` arm and steer a time-boxed autonomous
 * mission on top of the same ledger. Every call is still gated by the live
 * session's spoken-request or active-mission guard; these tools only maintain
 * local state and never perform a phone action themselves.
 */
object TaskTools {

    val toolNames = setOf(
        "plan_task",
        "update_task_step",
        "update_task",
        "task_status",
        "start_mission",
        "mission_status",
        "stop_mission"
    )

    data class Result(val message: String, val success: Boolean)

    fun isTaskTool(name: String): Boolean = name in toolNames

    fun execute(
        call: ToolCall,
        ledger: TaskLedger,
        planningEnabled: Boolean = true,
        missionsEnabled: Boolean = true,
        defaultMissionMinutes: Int = MissionPolicy.DEFAULT_MINUTES,
        now: Long = System.currentTimeMillis()
    ): Result {
        val args = call.args
        return try {
            when (call.name) {
                "plan_task" -> planTask(args, ledger, planningEnabled)
                "update_task_step" -> updateTaskStep(args, ledger, planningEnabled)
                "update_task" -> updateTask(args, ledger, planningEnabled, now)
                "task_status" -> taskStatus(args, ledger)
                "start_mission" ->
                    startMission(args, ledger, planningEnabled, missionsEnabled, defaultMissionMinutes, now)
                "mission_status" -> missionStatus(args, ledger, now)
                "stop_mission" -> stopMission(args, ledger, now)
                else -> Result("Unknown task tool: ${call.name}", false)
            }
        } catch (error: Exception) {
            Result("Task tool failed: ${error.message ?: "unknown error"}", false)
        }
    }

    private fun planTask(args: JSONObject, ledger: TaskLedger, enabled: Boolean): Result {
        if (!enabled) return planningOff()
        val title = clean(args.optString("title", ""), 120)
        if (title.isEmpty()) return Result("A task title is required.", false)
        val goal = clean(args.optString("goal", ""), 400)
        val (steps, error) = readSteps(args.optJSONArray("steps"))
        if (steps == null) {
            return Result(error ?: "steps must be an array of one to 20 step titles.", false)
        }
        if (ledger.list(includeClosed = false, limit = 50).size >= MAX_OPEN_TASKS) {
            return Result(
                "There are already $MAX_OPEN_TASKS open tasks. Finish, cancel or delete one " +
                    "before starting another.",
                false
            )
        }
        val task = ledger.create(title, goal, steps)
        val notes = buildString {
            append("Created persistent task #").append(task.id).append(". ")
            append("Mark step 1 active with update_task_step before starting it, ")
            append("and update each step as it actually finishes.")
        }
        return Result(TaskFormatting.full(task) + "\n" + notes, true)
    }

    private fun startMission(
        args: JSONObject,
        ledger: TaskLedger,
        planningEnabled: Boolean,
        missionsEnabled: Boolean,
        defaultMinutes: Int,
        now: Long
    ): Result {
        if (!planningEnabled) return planningOff()
        if (!missionsEnabled) {
            return Result(
                "Autonomous missions are turned off in Settings > Plans & tasks. No mission was started.",
                false
            )
        }
        val title = clean(args.optString("title", ""), 120)
        if (title.isEmpty()) return Result("A mission title is required.", false)
        val goal = clean(args.optString("goal", ""), 400)
        val (steps, error) = readSteps(args.optJSONArray("steps"))
        if (steps == null) {
            return Result(error ?: "steps must be an array of one to 20 step titles.", false)
        }
        val minutes = if (args.has("minutes") && !args.isNull("minutes")) {
            val raw = args.optInt("minutes", -1)
            if (raw < MissionPolicy.MIN_MINUTES || raw > MissionPolicy.MAX_MINUTES) {
                return Result(
                    "minutes must be between ${MissionPolicy.MIN_MINUTES} and ${MissionPolicy.MAX_MINUTES}.",
                    false
                )
            }
            raw
        } else {
            MissionPolicy.clampMinutes(defaultMinutes)
        }
        // Expired or budget-exhausted missions are no longer autonomous; pause
        // them so their plan is kept and a new mission can be started.
        ledger.expiredMission(now)?.let { ledger.pauseMission(it.id) }
        val active = ledger.activeMission(now)
        if (active != null) {
            if (MissionPolicy.isActive(active, now)) {
                return Result(
                    "Mission #${active.id} \"${active.title}\" is already active. " +
                        "Wait for it to finish or stop it with stop_mission first.",
                    false
                )
            }
            ledger.pauseMission(active.id)
        }
        if (ledger.list(includeClosed = false, limit = 50).size >= MAX_OPEN_TASKS) {
            return Result(
                "There are already $MAX_OPEN_TASKS open tasks. Finish, cancel or delete one " +
                    "before starting another.",
                false
            )
        }
        val created = ledger.create(title, goal, steps)
        val armed = ledger.startMission(created.id, minutes, now)
            ?: return Result(
                "Task #${created.id} was saved but could not be armed as a mission. " +
                    "Use plan_task and update_task_step instead.",
                false
            )
        val message = buildString {
            append(TaskFormatting.full(armed))
            append("\nMISSION ARMED for $minutes minutes; action budget ")
            append(MissionPolicy.actionBudget(minutes)).append(" tool calls. ")
            append("Start step 1 now: mark it active with update_task_step, then work through the steps ")
            append("without waiting for another user message. After every action read the result or run ")
            append("screen_look to verify it, and adapt if it failed. ")
            append("If a risky action returns CONFIRMATION REQUIRED, or you need a password, code or decision ")
            append("only the user can give, ask the user aloud and pause with stop_mission. ")
            append("When all steps are confirmed, mark the task done with update_task and give one short final summary.")
        }
        return Result(message, true)
    }

    private fun missionStatus(args: JSONObject, ledger: TaskLedger, now: Long): Result {
        val taskId = if (args.has("task_id") && !args.isNull("task_id")) {
            args.optLong("task_id", -1L)
        } else -1L
        if (taskId > 0L) {
            val task = ledger.get(taskId)
                ?: return Result("No task #$taskId exists.", false)
            if (!task.mission) {
                return Result("Task #$taskId is not a mission. Use task_status for ordinary tasks.", false)
            }
            return Result(missionReport(task, now), true)
        }
        val active = ledger.activeMission(now)
        if (active != null) return Result(missionReport(active, now), true)
        val expired = ledger.expiredMission(now)
        if (expired != null) {
            return Result(
                "Mission #${expired.id} \"${expired.title}\" has no time left and is no longer active. " +
                    "Its task will be paused; start a new mission if the user still wants more work.",
                true
            )
        }
        return Result(
            "No active mission. Start one with start_mission when the user hands over a long multi-step job.",
            true
        )
    }

    private fun missionReport(task: TaskRecord, now: Long): String = buildString {
        append(TaskFormatting.full(task))
        if (MissionPolicy.isArmed(task, now)) {
            val budget = MissionPolicy.actionBudget(task.missionMinutes)
            append("\nRemaining: ").append(MissionPolicy.remainingMinutes(task, now)).append(" min")
            append(" · actions left: ").append((budget - task.missionActions).coerceAtLeast(0))
            append("/").append(budget)
            append(
                if (MissionPolicy.isActive(task, now)) {
                    "\nMission is ACTIVE: keep working through the next open step without waiting for another command."
                } else {
                    "\nMission is holding: its action budget is used up. It cannot act further."
                }
            )
        } else if (task.status == TaskStatus.ACTIVE && task.missionDeadlineAt <= now) {
            append("\nThe mission time window has ended. It can no longer act autonomously.")
        } else if (task.status == TaskStatus.PAUSED) {
            append(
                "\nThis mission is paused. Resume it with update_task status=active while time remains, " +
                    "or start a new mission."
            )
        }
    }

    private fun stopMission(args: JSONObject, ledger: TaskLedger, now: Long): Result {
        val taskId = if (args.has("task_id") && !args.isNull("task_id")) {
            args.optLong("task_id", -1L)
        } else -1L
        val task = if (taskId > 0L) {
            val found = ledger.get(taskId)
                ?: return Result("No task #$taskId exists.", false)
            if (!found.mission) {
                return Result("Task #$taskId is not a mission. Use update_task to pause a normal task.", false)
            }
            found
        } else {
            ledger.activeMission(now) ?: ledger.expiredMission(now)
        }
        if (task == null) {
            return Result("No active mission to stop.", true)
        }
        if (task.isClosed) {
            return Result("Mission #${task.id} is already ${task.status}.", true)
        }
        if (task.status == TaskStatus.PAUSED) {
            return Result("Mission #${task.id} is already paused.\n" + TaskFormatting.full(task), true)
        }
        val paused = ledger.pauseMission(task.id)
            ?: return Result("Could not pause mission #${task.id}.", false)
        return Result(
            "Mission #${paused.id} stopped. MAX will not continue it on its own; the plan is saved " +
                "and can be resumed later with update_task status=active while time remains.\n" +
                TaskFormatting.full(paused),
            true
        )
    }

    private fun updateTaskStep(args: JSONObject, ledger: TaskLedger, enabled: Boolean): Result {
        if (!enabled) return planningOff()
        val taskId = args.optLong("task_id", -1L)
        if (taskId <= 0L) return Result("task_id is required.", false)
        val stepNumber = args.optInt("step", -1)
        if (stepNumber <= 0) {
            return Result("step must be 1 or higher (1 is the first step).", false)
        }
        val status = args.optString("status", "").trim().lowercase()
        if (status !in TaskStatus.stepValues) {
            return Result(
                "status must be one of: pending, active, done, skipped, blocked.",
                false
            )
        }
        val note = if (args.has("note")) clean(args.optString("note", ""), 240) else null
        val task = ledger.get(taskId)
            ?: return Result("No task #$taskId exists.", false)
        if (task.isClosed) {
            return Result(
                "Task #$taskId is ${task.status}. Reopen it with update_task status=active first.",
                false
            )
        }
        if (stepNumber > task.steps.size) {
            return Result(
                "Task #$taskId has ${task.steps.size} steps, so step $stepNumber does not exist.",
                false
            )
        }
        val updated = ledger.updateStep(taskId, stepNumber, status, note)
            ?: return Result("Could not update step $stepNumber on task #$taskId.", false)
        val fresh = ledger.get(taskId) ?: task
        val message = buildString {
            append("Updated task #").append(taskId).append(" step ")
            append(updated.position).append("/").append(fresh.steps.size)
            append(" to ").append(updated.status).append(": ").append(updated.title)
            if (updated.note.isNotBlank()) append(" — ").append(updated.note)
            append("\nProgress: ").append(fresh.completedSteps).append(" of ")
                .append(fresh.steps.size).append(" steps complete.")
            if (fresh.openSteps == 0 && !fresh.isClosed) {
                append("\nAll steps are complete. Mark the task done with update_task when ")
                append("the result is confirmed.")
            }
        }
        return Result(message, true)
    }

    private fun updateTask(
        args: JSONObject,
        ledger: TaskLedger,
        enabled: Boolean,
        now: Long
    ): Result {
        if (!enabled) return planningOff()
        val taskId = args.optLong("task_id", -1L)
        if (taskId <= 0L) return Result("task_id is required.", false)
        val existing = ledger.get(taskId)
            ?: return Result("No task #$taskId exists.", false)
        val hasStatus = args.has("status")
        val status = if (hasStatus) args.optString("status", "").trim().lowercase() else null
        if (status != null && status !in TaskStatus.taskValues) {
            return Result("status must be one of: active, paused, done, cancelled.", false)
        }
        val title = if (args.has("title")) clean(args.optString("title", ""), 120) else null
        if (title != null && title.isEmpty()) {
            return Result("A task title cannot be empty.", false)
        }
        val goal = if (args.has("goal")) clean(args.optString("goal", ""), 400) else null
        val addStep = if (args.has("add_step")) clean(args.optString("add_step", ""), 160) else null
        if (addStep != null && addStep.isEmpty()) {
            return Result("add_step cannot be empty.", false)
        }
        if (status == null && title == null && goal == null && addStep == null) {
            return Result("Provide status, title, goal or add_step to update the task.", false)
        }
        if (addStep != null && existing.steps.size >= 30) {
            return Result("A task can have at most 30 steps.", false)
        }
        val updated = ledger.update(taskId, status, title, goal, addStep)
            ?: return Result("Could not update task #$taskId.", false)
        val message = buildString {
            append(TaskFormatting.full(updated))
            if (updated.isClosed && updated.openSteps > 0) {
                append("\nNote: ").append(updated.openSteps)
                append(" steps are still open on this closed task.")
            }
            if (updated.mission) {
                when (status) {
                    TaskStatus.PAUSED, TaskStatus.DONE, TaskStatus.CANCELLED -> {
                        if (!existing.isClosed || existing.status != status) {
                            append("\nMission stopped: MAX will not continue it on its own.")
                        }
                    }
                    TaskStatus.ACTIVE -> {
                        val budget = MissionPolicy.actionBudget(updated.missionMinutes)
                        if (updated.missionDeadlineAt <= now) {
                            append(
                                "\nNote: this mission's time window has ended, so reopening the task " +
                                    "does not restart autonomous work. Start a new mission to continue."
                            )
                        } else if (updated.missionActions >= budget) {
                            append(
                                "\nNote: this mission's action budget is already used up " +
                                    "($budget actions), so reopening the task does not restart " +
                                    "autonomous work. Start a new mission to continue."
                            )
                        } else {
                            append(
                                "\nMission active again: " + MissionPolicy.remainingMinutes(updated, now) +
                                    " min of its time window remain."
                            )
                        }
                    }
                }
            }
        }
        return Result(message, true)
    }

    private fun taskStatus(args: JSONObject, ledger: TaskLedger): Result {
        if (args.has("task_id")) {
            val taskId = args.optLong("task_id", -1L)
            if (taskId <= 0L) return Result("task_id must be a positive number.", false)
            val task = ledger.get(taskId)
                ?: return Result(
                    "No task #$taskId exists. Use task_status without task_id to list tasks.",
                    false
                )
            return Result(TaskFormatting.full(task), true)
        }
        val includeClosed = args.optBoolean("include_closed", false)
        val tasks = ledger.list(includeClosed = includeClosed, limit = if (includeClosed) 20 else 12)
        val counts = ledger.counts()
        if (tasks.isEmpty()) {
            val tail = if (counts.closed > 0 && !includeClosed) {
                " ${counts.closed} finished task${if (counts.closed == 1) "" else "s"} can be shown with include_closed=true."
            } else ""
            return Result("No matching tasks.$tail", true)
        }
        val builder = StringBuilder()
        builder.append("Counts: ").append(counts.active).append(" active, ")
            .append(counts.paused).append(" paused, ")
            .append(counts.done).append(" done, ")
            .append(counts.cancelled).append(" cancelled.\n")
        for (task in tasks) {
            val block = TaskFormatting.full(task)
            if (builder.length + block.length + 2 > 5000) break
            builder.append("\n").append(block).append("\n")
        }
        return Result(builder.toString().trim(), true)
    }

    private fun readSteps(array: JSONArray?): Pair<List<String>?, String?> {
        if (array == null) {
            return null to "steps must be an array of one to 20 step titles."
        }
        if (array.length() < 1) return null to "Add at least one step to the plan."
        if (array.length() > 20) {
            return null to "A plan can have at most 20 steps. Split the work into smaller tasks."
        }
        val steps = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val raw = array.opt(index)
            if (raw !is String) {
                return null to "Step ${index + 1} must be plain text."
            }
            val step = clean(raw, 160)
            if (step.isEmpty()) {
                return null to "Step ${index + 1} is empty."
            }
            steps += step
        }
        return steps to null
    }

    private fun planningOff(): Result = Result(
        "Planning is turned off in Settings > Plans & tasks. No task was changed.",
        false
    )

    private fun clean(text: String, max: Int): String =
        text.trim().replace(Regex("\\s+"), " ").take(max).trim()

    private const val MAX_OPEN_TASKS = 12
}
