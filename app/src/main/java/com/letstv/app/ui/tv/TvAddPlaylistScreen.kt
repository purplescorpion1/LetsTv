package com.letstv.app.ui.tv

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.letstv.app.data.local.BackupPayload
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.LogoPreference
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistKind
import com.letstv.app.data.remote.StalkerPortal
import com.letstv.app.data.remote.XtreamCodes
import com.letstv.app.di.AppModule
import com.letstv.app.ui.theme.TvBackground
import com.letstv.app.ui.theme.TvOnSurfaceVariant
import com.letstv.app.ui.theme.TvSurface
import com.letstv.app.ui.util.formatRefreshTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class TvAddMode { M3U, XTREAM, STALKER }

/**
 * Android TV add / modify playlist screen. Same repositories and validation as the mobile
 * [com.letstv.app.ui.screen.AddPlaylistScreen]; laid out for the remote with wide focus targets.
 */
@Composable
fun TvAddPlaylistScreen(
    existing: Playlist?,
    onBack: () -> Unit,
    onSaved: (String) -> Unit,
    onDeleted: (String) -> Unit,
    onManageEpg: (String) -> Unit,
    onRestored: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initialFocus = remember { FocusRequester() }
    val restorePromptFocus = remember { FocusRequester() }

    var mode by remember(existing?.id) {
        mutableStateOf(
            when (existing?.kind) {
                PlaylistKind.XTREAM -> TvAddMode.XTREAM
                PlaylistKind.STALKER -> TvAddMode.STALKER
                else -> TvAddMode.M3U
            },
        )
    }
    var name by remember(existing?.id) { mutableStateOf(existing?.name.orEmpty()) }
    var url by remember(existing?.id) { mutableStateOf(if (existing?.kind == PlaylistKind.M3U) existing.url else "") }
    var epgUrl by remember(existing?.id) { mutableStateOf(existing?.epgUrl.orEmpty()) }
    var isLocal by remember(existing?.id) { mutableStateOf(existing?.isLocal == true) }
    var server by remember(existing?.id) {
        mutableStateOf(existing?.xtreamServer ?: if (existing?.isXtream == true) existing.url else "")
    }
    var username by remember(existing?.id) { mutableStateOf(existing?.xtreamUsername.orEmpty()) }
    var password by remember(existing?.id) { mutableStateOf(existing?.xtreamPassword.orEmpty()) }
    var portal by remember(existing?.id) {
        mutableStateOf(existing?.stalkerServer ?: if (existing?.isStalker == true) existing.url else "")
    }
    var mac by remember(existing?.id) { mutableStateOf(existing?.stalkerMac.orEmpty()) }
    var stalkerUser by remember(existing?.id) { mutableStateOf(existing?.stalkerUsername.orEmpty()) }
    var stalkerPass by remember(existing?.id) { mutableStateOf(existing?.stalkerPassword.orEmpty()) }
    var deviceId by remember(existing?.id) { mutableStateOf(existing?.stalkerDeviceId.orEmpty()) }
    var deviceId2 by remember(existing?.id) { mutableStateOf(existing?.stalkerDeviceId2.orEmpty()) }
    var serial by remember(existing?.id) { mutableStateOf(existing?.stalkerSerial.orEmpty()) }
    var portalEpg by remember(existing?.id) { mutableStateOf(existing?.stalkerEpg ?: true) }
    var logoPreference by remember(existing?.id) {
        mutableStateOf(existing?.logoPreference ?: LogoPreference.PLAYLIST)
    }
    var logoDialogOpen by remember(existing?.id) { mutableStateOf(false) }

    var existingSources by remember { mutableStateOf<List<EpgSource>>(emptyList()) }
    var selectedSourceId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var restoreBusy by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<BackupPayload?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val locked = busy || restoreBusy

    LaunchedEffect(Unit) {
        runCatching { withContext(Dispatchers.IO) { AppModule.epg.allSources() } }
            .onSuccess { existingSources = it }
        runCatching { initialFocus.requestFocus() }
    }

    // When the picked backup lands in the confirmation prompt, bring the remote focus straight
    // onto its Restore button instead of leaving it up in the playlist form.
    LaunchedEffect(pendingRestore) {
        if (pendingRestore != null) {
            delay(60)
            runCatching { restorePromptFocus.requestFocus() }
        }
    }

    fun reloadSources() {
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { AppModule.epg.allSources() } }
                .onSuccess { existingSources = it }
        }
    }

    fun toggleLinkedSource(source: EpgSource) {
        val playlist = existing ?: return
        error = null
        if (source.isLinkedTo(playlist.id)) {
            if (source.playlistIds.size > 1) {
                AppModule.epg.detach(source.id, playlist.id)
                reloadSources()
            } else {
                error = "This is the guide's only playlist - use Manage EPG sources to delete it."
            }
        } else {
            AppModule.epg.attach(source.id, playlist.id)
            reloadSources()
        }
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            url = uri.toString()
            isLocal = true
            if (name.isBlank()) {
                name = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.')
                    ?.replace('_', ' ')?.replace('-', ' ')?.take(40).orEmpty()
            }
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            restoreBusy = true
            error = null
            scope.launch {
                runCatching { AppModule.backup.readBackup(uri) }
                    .onSuccess { payload -> pendingRestore = payload }
                    .onFailure { failure -> error = failure.message ?: "Could not read backup file." }
                restoreBusy = false
            }
        }
    }

    fun restoreFromBackup(payload: BackupPayload) {
        if (locked) return
        restoreBusy = true
        error = null
        scope.launch {
            runCatching { AppModule.backup.restoreBackup(payload) }
                .onSuccess {
                    pendingRestore = null
                    restoreBusy = false
                    Toast.makeText(
                        context,
                        "Restored ${payload.playlists.size} playlist(s), " +
                            "${payload.epgSources.size} EPG source(s), and app settings.",
                        Toast.LENGTH_LONG,
                    ).show()
                    onRestored()
                }
                .onFailure { failure ->
                    pendingRestore = null
                    restoreBusy = false
                    error = failure.message ?: "Could not restore backup."
                }
        }
    }

    fun submit() {
        if (locked) return
        error = null
        when (mode) {
            TvAddMode.M3U -> {
                if (url.isBlank()) {
                    error = "Add a playlist URL or pick a file first"
                    return
                }
                busy = true
                scope.launch {
                    runCatching {
                        if (existing == null) {
                            val reuseId = selectedSourceId
                            val playlist = AppModule.playlists.add(
                                name = name,
                                url = url,
                                isLocal = isLocal,
                                epgUrl = if (reuseId == null) epgUrl.takeIf { it.isNotBlank() } else null,
                            )
                            if (reuseId != null) {
                                withContext(Dispatchers.IO) { AppModule.epg.attach(reuseId, playlist.id) }
                            } else {
                                epgUrl.takeIf { it.isNotBlank() }?.let { guide ->
                                    // Link the guide and download it in the background, so a large
                                    // XMLTV file never keeps "Add playlist" spinning.
                                    runCatching {
                                        withContext(Dispatchers.IO) {
                                            AppModule.epg.addDeferred(
                                                playlistId = playlist.id,
                                                name = "Guide",
                                                url = guide,
                                                isLocal = false,
                                            )
                                        }
                                    }
                                }
                            }
                            playlist.id
                        } else {
                            val changedUrl = url.trim() != existing.url
                            AppModule.playlists.rename(existing, name)
                            if (changedUrl) {
                                val renamed = AppModule.playlists.playlist(existing.id) ?: existing
                                AppModule.playlists.changeUrl(renamed, url)
                                AppModule.playlists.refresh(existing.id)
                            }
                            existing.id
                        }
                    }.onSuccess { id ->
                        busy = false
                        onSaved(id)
                    }.onFailure {
                        busy = false
                        error = it.message ?: "Couldn't load the playlist"
                    }
                }
            }

            TvAddMode.XTREAM -> {
                if (server.isBlank() || username.isBlank() || password.isBlank()) {
                    error = "Add the server address, username and password first"
                    return
                }
                busy = true
                scope.launch {
                    runCatching {
                        if (existing == null) {
                            AppModule.playlists.addXtream(
                                name = name,
                                serverAddress = server,
                                username = username,
                                password = password,
                            ).id
                        } else {
                            // Only a changed login needs a network refresh; a name-only edit saves
                            // immediately and never fails because the provider is unreachable.
                            val normalizedServer = XtreamCodes.normalizeServer(server)
                            val normalizedUser = username.trim()
                            val normalizedPass = password.trim()
                            val sourceChanged = normalizedServer != (existing.xtreamServer ?: existing.url) ||
                                normalizedUser != existing.xtreamUsername.orEmpty() ||
                                normalizedPass != existing.xtreamPassword.orEmpty()
                            AppModule.playlists.rename(existing, name)
                            if (sourceChanged) {
                                val renamed = AppModule.playlists.playlist(existing.id) ?: existing
                                AppModule.playlists.changeXtream(
                                    renamed,
                                    normalizedServer,
                                    normalizedUser,
                                    normalizedPass,
                                )
                                AppModule.playlists.refresh(existing.id)
                            }
                            existing.id
                        }
                    }.onSuccess { id ->
                        busy = false
                        onSaved(id)
                    }.onFailure {
                        busy = false
                        error = it.message ?: "Couldn't load the Xtream account"
                    }
                }
            }

            TvAddMode.STALKER -> {
                if (portal.isBlank() || mac.isBlank()) {
                    error = "Add the portal address and MAC address first"
                    return
                }
                busy = true
                scope.launch {
                    runCatching {
                        if (existing == null) {
                            AppModule.playlists.addStalker(
                                name = name,
                                portal = portal,
                                mac = mac,
                                username = stalkerUser,
                                password = stalkerPass,
                                deviceId = deviceId,
                                deviceId2 = deviceId2,
                                serial = serial,
                                includeEpg = portalEpg,
                            ).id
                        } else {
                            val root = StalkerPortal.normalizePortal(portal)
                            val normalizedMac = StalkerPortal.normalizeMac(mac)
                            val normalizedUser = stalkerUser.trim().takeIf { it.isNotEmpty() }
                            val normalizedPass = stalkerPass.trim().takeIf { it.isNotEmpty() }
                            val normalizedDeviceId = deviceId.trim().takeIf { it.isNotEmpty() }
                            val normalizedDeviceId2 = deviceId2.trim().takeIf { it.isNotEmpty() }
                            val normalizedSerial = serial.trim().takeIf { it.isNotEmpty() }
                            val identityChanged = root != (existing.stalkerServer ?: existing.url) ||
                                normalizedMac != existing.stalkerMac.orEmpty() ||
                                normalizedUser != existing.stalkerUsername ||
                                normalizedPass != existing.stalkerPassword ||
                                normalizedDeviceId != existing.stalkerDeviceId ||
                                normalizedDeviceId2 != existing.stalkerDeviceId2 ||
                                normalizedSerial != existing.stalkerSerial
                            val epgChanged = portalEpg != existing.stalkerEpg
                            AppModule.playlists.rename(existing, name)
                            if (identityChanged || epgChanged) {
                                val renamed = AppModule.playlists.playlist(existing.id) ?: existing
                                AppModule.playlists.changeStalker(
                                    playlist = renamed,
                                    portal = portal,
                                    mac = mac,
                                    username = stalkerUser,
                                    password = stalkerPass,
                                    deviceId = deviceId,
                                    deviceId2 = deviceId2,
                                    serial = serial,
                                    includeEpg = portalEpg,
                                )
                                // The portal guide follows the identity; only a changed identity
                                // requires reloading the channel list from the portal.
                                if (identityChanged) AppModule.playlists.refresh(existing.id)
                            }
                            existing.id
                        }
                    }.onSuccess { id ->
                        busy = false
                        onSaved(id)
                    }.onFailure {
                        busy = false
                        error = it.message ?: "Couldn't load the portal"
                    }
                }
            }
        }
    }

    fun refreshExisting() {
        val playlist = existing ?: return
        if (locked) return
        error = null
        busy = true
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { AppModule.playlists.refresh(playlist.id) }
            }.onSuccess {
                busy = false
                Toast.makeText(context, "Playlist refreshed", Toast.LENGTH_SHORT).show()
            }.onFailure { failure ->
                busy = false
                error = failure.message ?: "Couldn't refresh the playlist"
            }
        }
    }

    fun selectLogoPreference(preference: LogoPreference) {
        val playlist = existing ?: return
        logoPreference = preference
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { AppModule.playlists.setLogoPreference(playlist.id, preference) }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TvBackground)
            .padding(horizontal = 30.dp, vertical = 20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = if (existing == null) "Add playlist" else "Modify playlist",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (existing == null) {
                        "M3U link or file, Xtream Codes account, or Stalker portal."
                    } else {
                        "${existing.name} · edit the details and refresh the channel list."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = TvOnSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(12.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            TvAddMode.entries.forEach { item ->
                val label = when (item) {
                    TvAddMode.M3U -> "M3U"
                    TvAddMode.XTREAM -> "Xtream"
                    TvAddMode.STALKER -> "Stalker"
                }
                TvButton(
                    text = label,
                    onClick = {
                        if (!locked && existing == null && mode != item) {
                            mode = item
                            error = null
                        }
                    },
                    enabled = existing == null || mode == item,
                    primary = mode == item,
                    modifier = if (item == TvAddMode.M3U) Modifier.focusRequester(initialFocus) else Modifier,
                )
            }
            Spacer(Modifier.width(6.dp))
            TvButton(
                text = "Restore from backup",
                onClick = { if (!locked) restoreLauncher.launch(arrayOf("*/*")) },
                enabled = !locked,
                primary = false,
            )
        }

        Spacer(Modifier.height(12.dp))

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (mode) {
                TvAddMode.M3U -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvField("Name", name, { name = it }, Modifier.weight(1f), placeholder = "My IPTV")
                        TvField(
                            label = if (isLocal) "File URI" else "Playlist URL",
                            value = url,
                            onChange = {
                                url = it
                                if (!it.startsWith("content://")) isLocal = false
                            },
                            modifier = Modifier.weight(1f),
                            placeholder = "https://example.com/playlist.m3u",
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        TvButton(
                            text = "Pick playlist file…",
                            onClick = { filePicker.launch(arrayOf("*/*")) },
                            enabled = !locked,
                            primary = false,
                            compact = true,
                        )
                        if (existing != null) {
                            TvButton(
                                text = "Manage EPG sources",
                                onClick = { onManageEpg(existing.id) },
                                enabled = !locked,
                                primary = false,
                                compact = true,
                            )
                        }
                    }
                    if (existing == null && existingSources.isNotEmpty()) {
                        Text(
                            text = "Guide · reuse an existing EPG source",
                            style = MaterialTheme.typography.labelMedium,
                            color = TvOnSurfaceVariant,
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            item(key = "new") {
                                TvButton(
                                    text = "New guide",
                                    onClick = { selectedSourceId = null },
                                    primary = selectedSourceId == null,
                                    compact = true,
                                )
                            }
                            items(existingSources, key = { it.id }) { source ->
                                TvButton(
                                    text = source.name,
                                    onClick = { selectedSourceId = source.id },
                                    primary = selectedSourceId == source.id,
                                    compact = true,
                                )
                            }
                        }
                    }
                    if (existing == null && selectedSourceId == null) {
                        TvField(
                            label = "EPG URL (optional)",
                            value = epgUrl,
                            onChange = { epgUrl = it },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = "https://example.com/guide.xml.gz",
                        )
                    }
                }

                TvAddMode.XTREAM -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvField("Name (optional)", name, { name = it }, Modifier.weight(1f), placeholder = "My Xtream")
                        TvField("Server address", server, { server = it }, Modifier.weight(1f), placeholder = "http://example.com:8080")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvField("Username", username, { username = it }, Modifier.weight(1f))
                        TvField("Password", password, { password = it }, Modifier.weight(1f), password = true)
                    }
                    Text(
                        text = "The Xtream live channels and EPG are fetched and linked automatically.",
                        style = MaterialTheme.typography.labelMedium,
                        color = TvOnSurfaceVariant,
                    )
                }

                TvAddMode.STALKER -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvField("Name (optional)", name, { name = it }, Modifier.weight(1f), placeholder = "My portal")
                        TvField("Portal address", portal, { portal = it }, Modifier.weight(1f), placeholder = "http://example.com:8080/c/")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvField("MAC address", mac, { mac = it }, Modifier.weight(1f), placeholder = "00:1A:79:12:34:56")
                        TvField("Username (optional)", stalkerUser, { stalkerUser = it }, Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvField("Password (optional)", stalkerPass, { stalkerPass = it }, Modifier.weight(1f), password = true)
                        TvField("Device ID (optional)", deviceId, { deviceId = it }, Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvField("Device ID 2 (optional)", deviceId2, { deviceId2 = it }, Modifier.weight(1f))
                        TvField("Serial number (optional)", serial, { serial = it }, Modifier.weight(1f))
                    }
                    TvButton(
                        text = if (portalEpg) "Portal EPG: On" else "Portal EPG: Off",
                        onClick = { portalEpg = !portalEpg },
                        enabled = !locked,
                        primary = false,
                        compact = true,
                    )
                    Text(
                        text = "Serial and device ids are optional — blank values derive from the MAC address.",
                        style = MaterialTheme.typography.labelMedium,
                        color = TvOnSurfaceVariant,
                    )
                }
            }

            if (existing != null && existingSources.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Linked EPG sources",
                    style = MaterialTheme.typography.labelMedium,
                    color = TvOnSurfaceVariant,
                )
                val linkable = existingSources.filterNot { it.isStalker }
                if (linkable.isEmpty()) {
                    Text(
                        text = "No XMLTV guide sources yet - use Manage EPG sources to add one.",
                        style = MaterialTheme.typography.labelMedium,
                        color = TvOnSurfaceVariant,
                    )
                } else {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(linkable, key = { it.id }) { source ->
                            val linked = source.isLinkedTo(existing.id)
                            TvButton(
                                text = if (linked) "Linked - ${source.name}" else "Link - ${source.name}",
                                onClick = { toggleLinkedSource(source) },
                                enabled = !locked,
                                primary = linked,
                                compact = true,
                            )
                        }
                    }
                }
            }

            error?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        if (busy || restoreBusy) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.width(20.dp).height(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text(
                    text = if (restoreBusy) "Restoring backup…" else "Working…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TvOnSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
        }

        pendingRestore?.let { payload ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(TvSurface)
                    .border(1.dp, MaterialTheme.colorScheme.secondary, RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val createdLabel = if (payload.createdAt > 0L) {
                    "Backup from ${formatRefreshTime(payload.createdAt)}. "
                } else ""
                Text(
                    text = "${createdLabel}Restore ${payload.playlists.size} playlist(s), " +
                        "${payload.epgSources.size} EPG source(s), ${payload.totalChannelCount} channel(s)? " +
                        "This replaces current playlists, channels, guides and settings.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                TvButton(
                    text = "Restore",
                    onClick = { restoreFromBackup(payload) },
                    modifier = Modifier.focusRequester(restorePromptFocus),
                    enabled = !locked,
                    compact = true,
                )
                Spacer(Modifier.width(8.dp))
                TvButton(
                    text = "Cancel",
                    onClick = { pendingRestore = null },
                    enabled = !locked,
                    primary = false,
                    compact = true,
                )
            }
            Spacer(Modifier.height(8.dp))
        }

        if (confirmDelete && existing != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(TvSurface)
                    .border(1.dp, MaterialTheme.colorScheme.error, RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Delete ${existing.name} and its ${existing.channelCount} channels?",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                TvButton(
                    text = "Delete",
                    onClick = {
                        if (!locked) {
                            AppModule.playlists.delete(existing.id)
                            confirmDelete = false
                            onDeleted(existing.id)
                        }
                    },
                    enabled = !locked,
                    primary = false,
                    compact = true,
                )
                Spacer(Modifier.width(8.dp))
                TvButton(
                    text = "Cancel",
                    onClick = { confirmDelete = false },
                    enabled = !locked,
                    primary = false,
                    compact = true,
                )
            }
            Spacer(Modifier.height(8.dp))
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            TvButton(
                text = "Back",
                onClick = onBack,
                enabled = !locked,
                primary = false,
            )
            if (existing != null) {
                TvButton(
                    text = "Delete playlist",
                    onClick = { confirmDelete = true },
                    enabled = !locked,
                    primary = false,
                )
                TvButton(
                    text = "Manage EPG sources",
                    onClick = { onManageEpg(existing.id) },
                    enabled = !locked,
                    primary = false,
                )
                TvButton(
                    text = "Prefer Channel Logos From",
                    onClick = { logoDialogOpen = true },
                    enabled = !locked,
                    primary = false,
                )
                TvButton(
                    text = if (busy) "Refreshing…" else "Refresh playlist",
                    onClick = ::refreshExisting,
                    enabled = !locked,
                    primary = false,
                )
            }
            Spacer(Modifier.weight(1f))
            if (busy) {
                val label = when (mode) {
                    TvAddMode.M3U -> if (existing == null) "Loading channels…" else "Refreshing channels…"
                    TvAddMode.XTREAM -> if (existing == null) "Loading Xtream account…" else "Refreshing channels…"
                    TvAddMode.STALKER -> if (existing == null) "Loading portal…" else "Refreshing channels…"
                }
                Text(label, style = MaterialTheme.typography.bodyMedium, color = TvOnSurfaceVariant)
                Spacer(Modifier.width(10.dp))
            }
            TvButton(
                text = if (existing == null) "Add playlist" else "Save changes",
                onClick = ::submit,
                enabled = !locked,
                primary = true,
            )
        }
    }

    if (logoDialogOpen && existing != null) {
        AlertDialog(
            onDismissRequest = { logoDialogOpen = false },
            title = { Text("Prefer Channel Logos From") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Used for every channel in ${existing.name}. The other source is tried automatically when the preferred logo is missing or fails to load.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TvClickableRow(
                        onClick = { selectLogoPreference(LogoPreference.PLAYLIST) },
                        selected = logoPreference == LogoPreference.PLAYLIST,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "From Playlist",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Playlist logo first, EPG channel logo as fallback",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (logoPreference == LogoPreference.PLAYLIST) {
                            Text(
                                text = "SELECTED",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    TvClickableRow(
                        onClick = { selectLogoPreference(LogoPreference.EPG) },
                        selected = logoPreference == LogoPreference.EPG,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "From EPG",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "EPG channel logo first, playlist logo as fallback",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (logoPreference == LogoPreference.EPG) {
                            Text(
                                text = "SELECTED",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { logoDialogOpen = false }) { Text("Done") }
            },
        )
    }
}

@Composable
private fun TvField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    password: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, fontSize = 13.sp) },
        placeholder = placeholder?.let { { Text(it, fontSize = 13.sp) } },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 14.sp),
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = when {
                password -> KeyboardType.Password
                label.contains("URL", true) || label.contains("address", true) -> KeyboardType.Uri
                else -> KeyboardType.Text
            },
        ),
        modifier = modifier,
    )
}
