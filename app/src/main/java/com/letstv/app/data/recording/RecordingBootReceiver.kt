package com.letstv.app.data.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.letstv.app.di.AppModule

/**
 * Re-arms recording alarms after a reboot and lets [AppModule.recordings] resume a recording that
 * was still inside its window when the device restarted.
 */
class RecordingBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        AppModule.init(context.applicationContext)
        AppModule.recordings.initialize()
    }
}
