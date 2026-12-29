package com.letstv.app.data.cast

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaUpnpTest {

    @Test
    fun protocolInfoParsingPicksTheRenderersOwnSpellings() {
        val sink = DlnaProtocol.parseProtocolInfo(
            "http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_HP_HD_AAC," +
                "http-get:*:video/vnd.dlna.mpeg-tts:DLNA.ORG_PN=AVC_TS_MP_HD_AAC," +
                "http-get:*:application/x-mpegurl:*," +
                "http-get:*:audio/mpeg:DLNA.ORG_PN=MP3",
        )
        assertEquals(4, sink.size)
        assertEquals("video/vnd.dlna.mpeg-tts", DlnaProtocol.mpegTsSpelling(sink))
        assertEquals("application/x-mpegurl", DlnaProtocol.hlsSpelling(sink))
        assertEquals("video/mp4", DlnaProtocol.selectSpelling(sink, "video/mp4"))
        assertEquals("audio/mpeg", DlnaProtocol.selectSpelling(sink, "audio/mpeg"))
        // An alias the renderer does not list falls back to the canonical spelling.
        assertEquals("video/webm", DlnaProtocol.selectSpelling(sink, "video/webm"))
    }

    @Test
    fun protocolInfoIgnoresNonHttpEntriesAndWildcards() {
        val sink = DlnaProtocol.parseProtocolInfo(
            "rtsp-rtp-udp:*:video/mp4:*,http-get:*:*:*,http-get:*:video/mp2t:*",
        )
        assertEquals(1, sink.size)
        assertEquals("video/mp2t", sink[0].mimeType)
        assertTrue(DlnaProtocol.parseProtocolInfo(null).isEmpty())
        assertTrue(DlnaProtocol.parseProtocolInfo("").isEmpty())
    }

    @Test
    fun didlLiteAndSoapEnvelopeEscapeNestedXml() {
        val playable = DlnaPlayable(
            url = "http://192.168.1.5:8080/dlna/ts/abc?x=1&y=2",
            mimeType = "video/mp2t",
            seekable = false,
            audioOnly = false,
            label = "ts-relay",
        )
        val didl = DlnaProtocol.buildDidlLite("News & Sport <HD>", playable)
        assertTrue(didl.contains("<dc:title>News &amp; Sport &lt;HD&gt;</dc:title>"))
        assertTrue(didl.contains("<upnp:class>object.item.videoItem</upnp:class>"))
        assertTrue(didl.contains("protocolInfo=\"http-get:*:video/mp2t:DLNA.ORG_OP=00;DLNA.ORG_CI=0;"))
        assertTrue(didl.contains("dlna/ts/abc?x=1&amp;y=2"))
        assertTrue(DlnaProtocol.buildResProtocolInfo("video/mp4", seekable = true).contains("DLNA.ORG_OP=01"))

        val envelope = DlnaSoap.envelope(
            "urn:schemas-upnp-org:service:AVTransport:1",
            "SetAVTransportURI",
            listOf(
                "InstanceID" to "0",
                "CurrentURI" to playable.url,
                "CurrentURIMetaData" to didl,
            ),
        )
        assertTrue(envelope.contains("<u:SetAVTransportURI xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"))
        // The DIDL-Lite markup has to survive as escaped text inside the SOAP argument.
        assertTrue(envelope.contains("&lt;DIDL-Lite"))
        assertTrue(envelope.contains("&amp;amp;")) // "&" in the title is escaped twice, once per XML layer
        assertTrue(envelope.contains("dlna/ts/abc?x=1&amp;amp;y=2"))
    }

    @Test
    fun soapResponseParsesValuesAndFaults() {
        val ok = DlnaSoap.parseResponse(
            """
            <?xml version="1.0"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body>
                <u:GetProtocolInfoResponse xmlns:u="urn:schemas-upnp-org:service:ConnectionManager:1">
                  <Source></Source>
                  <Sink>http-get:*:video/mp4:*</Sink>
                </u:GetProtocolInfoResponse>
              </s:Body>
            </s:Envelope>
            """.trimIndent(),
        )
        assertTrue(!ok.isFault)
        assertEquals("http-get:*:video/mp4:*", ok.values["Sink"])

        val fault = DlnaSoap.parseResponse(
            """
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body>
                <s:Fault>
                  <faultcode>s:Client</faultcode>
                  <faultstring>UPnPError</faultstring>
                  <detail>
                    <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
                      <errorCode>714</errorCode>
                      <errorDescription>Illegal MIME-type</errorDescription>
                    </UPnPError>
                  </detail>
                </s:Fault>
              </s:Body>
            </s:Envelope>
            """.trimIndent(),
        )
        assertTrue(fault.isFault)
        assertEquals(714, fault.errorCode)
        assertEquals("Illegal MIME-type", fault.errorDescription)
    }

    @Test
    fun parsesHisenseStyleDeviceDescriptionAndResolvesControlUrls() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <specVersion><major>1</major><minor>0</minor></specVersion>
              <device>
                <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
                <friendlyName>Hisense HiSmartTV A4</friendlyName>
                <manufacturer>Hisense</manufacturer>
                <modelName>HiSmartTV A4</modelName>
                <UDN>uuid:11111111-2222-3333-4444-555555555555</UDN>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
                    <controlURL>/upnp/control/minguscmr</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <controlURL>/upnp/control/mingusavtr</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                    <controlURL>/upnp/control/mingusrcr</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()
        val location = "http://192.168.1.40:18400/MediaServer/rendererdevicedesc.xml"
        val renderer = UpnpDescriptor.parse(xml, location)
        assertNotNull(renderer)
        renderer!!
        assertEquals("uuid:11111111-2222-3333-4444-555555555555", renderer.id)
        assertEquals("Hisense HiSmartTV A4", renderer.friendlyName)
        assertEquals("http://192.168.1.40:18400/upnp/control/mingusavtr", renderer.avTransportControlUrl)
        assertEquals("urn:schemas-upnp-org:service:AVTransport:1", renderer.avTransportServiceType)
        assertEquals("http://192.168.1.40:18400/upnp/control/minguscmr", renderer.connectionManagerControlUrl)
        assertEquals("http://192.168.1.40:18400/upnp/control/mingusrcr", renderer.renderingControlControlUrl)
        assertTrue(renderer.description.contains("Hisense"))
        assertTrue(renderer.description.contains("DLNA"))
    }

    @Test
    fun parsesEmbeddedRendererAndIgnoresNonRendererDevices() {
        val xml = """
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <device>
                <deviceType>urn:schemas-upnp-org:device:Basic:1</deviceType>
                <friendlyName>Living Room TV</friendlyName>
                <manufacturer>Example</manufacturer>
                <modelName>Smart TV 55</modelName>
                <UDN>uuid:root-device</UDN>
                <deviceList>
                  <device>
                    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
                    <serviceList>
                      <service>
                        <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                        <controlURL>control/avt</controlURL>
                      </service>
                    </serviceList>
                  </device>
                </deviceList>
              </device>
            </root>
        """.trimIndent()
        val renderer = UpnpDescriptor.parse(xml, "http://10.0.0.7:8080/desc.xml")
        assertNotNull(renderer)
        renderer!!
        assertEquals("Living Room TV", renderer.friendlyName)
        assertEquals("Example", renderer.manufacturer)
        assertEquals("http://10.0.0.7:8080/control/avt", renderer.avTransportControlUrl)
        assertNull(renderer.connectionManagerControlUrl)
    }

    @Test
    fun descriptionWithoutMediaRendererReturnsNull() {
        val xml = """
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <device>
                <deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
                <friendlyName>NAS</friendlyName>
              </device>
            </root>
        """.trimIndent()
        assertNull(UpnpDescriptor.parse(xml, "http://10.0.0.2:9000/desc.xml"))
    }

    @Test
    fun ssdpQueryAndResponseParsing() {
        val query = SsdpDiscovery.buildQuery("urn:schemas-upnp-org:device:MediaRenderer:1")
        assertTrue(query.startsWith("M-SEARCH * HTTP/1.1\r\n"))
        assertTrue(query.contains("HOST: 239.255.255.250:1900\r\n"))
        assertTrue(query.contains("MAN: \"ssdp:discover\"\r\n"))
        assertTrue(query.contains("ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n"))
        assertTrue(query.endsWith("\r\n\r\n"))

        val response = SsdpDiscovery.parseResponse(
            "HTTP/1.1 200 OK\r\n" +
                "CACHE-CONTROL: max-age=1800\r\n" +
                "EXT:\r\n" +
                "LOCATION: http://192.168.1.40:18400/MediaServer/rendererdevicedesc.xml\r\n" +
                "SERVER: Linux UPnP/1.0\r\n" +
                "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n" +
                "USN: uuid:11111111::urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n",
            remoteAddress = "192.168.1.40",
        )
        assertNotNull(response)
        assertEquals("http://192.168.1.40:18400/MediaServer/rendererdevicedesc.xml", response!!.location)
        assertEquals("192.168.1.40", response.remoteAddress)
        assertTrue(SsdpDiscovery.parseResponse("NOTIFY * HTTP/1.1\r\nLOCATION: http://x/desc.xml\r\n") == null)
        assertTrue(SsdpDiscovery.parseResponse("HTTP/1.1 200 OK\r\nST: x\r\n") == null)
    }

    @Test
    fun adaptivePlayablesPreferTsRelayUnlessSinkOnlyListsHls() {
        val origin = CastOrigin(OkHttpClient(), { }, "127.0.0.1")
        assertTrue(origin.start())
        try {
            val adaptive = DlnaDelivery.Adaptive("http://192.168.1.5:9000/hls/abc", audioOnly = false)
            val both = DlnaProtocol.parseProtocolInfo(
                "http-get:*:video/mp2t:*,http-get:*:application/vnd.apple.mpegurl:*",
            )
            val bothPlayables = buildDlnaPlayables(adaptive, both, origin)
            assertEquals(listOf("ts-relay", "hls"), bothPlayables.map { it.label })
            assertEquals("video/mp2t", bothPlayables[0].mimeType)
            assertTrue(bothPlayables[0].url.startsWith("http://127.0.0.1:"))

            val hlsOnly = DlnaProtocol.parseProtocolInfo("http-get:*:application/x-mpegurl:*")
            val hlsPlayables = buildDlnaPlayables(adaptive, hlsOnly, origin)
            assertEquals(listOf("hls", "ts-relay"), hlsPlayables.map { it.label })
            assertEquals("application/x-mpegurl", hlsPlayables[0].mimeType)

            val unknown = buildDlnaPlayables(adaptive, emptyList(), origin)
            assertEquals(listOf("ts-relay", "hls"), unknown.map { it.label })
            assertEquals("video/mp2t", unknown[0].mimeType)
        } finally {
            origin.stop()
        }
    }

    @Test
    fun progressiveDeliveryKeepsSceneMimeAndSeekableFlag() {
        val origin = CastOrigin(OkHttpClient(), { }, "127.0.0.1")
        assertTrue(origin.start())
        try {
            val playable = buildDlnaPlayables(
                DlnaDelivery.Progressive(
                    url = "http://192.168.1.5:9000/blob/abc",
                    mimeType = "video/mp4",
                    audioOnly = false,
                ),
                DlnaProtocol.parseProtocolInfo("http-get:*:video/mp4:*"),
                origin,
            ).single()
            assertEquals("http://192.168.1.5:9000/blob/abc", playable.url)
            assertEquals("video/mp4", playable.mimeType)
            assertEquals("object.item.videoItem", playable.upnpClass)
            assertTrue(playable.seekable)
            assertTrue(playable.protocolInfo.contains("DLNA.ORG_OP=01"))
        } finally {
            origin.stop()
        }
    }
}
