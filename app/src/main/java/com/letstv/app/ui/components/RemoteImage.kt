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
import com.letstv.app.di.AppModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap

/**
 * Channel logos straight off the playlist. No image library: a small in-memory LRU plus one
 * OkHttp call per uncached URL keeps the APK lean and the guide scrolling.
 */
private object LogoCache {
    private val entries = object : LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?) = size > 160
    }

    @Synchronized
    fun get(key: String): Bitmap? = entries[key]

    @Synchronized
    fun put(key: String, value: Bitmap) {
        entries[key] = value
    }

    private val inFlight = ConcurrentHashMap<String, Boolean>()

    suspend fun load(url: String): Bitmap? {
        get(url)?.let { return it }
        if (inFlight.putIfAbsent(url, true) != null) return null
        return try {
            withContext(Dispatchers.IO) {
                val request = Request.Builder().url(url).header("User-Agent", "LetsTv/1.0").build()
                AppModule.httpClient().newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    val bytes = response.body?.bytes() ?: return@withContext null
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bitmap != null) put(url, bitmap)
                    bitmap
                }
            }
        } catch (e: Exception) {
            null
        } finally {
            inFlight.remove(url)
        }
    }
}

@Composable
fun rememberRemoteBitmap(url: String?): Bitmap? {
    var bitmap by remember(url) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(url) {
        if (!url.isNullOrBlank()) bitmap = LogoCache.load(url)
    }
    return bitmap
}

@Composable
fun ChannelLogo(
    url: String?,
    label: String,
    size: Dp = 40.dp,
    modifier: Modifier = Modifier,
) {
    var bitmap by remember(url) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(url) {
        if (!url.isNullOrBlank()) {
            bitmap = LogoCache.load(url)
        }
    }

    val shape = RoundedCornerShape(size * 0.22f)
    Box(
        modifier = modifier
            .size(size)
            .background(shape = shape, color = MaterialTheme.colorScheme.surfaceContainerHighest),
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
                modifier = Modifier
                    .fillMaxSize()
                    .padding(size * 0.05f),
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
