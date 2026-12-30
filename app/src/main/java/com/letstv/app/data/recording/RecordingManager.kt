package com.letstv.app.data.recording

import android.content.Context
import com.letstv.app.data.local.AppStorage
import com.letstv.app.data.local.RecordingPreferences
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Program
import com.letstv.app.data.model.RecordingStatus
import com.letstv.app.data.model.RecordingTask
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Result of trying to create a recording from the UI. */
sealed interface RecordingScheduleOutcome {
    data class Scheduled(val task: RecordingTask) : RecordingScheduleOutcome
    data class Started(val task: RecordingTask) : RecordingScheduleOutcome
    data class Rejected(val message: String) : RecordingScheduleOutcome
}

/**
 * Source of truth for recording tasks.
 *
 * Tasks are persisted in [AppStorage] so alarms, the boot receiver and the foreground service see
 * the same list after the app process was killed. Every change reschedules the alarms and wakes
 * [RecordingService] immediately when a task is already due, so a recording can run with the app
 * closed, in the background, or with the screen off.
 */
class RecordingManager internal constructor(
    private val context: Context,
    private val preferences: RecordingPreferences,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private val lock = Any()
    private val _recordings = MutableStateFlow<List<RecordingTask>>(emptyList())
    val recordings: StateFlow<List<RecordingTask>> = _recordings.asStateFlow()

    private var initialized = false

    /** Loads persisted tasks, re-arms alarms and resumes anything still inside its window. */
    fun initialize() {
        val loaded: List<RecordingTask>
        synchronized(lock) {
            if (initialized) return
            initialized = true
            loaded = AppStorage.loadRecordings()
                .sortedWith(compareBy({ it.startAt }, { it.createdAt }))
            _recordings.value = loaded
        }
        installLoadedTasks(loaded)
    }

    /**
     * Replaces the whole task list (used when a backup is restored). Old alarms are disarmed, the
     * replacement is persisted, stale windows are settled and alarms / the recording service are
     * re-synced exactly as on a fresh start, so disk, memory and AlarmManager always agree.
     */
    fun replaceAll(tasks: List<RecordingTask>) {
        snapshot().forEach { RecordingAlarms.cancel(context, it.id) }
        val loaded = tasks.sortedWith(compareBy({ it.startAt }, { it.createdAt }))
        synchronized(lock) {
            _recordings.value = loaded
            AppStorage.saveRecordings(loaded)
        }
        installLoadedTasks(loaded)
    }

    /**
     * Settles tasks whose window passed while the process was dead, re-arms every pending alarm
     * and wakes the service when something is due right now.
     */
    private fun installLoadedTasks(loaded: List<RecordingTask>) {
        val now = clock()
        // A process death or a missed alarm leaves a task in RECORDING/SCHEDULED past its window.
        // Settle those on the first load: a running recording keeps its file, a scheduled window
        // that has completely passed is reported as missed instead of staying active forever.
        loaded.forEach { task ->
            when {
                task.status == RecordingStatus.RECORDING && task.stopAt <= now -> markCompleted(
                    id = task.id,
                    bytes = task.bytesWritten,
                    fileName = task.fileName,
                    uri = task.fileUri,
                    completedAt = now,
                )
                task.status == RecordingStatus.SCHEDULED && task.stopAt <= now ->
                    markMissed(task.id, "The recording window passed before it could start.")
            }
        }
        val tasks = snapshot()
        RecordingAlarms.scheduleAll(context, tasks)
        val hasDue = tasks.any { task ->
            (task.status == RecordingStatus.RECORDING && task.stopAt > now) ||
                (task.status == RecordingStatus.SCHEDULED && task.startAt <= now && task.stopAt > now)
        }
        if (hasDue) RecordingService.sync(context)
    }

    fun snapshot(): List<RecordingTask> = _recordings.value

    /**
     * Re-arms the start/stop alarms for every pending task. Called when the exact-alarm permission
     * changes (grant replaces inexact alarms with exact ones; a silent revoke deletes them, so the
     * app re-arms on resume). Overwrites existing alarms with the same PendingIntents.
     */
    fun rescheduleAlarms() {
        RecordingAlarms.scheduleAll(context, snapshot())
    }

    fun task(id: String): RecordingTask? = _recordings.value.firstOrNull { it.id == id }

    fun scheduleProgram(playlistId: String, channel: Channel, program: Program): RecordingScheduleOutcome {
        val now = clock()
        val window = RecordingPlanner.programWindow(
            program = program,
            padBeforeMinutes = preferences.padBeforeMinutes,
            padAfterMinutes = preferences.padAfterMinutes,
            now = now,
        ) ?: return RecordingScheduleOutcome.Rejected("That programme has already finished.")
        val task = RecordingPlanner.newTask(
            playlistId = playlistId,
            channel = channel,
            title = program.title.ifBlank { channel.name },
            programTitle = program.title.takeIf { it.isNotBlank() },
            window = window,
            now = now,
            programStartAt = program.start,
        )
        addTask(task)
        return if (window.startsNow) {
            RecordingService.sync(context)
            RecordingScheduleOutcome.Started(task)
        } else {
            RecordingAlarms.schedule(context, task)
            RecordingScheduleOutcome.Scheduled(task)
        }
    }

    fun scheduleManual(
        playlistId: String,
        channel: Channel,
        startAt: Long,
        stopAt: Long,
    ): RecordingScheduleOutcome {
        val now = clock()
        val window = RecordingPlanner.manualWindow(startAt, stopAt, now)
            ?: return RecordingScheduleOutcome.Rejected(
                if (stopAt <= startAt) "The end time must be after the start time."
                else "That recording time has already passed.",
            )
        val task = RecordingPlanner.newTask(
            playlistId = playlistId,
            channel = channel,
            title = "Manual recording",
            programTitle = null,
            window = window,
            now = now,
        )
        addTask(task)
        return if (window.startsNow) {
            RecordingService.sync(context)
            RecordingScheduleOutcome.Started(task)
        } else {
            RecordingAlarms.schedule(context, task)
            RecordingScheduleOutcome.Scheduled(task)
        }
    }

    /**
     * Stops a recording at any time. A running recording stops at the next loop check and keeps
     * its file (marked completed); a scheduled task is cancelled and its alarm disarmed.
     */
    fun stop(id: String) {
        val current = task(id) ?: return
        when (current.status) {
            RecordingStatus.SCHEDULED -> {
                RecordingAlarms.cancel(context, id)
                update(id) { it.copy(status = RecordingStatus.CANCELLED, completedAt = clock()) }
            }
            RecordingStatus.RECORDING -> {
                val now = clock()
                update(id) { if (it.stopAt > now) it.copy(stopAt = now) else it }
                RecordingService.sync(context)
            }
            else -> Unit
        }
    }

    /** Removes a finished task entry from the list. */
    fun remove(id: String) {
        val current = task(id) ?: return
        if (current.isActive) stop(id)
        synchronized(lock) {
            val next = _recordings.value.filterNot { it.id == id }
            _recordings.value = next
            AppStorage.saveRecordings(next)
        }
        RecordingAlarms.cancel(context, id)
    }

    /**
     * Stops every active recording immediately. Finished files stay on disk and are marked
     * completed, so the notification's Stop action behaves like reaching the scheduled end.
     */
    fun stopActiveRecordings() {
        val now = clock()
        synchronized(lock) {
            val next = _recordings.value.map { task ->
                if (task.status == RecordingStatus.RECORDING && task.stopAt > now) {
                    task.copy(stopAt = now)
                } else {
                    task
                }
            }
            _recordings.value = next
            AppStorage.saveRecordings(next)
        }
        RecordingService.sync(context)
    }

    /** Stops scheduled/active tasks and forgets the task list (used by Clear all library data). */
    fun resetAll() {
        snapshot().forEach { RecordingAlarms.cancel(context, it.id) }
        synchronized(lock) {
            _recordings.value = emptyList()
            AppStorage.saveRecordings(emptyList())
        }
        RecordingService.sync(context)
    }

    // ---------------------------------------------------------------- service-side mutations

    internal fun markRecording(id: String) {
        update(id) { task ->
            if (task.status == RecordingStatus.SCHEDULED || task.status == RecordingStatus.RECORDING) {
                task.copy(status = RecordingStatus.RECORDING, error = null)
            } else {
                task
            }
        }
    }

    internal fun setOutput(id: String, fileName: String, uri: String) {
        update(id) { it.copy(fileName = fileName, fileUri = uri) }
    }

    internal fun updateProgress(id: String, bytes: Long) {
        update(id) { task ->
            if (task.status == RecordingStatus.RECORDING && task.bytesWritten != bytes) {
                task.copy(bytesWritten = bytes)
            } else {
                task
            }
        }
    }

    internal fun markCompleted(
        id: String,
        bytes: Long,
        fileName: String?,
        uri: String?,
        completedAt: Long,
    ) {
        RecordingAlarms.cancel(context, id)
        update(id) { task ->
            if (task.status == RecordingStatus.CANCELLED) {
                task
            } else {
                task.copy(
                    status = RecordingStatus.COMPLETED,
                    bytesWritten = maxOf(task.bytesWritten, bytes),
                    fileName = fileName ?: task.fileName,
                    fileUri = uri ?: task.fileUri,
                    error = null,
                    completedAt = completedAt,
                )
            }
        }
    }

    internal fun markFailed(id: String, message: String, bytes: Long) {
        RecordingAlarms.cancel(context, id)
        update(id) { task ->
            if (task.status == RecordingStatus.CANCELLED) {
                task
            } else {
                task.copy(
                    status = RecordingStatus.FAILED,
                    bytesWritten = maxOf(task.bytesWritten, bytes),
                    error = message,
                    completedAt = clock(),
                )
            }
        }
    }

    internal fun markMissed(id: String, message: String) {
        RecordingAlarms.cancel(context, id)
        update(id) { task ->
            if (task.status == RecordingStatus.SCHEDULED) {
                task.copy(status = RecordingStatus.FAILED, error = message, completedAt = clock())
            } else {
                task
            }
        }
    }

    internal fun markCancelled(id: String) {
        update(id) { task ->
            if (task.status == RecordingStatus.CANCELLED) {
                task.copy(completedAt = task.completedAt.takeIf { it > 0L } ?: clock())
            } else {
                task
            }
        }
    }

    // ---------------------------------------------------------------- storage

    private fun addTask(task: RecordingTask) {
        synchronized(lock) {
            val next = (_recordings.value + task)
                .sortedWith(compareBy({ it.startAt }, { it.createdAt }))
            _recordings.value = next
            AppStorage.saveRecordings(next)
        }
    }

    private fun update(id: String, transform: (RecordingTask) -> RecordingTask) {
        synchronized(lock) {
            var changed = false
            val next = _recordings.value.map { task ->
                if (task.id == id) {
                    val updated = transform(task)
                    if (updated != task) changed = true
                    updated
                } else {
                    task
                }
            }
            if (changed) {
                _recordings.value = next
                AppStorage.saveRecordings(next)
            }
        }
    }
}
