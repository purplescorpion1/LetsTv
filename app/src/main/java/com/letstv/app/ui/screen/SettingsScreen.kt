package com.letstv.app.ui.screen

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.letstv.app.BuildConfig
import com.letstv.app.data.local.AppStorage
import com.letstv.app.data.local.BackupPayload
import com.letstv.app.di.AppModule
import com.letstv.app.ui.theme.TvBackground
import com.letstv.app.ui.theme.TvGreen
import com.letstv.app.ui.util.formatRefreshTime
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onRecordingOptions: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var confirmClear by remember { mutableStateOf(false) }
    var cleared by remember { mutableStateOf(false) }
    var backupBusy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var pendingRestore by remember { mutableStateOf<BackupPayload?>(null) }

    val backupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        backupBusy = true
        statusMessage = null
        scope.launch {
            runCatching { AppModule.backup.exportBackup(uri) }
                .onSuccess { exported ->
                    statusMessage = "Backup saved: ${exported.playlists.size} playlist(s), " +
                        "${exported.epgSources.size} EPG source(s), ${exported.totalChannelCount} channel(s)."
                }
                .onFailure { error ->
                    errorMessage = error.message ?: "Could not export backup."
                }
            backupBusy = false
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        backupBusy = true
        statusMessage = null
        scope.launch {
            runCatching { AppModule.backup.readBackup(uri) }
                .onSuccess { payload ->
                    pendingRestore = payload
                }
                .onFailure { error ->
                    errorMessage = error.message ?: "Could not read backup file."
                }
            backupBusy = false
        }
    }

    Scaffold(
        containerColor = TvBackground,
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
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
            InfoCard(
                title = "LetsTv",
                lines = listOf(
                    "Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    "Android ${android.os.Build.VERSION.RELEASE} · SDK ${android.os.Build.VERSION.SDK_INT}",
                ),
            )

            InfoCard(
                title = "Playback",
                lines = listOf(
                    "HLS · DASH · SmoothStreaming · RTSP · progressive MP4/WebM",
                    "Widevine and ClearKey DRM via inputstream.adaptive properties",
                    "Per-channel referrer, origin and user-agent headers",
                ),
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Recording", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "Choose where recordings are saved, set the padding before and after scheduled programmes, and open the recordings list.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = onRecordingOptions,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Recording options") }
            }

            InfoCard(
                title = "Open-source licences",
                lines = listOf(
                    "LetsTv is licensed under GPL-3.0.",
                    "The full licence and NextLib native-dependency notices are bundled in the app.",
                ),
            )

            InfoCard(
                title = "Storage",
                lines = listOf(
                    "Playlists, channels and guides are stored on this device only.",
                    "Guide programmes live in a local SQLite database; nothing is uploaded anywhere.",
                ),
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Backup & restore", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "Export all app settings, playlists, URLs, EPG sources and file paths to a compressed .zip file, or restore from one.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = { backupLauncher.launch("letstv-backup-${LocalDate.now()}.zip") },
                        enabled = !backupBusy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Back up to zip")
                    }
                    OutlinedButton(
                        onClick = { restoreLauncher.launch(arrayOf("*/*")) },
                        enabled = !backupBusy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Restore from zip")
                    }
                }
                if (backupBusy) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Working on backup…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                statusMessage?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = TvGreen,
                    )
                }
            }

            OutlinedButton(
                onClick = { confirmClear = true },
                enabled = !backupBusy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Clear all library data", color = MaterialTheme.colorScheme.error)
            }

            if (cleared) {
                Text(
                    "Library cleared.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }
    }

    pendingRestore?.let { payload ->
        AlertDialog(
            onDismissRequest = { if (!backupBusy) pendingRestore = null },
            title = { Text("Restore from backup?") },
            text = {
                val createdLabel = if (payload.createdAt > 0L) {
                    "Backup from ${formatRefreshTime(payload.createdAt)}\n"
                } else {
                    ""
                }
                Text(
                    "${createdLabel}${payload.playlists.size} playlist(s), " +
                        "${payload.epgSources.size} EPG source(s), " +
                        "${payload.totalChannelCount} channel(s), and player settings.\n\n" +
                        "This replaces your current playlists, channels, EPG sources, and settings.",
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !backupBusy,
                    onClick = {
                        backupBusy = true
                        scope.launch {
                            runCatching { AppModule.backup.restoreBackup(payload) }
                                .onSuccess {
                                    cleared = false
                                    statusMessage = "Restored ${payload.playlists.size} playlist(s), " +
                                        "${payload.epgSources.size} EPG source(s), and app settings."
                                }
                                .onFailure { error ->
                                    errorMessage = error.message ?: "Could not restore backup."
                                }
                            pendingRestore = null
                            backupBusy = false
                        }
                    },
                ) { Text("Restore") }
            },
            dismissButton = {
                TextButton(
                    enabled = !backupBusy,
                    onClick = { pendingRestore = null },
                ) { Text("Cancel") }
            },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear everything?") },
            text = { Text("Every playlist, channel and guide on this device will be deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    backupBusy = true
                    scope.launch {
                        // Deleting the library removes guide.db, caches and recordings.json; do that
                        // off the main thread so a large guide never freezes the UI.
                        withContext(Dispatchers.IO) {
                            AppModule.epg.cancelActiveRefreshes()
                            AppModule.recordings.resetAll()
                            AppStorage.clearAll()
                            AppModule.epg.notifyLibraryChanged()
                        }
                        backupBusy = false
                        cleared = true
                        statusMessage = null
                    }
                }) { Text("Clear", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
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
private fun InfoCard(title: String, lines: List<String>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        lines.forEach { line ->
            Text(
                line,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Spacer(Modifier.height(1.dp))
}