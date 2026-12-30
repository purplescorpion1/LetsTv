package com.letstv.app.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.letstv.app.data.local.AppStorage
import com.letstv.app.data.local.safeStorageFileId
import com.letstv.app.di.AppModule
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * Channel and programme image cache. Bitmaps live in a small in-memory LRU and persist as raw
 * image bytes under `filesDir/letstv/logo_cache/<playlistId>/`, so channel logos survive restarts
 * and scroll without re-downloading.
 *
 * Every file is owned by the playlist it was shown for. Playlist changes (refresh, URL edit),
 * playlist deletion, EPG refreshes and library clears purge the affected owner directory through
 * the [AppStorage.TvCacheListener] hooks; switching the "Prefer Logos From" setting changes the
 * candidate URL list, which resolves to a different cache key and re-checks the preferred source.
 */
internal object LogoCache : AppStorage.TvCacheListener {

    private const val SHARED_OWNER = "__shared__"
    private const val MAX_MEMORY_ENTRIES = 128
    private const val MAX_LOGO_DIMENSION = 192
    private const val DISK_BUDGET_BYTES = 64L * 1024L * 1024L
    private const val DISK_BUDGET_FILES = 4096
    private const val SWEEP_EVERY_WRITES = 24
    /** Hard ceiling for one logo download; a larger response is rejected before it reaches the heap. */
    private const val MAX_LOGO_BYTES = 2L * 1024L * 1024L
    private const val FETCH_BUFFER_BYTES = 16_384

