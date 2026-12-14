package com.letstv.app.ui.screen

import androidx.media3.common.PlaybackException

/** Converts Media3's low-level exception chain into a short, actionable player message. */
internal object PlaybackErrorFormatter {

    fun describe(error: PlaybackException): String = describe(error.errorCodeName, error)

    internal fun describe(errorCodeName: String, error: Throwable): String {
        val chain = causeChain(error)
        val combined = chain.joinToString("\n") { throwable ->
            buildString {
                append(throwable.javaClass.simpleName)
                throwable.message?.takeIf { it.isNotBlank() }?.let {
                    append(": ")
                    append(it)
                }
            }
        }
        val normalized = combined.lowercase()

        if (hasExplicitSampleAesMarker(normalized)) {
            return "Unsupported Apple FairPlay/SAMPLE-AES encryption. Android Media3 cannot " +
                "decrypt this HLS protection. Use a clear HLS/DASH URL, or a Widevine/ClearKey " +
                "source with its licence URL."
        }
        if (normalized.contains("samplequeuemappingexception") ||
            normalized.contains("unable to bind a sample queue")
        ) {
            return "Media3 could not map this HLS variant to a decodable track. This is commonly " +
                "caused by Apple FairPlay/SAMPLE-AES encryption, which Media3 cannot decrypt. Use " +
                "a clear HLS/DASH URL, or a Widevine/ClearKey source with its licence URL."
        }

        return buildString {
            append(errorCodeName)
            error.message?.takeIf { it.isNotBlank() }?.let {
                append(" — ")
                append(it)
            }
            chain.asSequence()
                .drop(1)
                .mapNotNull { it.message?.takeIf { message -> message.isNotBlank() } }
                .distinct()
                .forEach { detail ->
                    append("\n")
                    append(detail)
                }
        }.take(500)
    }

    private fun hasExplicitSampleAesMarker(normalized: String): Boolean =
        normalized.contains("sample-aes") ||
            normalized.contains("sample aes") ||
            normalized.contains("skd:") ||
            normalized.contains("com.apple.streamingkeydelivery") ||
            normalized.contains("fairplay")

    private fun causeChain(error: Throwable): List<Throwable> {
        val chain = ArrayList<Throwable>()
        var current: Throwable? = error
        while (current != null && chain.size < 8 && chain.none { it === current }) {
            chain += current
            current = current.cause
        }
        return chain
    }
}
