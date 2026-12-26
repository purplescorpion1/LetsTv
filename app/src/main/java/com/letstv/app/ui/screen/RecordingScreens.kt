package com.letstv.app.ui.screen

import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.letstv.app.data.local.RecordingPreferences
import com.letstv.app.data.model.RecordingStatus
import com.letstv.app.data.model.RecordingTask
import com.letstv.app.data.recording.RecordingStorage
import com.letstv.app.di.AppModule
import com.letstv.app.ui.theme.TvBackground
import com.letstv.app.ui.util.formatDay
import com.letstv.app.ui.util.formatRangeCompact
import java.util.Locale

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
    val recordings by AppModule.recordings.recordings.collectAsState()
    val activeCount = recordings.count { it.isActive }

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
                        "Allow exact alarms so scheduled recordings start on time while the app is closed.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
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
    val recordings by AppModule.recordings.recordings.collectAsState()
    val active = recordings.filter { it.isActive }.sortedBy { it.startAt }
    val finished = recordings.filter { it.isFinished }
        .sortedByDescending { if (it.completedAt > 0L) it.completedAt else it.startAt }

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
                    )
                }
            }
        }
    }
}

@Composable
private fun RecordingTaskRow(
    task: RecordingTask,
    onStop: (() -> Unit)?,
    onRemove: (() -> Unit)?,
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