    private val entries = object : LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?) =
            size > MAX_MEMORY_ENTRIES
    }

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Bitmap?>>()
    private val diskLock = Any()
    private var diskWritesSinceSweep = 0

    @Volatile
    private var listenerRegistered = false

    /** Registers the cache purge hooks once at app start (called from AppModule.init). */
    fun register() {
        ensureRegistered()
    }

    private fun ensureRegistered() {
        if (listenerRegistered) return
        synchronized(this) {
            if (!listenerRegistered) {
                AppStorage.addTvCacheListener(this)
                listenerRegistered = true
            }
        }
    }

    @Synchronized
    private fun memoryGet(key: String): Bitmap? = entries[key]

    @Synchronized
    private fun memoryPut(key: String, value: Bitmap) {
        entries[key] = value
    }

    private fun cacheKey(owner: String?, urls: List<String>): String =
        safeId(owner ?: SHARED_OWNER) + "|" + urls.joinToString("\n")

    /**
     * Loads the first candidate URL that yields a decodable image. [urls] is ordered primary →
     * fallback, so a missing or failing (404) preferred logo transparently falls through to the
     * other source. [owner] is the playlist id the bitmap belongs to.
     */
    suspend fun load(urls: List<String>, owner: String? = null): Bitmap? {
        ensureRegistered()
        val candidates = urls.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct()
        if (candidates.isEmpty()) return null
        val key = cacheKey(owner, candidates)
        memoryGet(key)?.let { return it }
        val pending = CompletableDeferred<Bitmap?>()
        val existing = inFlight.putIfAbsent(key, pending)
        if (existing != null) return existing.await()
        return try {
            val result = withContext(Dispatchers.IO) {
                val file = runCatching { diskFile(owner, key) }.getOrNull()
                if (file != null && file.exists()) {
                    val cached = runCatching { decodeLogo(file.readBytes()) }.getOrNull()
                    if (cached != null) {
                        runCatching { file.setLastModified(System.currentTimeMillis()) }
                        memoryPut(key, cached)
                        return@withContext cached
                    }
                    runCatching { file.delete() }
                }
                for (url in candidates) {
                    val bytes = fetchBytes(url) ?: continue
                    val bitmap = decodeLogo(bytes) ?: continue
                    if (file != null) writeDisk(file, bytes)
                    memoryPut(key, bitmap)
                    return@withContext bitmap
                }
                null
            }
            pending.complete(result)
            result
        } catch (e: CancellationException) {
            pending.complete(null)
            throw e
        } catch (e: Exception) {
            pending.complete(null)
            null
        } finally {
            inFlight.remove(key, pending)
        }
    }

    /**
     * Downloads a logo with a hard byte ceiling. The Content-Type header is deliberately not
     * enforced: plenty of IPTV providers serve valid PNG/JPEG logos as application/octet-stream.
     * The bytes are validated by [decodeLogo] instead; an oversize response is dropped unread past
     * the cap so one bad URL cannot push megabytes through the heap.
     */
    private fun fetchBytes(url: String): ByteArray? = try {
        val request = Request.Builder().url(url).header("User-Agent", "LetsTv/1.0").build()
        AppModule.httpClient().newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body ?: return null
            if (body.contentLength() > MAX_LOGO_BYTES) return null
            val source = body.source()
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(FETCH_BUFFER_BYTES)
            var total = 0L
            while (true) {
                val read = source.read(buffer)
                if (read <= 0) break
                total += read
                if (total > MAX_LOGO_BYTES) return null
                out.write(buffer, 0, read)
            }
            if (total == 0L) null else out.toByteArray()
        }
    } catch (e: Exception) {
        null
    }

    private fun ownerDir(owner: String?): File =
        File(AppStorage.logoCacheDirectory(), safeId(owner ?: SHARED_OWNER))

    private fun diskFile(owner: String?, key: String): File =
        File(ownerDir(owner), sha256(key) + ".img")

    /**
     * Decodes a logo at a bounded resolution: logos are displayed at ≤ 82dp, so huge provider
     * images are downsampled before they enter the in-memory LRU (keeps RAM predictable).
     */
    private fun decodeLogo(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        if (maxDim <= 0) return null
        var sample = 1
        while (maxDim / (sample * 2) >= MAX_LOGO_DIMENSION) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun writeDisk(file: File, bytes: ByteArray) {
        synchronized(diskLock) {
            runCatching {
                val dir = file.parentFile ?: return
                if (!dir.exists() && !dir.mkdirs()) return
                val tmp = File(dir, file.name + ".tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(file)) {
                    file.delete()
                    if (!tmp.renameTo(file)) tmp.delete()
                }
            }
            diskWritesSinceSweep++
            if (diskWritesSinceSweep >= SWEEP_EVERY_WRITES) {
                diskWritesSinceSweep = 0
                enforceDiskBudgetLocked()
            }
        }
    }

    /** Caps the persistent logo cache by total bytes and file count, evicting oldest files. */
    private fun enforceDiskBudgetLocked() {
        runCatching {
            val root = AppStorage.logoCacheDirectory()
            if (!root.exists()) return
            val files = ArrayList<File>()
            var totalBytes = 0L
            root.listFiles()?.forEach { entry ->
                if (entry.isDirectory) {
                    entry.listFiles()?.forEach { file ->
                        if (file.isFile) {
                            files.add(file)
                            totalBytes += file.length()
                        }
                    }
                } else if (entry.name.endsWith(".tmp")) {
                    entry.delete()
                }
            }
            if (files.size <= DISK_BUDGET_FILES && totalBytes <= DISK_BUDGET_BYTES) return
            files.sortBy { it.lastModified() }
            var remainingFiles = files.size
            var remainingBytes = totalBytes
            for (file in files) {
                if (remainingFiles <= DISK_BUDGET_FILES && remainingBytes <= DISK_BUDGET_BYTES) break
                val length = file.length()
                if (file.delete()) {
                    remainingFiles--
                    remainingBytes -= length
                }
            }
            root.listFiles()?.forEach { dir ->
                if (dir.isDirectory && dir.listFiles().isNullOrEmpty()) dir.delete()
            }
        }
    }

    private fun purgeOwner(playlistId: String) {
        val dirName = safeId(playlistId)
        val prefix = "$dirName|"
        synchronized(this) {
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().key.startsWith(prefix)) iterator.remove()
            }
        }
        val dir = runCatching {
            File(AppStorage.logoCacheDirectory(), dirName)
        }.getOrNull() ?: return
        synchronized(diskLock) {
            if (dir.exists()) dir.deleteRecursively()
        }
    }

    /** Deletes cached logo directories whose playlist no longer exists. */
    fun pruneOrphans(validPlaylistIds: Set<String>) {
        val root = runCatching { AppStorage.logoCacheDirectory() }.getOrNull() ?: return
        if (!root.exists()) return
        val validNames = validPlaylistIds.map(::safeId).toSet() + safeId(SHARED_OWNER)
        synchronized(diskLock) {
            root.listFiles()?.forEach { entry ->
                if (entry.name !in validNames) entry.deleteRecursively()
            }
        }
    }

    private fun clearMemoryAndDisk() {
        synchronized(this) { entries.clear() }
        val root = runCatching { AppStorage.logoCacheDirectory() }.getOrNull() ?: return
        synchronized(diskLock) {
            if (root.exists()) root.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    override fun onPlaylistChanged(playlistId: String) = purgeOwner(playlistId)

    override fun onPlaylistStateChanged(playlistId: String) = Unit

    override fun onPlaylistDeleted(playlistId: String) = purgeOwner(playlistId)

    override fun onEpgChanged(playlistIds: Collection<String>) {
        playlistIds.forEach(::purgeOwner)
    }

    override fun onLibraryCleared() = clearMemoryAndDisk()

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun safeId(id: String): String = safeStorageFileId(id).ifBlank { SHARED_OWNER }
}

@Composable
fun rememberRemoteBitmap(
    url: String?,
    fallbackUrl: String? = null,
    owner: String? = null,
): Bitmap? {
    var bitmap by remember(url, fallbackUrl, owner) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(url, fallbackUrl, owner) {
        val candidates = listOfNotNull(url, fallbackUrl).filter { it.isNotBlank() }
        bitmap = if (candidates.isEmpty()) null else LogoCache.load(candidates, owner)
    }
    return bitmap
}

/**
 * Channel logo tile. [url] is tried first and [fallbackUrl] when it is missing or fails to load;
 * [cacheOwner] names the playlist that owns the cached bitmap. [transparent] drops the rounded
 * background tile and padding so the logo floats directly on the surface (Android TV layout).
 */
@Composable
fun ChannelLogo(
    url: String?,
    label: String,
    size: Dp = 40.dp,
    modifier: Modifier = Modifier,
    fallbackUrl: String? = null,
    cacheOwner: String? = null,
    transparent: Boolean = false,
) {
    var bitmap by remember(url, fallbackUrl, cacheOwner) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(url, fallbackUrl, cacheOwner) {
        val candidates = listOfNotNull(url, fallbackUrl).filter { it.isNotBlank() }
        bitmap = if (candidates.isEmpty()) null else LogoCache.load(candidates, cacheOwner)
    }

    val shape = RoundedCornerShape(size * 0.22f)
    val container = if (transparent) {
        modifier.size(size)
    } else {
        modifier
            .size(size)
            .background(shape = shape, color = MaterialTheme.colorScheme.surfaceContainerHighest)
    }
    Box(
        modifier = container,
        contentAlignment = Alignment.Center,
    ) {
        val current = bitmap
        if (current != null) {
            // Logos have wildly different aspect ratios. Fit keeps the complete artwork visible;
            // Crop used to magnify square logos until their edges disappeared.
            Image(
                bitmap = current.asImageBitmap(),
                contentDescription = label,
                contentScale = ContentScale.Fit,
                modifier = if (transparent) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier
                        .fillMaxSize()
                        .padding(size * 0.05f)
                },
            )
        } else {
            Text(
                text = initials(label),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
                fontSize = (size.value * 0.34f).sp,
            )
        }
    }
}

private fun initials(label: String): String {
    val words = label.trim().split(' ', '-', '_').filter { it.isNotBlank() }
    return when {
        words.isEmpty() -> "?"
        words.size == 1 -> words[0].take(2).uppercase()
        else -> (words[0].take(1) + words[1].take(1)).uppercase()
    }
}

/** Deterministic accent per playlist/channel so tiles look intentional, not random. */
fun accentFor(seed: String): Color {
    val palette = listOf(
        Color(0xFF2D7FF9), Color(0xFF22D3EE), Color(0xFF3DD68C), Color(0xFFF5A524),
        Color(0xFFEF4444), Color(0xFFA855F7), Color(0xFFEC4899), Color(0xFF14B8A6),
    )
    val index = (seed.hashCode().toLong() and 0x7fffffff).rem(palette.size).toInt()
    return palette[index]
}
