package com.letstv.app.ui.components

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Program
import com.letstv.app.data.model.RecordingStatus
import com.letstv.app.data.model.RecordingTask
import com.letstv.app.data.recording.RecordingPlanner
import com.letstv.app.data.recording.RecordingScheduleOutcome
import com.letstv.app.data.recording.RecordingStorage
import com.letstv.app.di.AppModule
import com.letstv.app.ui.screen.formatBytes
import com.letstv.app.ui.theme.TvLive
import com.letstv.app.ui.theme.TvOnSurfaceVariant
import com.letstv.app.ui.util.formatClock
import com.letstv.app.ui.util.formatDay
import com.letstv.app.ui.util.formatRange
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

internal fun showRecordingOutcome(context: Context, outcome: RecordingScheduleOutcome) {
    val message = when (outcome) {
        is RecordingScheduleOutcome.Scheduled -> {
            val task = outcome.task
            "Recording scheduled: ${task.channel.name} · ${task.title}\n" +
                "${formatDay(task.startAt)} ${formatClock(task.startAt)} – ${formatClock(task.stopAt)}"
        }
        is RecordingScheduleOutcome.Started -> "Recording started: ${outcome.task.channel.name}"
        is RecordingScheduleOutcome.Rejected -> outcome.message
    }
    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
}

/** Asks for POST_NOTIFICATIONS once so the recording foreground notification can be shown. */
@Composable
internal fun rememberNotificationPermissionRequest(): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    return remember(context, launcher) {
        {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                runCatching { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }
            }
        }
    }
}

/** Finds the active recording task created for this programme, if one exists. */
internal fun findActiveProgramTask(
    recordings: List<RecordingTask>,
    playlistId: String,
    channel: Channel,
    program: Program,
): RecordingTask? = recordings.firstOrNull { task ->
    task.isActive && task.playlistId == playlistId && task.channel.id == channel.id &&
        when {
            task.programStartAt != null -> task.programStartAt == program.start
            else -> task.programTitle == program.title &&
                task.startAt <= program.stop && task.stopAt > program.start
        }
}

/**
 * Trailing marker for a guide programme: a red circle while the programme is being recorded and a
 * clock while it is scheduled to record. Nothing renders when the programme has no active task.
 */
@Composable
internal fun RecordingStatusBadge(
    task: RecordingTask?,
    modifier: Modifier = Modifier,
    scheduledTint: Color = TvOnSurfaceVariant,
) {
    when (task?.status) {
        RecordingStatus.RECORDING -> Box(
            modifier = modifier
                .size(9.dp)
                .clip(CircleShape)
                .background(TvLive),
        )

        RecordingStatus.SCHEDULED -> Icon(
            imageVector = Icons.Filled.Schedule,
            contentDescription = "Scheduled to record",
            tint = scheduledTint,
            modifier = modifier.size(13.dp),
        )

        else -> Unit
    }
}

/** Finds the active manual recording task for this channel, if one exists. */
internal fun findActiveManualTask(
    recordings: List<RecordingTask>,
    playlistId: String,
    channel: Channel,
): RecordingTask? = recordings.firstOrNull { task ->
    task.isActive && task.playlistId == playlistId && task.channel.id == channel.id &&
        task.programTitle == null
}

private fun stopRecording(context: Context, task: RecordingTask) {
    AppModule.recordings.stop(task.id)
    val message = if (task.status == RecordingStatus.RECORDING) {
        "Recording stopped — the file is kept."
    } else {
        "Scheduled recording cancelled."
    }
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}

/**
 * Long-press programme menu: records the programme, or stops it when this programme already has
 * an active recording. [onManualRecord] is shown only where a channel's EPG popup does not already
 * carry the manual-record button (the guide grid).
 */
