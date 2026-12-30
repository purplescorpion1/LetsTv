package com.letstv.app.ui.screen

import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.letstv.app.data.local.RecordingPreferences
import com.letstv.app.data.model.RecordingStatus
import com.letstv.app.data.model.RecordingTask
import com.letstv.app.data.recording.ExactAlarmAccess
import com.letstv.app.data.recording.RecordingStorage
import com.letstv.app.data.recording.exactAlarmAccess
import com.letstv.app.di.AppModule
import com.letstv.app.ui.components.playRecording
import com.letstv.app.ui.theme.TvBackground
import com.letstv.app.ui.util.formatDay
import com.letstv.app.ui.util.formatRangeCompact
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings → Recording options: storage folder, padding steppers, exact-alarm access and the list entry. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordingSettingsScreen(
    onBack: () -> Unit,
    onShowRecordings: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val preferences = AppModule.recordingPreferences
    var locationLabel by remember { mutableStateOf(RecordingStorage.locationLabel(context, preferences)) }
    var padBefore by remember { mutableStateOf(preferences.padBeforeMinutes) }
    var padAfter by remember { mutableStateOf(preferences.padAfterMinutes) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var alarmAccess by remember { mutableStateOf(exactAlarmAccess(context)) }
    val recordings by AppModule.recordings.recordings.collectAsState()
    val activeCount = recordings.count { it.isActive }

    // Refresh the exact-alarm row whenever the screen returns to the foreground (the user may
    // have just toggled Alarms & reminders in system settings).
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        alarmAccess = exactAlarmAccess(context)
    }

    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val taken = runCatching {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        }.isSuccess
        if (taken) {
            preferences.locationUri = uri.toString()
            locationLabel = RecordingStorage.locationLabel(context, preferences)
        } else {
            errorMessage = "Android did not grant lasting access to that folder. Pick another folder or keep the app folder."
        }
    }

    Scaffold(
        containerColor = TvBackground,
        topBar = {
            TopAppBar(
                title = { Text("Recording options") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = TvBackground),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                "Recordings are saved straight from the stream without playing it. A foreground service keeps them running with the screen off, in the background, or with the app closed.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Recording location", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    locationLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { folderLauncher.launch(null) },
                        modifier = Modifier.weight(1f),
                    ) { Text("Choose folder") }
                    OutlinedButton(
                        enabled = preferences.locationUri != null,
                        onClick = {
                            preferences.locationUri = null
                            locationLabel = RecordingStorage.locationLabel(context, preferences)
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Use app folder") }
                }
            }

            Text(
                "Padding around scheduled programmes",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            PadStepper(
                label = "Record before programme start",
                value = padBefore,
                onChange = {
                    padBefore = it
                    preferences.padBeforeMinutes = it
                },
            )
            PadStepper(
                label = "Record after programme end",
                value = padAfter,
                onChange = {
                    padAfter = it
                    preferences.padAfterMinutes = it
                },
            )

            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("Exact alarms", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        when (alarmAccess) {
                            ExactAlarmAccess.NOT_NEEDED ->
                                "This Android version starts scheduled recordings on time without a permission."
                            ExactAlarmAccess.GRANTED ->
                                "Allowed. Scheduled recordings start on time while the app is closed."
                            ExactAlarmAccess.REQUESTABLE ->
                                "Allow exact alarms so scheduled recordings start on time while the app is closed."
                            ExactAlarmAccess.UNAVAILABLE ->
                                "This device has no Alarms & reminders setting. Scheduled recordings still run, but the system may start them a few minutes late."
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (alarmAccess == ExactAlarmAccess.REQUESTABLE) {
                    TextButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        AndroidSettings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                        Uri.parse("package:${context.packageName}"),
                                    ),
                                )
                            }.onFailure { errorMessage = "Could not open the exact alarm permission screen." }
                        },
                    ) { Text("Open") }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(
                    onClick = onShowRecordings,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (activeCount > 0) "Show recordings ($activeCount active)" else "Show recordings",
                    )
                }
                Text(
                    "See every scheduled recording and every finished file.",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    errorMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { errorMessage = null },
            title = { Text("Something went wrong") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { errorMessage = null }) { Text("OK") } },
        )
    }
}

@Composable
private fun PadStepper(label: String, value: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(
                "$value min",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(
            onClick = { if (value > RecordingPreferences.MIN_PAD_MINUTES) onChange(value - 1) },
            enabled = value > RecordingPreferences.MIN_PAD_MINUTES,
        ) {
            Icon(Icons.Filled.Remove, contentDescription = "One minute less")
        }
        Text(
            "$value",
            modifier = Modifier.width(26.dp),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium,
        )
        IconButton(
            onClick = { if (value < RecordingPreferences.MAX_PAD_MINUTES) onChange(value + 1) },
            enabled = value < RecordingPreferences.MAX_PAD_MINUTES,
        ) {
            Icon(Icons.Filled.Add, contentDescription = "One minute more")
        }
    }
}

