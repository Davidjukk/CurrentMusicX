package io.github.currencortex.music.core.dlna

import org.junit.Assert.*
import org.junit.Test

/**
 * Pure-JVM tests for the SSDP / description / SOAP / DIDL-Lite / DOM helpers of the DLNA MVP.
 * None of these objects touch the Android framework, so they run on a plain JUnit classpath.
 */
class DlnaProtocolTest {

    // ---------------------------------------------------------------------
    // Ssdp
    // ---------------------------------------------------------------------

    @Test
    fun searchMessageBuildsMSearchDatagramWithRequiredHeaders() {
        val st = "urn:schemas-upnp-org:device:MediaRenderer:1"
        val message = Ssdp.searchMessage(st)

        val lines = message.split("\r\n")
        assertEquals("M-SEARCH * HTTP/1.1", lines[0])
        assertTrue(lines.contains("HOST: 239.255.255.250:1900"))
        assertTrue(lines.contains("MAN: \"ssdp:discover\""))
        assertTrue(lines.contains("MX: 2"))
        assertTrue(lines.contains("ST: $st"))
        assertTrue(lines.contains("USER-AGENT: ${DlnaProtocol.USER_AGENT}"))

        // Blank line terminates the datagram, and every line break is CRLF.
        assertTrue(message.endsWith("\r\n\r\n"))
        assertEquals("", lines[lines.size - 1])
        assertEquals("", lines[lines.size - 2])
        assertFalse(message.replace("\r\n", "").contains("\n"))
        assertFalse(message.replace("\r\n", "").contains("\r"))

        // Custom MX is carried through.
        assertTrue(Ssdp.searchMessage(st, mxSeconds = 5).contains("MX: 5\r\n"))
    }

    @Test
    fun parseResponseReadsMixedCaseHeaders() {
        val text = "HTTP/1.1 200 OK\r\n" +
            "CACHE-CONTROL: max-age=1800\r\n" +
            "Location: http://192.168.1.10:49152/description.xml\r\n" +
            "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n" +
            "UsN: uuid:1234-5678-90ab::urn:schemas-upnp-org:device:MediaRenderer:1\r\n" +
            "SeRvEr: Linux/5.10 UPnP/1.0 AcmeRenderer/2.1\r\n" +
            "\r\n"

        val response = Ssdp.parseResponse(text)
        assertNotNull(response)
        val parsed = response!!
        assertEquals("http://192.168.1.10:49152/description.xml", parsed.location)
        assertEquals("urn:schemas-upnp-org:device:MediaRenderer:1", parsed.st)
        assertEquals("uuid:1234-5678-90ab::urn:schemas-upnp-org:device:MediaRenderer:1", parsed.usn)
        assertEquals("Linux/5.10 UPnP/1.0 AcmeRenderer/2.1", parsed.server)

        // Only LOCATION is mandatory; the other headers default to empty strings.
        val minimal = Ssdp.parseResponse("HTTP/1.1 200 OK\r\nlocation: http://192.168.1.11:80/desc.xml\r\n\r\n")
        assertNotNull(minimal)
        val minimalParsed = minimal!!
        assertEquals("http://192.168.1.11:80/desc.xml", minimalParsed.location)
        assertEquals("", minimalParsed.st)
        assertEquals("", minimalParsed.usn)
        assertEquals("", minimalParsed.server)
    }

    @Test
    fun parseResponseReturnsNullForNon200OrMissingLocation() {
        // Non-200 status.
        assertNull(
            Ssdp.parseResponse(
                "HTTP/1.1 404 Not Found\r\n" +
                    "LOCATION: http://192.168.1.10:49152/description.xml\r\n" +
                    "ST: upnp:rootdevice\r\n\r\n",
            ),
        )
        // HTTP/1.0 is not accepted for SSDP replies.
        assertNull(Ssdp.parseResponse("HTTP/1.0 200 OK\r\nLOCATION: http://192.168.1.10:49152/description.xml\r\n\r\n"))
        // NOTIFY announcements are not search responses.
        assertNull(
            Ssdp.parseResponse(
                "NOTIFY * HTTP/1.1\r\n" +
                    "HOST: 239.255.255.250:1900\r\n" +
                    "LOCATION: http://192.168.1.10:49152/description.xml\r\n\r\n",
            ),
        )
        // Missing or blank LOCATION.
        assertNull(Ssdp.parseResponse("HTTP/1.1 200 OK\r\nST: upnp:rootdevice\r\nUSN: uuid:abc::upnp:rootdevice\r\nSERVER: Linux UPnP/1.0\r\n\r\n"))
        assertNull(Ssdp.parseResponse("HTTP/1.1 200 OK\r\nLocation:    \r\nST: upnp:rootdevice\r\n\r\n"))
        assertNull(Ssdp.parseResponse(""))
    }

