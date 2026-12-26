package com.letstv.app.data.local

import android.content.Context

/**
 * Recording-wide settings that survive screen changes and reboots:
 *  - [locationUri]: a persisted SAF tree URI chosen in Settings; null uses the app's own
 *    Recordings folder under external app storage (no permission needed).
 *  - [padBeforeMinutes] / [padAfterMinutes]: how much lead-in and overrun to capture around an
 *    EPG programme (0–10 minutes, default 2).
 */
class RecordingPreferences(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("letstv_recording", Context.MODE_PRIVATE)

    var locationUri: String?
        get() = prefs.getString(KEY_LOCATION_URI, null)?.takeIf { it.isNotBlank() }
        set(value) {
            val editor = prefs.edit()
            if (value.isNullOrBlank()) editor.remove(KEY_LOCATION_URI) else editor.putString(KEY_LOCATION_URI, value)
            editor.apply()
        }

    var padBeforeMinutes: Int
        get() = prefs.getInt(KEY_PAD_BEFORE, DEFAULT_PAD_MINUTES).coerceIn(MIN_PAD_MINUTES, MAX_PAD_MINUTES)
        set(value) {
            prefs.edit().putInt(KEY_PAD_BEFORE, value.coerceIn(MIN_PAD_MINUTES, MAX_PAD_MINUTES)).apply()
        }

    var padAfterMinutes: Int
        get() = prefs.getInt(KEY_PAD_AFTER, DEFAULT_PAD_MINUTES).coerceIn(MIN_PAD_MINUTES, MAX_PAD_MINUTES)
        set(value) {
            prefs.edit().putInt(KEY_PAD_AFTER, value.coerceIn(MIN_PAD_MINUTES, MAX_PAD_MINUTES)).apply()
        }

    companion object {
        const val DEFAULT_PAD_MINUTES = 2
        const val MIN_PAD_MINUTES = 0
        const val MAX_PAD_MINUTES = 10
        private const val KEY_LOCATION_URI = "location_uri"
        private const val KEY_PAD_BEFORE = "pad_before_minutes"
        private const val KEY_PAD_AFTER = "pad_after_minutes"
    }
}
