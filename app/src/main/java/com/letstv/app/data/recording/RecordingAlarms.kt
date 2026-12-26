package com.letstv.app.data.recording

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.letstv.app.data.model.RecordingStatus
import com.letstv.app.data.model.RecordingTask

/**
 * Arms exact (or, when the permission is missing, idle-tolerant) alarms for scheduled recordings.
 * The alarm only wakes [RecordingService]; the service reconciles the persisted task list, so a
 * stale alarm is harmless and a missed one is corrected on the next app start or boot.
 */
internal object RecordingAlarms {

    const val ACTION_ALARM = "com.letstv.app.recording.ALARM"
    const val EXTRA_TASK_ID = "taskId"
    private const val START_OFFSET = 0x1000
    private const val STOP_OFFSET = 0x2000

    fun scheduleAll(context: Context, tasks: List<RecordingTask>) {
        val now = System.currentTimeMillis()
        tasks.forEach { task ->
            if (task.status == RecordingStatus.SCHEDULED && task.stopAt > now) {
                if (task.startAt > now) arm(context, task.id, START_OFFSET, task.startAt)
                arm(context, task.id, STOP_OFFSET, task.stopAt)
            }
        }
    }

    fun schedule(context: Context, task: RecordingTask) {
        val now = System.currentTimeMillis()
        if (task.status != RecordingStatus.SCHEDULED || task.stopAt <= now) return
        if (task.startAt > now) arm(context, task.id, START_OFFSET, task.startAt)
        arm(context, task.id, STOP_OFFSET, task.stopAt)
    }

    fun cancel(context: Context, taskId: String) {
        cancelArm(context, taskId, START_OFFSET)
        cancelArm(context, taskId, STOP_OFFSET)
    }

    private fun arm(context: Context, taskId: String, offset: Int, triggerAtMs: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending = pendingIntent(context, taskId, offset) ?: return
        try {
            if (alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pending)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pending)
            }
        } catch (_: SecurityException) {
            runCatching { alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pending) }
        }
    }

    private fun cancelArm(context: Context, taskId: String, offset: Int) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending = PendingIntent.getBroadcast(
            context,
            taskId.hashCode() + offset,
            alarmIntent(context, taskId),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return
        alarmManager.cancel(pending)
        pending.cancel()
    }

    private fun pendingIntent(context: Context, taskId: String, offset: Int): PendingIntent? = runCatching {
        PendingIntent.getBroadcast(
            context,
            taskId.hashCode() + offset,
            alarmIntent(context, taskId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }.getOrNull()

    private fun alarmIntent(context: Context, taskId: String): Intent =
        Intent(context, RecordingAlarmReceiver::class.java).apply {
            action = ACTION_ALARM
            putExtra(EXTRA_TASK_ID, taskId)
        }
}
