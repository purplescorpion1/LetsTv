package com.letstv.app.data.cast

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * SSDP (UPnP discovery) client used to find DLNA MediaRenderers on the local network.
 *
 * Android's Cast router only reports Google Cast devices, so a VIDAA/Hisense or other DLNA-only
 * television never appears there. A plain SSDP `M-SEARCH` for `MediaRenderer` targets returns its
 * device description `LOCATION`, which [UpnpDescriptor] then turns into an AVTransport endpoint.
 */
object SsdpDiscovery {

    private const val MULTICAST_ADDRESS = "239.255.255.250"
    private const val MULTICAST_PORT = 1900
    private const val USER_AGENT = "Android/1.0 UPnP/1.1 LetsTv/2.0"

    val DEFAULT_TARGETS = listOf(
        "urn:schemas-upnp-org:device:MediaRenderer:1",
        "urn:schemas-upnp-org:device:MediaRenderer:2",
        "urn:schemas-upnp-org:device:MediaRenderer:3",
    )

    data class Response(
        val location: String,
        val usn: String?,
        val st: String?,
        val server: String?,
        val remoteAddress: String?,
    )

    /**
     * Sends M-SEARCH probes for [targets] and collects the unicast responses until [timeoutMs]
     * passes. Blocks the calling thread; call it off the main thread. Two passes cover UDP loss
     * without flooding the network.
     */
    fun search(
        targets: List<String> = DEFAULT_TARGETS,
        timeoutMs: Long = 2_500L,
        log: (String) -> Unit = {},
    ): List<Response> {
        val found = LinkedHashMap<String, Response>()
        val targetAddress = InetAddress.getByName(MULTICAST_ADDRESS)
        runCatching {
            DatagramSocket().use { socket ->
                socket.soTimeout = 250
                val deadline = System.currentTimeMillis() + timeoutMs
                var nextSendAt = 0L
                var passes = 0
                while (System.currentTimeMillis() < deadline) {
                    val now = System.currentTimeMillis()
                    if (passes < 2 && now >= nextSendAt) {
                        targets.forEach { target ->
                            val payload = buildQuery(target, mx = 1).toByteArray(Charsets.ISO_8859_1)
                            runCatching {
                                socket.send(DatagramPacket(payload, payload.size, targetAddress, MULTICAST_PORT))
                            }
                        }
                        passes++
                        nextSendAt = now + 1_100L
                    }
                    val buffer = ByteArray(4096)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val text = String(packet.data, 0, packet.length, Charsets.ISO_8859_1)
                    val response = parseResponse(text, packet.address?.hostAddress) ?: continue
                    found.putIfAbsent(response.location, response)
                }
            }
        }.onFailure { failure -> log("ssdp search failed: ${failure.message}") }
        return found.values.toList()
    }

    fun buildQuery(target: String, mx: Int = 1): String = buildString {
        append("M-SEARCH * HTTP/1.1\r\n")
        append("HOST: ").append(MULTICAST_ADDRESS).append(':').append(MULTICAST_PORT).append("\r\n")
        append("MAN: \"ssdp:discover\"\r\n")
        append("MX: ").append(mx).append("\r\n")
        append("ST: ").append(target).append("\r\n")
        append("USER-AGENT: ").append(USER_AGENT).append("\r\n")
        append("\r\n")
    }

    /** Parses one SSDP `HTTP/1.1 200 OK` response; null for anything without a usable LOCATION. */
    fun parseResponse(text: String, remoteAddress: String? = null): Response? {
        val lines = text.lineSequence().map { it.trimEnd('\r') }.toList()
        if (lines.isEmpty()) return null
        val status = lines.first()
        if (!status.startsWith("HTTP/", ignoreCase = true) || !status.contains("200")) return null
        val headers = HashMap<String, String>()
        for (index in 1 until lines.size) {
            val line = lines[index]
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator > 0) {
                headers[line.substring(0, separator).trim().lowercase()] = line.substring(separator + 1).trim()
            }
        }
        val location = headers["location"]
            ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            ?: return null
        return Response(
            location = location,
            usn = headers["usn"],
            st = headers["st"],
            server = headers["server"],
            remoteAddress = remoteAddress,
        )
    }
}
