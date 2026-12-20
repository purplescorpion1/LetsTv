package com.letstv.app.ui.screen

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistOrder
import com.letstv.app.di.AppModule
import com.letstv.app.ui.components.EmptyState
import com.letstv.app.ui.components.accentFor
import com.letstv.app.ui.theme.TvBackground
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onOpenPlaylist: (String) -> Unit,
    onAddPlaylist: () -> Unit,
    onSettings: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var playlists by remember { mutableStateOf(AppModule.playlists.playlists()) }
    var epgCounts by remember { mutableStateOf(emptyMap<String, Int>()) }
    var refreshingId by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var renameTarget by remember { mutableStateOf<Playlist?>(null) }
    var urlTarget by remember { mutableStateOf<Playlist?>(null) }
    var deleteTarget by remember { mutableStateOf<Playlist?>(null) }
    var settingsTarget by remember { mutableStateOf<Playlist?>(null) }
    var unlockTarget by remember { mutableStateOf<Playlist?>(null) }

    fun reload() {
        playlists = AppModule.playlists.playlists()
        epgCounts = playlists.associate { it.id to AppModule.epg.sources(it.id).size }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        reload()
    }

    Scaffold(
        containerColor = TvBackground,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(10.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(MaterialTheme.colorScheme.secondary),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text("LetsTv", style = MaterialTheme.typography.titleLarge)
                            Text(
                                text = "${playlists.size} playlist${if (playlists.size == 1) "" else "s"}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = TvBackground,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                ),
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = onAddPlaylist,
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = Color.White,
            ) {
                Icon(Icons.Default.Add, contentDescription = "Add playlist")
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (playlists.isEmpty()) {
                EmptyState(
                    title = "No playlists yet",
                    message = "Add an M3U link, a local playlist file, an Xtream Codes account or a Stalker portal to start watching.",
                    actionLabel = "Add playlist",
                    onAction = onAddPlaylist,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(playlists, key = { it.id }) { playlist ->
                        PlaylistCard(
                            playlist = playlist,
                            epgCount = epgCounts[playlist.id] ?: 0,
                            refreshing = refreshingId == playlist.id,
                            onClick = {
                                if (playlist.isPasswordProtected) {
                                    unlockTarget = playlist
                                } else {
                                    onOpenPlaylist(playlist.id)
                                }
                            },
                            onRefresh = {
                                if (refreshingId == null) {
                                    refreshingId = playlist.id
                                    scope.launch {
                                        runCatching { AppModule.playlists.refresh(playlist.id) }
                                            .onFailure { error = it.message ?: "Refresh failed" }
                                        refreshingId = null
                                        reload()
                                    }
                                }
                            },
                            onRename = { renameTarget = playlist },
                            onChangeUrl = { urlTarget = playlist },
                            onSettings = { settingsTarget = playlist },
                            onDelete = { deleteTarget = playlist },
                        )
                    }
                }
            }
        }
    }

    renameTarget?.let { target ->
        var value by remember(target.id) { mutableStateOf(target.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename playlist") },
            text = {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = true,
                    label = { Text("Name") },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    AppModule.playlists.rename(target, value)
                    renameTarget = null
                    reload()
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Cancel") } },
        )
    }

    urlTarget?.let { target ->
        if (target.isXtream) {
            XtreamAccountDialog(
                playlist = target,
                onDismiss = { urlTarget = null },
                onSaved = {
                    urlTarget = null
                    reload()
                },
            )
        } else if (target.isStalker) {
            StalkerAccountDialog(
                playlist = target,
                onDismiss = { urlTarget = null },
                onSaved = {
                    urlTarget = null
                    reload()
                },
            )
        } else {
            var value by remember(target.id) { mutableStateOf(target.url) }
            AlertDialog(
                onDismissRequest = { urlTarget = null },
                title = { Text("Change playlist URL") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = value,
                            onValueChange = { value = it },
                            singleLine = true,
                            label = { Text("Playlist URL or file URI") },
                        )
                        Text(
                            text = "The next refresh loads channels from this URL. Cached channels stay available until then.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = value.isNotBlank(),
                        onClick = {
                            AppModule.playlists.changeUrl(target, value)
                            urlTarget = null
                            reload()
                        },
                    ) { Text("Save") }
                },
                dismissButton = { TextButton(onClick = { urlTarget = null }) { Text("Cancel") } },
            )
        }
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete playlist?") },
            text = { Text("${target.name} and its ${target.channelCount} channels will be removed from this device.") },
            confirmButton = {
                TextButton(onClick = {
                    AppModule.playlists.delete(target.id)
                    deleteTarget = null
                    reload()
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Cancel") } },
        )
    }

    settingsTarget?.let { target ->
        PlaylistSettingsDialog(
            playlist = target,
            onDismiss = {
                settingsTarget = null
                reload()
            },
            onChanged = ::reload,
        )
    }

    unlockTarget?.let { target ->
        PlaylistUnlockDialog(
            playlist = target,
            onDismiss = { unlockTarget = null },
            onUnlocked = {
                unlockTarget = null
                onOpenPlaylist(target.id)
            },
        )
    }

    error?.let { message ->
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text("Couldn't refresh") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { error = null }) { Text("OK") } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun PlaylistCard(
    playlist: Playlist,
    epgCount: Int,
    refreshing: Boolean,
    onClick: () -> Unit,
    onRefresh: () -> Unit,
    onRename: () -> Unit,
    onChangeUrl: () -> Unit,
    onSettings: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val accent = accentFor(playlist.id)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surface)
            .combinedClickable(onClick = onClick, onLongClick = onRefresh)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(54.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(accent.copy(alpha = 0.18f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = initials(playlist.name),
                color = accent,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
        }

        Spacer(Modifier.width(12.dp))

        Column(Modifier.weight(1f)) {
            Text(
                text = playlist.name,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = buildString {
                    append("${playlist.channelCount} channels")
                    if (epgCount > 0) append(" · $epgCount EPG")
                    if (playlist.isXtream) append(" · Xtream")
                    if (playlist.isStalker) append(" · Stalker")
                    if (playlist.isLocal) append(" · local file")
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = playlist.url,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
        }

        Box {
            if (refreshing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp).padding(end = 4.dp),
                    strokeWidth = 2.dp,
                )
            } else {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "Playlist actions")
                }
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text("Refresh") },
                    leadingIcon = { Icon(Icons.Default.Refresh, contentDescription = null) },
                    onClick = { menuOpen = false; onRefresh() },
                )
                DropdownMenuItem(
                    text = { Text("Rename") },
                    onClick = { menuOpen = false; onRename() },
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            when {
                                playlist.isXtream -> "Xtream account"
                                playlist.isStalker -> "Portal account"
                                else -> "Change URL"
                            },
                        )
                    },
                    leadingIcon = { Icon(Icons.Default.Link, contentDescription = null) },
                    onClick = { menuOpen = false; onChangeUrl() },
                )
                DropdownMenuItem(
                    text = { Text("Playlist settings") },
                    leadingIcon = { Icon(Icons.Default.Settings, contentDescription = null) },
                    onClick = { menuOpen = false; onSettings() },
                )
                DropdownMenuItem(
                    text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                    onClick = { menuOpen = false; onDelete() },
                )
            }
        }
    }
}

