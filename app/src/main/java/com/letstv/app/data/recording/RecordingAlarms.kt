package com.letstv.app.data.recording

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.letstv.app.data.model.RecordingStatus
import com.letstv.app.data.model.RecordingTask

/**
 * Arms exact (or, when the platform withholds exact alarms, idle-tolerant inexact) alarms for
 * scheduled recordings. The alarm only wakes [RecordingService]; the service reconciles the
 * persisted task list, so a stale alarm is harmless and a missed one is corrected on the next
 * app start or boot.
 *
 * Exact-alarm availability by Android version:
 *  - API 26–30 (Android 8–11, including the NVIDIA SHIELD): exact alarms need no permission and
 *    `canScheduleExactAlarms()` does not exist yet, so it must not be called there.
 *  - API 31–32 (Android 12–12L): `SCHEDULE_EXACT_ALARM` is declared for these versions and is
 *    granted on install; if a user revokes it, the alarm falls back to inexact.
 *  - API 33+: `USE_EXACT_ALARM` is auto-granted (not revocable), so no Alarms & reminders settings
 *    screen is required. [exactAlarmAccess] mirrors the same rules for the settings UI.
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
        // canScheduleExactAlarms() only exists from API 31; calling it on Android 8–11 throws
        // NoSuchMethodError. Those versions always allow exact alarms without a permission.
        val exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            alarmManager.canScheduleExactAlarms()
        try {
            if (exactAllowed) {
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

/** What the current device/Android version lets the app do with exact alarms. */
internal enum class ExactAlarmAccess {
    /** Android 11 and older: exact alarms need no permission at all. */
    NOT_NEEDED,
    /** Exact alarms are allowed right now. */
    GRANTED,
    /** The Alarms & reminders settings screen exists and the user can allow exact alarms. */
    REQUESTABLE,
    /** Exact alarms are withheld and this device exposes no settings screen to grant them. */
    UNAVAILABLE,
}

/**
 * Reads the device's exact-alarm state for the recording settings UI. Handles Android 11 and older
 * (no permission concept), Android 12/12L (special app access), and devices whose TV build has no
 * Alarms & reminders screen at all.
 */
internal fun exactAlarmAccess(context: Context): ExactAlarmAccess {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return ExactAlarmAccess.NOT_NEEDED
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        ?: return ExactAlarmAccess.UNAVAILABLE
    if (alarmManager.canScheduleExactAlarms()) return ExactAlarmAccess.GRANTED
    val request = Intent(
        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
        Uri.parse("package:${context.packageName}"),
    )
    val resolved = runCatching {
        context.packageManager.resolveActivity(request, PackageManager.MATCH_DEFAULT_ONLY)
    }.getOrNull()
    return if (resolved != null) ExactAlarmAccess.REQUESTABLE else ExactAlarmAccess.UNAVAILABLE
}