    // ---------------------------------------------------------------------
    // DlnaDescriptionParser
    // ---------------------------------------------------------------------

    @Test
    fun parseDescriptionResolvesRelativeControlUrls() {
        val rootLocation = "http://192.168.1.10:49152/description.xml"
        val rootRenderer = DlnaDescriptionParser.parse(rendererDescription, rootLocation)
        assertNotNull(rootRenderer)
        val atRoot = rootRenderer!!
        assertEquals("uuid:1234-5678-90ab", atRoot.udn)
        assertEquals("Living Room Speaker", atRoot.friendlyName)
        assertEquals("Acme Audio", atRoot.manufacturer)
        assertEquals("SPK-100", atRoot.modelName)
        assertEquals(rootLocation, atRoot.location)
        assertEquals("urn:schemas-upnp-org:service:AVTransport:1", atRoot.avTransportServiceType)
        assertEquals("urn:schemas-upnp-org:service:RenderingControl:1", atRoot.renderingControlServiceType)
        assertEquals("http://192.168.1.10:49152/upnp/control/AVTransport1", atRoot.avTransportControlUrl)
        assertEquals("http://192.168.1.10:49152/upnp/control/RenderingControl1", atRoot.renderingControlControlUrl)

        // A relative controlURL is resolved against the directory of the description URL (RFC 3986), not concatenated.
        val nestedLocation = "http://192.168.1.10:49152/upnp/description.xml"
        val nestedRenderer = DlnaDescriptionParser.parse(rendererDescription, nestedLocation)
        assertNotNull(nestedRenderer)
        val nested = nestedRenderer!!
        assertEquals("http://192.168.1.10:49152/upnp/control/AVTransport1", nested.avTransportControlUrl)
        assertEquals("http://192.168.1.10:49152/upnp/upnp/control/RenderingControl1", nested.renderingControlControlUrl)
        assertEquals("urn:schemas-upnp-org:service:AVTransport:1", nested.avTransportServiceType)
        assertEquals("urn:schemas-upnp-org:service:RenderingControl:1", nested.renderingControlServiceType)
        assertEquals(nestedLocation, nested.location)

        // An already-absolute controlURL is kept as-is, and connection-manager services are ignored.
        val absoluteRenderer = DlnaDescriptionParser.parse(
            rendererDescription
                .replace("/upnp/control/AVTransport1", "http://192.168.1.10:9000/custom/av")
                .replace("upnp/control/RenderingControl1", "http://192.168.1.10:9000/custom/rc"),
            rootLocation,
        )
        assertNotNull(absoluteRenderer)
        val absolute = absoluteRenderer!!
        assertEquals("http://192.168.1.10:9000/custom/av", absolute.avTransportControlUrl)
        assertEquals("http://192.168.1.10:9000/custom/rc", absolute.renderingControlControlUrl)
    }

    @Test
    fun parseDescriptionReturnsNullForMediaServer() {
        val renderer = DlnaDescriptionParser.parse(mediaServerDescription, "http://192.168.1.30:8200/MediaServer/description.xml")
        assertNull(renderer)
    }

    @Test
    fun parseDescriptionReturnsNullForRendererWithoutAvTransport() {
        val renderer = DlnaDescriptionParser.parse(rendererWithoutAvTransport, "http://192.168.1.31:49152/description.xml")
        assertNull(renderer)
    }

