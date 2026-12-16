package com.letstv.app.ui.screen

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.letstv.app.data.model.EpgSource
import com.letstv.app.di.AppModule
import com.letstv.app.ui.theme.TvBackground
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class AddMode { M3U, XTREAM }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddPlaylistScreen(
    onBack: () -> Unit,
    onCreated: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var mode by remember { mutableStateOf(AddMode.M3U) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var epgUrl by remember { mutableStateOf("") }
    var isLocal by remember { mutableStateOf(false) }
    var server by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var existingSources by remember { mutableStateOf<List<EpgSource>>(emptyList()) }
    var selectedSourceId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        existingSources = withContext(Dispatchers.IO) { AppModule.epg.allSources() }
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

    Scaffold(
        containerColor = TvBackground,
        topBar = {
            TopAppBar(
                title = { Text("Add playlist") },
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
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                AddMode.entries.forEachIndexed { index, item ->
                    SegmentedButton(
                        selected = mode == item,
                        onClick = {
                            if (!busy && mode != item) {
                                mode = item
                                error = null
                            }
                        },
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = AddMode.entries.size,
                        ),
                        label = {
                            Text(if (item == AddMode.M3U) "M3U / URL" else "Xtream Codes")
                        },
                    )
                }
            }

            when (mode) {
                AddMode.M3U -> {
                    Text(
                        text = "Paste an M3U / M3U8 link, or pick a playlist file from this device.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Name") },
                        placeholder = { Text("My IPTV") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = url,
                        onValueChange = {
                            url = it
                            if (!it.startsWith("content://")) isLocal = false
                        },
                        label = { Text(if (isLocal) "File URI" else "Playlist URL") },
                        placeholder = { Text("https://example.com/playlist.m3u") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedButton(
                        onClick = { filePicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Pick playlist file…")
                    }

                    if (existingSources.isNotEmpty()) {
                        Text(
                            text = "Guide",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = selectedSourceId == null,
                                onClick = { selectedSourceId = null },
                                label = { Text("New guide") },
                            )
                            existingSources.forEach { source ->
                                FilterChip(
                                    selected = selectedSourceId == source.id,
                                    onClick = { selectedSourceId = source.id },
                                    label = {
                                        Text(
                                            text = source.name,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                )
                            }
                        }
                    }

                    val reusedSource = existingSources.firstOrNull { it.id == selectedSourceId }
                    if (reusedSource == null) {
                        OutlinedTextField(
                            value = epgUrl,
                            onValueChange = { epgUrl = it },
                            label = { Text("EPG URL (optional)") },
                            placeholder = { Text("https://example.com/guide.xml.gz") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Text(
                            text = "Reuses “${reusedSource.name}” — ${reusedSource.programCount} programmes already downloaded. Nothing extra to fetch.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                AddMode.XTREAM -> {
                    Text(
                        text = "Sign in with an Xtream Codes account. Its live channels and the Xtream EPG are fetched and linked automatically.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Name (optional)") },
                        placeholder = { Text("My Xtream") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = server,
                        onValueChange = { server = it },
                        label = { Text("Server address") },
                        placeholder = { Text("http://example.com:8080") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Username") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }

            Spacer(Modifier.height(4.dp))

            Button(
                onClick = {
                    when (mode) {
                        AddMode.M3U -> {
                            if (url.isBlank()) {
                                error = "Add a playlist URL or pick a file first"
                                return@Button
                            }
                            busy = true
                            error = null
                            scope.launch {
                                runCatching {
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
                                            runCatching {
                                                AppModule.epg.add(
                                                    playlistId = playlist.id,
                                                    name = "Guide",
                                                    url = guide,
                                                    isLocal = false,
                                                )
                                            }
                                        }
                                    }
                                    playlist.id
                                }.onSuccess { id ->
                                    busy = false
                                    onCreated(id)
                                }.onFailure {
                                    busy = false
                                    error = it.message ?: "Couldn't load the playlist"
                                }
                            }
                        }

                        AddMode.XTREAM -> {
                            if (server.isBlank() || username.isBlank() || password.isBlank()) {
                                error = "Add the server address, username and password first"
                                return@Button
                            }
                            busy = true
                            error = null
                            scope.launch {
                                runCatching {
                                    AppModule.playlists.addXtream(
                                        name = name,
                                        serverAddress = server,
                                        username = username,
                                        password = password,
                                    ).id
                                }.onSuccess { id ->
                                    busy = false
                                    onCreated(id)
                                }.onFailure {
                                    busy = false
                                    error = it.message ?: "Couldn't load the Xtream account"
                                }
                            }
                        }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.size(10.dp))
                    Text(if (mode == AddMode.XTREAM) "Loading Xtream account…" else "Loading channels…")
                } else {
                    Text("Add playlist")
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Supports HLS, DASH, SmoothStreaming, RTSP, MP4 and Widevine/ClearKey DRM.",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
