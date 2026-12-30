package com.letstv.app.data.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.letstv.app.di.AppModule

/**
 * Re-arms recording alarms after a reboot and lets [AppModule.recordings] resume a recording that
 * was still inside its window when the device restarted.
 *
 * Also listens for [ACTION_EXACT_ALARM_GRANTED]: when the user (or the system) grants the exact
 * alarm permission on Android 12–12L, alarms previously armed as inexact are replaced with exact
 * ones right away. (Revoking deletes exact alarms silently, so the main activity re-arms the
 * pending alarms every time the app returns to the foreground.)
 */
class RecordingBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                AppModule.init(context.applicationContext)
                AppModule.recordings.initialize()
            }

            ACTION_EXACT_ALARM_GRANTED -> {
                AppModule.init(context.applicationContext)
                AppModule.recordings.initialize()
                AppModule.recordings.rescheduleAlarms()
            }
        }
    }

    private companion object {
        /** AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED (API 31+). */
        const val ACTION_EXACT_ALARM_GRANTED =
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
    }
}
