package com.letstv.app.data.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.letstv.app.di.AppModule

/**
 * Receives the start/stop alarms armed by [RecordingAlarms]. It starts the foreground
 * [RecordingService], which reconciles the persisted task list and begins any due recording.
 */
class RecordingAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AppModule.init(context.applicationContext)
        AppModule.recordings.initialize()
        runCatching { RecordingService.sync(context) }
    }
}
