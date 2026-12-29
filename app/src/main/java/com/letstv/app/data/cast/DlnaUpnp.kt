package com.letstv.app.data.cast

import java.io.ByteArrayInputStream
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node

/** A UPnP/DLNA MediaRenderer discovered through SSDP and its device description. */
data class DlnaRenderer(
    val id: String,
    val friendlyName: String,
    val manufacturer: String?,
    val modelName: String?,
    val location: String,
    val avTransportControlUrl: String,
    val avTransportServiceType: String,
    val connectionManagerControlUrl: String?,
    val connectionManagerServiceType: String,
    val renderingControlControlUrl: String?,
    val renderingControlServiceType: String,
) {
    /** The subtitle the device chooser shows under the renderer's name. */
    val description: String
        get() {
            val model = listOfNotNull(
                manufacturer?.takeIf { it.isNotBlank() },
                modelName?.takeIf { it.isNotBlank() },
            ).joinToString(" ")
            return if (model.isBlank()) "DLNA" else "$model · DLNA"
        }
}

/** One entry of a renderer's `ConnectionManager.GetProtocolInfo` sink list. */
data class DlnaProtocolEntry(
    val protocol: String,
    val network: String,
    val mimeType: String,
    val additionalInfo: String,
)

/**
 * What the DLNA sender should hand a renderer for an already planned channel.
 *
 * [DlnaDelivery.Progressive] is a byte-relayed resource (MP4, MP3, ...); [DlnaDelivery.Adaptive]
 * is the phone's clear HLS publication of an HLS/DASH/MPEG-TS source; [DlnaDelivery.Smooth] is a
 * SmoothStreaming source that only exists in the original manifest and is remuxed by the phone.
 */
sealed interface DlnaDelivery {
    data class Adaptive(val hlsUrl: String, val audioOnly: Boolean) : DlnaDelivery
    data class Smooth(
        val url: String,
        val manifestHeaders: Map<String, String>,
        val segmentHeaders: Map<String, String>,
        val audioOnly: Boolean,
    ) : DlnaDelivery
    data class Progressive(val url: String, val mimeType: String, val audioOnly: Boolean) : DlnaDelivery
}

/** What `/dlna/ts/<id>` pulls from and turns into a progressive MPEG-TS HTTP stream. */
sealed interface DlnaRelaySource {
    /** An HLS playlist already rewritten and decrypted by [CastOrigin]. */
    data class Hls(val url: String) : DlnaRelaySource

    /** A SmoothStreaming manifest the phone remuxes itself. */
    data class Smooth(
        val url: String,
        val manifestHeaders: Map<String, String>,
        val segmentHeaders: Map<String, String>,
    ) : DlnaRelaySource
}

internal data class DlnaRelaySpec(
    val source: DlnaRelaySource,
    val contentType: String,
)

/** One concrete URL + content type a renderer can be asked to play. */
data class DlnaPlayable(
    val url: String,
    val mimeType: String,
    val seekable: Boolean,
    val audioOnly: Boolean,
    val label: String,
) {
    val upnpClass: String
        get() = if (audioOnly) "object.item.audioItem.musicTrack" else "object.item.videoItem"

    val protocolInfo: String get() = DlnaProtocol.buildResProtocolInfo(mimeType, seekable)
}

/** Pure DLNA/UPnP protocol helpers: protocolInfo parsing, DIDL-Lite, SOAP envelopes. */
object DlnaProtocol {

    const val DEFAULT_TS_MIME = "video/mp2t"
    const val DEFAULT_HLS_MIME = "application/vnd.apple.mpegurl"

    private val HLS_ALIASES = listOf(
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "application/mpegurl",
        "audio/mpegurl",
    )
    private val TS_ALIASES = listOf(
        "video/mp2t",
        "video/vnd.dlna.mpeg-tts",
        "video/mpeg",
    )

