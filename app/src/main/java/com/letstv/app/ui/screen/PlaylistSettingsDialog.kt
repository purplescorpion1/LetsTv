package com.letstv.app.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.letstv.app.data.model.LogoPreference
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistOrder
import com.letstv.app.di.AppModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
 * Per-playlist settings: group/channel presentation order, hidden groups, and the optional
 * access password. Order choices and group visibility apply immediately. The password is
 * write-only from this dialog — once set, only its existence is shown; changing or removing it
 * requires the current password.
 */
@Composable
internal fun PlaylistSettingsDialog(
    playlist: Playlist,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var groupOrder by remember(playlist.id) { mutableStateOf(playlist.groupOrder) }
    var channelOrder by remember(playlist.id) { mutableStateOf(playlist.channelOrder) }
    var logoPreference by remember(playlist.id) { mutableStateOf(playlist.logoPreference) }
    var hiddenGroups by remember(playlist.id) {
        mutableStateOf(AppModule.playlists.hiddenGroups(playlist.id))
    }
    var showGroupVisibility by remember(playlist.id) { mutableStateOf(false) }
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

                Text("Prefer Logos From", style = MaterialTheme.typography.titleSmall)
                OrderChoiceRow(
                    label = "From Playlist",
                    detail = "Playlist logo first, EPG channel logo as fallback",
                    selected = logoPreference == LogoPreference.PLAYLIST,
                    onClick = {
                        logoPreference = LogoPreference.PLAYLIST
                        AppModule.playlists.setLogoPreference(playlist.id, LogoPreference.PLAYLIST)
                        onChanged()
                    },
                )
                OrderChoiceRow(
                    label = "From EPG",
                    detail = "EPG channel logo first, playlist logo as fallback",
                    selected = logoPreference == LogoPreference.EPG,
                    onClick = {
                        logoPreference = LogoPreference.EPG
                        AppModule.playlists.setLogoPreference(playlist.id, LogoPreference.EPG)
                        onChanged()
                    },
                )

                HorizontalDivider(
                    color = Color.White.copy(alpha = 0.08f),
                    modifier = Modifier.padding(vertical = 4.dp),
                )

                Text("Groups", style = MaterialTheme.typography.titleSmall)
                OutlinedButton(
                    onClick = { showGroupVisibility = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Hide/unhide groups")
                }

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

    if (showGroupVisibility) {
        GroupVisibilityDialog(
            playlistId = playlist.id,
            hiddenGroups = hiddenGroups,
            onHiddenGroupsChange = { hiddenGroups = it },
            onChanged = onChanged,
            onDismiss = { showGroupVisibility = false },
        )
    }
}

/** Checkbox list of every group in the playlist; ticked = visible, unticked = hidden. */
@Composable
private fun GroupVisibilityDialog(
    playlistId: String,
    hiddenGroups: Set<String>,
    onHiddenGroupsChange: (Set<String>) -> Unit,
    onChanged: () -> Unit,
    onDismiss: () -> Unit,
) {
    var groups by remember(playlistId) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(playlistId) {
        groups = withContext(Dispatchers.IO) {
            AppModule.playlists.groups(playlistId)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Hide/unhide groups") },
        text = {
            val loaded = groups
            when {
                loaded == null -> Text(
                    text = "Loading groups…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                loaded.isEmpty() -> Text(
                    text = "This playlist has no groups.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                else -> Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    loaded.forEach { group ->
                        val visible = group !in hiddenGroups
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .toggleable(
                                    value = visible,
                                    role = Role.Checkbox,
                                    onValueChange = { checked ->
                                        val next = if (checked) hiddenGroups - group else hiddenGroups + group
                                        if (next != hiddenGroups) {
                                            onHiddenGroupsChange(next)
                                            AppModule.playlists.setGroupHidden(
                                                playlistId = playlistId,
                                                group = group,
                                                hidden = !checked,
                                            )
                                            onChanged()
                                        }
                                    },
                                )
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = visible, onCheckedChange = null)
                            Text(
                                text = group,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 8.dp),
                            )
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