@Composable
private fun XtreamAccountDialog(
    playlist: Playlist,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    var server by remember(playlist.id) { mutableStateOf(playlist.xtreamServer ?: playlist.url) }
    var username by remember(playlist.id) { mutableStateOf(playlist.xtreamUsername.orEmpty()) }
    var password by remember(playlist.id) { mutableStateOf(playlist.xtreamPassword.orEmpty()) }
    var error by remember(playlist.id) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Xtream account") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = server,
                    onValueChange = { server = it },
                    singleLine = true,
                    label = { Text("Server address") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    singleLine = true,
                    label = { Text("Username") },
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    label = { Text("Password") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                error?.let {
                    Text(
                        text = it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    text = "The next refresh signs in with these details. The linked Xtream guide URL is updated too.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = server.isNotBlank() && username.isNotBlank() && password.isNotBlank(),
                onClick = {
                    runCatching {
                        AppModule.playlists.changeXtream(playlist, server, username, password)
                    }.onSuccess { onSaved() }
                        .onFailure { error = it.message ?: "Couldn't save the Xtream account" }
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * Edits the portal identity. Changing the MAC or device ids re-reads the portal guide, so the save
 * runs in a coroutine and the dialog stays up with the failure message when the portal refuses it.
 */
@Composable
private fun StalkerAccountDialog(
    playlist: Playlist,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var portal by remember(playlist.id) { mutableStateOf(playlist.stalkerServer ?: playlist.url) }
    var mac by remember(playlist.id) { mutableStateOf(playlist.stalkerMac.orEmpty()) }
    var username by remember(playlist.id) { mutableStateOf(playlist.stalkerUsername.orEmpty()) }
    var password by remember(playlist.id) { mutableStateOf(playlist.stalkerPassword.orEmpty()) }
    var deviceId by remember(playlist.id) { mutableStateOf(playlist.stalkerDeviceId.orEmpty()) }
    var deviceId2 by remember(playlist.id) { mutableStateOf(playlist.stalkerDeviceId2.orEmpty()) }
    var serial by remember(playlist.id) { mutableStateOf(playlist.stalkerSerial.orEmpty()) }
    var portalEpg by remember(playlist.id) { mutableStateOf(playlist.stalkerEpg) }
    var busy by remember(playlist.id) { mutableStateOf(false) }
    var error by remember(playlist.id) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Portal account") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = portal,
                    onValueChange = { portal = it },
                    label = { Text("Portal address") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                OutlinedTextField(
                    value = mac,
                    onValueChange = { mac = it },
                    label = { Text("MAC address") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("Username (optional)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password (optional)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                OutlinedTextField(
                    value = deviceId,
                    onValueChange = { deviceId = it },
                    label = { Text("Device ID (optional)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = deviceId2,
                    onValueChange = { deviceId2 = it },
                    label = { Text("Device ID 2 (optional)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = serial,
                    onValueChange = { serial = it },
                    label = { Text("Serial number (optional)") },
                    singleLine = true,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Portal EPG", style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = "Use the guide the portal publishes over its own API.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = portalEpg,
                        onCheckedChange = { portalEpg = it },
                        enabled = !busy,
                    )
                }
                error?.let {
                    Text(
                        text = it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && portal.isNotBlank() && mac.isNotBlank(),
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        runCatching {
                            AppModule.playlists.changeStalker(
                                playlist = playlist,
                                portal = portal,
                                mac = mac,
                                username = username,
                                password = password,
                                deviceId = deviceId,
                                deviceId2 = deviceId2,
                                serial = serial,
                                includeEpg = portalEpg,
                            )
                        }.onSuccess { onSaved() }
                            .onFailure {
                                busy = false
                                error = it.message ?: "Couldn't save the portal account"
                            }
                    }
                },
            ) { Text(if (busy) "Saving…" else "Save") }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") }
        },
    )
}

private fun initials(name: String): String {
    val words = name.trim().split(' ', '-', '_').filter { it.isNotBlank() }
    return when {
        words.isEmpty() -> "TV"
        words.size == 1 -> words[0].take(2).uppercase()
        else -> (words[0].take(1) + words[1].take(1)).uppercase()
    }
}

private enum class PasswordEditor { NONE, SET, CHANGE, REMOVE }

@Composable
private fun OrderChoiceRow(
    label: String,
    detail: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.padding(start = 8.dp)) {
            Text(text = label, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Per-playlist settings: group/channel presentation order and the optional access password.
 * Order choices apply immediately. The password is write-only from this dialog — once set, only
 * its existence is shown; changing or removing it requires the current password.
 */
@Composable
private fun PlaylistSettingsDialog(
    playlist: Playlist,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var groupOrder by remember(playlist.id) { mutableStateOf(playlist.groupOrder) }
    var channelOrder by remember(playlist.id) { mutableStateOf(playlist.channelOrder) }
    var hasPassword by remember(playlist.id) { mutableStateOf(playlist.isPasswordProtected) }
    var editor by remember(playlist.id) { mutableStateOf(PasswordEditor.NONE) }
    var currentPassword by remember(playlist.id) { mutableStateOf("") }
    var newPassword by remember(playlist.id) { mutableStateOf("") }
    var passwordError by remember(playlist.id) { mutableStateOf<String?>(null) }
    var working by remember(playlist.id) { mutableStateOf(false) }

    fun resetEditor() {
        editor = PasswordEditor.NONE
        currentPassword = ""
        newPassword = ""
        passwordError = null
    }

    fun submitSet() {
        working = true
        passwordError = null
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                AppModule.playlists.setPassword(playlist.id, newPassword)
            }
            working = false
            if (ok) {
                hasPassword = true
                resetEditor()
                onChanged()
            } else {
                passwordError = "Password cannot be empty"
            }
        }
    }

    fun submitChange() {
        working = true
        passwordError = null
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                AppModule.playlists.changePassword(playlist.id, currentPassword, newPassword)
            }
            working = false
            if (ok) {
                hasPassword = true
                resetEditor()
                onChanged()
            } else {
                passwordError = "Current password is incorrect"
            }
        }
    }

    fun submitRemove() {
        working = true
        passwordError = null
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                AppModule.playlists.removePassword(playlist.id, currentPassword)
            }
            working = false
            if (ok) {
                hasPassword = false
                resetEditor()
                onChanged()
            } else {
                passwordError = "Current password is incorrect"
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Playlist settings") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = playlist.name,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                Text(
                    text = "Group display",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = 4.dp),
                )
                OrderChoiceRow(
                    label = "Alphabetically",
                    detail = "Groups sorted A to Z",
                    selected = groupOrder == PlaylistOrder.ALPHABETICAL,
                    onClick = {
                        groupOrder = PlaylistOrder.ALPHABETICAL
                        AppModule.playlists.setGroupOrder(playlist.id, PlaylistOrder.ALPHABETICAL)
                        onChanged()
                    },
                )
                OrderChoiceRow(
                    label = "As Playlist",
                    detail = "Groups in the order the playlist lists them",
                    selected = groupOrder == PlaylistOrder.AS_PLAYLIST,
                    onClick = {
                        groupOrder = PlaylistOrder.AS_PLAYLIST
                        AppModule.playlists.setGroupOrder(playlist.id, PlaylistOrder.AS_PLAYLIST)
                        onChanged()
                    },
                )

                HorizontalDivider(
                    color = Color.White.copy(alpha = 0.08f),
                    modifier = Modifier.padding(vertical = 4.dp),
                )

                Text("Channel display", style = MaterialTheme.typography.titleSmall)
                OrderChoiceRow(
                    label = "Alphabetically",
                    detail = "Channels sorted by name",
                    selected = channelOrder == PlaylistOrder.ALPHABETICAL,
                    onClick = {
                        channelOrder = PlaylistOrder.ALPHABETICAL
                        AppModule.playlists.setChannelOrder(playlist.id, PlaylistOrder.ALPHABETICAL)
                        onChanged()
                    },
                )
                OrderChoiceRow(
                    label = "As Playlist",
                    detail = "Channels in the order the playlist lists them",
                    selected = channelOrder == PlaylistOrder.AS_PLAYLIST,
                    onClick = {
                        channelOrder = PlaylistOrder.AS_PLAYLIST
                        AppModule.playlists.setChannelOrder(playlist.id, PlaylistOrder.AS_PLAYLIST)
                        onChanged()
                    },
                )

                HorizontalDivider(
                    color = Color.White.copy(alpha = 0.08f),
                    modifier = Modifier.padding(vertical = 4.dp),
                )

                Text("Password", style = MaterialTheme.typography.titleSmall)
                if (!hasPassword) {
                    Text(
                        text = "No password set. Opening this playlist does not ask for one.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (editor == PasswordEditor.SET) {
                        PasswordField(
                            label = "New password",
                            value = newPassword,
                            onValueChange = { newPassword = it; passwordError = null },
                        )
                        PasswordError(passwordError)
                        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = ::resetEditor) { Text("Cancel") }
                            TextButton(
                                enabled = newPassword.isNotEmpty() && !working,
                                onClick = ::submitSet,
                            ) { Text(if (working) "Saving…" else "Save password") }
                        }
                    } else {
                        TextButton(
                            onClick = {
                                editor = PasswordEditor.SET
                                newPassword = ""
                                passwordError = null
                            },
                        ) { Text("Set password") }
                    }
                } else {
                    Text(
                        text = "A password is set. It cannot be viewed; enter the current password " +
                            "to change or remove it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    when (editor) {
                        PasswordEditor.CHANGE -> {
                            PasswordField(
                                label = "Current password",
                                value = currentPassword,
                                onValueChange = { currentPassword = it; passwordError = null },
                            )
                            PasswordField(
                                label = "New password",
                                value = newPassword,
                                onValueChange = { newPassword = it; passwordError = null },
                            )
                            PasswordError(passwordError)
                            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                                TextButton(onClick = ::resetEditor) { Text("Cancel") }
                                TextButton(
                                    enabled = currentPassword.isNotEmpty() &&
                                        newPassword.isNotEmpty() &&
                                        !working,
                                    onClick = ::submitChange,
                                ) { Text(if (working) "Saving…" else "Change password") }
                            }
                        }

                        PasswordEditor.REMOVE -> {
                            PasswordField(
                                label = "Current password",
                                value = currentPassword,
                                onValueChange = { currentPassword = it; passwordError = null },
                            )
                            PasswordError(passwordError)
                            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                                TextButton(onClick = ::resetEditor) { Text("Cancel") }
                                TextButton(
                                    enabled = currentPassword.isNotEmpty() && !working,
                                    onClick = ::submitRemove,
                                ) {
                                    Text(
                                        text = if (working) "Removing…" else "Remove password",
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }

                        PasswordEditor.SET, PasswordEditor.NONE -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(
                                    onClick = {
                                        editor = PasswordEditor.CHANGE
                                        currentPassword = ""
                                        newPassword = ""
                                        passwordError = null
                                    },
                                ) { Text("Change password") }
                                TextButton(
                                    onClick = {
                                        editor = PasswordEditor.REMOVE
                                        currentPassword = ""
                                        passwordError = null
                                    },
                                ) { Text("Remove password") }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

/** Masked field for every password entry in these dialogs; nothing is ever shown in the clear. */
@Composable
private fun PasswordField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        label = { Text(label) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Done,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun PasswordError(message: String?) {
    if (message != null) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

/** Gate shown when a password-protected playlist is tapped on the home list. */
@Composable
private fun PlaylistUnlockDialog(
    playlist: Playlist,
    onDismiss: () -> Unit,
    onUnlocked: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var password by remember(playlist.id) { mutableStateOf("") }
    var error by remember(playlist.id) { mutableStateOf<String?>(null) }
    var checking by remember(playlist.id) { mutableStateOf(false) }

    fun submit() {
        checking = true
        error = null
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                AppModule.playlists.verifyPassword(playlist.id, password)
            }
            checking = false
            if (ok) onUnlocked() else error = "Incorrect password"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Enter password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "\"${playlist.name}\" is password protected.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it; error = null },
                    singleLine = true,
                    label = { Text("Password") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Go,
                    ),
                    isError = error != null,
                    supportingText = error?.let { message -> { Text(message) } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = password.isNotEmpty() && !checking,
                onClick = ::submit,
            ) { Text(if (checking) "Checking…" else "Open") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