    /**
     * Sink content types a renderer may advertise for each canonical MIME the app knows. The
     * renderer's own spelling is sent back: several TVs match their media type strings exactly.
     */
    private val MIME_ALIASES: Map<String, List<String>> = mapOf(
        "application/x-mpegurl" to HLS_ALIASES,
        "application/vnd.apple.mpegurl" to HLS_ALIASES,
        "video/mp2t" to TS_ALIASES,
        "video/mp4" to listOf("video/mp4", "video/x-m4v"),
        "video/webm" to listOf("video/webm"),
        "video/x-matroska" to listOf("video/x-matroska", "video/x-mkv", "video/mkv"),
        "audio/mpeg" to listOf("audio/mpeg", "audio/mp3", "audio/mpeg3"),
        "audio/aac" to listOf("audio/aac", "audio/x-aac", "audio/aacp"),
        "audio/mp4" to listOf("audio/mp4", "audio/x-m4a", "audio/m4a"),
        "audio/webm" to listOf("audio/webm"),
        "audio/flac" to listOf("audio/flac", "audio/x-flac"),
    )

    /**
     * Parses the CSV `Sink` parameter of `ConnectionManager.GetProtocolInfo`:
     * `http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_HP_HD_AAC,...`.
     */
    fun parseProtocolInfo(csv: String?): List<DlnaProtocolEntry> {
        if (csv.isNullOrBlank()) return emptyList()
        return csv.split(',').mapNotNull { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return@mapNotNull null
            val parts = trimmed.split(':', limit = 4)
            if (parts.size < 3) return@mapNotNull null
            val protocol = parts[0].trim()
            if (protocol.isNotEmpty() && !protocol.equals("http-get", ignoreCase = true)) {
                return@mapNotNull null
            }
            val mime = parts[2].trim()
            if (mime.isEmpty() || mime == "*") return@mapNotNull null
            DlnaProtocolEntry(
                protocol = protocol,
                network = parts[1].trim(),
                mimeType = mime,
                additionalInfo = parts.getOrElse(3) { "" },
            )
        }
    }

    /** Picks the renderer's own spelling for [canonicalMime], or the canonical value itself. */
    fun selectSpelling(sink: List<DlnaProtocolEntry>, canonicalMime: String): String {
        val aliases = MIME_ALIASES[canonicalMime.lowercase()] ?: listOf(canonicalMime)
        aliases.forEach { alias ->
            sink.firstOrNull { it.mimeType.equals(alias, ignoreCase = true) }?.let { return it.mimeType }
        }
        return canonicalMime
    }

    /** The HLS content type the renderer advertises, or null when it lists none. */
    fun hlsSpelling(sink: List<DlnaProtocolEntry>): String? = firstMatching(sink, HLS_ALIASES)

    /** The MPEG-TS content type the renderer advertises, or null when it lists none. */
    fun mpegTsSpelling(sink: List<DlnaProtocolEntry>): String? = firstMatching(sink, TS_ALIASES)

    private fun firstMatching(sink: List<DlnaProtocolEntry>, aliases: List<String>): String? {
        aliases.forEach { alias ->
            sink.firstOrNull { it.mimeType.equals(alias, ignoreCase = true) }?.let { return it.mimeType }
        }
        return null
    }

    /**
     * The `res@protocolInfo` value for a DIDL-Lite item. OP=01 marks byte-seekable progressive
     * media; live relays are streaming only (OP=00) with the DLNA streaming flags.
     */
    fun buildResProtocolInfo(mimeType: String, seekable: Boolean): String {
        val op = if (seekable) "01" else "00"
        val flags = if (seekable) "01500000000000000000000000000000" else "01700000000000000000000000000000"
        return "http-get:*:$mimeType:DLNA.ORG_OP=$op;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=$flags"
    }