@Composable
internal fun RecordProgramDialog(
    playlistId: String,
    channel: Channel,
    program: Program,
    onDismiss: () -> Unit,
    onManualRecord: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val requestNotifications = rememberNotificationPermissionRequest()
    val now = remember(program) { System.currentTimeMillis() }
    val recordings by AppModule.recordings.recordings.collectAsState()
    val activeTask = remember(recordings, playlistId, channel.id, program.start, program.title, program.stop) {
        findActiveProgramTask(recordings, playlistId, channel, program)
    }
    val window = remember(program, now) {
        RecordingPlanner.programWindow(
            program = program,
            padBeforeMinutes = AppModule.recordingPreferences.padBeforeMinutes,
            padAfterMinutes = AppModule.recordingPreferences.padAfterMinutes,
            now = now,
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(program.title.ifBlank { "Record programme" }) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    channel.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "${formatDay(program.start)} · ${formatRange(program.start, program.stop)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (activeTask != null) {
                    Text(
                        if (activeTask.status == RecordingStatus.RECORDING) {
                            "Recording now · ${formatBytes(activeTask.bytesWritten)}"
                        } else {
                            "Scheduled to record"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "Window ${formatDay(activeTask.startAt)} ${formatClock(activeTask.startAt)} – ${formatClock(activeTask.stopAt)}.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "Stop it here or from the notification.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (window == null) {
                    Text(
                        "This programme has already finished.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text(
                        if (window.startsNow) {
                            "Starts recording immediately and runs until ${formatClock(window.stopAt)}."
                        } else {
                            "Records ${formatDay(window.startAt)} ${formatClock(window.startAt)} – ${formatClock(window.stopAt)}."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "Includes ${AppModule.recordingPreferences.padBeforeMinutes} min before and " +
                            "${AppModule.recordingPreferences.padAfterMinutes} min after.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            if (activeTask != null) {
                TextButton(
                    onClick = {
                        stopRecording(context, activeTask)
                        onDismiss()
                    },
                ) { Text("Stop recording", color = MaterialTheme.colorScheme.error) }
            } else {
                TextButton(
                    enabled = window != null,
                    onClick = {
                        requestNotifications()
                        showRecordingOutcome(
                            context,
                            AppModule.recordings.scheduleProgram(playlistId, channel, program),
                        )
                        onDismiss()
                    },
                ) { Text("Record programme") }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onManualRecord != null) {
                    TextButton(onClick = onManualRecord) { Text("Manual record") }
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

/**
 * Date + start/end time picker for recording a channel manually. When a manual recording is
 * already active for the channel, the same dialog reports it and offers Stop recording.
 */
@Composable
internal fun ManualRecordDialog(
    playlistId: String,
    channel: Channel,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val requestNotifications = rememberNotificationPermissionRequest()
    val recordings by AppModule.recordings.recordings.collectAsState()
    val activeManual = remember(recordings, playlistId, channel.id) {
        findActiveManualTask(recordings, playlistId, channel)
    }
    if (activeManual != null) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Manual recording") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        channel.name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (activeManual.status == RecordingStatus.RECORDING) {
                            "Recording now · ${formatBytes(activeManual.bytesWritten)}"
                        } else {
                            "Scheduled manual recording"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "${formatDay(activeManual.startAt)} ${formatClock(activeManual.startAt)} – ${formatClock(activeManual.stopAt)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        stopRecording(context, activeManual)
                        onDismiss()
                    },
                ) { Text("Stop recording", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        )
        return
    }

    val zone = remember { ZoneId.systemDefault() }
    var date by remember { mutableStateOf(LocalDate.now(zone)) }
    val initialStart = remember { LocalTime.now(zone).withSecond(0).withNano(0) }
    var start by remember { mutableStateOf(initialStart) }
    var end by remember { mutableStateOf(initialStart.plusHours(1)) }
    // Follow the device's 12/24-hour setting in both the label and the time picker dial.
    val hour24 = remember {
        runCatching { android.text.format.DateFormat.is24HourFormat(context) }.getOrDefault(false)
    }
    val timeFormat = remember(hour24) {
        DateTimeFormatter.ofPattern(if (hour24) "HH:mm" else "h:mm a", Locale.getDefault())
    }
    val dateFormat = remember {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(Locale.getDefault())
    }

    val startAt = date.atTime(start).atZone(zone).toInstant().toEpochMilli()
    var stopAt = date.atTime(end).atZone(zone).toInstant().toEpochMilli()
    if (stopAt <= startAt) {
        stopAt = date.plusDays(1).atTime(end).atZone(zone).toInstant().toEpochMilli()
    }
    val now = System.currentTimeMillis()
    val valid = stopAt > now && stopAt > startAt
    val note = when {
        stopAt <= now -> "That end time has already passed."
        startAt <= now -> "Starts immediately and records until ${formatClock(stopAt)}."
        else -> "Records ${formatDay(startAt)} ${formatClock(startAt)} – ${formatClock(stopAt)}."
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Manual record") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    channel.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                RecordFieldRow(
                    label = "Date",
                    value = date.format(dateFormat),
                    onClick = {
                        DatePickerDialog(
                            context,
                            { _, year, month, day -> date = LocalDate.of(year, month + 1, day) },
                            date.year,
                            date.monthValue - 1,
                            date.dayOfMonth,
                        ).show()
                    },
                )
                RecordFieldRow(
                    label = "Start",
                    value = start.format(timeFormat),
                    onClick = {
                        TimePickerDialog(
                            context,
                            { _, hour, minute -> start = LocalTime.of(hour, minute) },
                            start.hour,
                            start.minute,
                            hour24,
                        ).show()
                    },
                )
                RecordFieldRow(
                    label = "End",
                    value = end.format(timeFormat),
                    onClick = {
                        TimePickerDialog(
                            context,
                            { _, hour, minute -> end = LocalTime.of(hour, minute) },
                            end.hour,
                            end.minute,
                            hour24,
                        ).show()
                    },
                )
                Text(
                    note,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (valid) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = {
                    requestNotifications()
                    showRecordingOutcome(
                        context,
                        AppModule.recordings.scheduleManual(playlistId, channel, startAt, stopAt),
                    )
                    onDismiss()
                },
            ) { Text("Record") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun RecordFieldRow(label: String, value: String, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(52.dp))
        OutlinedButton(onClick = onClick, modifier = Modifier.weight(1f)) { Text(value) }
    }
}

/**
 * Resolves a finished recording to a URI another app may read. SAF `content://` documents are
 * handed out directly (the VIEW intent carries a read grant); `file://` paths inside the app's
 * recordings folder go through the app's FileProvider, because Android 7+ rejects raw file:// URIs
 * shared across processes.
 */
private fun recordingPlaybackUri(context: Context, task: RecordingTask): Uri? {
    val raw = task.fileUri?.takeIf { it.isNotBlank() } ?: return null
    val uri = Uri.parse(raw)
    if (uri.scheme != "file") return uri
    val path = uri.path ?: return null
    val file = File(path)
    if (!file.exists()) return null
    return runCatching {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }.getOrNull()
}

/**
 * Opens a finished recording in an external player. Returns false when there is no readable file
 * or no app can handle the intent, so the caller can show a message instead of failing silently.
 */
internal fun playRecording(context: Context, task: RecordingTask): Boolean {
    val uri = recordingPlaybackUri(context, task) ?: return false
    val extension = (task.fileName ?: uri.toString())
        .substringBefore('?')
        .substringAfterLast('.', "")
        .lowercase()
    val mime = RecordingStorage.mimeForExtension(extension)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        clipData = ClipData.newRawUri(task.fileName ?: "recording", uri)
    }
    return runCatching {
        context.startActivity(Intent.createChooser(intent, "Play recording").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
}
