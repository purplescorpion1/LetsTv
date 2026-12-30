package com.letstv.app.ui.screen

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.remote.XtreamCodes
import com.letstv.app.di.AppModule
import com.letstv.app.ui.components.EmptyState
import com.letstv.app.ui.theme.TvAmber
import com.letstv.app.ui.theme.TvBackground
import com.letstv.app.ui.theme.TvGreen
import com.letstv.app.ui.util.formatAgo
import com.letstv.app.ui.util.formatRefreshTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EpgManagerScreen(
    playlistId: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // The guide library is global. Showing every source here makes it possible to inspect and edit
    // an EPG without first attaching it to this playlist. Read on the IO dispatcher: a cold
    // sources cache means parsing sources.json, which must not happen inside composition.
    var sources by remember { mutableStateOf<List<EpgSource>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    val guideRevision by AppModule.epg.guideRevision.collectAsState()
    val sourcesRevision by AppModule.epg.sourcesRevision.collectAsState()
    val refreshingIds by AppModule.epg.refreshingSourceIds.collectAsState()
    var showAdd by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<EpgSource?>(null) }
    var urlTarget by remember { mutableStateOf<EpgSource?>(null) }
    var deleteTarget by remember { mutableStateOf<EpgSource?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingFileUri by remember { mutableStateOf<String?>(null) }
    var refreshingAll by remember { mutableStateOf(false) }

    val attachedCount = sources.count { it.isLinkedTo(playlistId) }

    LaunchedEffect(guideRevision, sourcesRevision) {
        sources = withContext(Dispatchers.IO) { AppModule.epg.allSources() }
        loaded = true
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            pendingFileUri = uri.toString()
        }
    }

    fun reload() {
        scope.launch {
            sources = withContext(Dispatchers.IO) { AppModule.epg.allSources() }
            loaded = true
        }
    }

    fun refreshAllSources() {
        if (refreshingAll || sources.isEmpty()) return
        refreshingAll = true
        scope.launch {
            try {
                val result = AppModule.epg.refreshAll()
                if (result.failures > 0) {
                    error = result.lastError ?: "${result.failures} guide source(s) failed to refresh"
                }
            } finally {
                refreshingAll = false
                reload()
            }
        }
    }

    Scaffold(
        containerColor = TvBackground,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("EPG sources")
                        Text(
                            "${sources.size} source${if (sources.size == 1) "" else "s"} · $attachedCount linked here",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (sources.isNotEmpty()) {
                        TextButton(
                            onClick = { refreshAllSources() },
                            enabled = !refreshingAll,
                        ) {
                            if (refreshingAll) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(6.dp))
                                Text("Refreshing…")
                            } else {
                                Icon(
                                    imageVector = Icons.Filled.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text("Refresh all")
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = TvBackground),
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAdd = true },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = Color.White,
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Add EPG source")
            }
        },
    ) { padding ->
        if (!loaded && sources.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }
        if (sources.isEmpty()) {
            EmptyState(
                title = "No guide data",
                message = "Add an XMLTV file (.xml or .xml.gz) so the guide can show what's on now.",
                actionLabel = "Add EPG source",
                onAction = { showAdd = true },
                modifier = Modifier.fillMaxSize().padding(padding),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp, 4.dp, 16.dp, 96.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(sources, key = { it.id }) { source ->
                    EpgSourceCard(
                        source = source,
                        linkedHere = source.isLinkedTo(playlistId),
                        refreshing = source.id in refreshingIds,
                        onRefresh = {
                            if (source.id !in refreshingIds) {
                                scope.launch {
                                    runCatching { AppModule.epg.refresh(source) }
                                        .onFailure { error = it.message ?: "EPG refresh failed" }
                                    reload()
                                }
                            }
                        },
                        onRename = { renameTarget = source },
                        onChangeUrl = { urlTarget = source },
                        onAttach = {
                            scope.launch {
                                sources = withContext(Dispatchers.IO) {
                                    AppModule.epg.attach(source.id, playlistId)
                                    AppModule.epg.allSources()
                                }
                            }
                        },
                        onDelete = { deleteTarget = source },
                    )
                }
            }
        }
    }

    if (showAdd) {
        var name by remember { mutableStateOf("") }
        var url by remember(pendingFileUri) { mutableStateOf(pendingFileUri ?: "") }
        var adding by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { if (!adding) { showAdd = false; pendingFileUri = null } },
            title = { Text("Add EPG source") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Name") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text("XMLTV URL or file") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                    OutlinedButton(
                        onClick = { filePicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Pick .xml / .xml.gz file…") }
                    if (adding) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("Parsing guide…", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = url.isNotBlank() && !adding,
                    onClick = {
                        adding = true
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    AppModule.epg.add(
                                        playlistId = playlistId,
                                        name = name,
                                        url = url,
                                        isLocal = url.startsWith("content://", ignoreCase = true) ||
                                            url.startsWith("file://", ignoreCase = true),
                                    )
                                }
                            }.onSuccess {
                                showAdd = false
                                pendingFileUri = null
                                reload()
                            }.onFailure {
                                error = it.message ?: "Couldn't load the guide"
                            }
                            adding = false
                        }
                    },
                ) { Text("Add") }
            },
            dismissButton = {
                TextButton(enabled = !adding, onClick = { showAdd = false; pendingFileUri = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    renameTarget?.let { target ->
        var value by remember(target.id) { mutableStateOf(target.name) }
        val sharedCount = target.playlistIds.size
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename EPG source") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = value,
                        onValueChange = { value = it },
                        singleLine = true,
                        label = { Text("Name") },
                    )
                    Text(
                        text = if (sharedCount > 1) {
                            "This EPG is shared by $sharedCount playlists. Saving updates the name for all of them."
                        } else {
                            "The new name is stored with this EPG source."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = value.isNotBlank(),
                    onClick = {
                        renameTarget = null
                        scope.launch {
                            withContext(Dispatchers.IO) { AppModule.epg.rename(target, value) }
                            reload()
                        }
                    },
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Cancel") } },
        )
    }

    urlTarget?.let { target ->
        var value by remember(target.id) { mutableStateOf(target.url) }
        val sharedCount = target.playlistIds.size
        AlertDialog(
            onDismissRequest = { urlTarget = null },
            title = { Text("Change EPG source URL") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = value,
                        onValueChange = { value = it },
                        singleLine = true,
                        label = { Text("EPG source URL or file URI") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                    Text(
                        text = if (sharedCount > 1) {
                            "This EPG is shared by $sharedCount playlists. Saving updates the source URL for all of them; the next refresh uses it everywhere."
                        } else {
                            "The next refresh downloads guide data from this URL. Existing programme data stays available until then."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = value.isNotBlank(),
                    onClick = {
                        urlTarget = null
                        scope.launch {
                            withContext(Dispatchers.IO) { AppModule.epg.changeUrl(target, value) }
                            reload()
                        }
                    },
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { urlTarget = null }) { Text("Cancel") } },
        )
    }

    deleteTarget?.let { target ->
        val attachedHere = target.isLinkedTo(playlistId)
        val otherPlaylists = target.playlistIds.count { it != playlistId }
        val detachOnly = attachedHere && otherPlaylists > 0
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(if (detachOnly) "Remove from this playlist?" else "Delete EPG source?") },
            text = {
                Text(
                    when {
                        detachOnly ->
                            "${target.name} stays in the library for $otherPlaylists other playlist${if (otherPlaylists == 1) "" else "s"}. Nothing is downloaded again."
                        attachedHere ->
                            "${target.name} and its ${target.programCount} programmes will be deleted."
                        otherPlaylists > 0 ->
                            "${target.name} is not linked here but is used by $otherPlaylists other " +
                                "playlist${if (otherPlaylists == 1) "" else "s"}. Deleting it removes " +
                                "their guide too, along with its ${target.programCount} programmes."
                        else ->
                            "${target.name} is not attached to this playlist. It and its ${target.programCount} programmes will be deleted from the guide library."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            if (detachOnly) {
                                AppModule.epg.detach(target.id, playlistId)
                            } else {
                                AppModule.epg.delete(target)
                            }
                        }
                        reload()
                    }
                }) {
                    Text(if (detachOnly) "Detach" else "Remove", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Cancel") } },
        )
    }

    error?.let { message ->
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text("Guide error") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { error = null }) { Text("OK") } },
        )
    }
}

