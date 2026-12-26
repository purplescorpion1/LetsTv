package com.letstv.app.data.model

/** Lifecycle of a recording task stored on the device. */
enum class RecordingStatus {
    SCHEDULED,
    RECORDING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

/**
 * One scheduled or finished recording.
 *
 * [channel] is a snapshot taken when the recording was scheduled: it carries the URL, request
 * headers and DRM properties, so a background alarm can open the stream without any list screen
 * loaded — and even after the playlist's channel cache has been refreshed. [fileUri] is a
 * `content://` document URI (SAF folder) or a `file://` URI under the app's default recordings
 * folder. [programTitle] is set when the task came from an EPG programme; manual recordings leave
 * it null.
 */
data class RecordingTask(
    val id: String,
    val playlistId: String,
    val channel: Channel,
    val title: String,
    val programTitle: String? = null,
    /** Start time of the EPG programme this task was created from, when it came from the guide. */
    val programStartAt: Long? = null,
    val startAt: Long,
    val stopAt: Long,
    val createdAt: Long = System.currentTimeMillis(),
    val status: RecordingStatus = RecordingStatus.SCHEDULED,
    val fileName: String? = null,
    val fileUri: String? = null,
    val bytesWritten: Long = 0L,
    val error: String? = null,
    val completedAt: Long = 0L,
) {
    val isActive: Boolean
        get() = status == RecordingStatus.SCHEDULED || status == RecordingStatus.RECORDING

    val isFinished: Boolean get() = !isActive
}