    @Test
    fun parseDescriptionReturnsNullForMalformedXml() {
        assertNull(DlnaDescriptionParser.parse("not xml at all", "http://192.168.1.10:49152/description.xml"))
        assertNull(DlnaDescriptionParser.parse("", "http://192.168.1.10:49152/description.xml"))
        assertNull(
            DlnaDescriptionParser.parse(
                "<root><device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>",
                "http://192.168.1.10:49152/description.xml",
            ),
        )
        // Well-formed XML without any device element.
        assertNull(DlnaDescriptionParser.parse("<root xmlns=\"urn:schemas-upnp-org:device-1-0\"/>", "http://192.168.1.10:49152/description.xml"))
    }

    @Test
    fun parseDescriptionFindsEmbeddedRenderer() {
        val location = "http://192.168.1.20:8080/desc/rootDesc.xml"
        val renderer = DlnaDescriptionParser.parse(embeddedRendererDescription, location)
        assertNotNull(renderer)
        val parsed = renderer!!
        assertEquals("uuid:combo-renderer-0004", parsed.udn)
        assertEquals("Combo Box Renderer", parsed.friendlyName)
        assertEquals("Acme", parsed.manufacturer)
        assertEquals("Combo-300", parsed.modelName)
        assertEquals(location, parsed.location)
        assertEquals("urn:schemas-upnp-org:service:AVTransport:1", parsed.avTransportServiceType)
        assertEquals("urn:schemas-upnp-org:service:RenderingControl:1", parsed.renderingControlServiceType)
        assertEquals("http://192.168.1.20:8080/ctl/AVTransport", parsed.avTransportControlUrl)
        // Relative to /desc/rootDesc.xml -> /desc/rc/control.
        assertEquals("http://192.168.1.20:8080/desc/rc/control", parsed.renderingControlControlUrl)
    }

    // ---------------------------------------------------------------------
    // SoapMessages
    // ---------------------------------------------------------------------

    @Test
    fun envelopeBuildsActionWithEscapedArguments() {
        val envelope = SoapMessages.envelope(
            serviceType = "urn:schemas-upnp-org:service:AVTransport:1",
            action = "SetAVTransportURI",
            arguments = listOf(
                "InstanceID" to "0",
                "CurrentURI" to "http://192.168.1.2:8080/dlna/media/track-1?a=1&b=2",
                "CurrentURIMetaData" to "<DIDL-Lite><item id=\"dlna-cast\">A & B</item></DIDL-Lite>",
            ),
        )

        assertTrue(envelope.startsWith("<?xml"))
        assertTrue(envelope.contains("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\""))
        assertTrue(envelope.contains("<s:Body>"))
        assertTrue(envelope.contains("<u:SetAVTransportURI xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"))
        assertTrue(envelope.contains("<InstanceID>0</InstanceID>"))
        assertTrue(envelope.contains("<CurrentURI>http://192.168.1.2:8080/dlna/media/track-1?a=1&amp;b=2</CurrentURI>"))
        assertTrue(
            envelope.contains(
                "<CurrentURIMetaData>&lt;DIDL-Lite&gt;&lt;item id=&quot;dlna-cast&quot;&gt;A &amp; B&lt;/item&gt;&lt;/DIDL-Lite&gt;</CurrentURIMetaData>",
            ),
        )
        assertTrue(envelope.contains("</u:SetAVTransportURI></s:Body></s:Envelope>"))
        // Raw special characters must never leak into the envelope.
        assertFalse(envelope.contains("a=1&b=2"))
        assertFalse(envelope.contains("<DIDL-Lite>"))
    }