    /** Escapes text for XML element content and attribute values. */
    fun escapeXml(value: String): String = buildString(value.length + 16) {
        value.forEach { ch ->
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    /**
     * Builds the DIDL-Lite `CurrentURIMetaData` for a renderer. The title and URL are escaped
     * once here; [DlnaSoap.envelope] escapes the whole metadata string again for the SOAP body.
     */
    fun buildDidlLite(title: String, playable: DlnaPlayable): String = buildString {
        append("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" ")
        append("xmlns:dc=\"http://purl.org/dc/elements/1.1/\" ")
        append("xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">")
        append("<item id=\"0\" parentID=\"-1\" restricted=\"1\">")
        append("<dc:title>").append(escapeXml(title.ifBlank { "LetsTv" })).append("</dc:title>")
        append("<upnp:class>").append(playable.upnpClass).append("</upnp:class>")
        append("<res protocolInfo=\"").append(escapeXml(playable.protocolInfo)).append("\">")
        append(escapeXml(playable.url))
        append("</res>")
        append("</item></DIDL-Lite>")
    }
}

/** SOAP 1.1 envelope construction and response parsing for UPnP AVTransport actions. */
object DlnaSoap {

    data class Parsed(
        val values: Map<String, String>,
        val errorCode: Int?,
        val errorDescription: String?,
        val faultString: String? = null,
    ) {
        val isFault: Boolean
            get() = errorCode != null || errorDescription != null || faultString != null
    }

    fun envelope(serviceType: String, action: String, args: List<Pair<String, String>>): String =
        buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
            append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">")
            append("<s:Body>")
            append("<u:").append(action).append(" xmlns:u=\"")
                .append(DlnaProtocol.escapeXml(serviceType)).append("\">")
            args.forEach { (name, value) ->
                append('<').append(name).append('>')
                append(DlnaProtocol.escapeXml(value))
                append("</").append(name).append('>')
            }
            append("</u:").append(action).append(">")
            append("</s:Body></s:Envelope>")
        }

    /**
     * Reads the leaf values of a SOAP response. A UPnP fault carries `errorCode` and
     * `errorDescription` under `<detail><UPnPError>`; a success carries action out-arguments.
     */
    fun parseResponse(xml: String): Parsed {
        val doc = UpnpXml.parse(xml) ?: return Parsed(emptyMap(), null, null)
        val values = LinkedHashMap<String, String>()
        val nodes = doc.getElementsByTagName("*")
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as? Element ?: continue
            val text = directText(element) ?: continue
            values.putIfAbsent(UpnpXml.localName(element), text)
        }
        val errorCode = values["errorCode"]?.toIntOrNull()
        val errorDescription = values["errorDescription"]
        val faultString = values["faultstring"]
        return Parsed(values, errorCode, errorDescription, faultString)
    }

    private fun directText(element: Element): String? {
        val children = element.childNodes
        if (children.length == 0) return null
        val text = StringBuilder()
        for (index in 0 until children.length) {
            when (val child = children.item(index)) {
                is Element -> return null
                is org.w3c.dom.Text -> text.append(child.data)
                else -> if (child.nodeType == Node.TEXT_NODE || child.nodeType == Node.CDATA_SECTION_NODE) {
                    text.append(child.nodeValue.orEmpty())
                }
            }
        }
        val value = text.toString().trim()
        return value.takeIf { it.isNotEmpty() }
    }
}

/** Parses UPnP device descriptions into [DlnaRenderer] control endpoints. */
object UpnpDescriptor {