/** All scheduled recordings and finished files, with stop/remove actions. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val recordings by AppModule.recordings.recordings.collectAsState()
    val active = recordings.filter { it.isActive }.sortedBy { it.startAt }
    val finished = recordings.filter { it.isFinished }
        .sortedByDescending { if (it.completedAt > 0L) it.completedAt else it.startAt }
    var pendingDelete by remember { mutableStateOf<RecordingTask?>(null) }

    Scaffold(
        containerColor = TvBackground,
        topBar = {
            TopAppBar(
                title = { Text("Recordings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = TvBackground),
            )
        },
    ) { padding ->
        if (active.isEmpty() && finished.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "No recordings yet. Long-press a channel or a programme in the guide to schedule one, or start a manual recording from the channel's guide.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            return@Scaffold
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (active.isNotEmpty()) {
                Text("Active", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                active.forEach { task ->
                    RecordingTaskRow(
                        task = task,
                        onStop = { AppModule.recordings.stop(task.id) },
                        onRemove = null,
                        onPlay = null,
                        onDeleteFile = null,
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
            if (finished.isNotEmpty()) {
                Text("Finished", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                finished.forEach { task ->
                    RecordingTaskRow(
                        task = task,
                        onStop = null,
                        onRemove = { AppModule.recordings.remove(task.id) },
                        onPlay = if (task.status == RecordingStatus.COMPLETED && !task.fileUri.isNullOrBlank()) {
                            {
                                if (!playRecording(context, task)) {
                                    Toast.makeText(
                                        context,
                                        "No app on this device can play that recording.",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                        } else null,
                        onDeleteFile = if (!task.fileUri.isNullOrBlank()) {
                            { pendingDelete = task }
                        } else null,
                    )
                }
            }
        }
    }

    pendingDelete?.let { task ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete recording file?") },
            text = {
                Text(
                    "The file for ${task.channel.name} will be removed from storage and its entry " +
                        "taken off this list. This cannot be undone.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                RecordingStorage.delete(context, task.fileUri)
                            }
                            AppModule.recordings.remove(task.id)
                        }
                    },
                ) { Text("Delete file", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun RecordingTaskRow(
    task: RecordingTask,
    onStop: (() -> Unit)?,
    onRemove: (() -> Unit)?,
    onPlay: (() -> Unit)?,
    onDeleteFile: (() -> Unit)?,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = buildString {
                    append(task.channel.name)
                    val extra = task.programTitle?.takeIf { it.isNotBlank() }
                        ?: task.title.takeIf { it.isNotBlank() && it != task.channel.name }
                    if (extra != null) append(" · ").append(extra)
                },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${formatDay(task.startAt)} ${formatRangeCompact(task.startAt, task.stopAt)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val status = when (task.status) {
                RecordingStatus.SCHEDULED -> "Scheduled"
                RecordingStatus.RECORDING -> "Recording · ${formatBytes(task.bytesWritten)}"
                RecordingStatus.COMPLETED -> buildString {
                    append("Completed")
                    task.fileName?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
                    if (task.bytesWritten > 0L) append(" · ").append(formatBytes(task.bytesWritten))
                }
                RecordingStatus.FAILED -> buildString {
                    append("Failed")
                    task.error?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
                }
                RecordingStatus.CANCELLED -> "Cancelled"
            }
            Text(
                text = status,
                style = MaterialTheme.typography.labelMedium,
                color = when (task.status) {
                    RecordingStatus.FAILED -> MaterialTheme.colorScheme.error
                    RecordingStatus.RECORDING -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (onPlay != null || onDeleteFile != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (onPlay != null) {
                        TextButton(onClick = onPlay) { Text("Play") }
                    }
                    if (onDeleteFile != null) {
                        TextButton(onClick = onDeleteFile) {
                            Text("Delete file", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
        if (onStop != null) {
            TextButton(onClick = onStop) {
                Text(
                    text = if (task.status == RecordingStatus.RECORDING) "Stop" else "Cancel",
                    color = MaterialTheme.colorScheme.error,
                )
            }
        } else if (onRemove != null) {
            TextButton(onClick = onRemove) { Text("Remove") }
        }
    }
}

internal fun formatBytes(bytes: Long): String = when {
    bytes <= 0L -> "0 MB"
    bytes < 1_048_576L -> "${bytes / 1024L} KB"
    bytes < 1_073_741_824L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
    else -> String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0)
}