    @Test
    fun envelopeEscapesQuotesAndSupportsEmptyArguments() {
        val withQuotes = SoapMessages.envelope(
            "urn:schemas-upnp-org:service:AVTransport:1",
            "SetAVTransportURI",
            listOf("InstanceID" to "0", "Note" to "it's a \"test\""),
        )
        assertTrue(withQuotes.contains("<Note>it&apos;s a &quot;test&quot;</Note>"))

        val noArgs = SoapMessages.envelope(
            serviceType = "urn:schemas-upnp-org:service:AVTransport:1",
            action = "GetTransportInfo",
            arguments = emptyList(),
        )
        assertTrue(noArgs.contains("<u:GetTransportInfo xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"></u:GetTransportInfo>"))
        assertFalse(noArgs.contains("InstanceID"))
        assertTrue(noArgs.endsWith("</u:GetTransportInfo></s:Body></s:Envelope>"))
    }

    @Test
    fun parseResponseMapsActionOutput() {
        val result = SoapMessages.parseResponse(transportInfoResponse)
        assertEquals("PLAYING", result["CurrentTransportState"])
        assertEquals("OK", result["CurrentTransportStatus"])
        assertEquals("1", result["CurrentSpeed"])
        assertEquals(3, result.size)
        // The wrapper element itself is not part of the result map.
        assertFalse(result.containsKey("GetTransportInfoResponse"))
    }

    @Test
    fun parseResponseTrimsSurroundingWhitespace() {
        val xml = """
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body>
                <u:GetVolumeResponse xmlns:u="urn:schemas-upnp-org:service:RenderingControl:1">
                  <CurrentVolume>
                    35
                  </CurrentVolume>
                  <Channel> Master </Channel>
                </u:GetVolumeResponse>
              </s:Body>
            </s:Envelope>
        """.trimIndent()

        val result = SoapMessages.parseResponse(xml)
        assertEquals("35", result["CurrentVolume"])
        assertEquals("Master", result["Channel"])
        assertEquals(2, result.size)
    }

    @Test
    fun parseResponseThrowsMappedFaultException() {
        val error = assertThrows(DlnaException::class.java) { SoapMessages.parseResponse(faultResponse) }

        assertEquals(701, error.errorCode)
        assertEquals("设备返回错误 701：Transition not available", error.message)
        assertTrue(error.message!!.contains("701"))
        assertTrue(error.message!!.contains("Transition not available"))
    }

    @Test
    fun parseResponseThrowsGenericExceptionForFaultWithoutUpnpError() {
        val bareFault = """
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body>
                <s:Fault>
                  <faultcode>s:Server</faultcode>
                  <faultstring>Internal error</faultstring>
                </s:Fault>
              </s:Body>
            </s:Envelope>
        """.trimIndent()

        val error = assertThrows(DlnaException::class.java) { SoapMessages.parseResponse(bareFault) }
        assertEquals("播放设备返回了未知错误", error.message)
        assertNull(error.errorCode)
    }

    @Test
    fun parseFaultReturnsNullForNonFaultXml() {
        // A normal action response carries no UPnPError.
        assertNull(SoapMessages.parseFault(transportInfoResponse))
        // Malformed XML must never throw.
        assertNull(SoapMessages.parseFault("<s:Envelope><s:Body><s:Fault>"))
        assertNull(SoapMessages.parseFault(""))
        // A UPnPError without a numeric errorCode cannot be interpreted.
        assertNull(SoapMessages.parseFault("<UPnPError><errorDescription>Broken</errorDescription></UPnPError>"))
        assertNull(SoapMessages.parseFault("<UPnPError><errorCode>ABC</errorCode><errorDescription>Broken</errorDescription></UPnPError>"))
    }

    @Test
    fun parseFaultExtractsErrorCodeAndDescription() {
        val standalone = """
            <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
              <errorCode>714</errorCode>
              <errorDescription>Illegal MIME-type</errorDescription>
            </UPnPError>
        """.trimIndent()

        val error = SoapMessages.parseFault(standalone)
        assertNotNull(error)
        val extracted = error!!
        assertEquals(714, extracted.errorCode)
        assertEquals("设备返回错误 714：Illegal MIME-type", extracted.message)

        val fromEnvelope = SoapMessages.parseFault(faultResponse)
        assertNotNull(fromEnvelope)
        val envelopeFault = fromEnvelope!!
        assertEquals(701, envelopeFault.errorCode)
        assertEquals("设备返回错误 701：Transition not available", envelopeFault.message)
    }

    // ---------------------------------------------------------------------
    // UpnpTime
    // ---------------------------------------------------------------------

    @Test
    fun upnpTimeParsesClockFormats() {
        assertEquals(261_000L, UpnpTime.parse("0:04:21"))
        assertEquals(187_500L, UpnpTime.parse("00:03:07.500"))
        assertEquals(261_000L, UpnpTime.parse("0:04:21.000"))
        assertEquals(261_500L, UpnpTime.parse("0:04:21.5"))
        assertEquals(3_723_456L, UpnpTime.parse("1:02:03.456"))
        assertEquals(3_600_000L, UpnpTime.parse("1:00:00"))
        assertEquals(90_000L, UpnpTime.parse("00:01:30"))
        assertEquals(0L, UpnpTime.parse("0:00:00"))
        assertEquals(360_000_000L, UpnpTime.parse("100:00:00"))
        // Surrounding whitespace (common in XML text nodes) is tolerated.
        assertEquals(261_000L, UpnpTime.parse(" 0:04:21 "))
    }

    @Test
    fun upnpTimeRejectsInvalidAndSentinelValues() {
        assertNull(UpnpTime.parse("NOT_IMPLEMENTED"))
        assertNull(UpnpTime.parse(""))
        assertNull(UpnpTime.parse("   "))
        assertNull(UpnpTime.parse(null))
        assertNull(UpnpTime.parse("garbage"))
        assertNull(UpnpTime.parse("12:34"))
        assertNull(UpnpTime.parse("0:60:00"))
        assertNull(UpnpTime.parse("0:00:60"))
        assertNull(UpnpTime.parse("0:04:21."))
        assertNull(UpnpTime.parse("0:04:21xyz"))
        assertNull(UpnpTime.parse("-1:00:00"))
    }

    @Test
    fun upnpTimeFormatsMillisecondsAsHoursMinutesSeconds() {
        assertEquals("00:04:21", UpnpTime.format(261_000L))
        assertEquals("00:00:00", UpnpTime.format(0L))
        assertEquals("00:03:07", UpnpTime.format(187_500L))
        assertEquals("01:02:03", UpnpTime.format(3_723_456L))
        assertEquals("100:00:00", UpnpTime.format(360_000_000L))
        // Negative positions are clamped to zero rather than rendered as a negative clock.
        assertEquals("00:00:00", UpnpTime.format(-1_500L))
        // Round trip through the wire format.
        assertEquals(261_000L, UpnpTime.parse(UpnpTime.format(261_000L)))
    }

    // ---------------------------------------------------------------------
    // DidlLite
    // ---------------------------------------------------------------------

    @Test
    fun didlLiteMetadataEscapesTextAndOmitsBlankAlbum() {
        val xml = DidlLite.metadata(
            title = "A & B <C>",
            artist = "Tom \"T\" & Jerry's",
            album = "",
            url = "http://192.168.1.2:8080/dlna/media/track-1",
            mimeType = "audio/flac",
        )

        assertTrue(xml.startsWith("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\""))
        assertTrue(xml.contains("xmlns:dc=\"http://purl.org/dc/elements/1.1/\""))
        assertTrue(xml.contains("xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\""))
        assertTrue(xml.contains("<item id=\"dlna-cast\" parentID=\"0\" restricted=\"1\">"))
        assertTrue(xml.contains("<dc:title>A &amp; B &lt;C&gt;</dc:title>"))
        assertTrue(xml.contains("<dc:creator>Tom &quot;T&quot; &amp; Jerry&apos;s</dc:creator>"))
        assertTrue(xml.contains("<upnp:class>object.item.audioItem.musicTrack</upnp:class>"))
        assertTrue(xml.contains("<res protocolInfo=\"http-get:*:audio/flac:*\">http://192.168.1.2:8080/dlna/media/track-1</res>"))
        assertTrue(xml.endsWith("</item></DIDL-Lite>"))
        // Raw user text must never appear unescaped, and a blank album is omitted entirely.
        assertFalse(xml.contains("A & B <C>"))
        assertFalse(xml.contains("upnp:album"))

        // Whitespace-only album is blank too.
        val whitespaceAlbum = DidlLite.metadata("T", "Artist", "   ", "http://192.168.1.2:8080/dlna/media/track-2", "audio/mpeg")
        assertFalse(whitespaceAlbum.contains("upnp:album"))

        // The escaped document must still be well-formed XML that round-trips to the original text.
        val document = XmlDocuments.parse(xml)
        assertEquals("A & B <C>", XmlDocuments.firstDescendant(document, "title")?.textContent)
        assertEquals("Tom \"T\" & Jerry's", XmlDocuments.firstDescendant(document, "creator")?.textContent)
        assertEquals("http://192.168.1.2:8080/dlna/media/track-1", XmlDocuments.firstDescendant(document, "res")?.textContent)
        assertNull(XmlDocuments.firstDescendant(document, "album"))
    }

    @Test
    fun didlLiteMetadataIncludesEscapedAlbumWhenPresent() {
        val url = "http://192.168.1.2:8080/dlna/media/track-2?a=1&b=2"
        val xml = DidlLite.metadata(
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美 & <Live>",
            url = url,
            mimeType = "audio/mpeg",
        )

        assertTrue(xml.contains("<dc:title>晴天</dc:title>"))
        assertTrue(xml.contains("<dc:creator>周杰伦</dc:creator>"))
        assertTrue(xml.contains("<upnp:album>叶惠美 &amp; &lt;Live&gt;</upnp:album>"))
        assertTrue(xml.contains("<res protocolInfo=\"http-get:*:audio/mpeg:*\">http://192.168.1.2:8080/dlna/media/track-2?a=1&amp;b=2</res>"))
        assertFalse(xml.contains("?a=1&b=2"))

        val document = XmlDocuments.parse(xml)
        assertEquals("叶惠美 & <Live>", XmlDocuments.firstDescendant(document, "album")?.textContent)
        assertEquals(url, XmlDocuments.firstDescendant(document, "res")?.textContent)
    }

    // ---------------------------------------------------------------------
    // XmlDocuments
    // ---------------------------------------------------------------------

    @Test
    fun escapeTextReplacesAllFiveXmlEntities() {
        assertEquals("&amp;", XmlDocuments.escapeText("&"))
        assertEquals("&lt;", XmlDocuments.escapeText("<"))
        assertEquals("&gt;", XmlDocuments.escapeText(">"))
        assertEquals("&quot;", XmlDocuments.escapeText("\""))
        assertEquals("&apos;", XmlDocuments.escapeText("'"))
        assertEquals(
            "A &amp; B &lt;C&gt; &quot;D&quot; &apos;E&apos;",
            XmlDocuments.escapeText("A & B <C> \"D\" 'E'"),
        )
        // Plain text (including non-ASCII and URLs without special characters) is returned unchanged.
        assertEquals("", XmlDocuments.escapeText(""))
        assertEquals("普通文本 123 / http://x/y?a=1", XmlDocuments.escapeText("普通文本 123 / http://x/y?a=1"))
    }

    @Test
    fun xmlDocumentsHelpersOperateOnNamespacedDocuments() {
        val document = XmlDocuments.parse(
            "<root xmlns:s=\"urn:test\"><s:a>1</s:a><a>2</a><!-- comment --><b><a>3</a></b></root>",
        )
        val root = document.documentElement
        assertEquals("root", XmlDocuments.localName(root))

        // Only direct element children, comments and text nodes are skipped.
        assertEquals(listOf("a", "a", "b"), XmlDocuments.childElements(root).map { XmlDocuments.localName(it) })
        assertEquals("1", XmlDocuments.child(root, "a")?.textContent)
        assertEquals(listOf("1", "2"), XmlDocuments.children(root, "a").map { it.textContent })
        assertNull(XmlDocuments.child(root, "missing"))
        assertTrue(XmlDocuments.children(root, "missing").isEmpty())

        // Depth-first traversal, root exclusive, namespaces ignored via local name.
        assertEquals(listOf("1", "2", "3"), XmlDocuments.descendants(root, "a").map { it.textContent })
        assertEquals("1", XmlDocuments.firstDescendant(root, "a")?.textContent)
        assertEquals("3", XmlDocuments.firstDescendant(XmlDocuments.child(root, "b")!!, "a")?.textContent)
        assertNull(XmlDocuments.firstDescendant(root, "missing"))
    }

    // ---------------------------------------------------------------------
    // Sample documents
    // ---------------------------------------------------------------------

    private val rendererDescription = """
        <?xml version="1.0" encoding="utf-8"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <specVersion>
            <major>1</major>
            <minor>0</minor>
          </specVersion>
          <device>
            <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
            <friendlyName>Living Room Speaker</friendlyName>
            <manufacturer>Acme Audio</manufacturer>
            <modelName>SPK-100</modelName>
            <UDN>uuid:1234-5678-90ab</UDN>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
                <controlURL>/upnp/control/AVTransport1</controlURL>
                <eventSubURL>/upnp/event/AVTransport1</eventSubURL>
                <SCPDURL>/AVTransport.xml</SCPDURL>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
                <controlURL>upnp/control/RenderingControl1</controlURL>
                <eventSubURL>upnp/event/RenderingControl1</eventSubURL>
                <SCPDURL>/RenderingControl.xml</SCPDURL>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
                <controlURL>/upnp/control/ConnectionManager1</controlURL>
                <eventSubURL>/upnp/event/ConnectionManager1</eventSubURL>
                <SCPDURL>/ConnectionManager.xml</SCPDURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    private val mediaServerDescription = """
        <?xml version="1.0" encoding="utf-8"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <specVersion>
            <major>1</major>
            <minor>0</minor>
          </specVersion>
          <device>
            <deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
            <friendlyName>NAS Music Library</friendlyName>
            <manufacturer>Acme</manufacturer>
            <modelName>NAS-2000</modelName>
            <UDN>uuid:media-server-0001</UDN>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
                <controlURL>/upnp/control/ContentDirectory1</controlURL>
                <eventSubURL>/upnp/event/ContentDirectory1</eventSubURL>
                <SCPDURL>/ContentDirectory.xml</SCPDURL>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
                <controlURL>/upnp/control/ConnectionManager1</controlURL>
                <eventSubURL>/upnp/event/ConnectionManager1</eventSubURL>
                <SCPDURL>/ConnectionManager.xml</SCPDURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    private val rendererWithoutAvTransport = """
        <?xml version="1.0" encoding="utf-8"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
            <friendlyName>Volume Only Renderer</friendlyName>
            <UDN>uuid:renderer-no-av-0002</UDN>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
                <controlURL>/upnp/control/RenderingControl1</controlURL>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
                <controlURL>/upnp/control/ConnectionManager1</controlURL>
              </service>
            </serviceList>
          </device>
        </root>
    """.trimIndent()

    private val embeddedRendererDescription = """
        <?xml version="1.0" encoding="utf-8"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
            <friendlyName>Combo Box</friendlyName>
            <UDN>uuid:combo-root-0003</UDN>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
                <controlURL>/upnp/control/ContentDirectory1</controlURL>
              </service>
            </serviceList>
            <deviceList>
              <device>
                <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
                <friendlyName>Combo Box Renderer</friendlyName>
                <manufacturer>Acme</manufacturer>
                <modelName>Combo-300</modelName>
                <UDN>uuid:combo-renderer-0004</UDN>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
                    <controlURL>/ctl/AVTransport</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                    <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
                    <controlURL>rc/control</controlURL>
                  </service>
                </serviceList>
              </device>
            </deviceList>
          </device>
        </root>
    """.trimIndent()

    private val transportInfoResponse = """
        <?xml version="1.0" encoding="utf-8"?>
        <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
          <s:Body>
            <u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
              <CurrentTransportState>PLAYING</CurrentTransportState>
              <CurrentTransportStatus>OK</CurrentTransportStatus>
              <CurrentSpeed>1</CurrentSpeed>
            </u:GetTransportInfoResponse>
          </s:Body>
        </s:Envelope>
    """.trimIndent()

    private val faultResponse = """
        <?xml version="1.0" encoding="utf-8"?>
        <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
          <s:Body>
            <s:Fault>
              <faultcode>s:Client</faultcode>
              <faultstring>UPnPError</faultstring>
              <detail>
                <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
                  <errorCode>701</errorCode>
                  <errorDescription>Transition not available</errorDescription>
                </UPnPError>
              </detail>
            </s:Fault>
          </s:Body>
        </s:Envelope>
    """.trimIndent()
}
