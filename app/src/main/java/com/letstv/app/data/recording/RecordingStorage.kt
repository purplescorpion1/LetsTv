package com.letstv.app.data.recording

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import com.letstv.app.data.local.RecordingPreferences
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A writable recording destination: a SAF document or a file in the app's recordings folder. */
internal class RecordingOutput(
    val fileName: String,
    val uri: String,
    val extension: String,
    val isAppend: Boolean,
    private val stream: OutputStream,
) : Closeable {

    var bytesWritten: Long = 0L
        private set

    @Synchronized
    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        if (length <= 0) return
        stream.write(bytes, offset, length)
        bytesWritten += length
    }

    fun flush() {
        runCatching { stream.flush() }
    }

    override fun close() {
        runCatching { stream.flush() }
        runCatching { stream.close() }
    }
}

/**
 * Resolves the recording folder and opens output documents.
 *
 * When Settings has a persisted SAF tree, files are created with `DocumentsContract.createDocument`
 * (no extra dependency) and written through a `content://` document URI. Without one, recordings
 * land in the app's external Recordings folder, which needs no runtime permission and stays
 * readable by any gallery/player on the device.
 */
internal object RecordingStorage {

    private val stampFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

    fun defaultDirectory(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: File(context.filesDir, "recordings")
        return File(base, "Recordings").apply { runCatching { mkdirs() } }
    }

    fun locationLabel(context: Context, preferences: RecordingPreferences): String {
        val tree = preferences.locationUri
        if (tree != null) {
            val label = runCatching {
                val uri = Uri.parse(tree)
                val id = DocumentsContract.getTreeDocumentId(uri)
                id.substringAfter(':').ifBlank { id }
            }.getOrNull()
            return if (label.isNullOrBlank()) "Chosen folder" else "Chosen folder · $label"
        }
        return "App folder · ${defaultDirectory(context).absolutePath}"
    }

    fun baseName(channelName: String, title: String?, now: Long): String {
        val stamp = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), ZoneId.systemDefault())
            .format(stampFormat)
        val subject = sanitize(channelName.ifBlank { title ?: "recording" })
        return "${subject}_$stamp"
    }

    fun sanitize(raw: String): String =
        raw.trim()
            .replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_")
            .replace(Regex("""\s+"""), "_")
            .take(60)
            .trim('_', '.')
            .ifBlank { "recording" }

    fun mimeForExtension(extension: String): String = when (extension.lowercase()) {
        "ts" -> "video/mp2t"
        "mp4", "m4s" -> "video/mp4"
        "aac" -> "audio/aac"
        "mp3" -> "audio/mpeg"
        "webm" -> "video/webm"
        else -> "application/octet-stream"
    }

    /**
     * Opens the output for a recording. When [appendUri] names an existing document with the same
     * extension, the stream is opened in append mode so a recording resumed after a service restart
     * keeps the bytes already written. If append is not possible, a fresh file is created instead.
     */
    fun open(
        context: Context,
        preferences: RecordingPreferences,
        baseName: String,
        extension: String,
        appendUri: String? = null,
        appendName: String? = null,
    ): RecordingOutput {
        val resolver = context.contentResolver
        if (appendUri != null) {
            val existingName = appendName ?: "$baseName.$extension"
            if (existingName.endsWith(".$extension", ignoreCase = true)) {
                val resumed = runCatching {
                    val uri = Uri.parse(appendUri)
                    val stream = if (uri.scheme == "file") {
                        val file = File(uri.path ?: throw IOException("bad file uri"))
                        if (!file.exists()) throw IOException("missing file")
                        FileOutputStream(file, true)
                    } else {
                        resolver.openOutputStream(uri, "wa") ?: throw IOException("no append stream")
                    }
                    RecordingOutput(existingName, appendUri, extension, isAppend = true, stream = stream)
                }.getOrNull()
                if (resumed != null) return resumed
            }
        }
        val fileName = "$baseName.$extension"
        val mime = mimeForExtension(extension)
        val tree = preferences.locationUri
        if (tree != null) {
            try {
                val treeUri = Uri.parse(tree)
                val parentId = DocumentsContract.getTreeDocumentId(treeUri)
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
                val created = DocumentsContract.createDocument(resolver, parentUri, mime, fileName)
                    ?: throw IOException("Recording folder refused the new file.")
                val stream = resolver.openOutputStream(created, "w")
                    ?: throw IOException("Could not open the recording file.")
                return RecordingOutput(fileName, created.toString(), extension, isAppend = false, stream = stream)
            } catch (failure: SecurityException) {
                throw IOException("The recording folder is no longer accessible. Pick it again in Settings.")
            }
        }
        val dir = defaultDirectory(context)
        var file = File(dir, fileName)
        var suffix = 2
        while (file.exists()) {
            file = File(dir, "$baseName-$suffix.$extension")
            suffix++
        }
        return RecordingOutput(
            fileName = file.name,
            uri = Uri.fromFile(file).toString(),
            extension = extension,
            isAppend = false,
            stream = FileOutputStream(file, false),
        )
    }

    fun delete(context: Context, uri: String?) {
        if (uri.isNullOrBlank()) return
        runCatching {
            val parsed = Uri.parse(uri)
            if (parsed.scheme == "file") {
                parsed.path?.let { File(it).delete() }
            } else {
                DocumentsContract.deleteDocument(context.contentResolver, parsed)
            }
        }
    }
}