    fun parse(xml: String, location: String): DlnaRenderer? {
        val doc = UpnpXml.parse(xml) ?: return null
        val root = doc.documentElement ?: return null
        val urlBase = UpnpXml.childText(root, "URLBase")
            ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        val base = urlBase ?: location
        val rootDevice = UpnpXml.childElements(root, "device").firstOrNull()
        val fallbackName = rootDevice?.let { UpnpXml.childText(it, "friendlyName") }?.takeIf { it.isNotBlank() }
        val fallbackManufacturer = rootDevice?.let { UpnpXml.childText(it, "manufacturer") }
        val fallbackModel = rootDevice?.let { UpnpXml.childText(it, "modelName") }
        val fallbackUdn = rootDevice?.let { UpnpXml.childText(it, "UDN") }?.takeIf { it.isNotBlank() }
        val devices = UpnpXml.descendants(root, "device")
        for (device in devices) {
            val services = UpnpXml.childElements(device, "serviceList")
                .flatMap { UpnpXml.childElements(it, "service") }
            val avTransport = services.firstOrNull { service ->
                UpnpXml.childText(service, "serviceType")?.contains("AVTransport", ignoreCase = true) == true
            } ?: continue
            val avControl = UpnpXml.childText(avTransport, "controlURL") ?: continue
            val avControlUrl = resolveUrl(base, avControl) ?: continue
            val avType = UpnpXml.childText(avTransport, "serviceType")
                ?: "urn:schemas-upnp-org:service:AVTransport:1"
            val connectionManager = services.firstOrNull { service ->
                UpnpXml.childText(service, "serviceType")?.contains("ConnectionManager", ignoreCase = true) == true
            }
            val renderingControl = services.firstOrNull { service ->
                UpnpXml.childText(service, "serviceType")?.contains("RenderingControl", ignoreCase = true) == true
            }
            val udn = UpnpXml.childText(device, "UDN")?.takeIf { it.isNotBlank() }
                ?: fallbackUdn
                ?: "dlna:$location"
            val name = UpnpXml.childText(device, "friendlyName")?.takeIf { it.isNotBlank() }
                ?: fallbackName
                ?: "DLNA device"
            return DlnaRenderer(
                id = udn,
                friendlyName = name,
                manufacturer = UpnpXml.childText(device, "manufacturer") ?: fallbackManufacturer,
                modelName = UpnpXml.childText(device, "modelName") ?: fallbackModel,
                location = location,
                avTransportControlUrl = avControlUrl,
                avTransportServiceType = avType,
                connectionManagerControlUrl = connectionManager
                    ?.let { UpnpXml.childText(it, "controlURL") }
                    ?.let { resolveUrl(base, it) },
                connectionManagerServiceType = connectionManager
                    ?.let { UpnpXml.childText(it, "serviceType") }
                    ?: "urn:schemas-upnp-org:service:ConnectionManager:1",
                renderingControlControlUrl = renderingControl
                    ?.let { UpnpXml.childText(it, "controlURL") }
                    ?.let { resolveUrl(base, it) },
                renderingControlServiceType = renderingControl
                    ?.let { UpnpXml.childText(it, "serviceType") }
                    ?: "urn:schemas-upnp-org:service:RenderingControl:1",
            )
        }
        return null
    }

    fun resolveUrl(base: String, reference: String): String? =
        runCatching { URL(URL(base), reference.trim()).toString() }.getOrNull()
}

/** Small DOM helpers shared by the UPnP description and SOAP parsers. */
internal object UpnpXml {

    fun parse(xml: String): Document? = try {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
    } catch (_: Exception) {
        null
    }

    fun localName(element: Element): String = element.tagName.substringAfter(':')

    fun childElements(parent: Element, name: String): List<Element> {
        val result = ArrayList<Element>()
        val children = parent.childNodes
        for (index in 0 until children.length) {
            val child = children.item(index) as? Element ?: continue
            if (localName(child).equals(name, ignoreCase = true)) result.add(child)
        }
        return result
    }

    fun descendants(root: Element, name: String): List<Element> {
        val result = ArrayList<Element>()
        val nodes = root.getElementsByTagName("*")
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as? Element ?: continue
            if (localName(element).equals(name, ignoreCase = true)) result.add(element)
        }
        return result
    }

    fun childText(parent: Element, name: String): String? =
        childElements(parent, name).firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }
}