@Composable
private fun EpgSourceCard(
    source: EpgSource,
    linkedHere: Boolean,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onRename: () -> Unit,
    onChangeUrl: () -> Unit,
    onAttach: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(source.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(3.dp))
            Text(
                text = buildString {
                    append("${source.programCount} programmes")
                    append(if (linkedHere) " · linked here" else " · not linked here")
                    if (source.isStalker) append(" · portal guide")
                    if (source.playlistIds.size > 1) {
                        append(" · shared by ${source.playlistIds.size} playlists")
                    }
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (source.lastError != null) TvAmber else TvGreen,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = buildString {
                    append("Last refreshed: ")
                    if (refreshing) {
                        append("Refreshing…")
                    } else {
                        append(formatRefreshTime(source.lastRefresh))
                        if (source.lastRefresh > 0L) {
                            append(" (${formatAgo(source.lastRefresh)})")
                        }
                    }
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            source.lastError?.let {
                Spacer(Modifier.height(2.dp))
                Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error, maxLines = 2)
            }
            Spacer(Modifier.height(3.dp))
            Text(
                XtreamCodes.redact(source.url),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
        }

        Box {
            if (refreshing) {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                }
            } else {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = "EPG actions")
                }
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text("Refresh") },
                    leadingIcon = { Icon(Icons.Filled.Refresh, contentDescription = null) },
                    onClick = { menuOpen = false; onRefresh() },
                )
                DropdownMenuItem(
                    text = { Text("Rename") },
                    leadingIcon = { Icon(Icons.Filled.Edit, contentDescription = null) },
                    onClick = { menuOpen = false; onRename() },
                )
                if (!source.isStalker) {
                    DropdownMenuItem(
                        text = { Text("Change URL") },
                        leadingIcon = { Icon(Icons.Filled.Link, contentDescription = null) },
                        onClick = { menuOpen = false; onChangeUrl() },
                    )
                }
                if (!linkedHere && !source.isStalker) {
                    DropdownMenuItem(
                        text = { Text("Link to this playlist") },
                        leadingIcon = { Icon(Icons.Filled.Link, contentDescription = null) },
                        onClick = { menuOpen = false; onAttach() },
                    )
                }
                DropdownMenuItem(
                    text = {
                        Text(
                            text = if (linkedHere && source.playlistIds.size > 1) {
                                "Remove from this playlist"
                            } else {
                                "Delete EPG source"
                            },
                            color = MaterialTheme.colorScheme.error,
                        )
                    },
                    onClick = { menuOpen = false; onDelete() },
                )
            }
        }
    }
}
