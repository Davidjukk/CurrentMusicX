package io.github.currencortex.music.core.dlna

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.w3c.dom.Element
import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.util.Locale

/** One parsed SSDP M-SEARCH reply. [location] is the device description URL. */
data class SsdpSearchResponse(val location: String, val st: String, val usn: String, val server: String)

/** SSDP wire-format helpers (pure string logic, unit-testable without Android). */
object Ssdp {
    /** Build an M-SEARCH datagram payload using CRLF line endings. */
    fun searchMessage(st: String, mxSeconds: Int = 2): String {
        // MX must be at least 1 second per the SSDP spec; values above 1 make renderers wait before replying.
        val mx = mxSeconds.coerceAtLeast(1)
        return buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: ").append(DlnaProtocol.SSDP_ADDRESS).append(':').append(DlnaProtocol.SSDP_PORT).append("\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            append("MX: ").append(mx).append("\r\n")
            append("ST: ").append(st).append("\r\n")
            append("USER-AGENT: ").append(DlnaProtocol.USER_AGENT).append("\r\n")
            append("\r\n")
        }
    }

    /** Parse a unicast SSDP reply; returns null unless it is an HTTP/1.1 200 message carrying a LOCATION header. */
    fun parseResponse(text: String): SsdpSearchResponse? {
        val normalized = text.trim().replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        val statusLine = lines.firstOrNull()?.trim().orEmpty()
        if (!statusLine.startsWith("HTTP/1.1 200")) return null
        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val colon = trimmed.indexOf(':')
            if (colon <= 0) continue
            val name = trimmed.substring(0, colon).trim().lowercase(Locale.ROOT)
            val value = trimmed.substring(colon + 1).trim()
            // Header names are case-insensitive; keep the first occurrence if a device repeats one.
            if (!headers.containsKey(name)) {
                headers[name] = value
            }
        }
        val location = headers["location"]?.takeIf { it.isNotBlank() } ?: return null
        return SsdpSearchResponse(
            location = location,
            st = headers["st"].orEmpty(),
            usn = headers["usn"].orEmpty(),
            server = headers["server"].orEmpty(),
        )
    }
}

/** Turns a UPnP device description document into a [DlnaRenderer]; pure JVM logic. */
object DlnaDescriptionParser {

    /**
     * Parse a device description XML document. Picks the first device (root or embedded) whose
     * `deviceType` contains "MediaRenderer" and that exposes an AVTransport service with a control URL.
     * Returns null for malformed XML, non-renderers, or renderers without a usable AVTransport endpoint.
     */
    fun parse(xml: String, locationUrl: String): DlnaRenderer? {
        val document = runCatching { XmlDocuments.parse(xml) }.getOrNull() ?: return null
        val root = document.documentElement ?: return null
        val base = locationUrl.trim().toHttpUrlOrNull()
        // descendants() is root-exclusive, so add the root itself when the document is a bare <device>.
        val devices = ArrayList<Element>()
        if (XmlDocuments.localName(root) == "device") {
            devices.add(root)
        }
        devices.addAll(XmlDocuments.descendants(root, "device"))
        for (device in devices) {
            val deviceType = childText(device, "deviceType").orEmpty()
            if (!deviceType.contains("MediaRenderer", ignoreCase = true)) continue
            val serviceList = child(device, "serviceList") ?: continue

            var avControlUrl: String? = null
            var avServiceType: String? = null
            var rcControlUrl: String? = null
            var rcServiceType: String? = null
            for (service in children(serviceList, "service")) {
                val type = childText(service, "serviceType").orEmpty()
                val id = childText(service, "serviceId").orEmpty()
                val controlUrl = resolveControlUrl(base, childText(service, "controlURL")) ?: continue
                // Match on <serviceType>; if a device omits it, fall back to the well-known serviceId naming.
                val isAvTransport = type.contains("AVTransport", ignoreCase = true) ||
                    (type.isEmpty() && id.contains("AVTransport", ignoreCase = true))
                val isRenderingControl = type.contains("RenderingControl", ignoreCase = true) ||
                    (type.isEmpty() && id.contains("RenderingControl", ignoreCase = true))
                if (isAvTransport && avControlUrl == null) {
                    avControlUrl = controlUrl
                    avServiceType = type.ifBlank { "${DlnaProtocol.AV_TRANSPORT}:1" }
                } else if (isRenderingControl && rcControlUrl == null) {
                    rcControlUrl = controlUrl
                    rcServiceType = type.ifBlank { "${DlnaProtocol.RENDERING_CONTROL}:1" }
                }
            }
            val controlUrl = avControlUrl ?: continue
            return DlnaRenderer(
                udn = childText(device, "UDN").orEmpty(),
                friendlyName = childText(device, "friendlyName").orEmpty(),
                manufacturer = childText(device, "manufacturer").orEmpty(),
                modelName = childText(device, "modelName").orEmpty(),
                location = locationUrl.trim(),
                avTransportControlUrl = controlUrl,
                avTransportServiceType = avServiceType ?: "${DlnaProtocol.AV_TRANSPORT}:1",
                renderingControlControlUrl = rcControlUrl,
                renderingControlServiceType = if (rcControlUrl != null) {
                    rcServiceType ?: "${DlnaProtocol.RENDERING_CONTROL}:1"
                } else {
                    null
                },
            )
        }
        return null
    }

    /** Resolve a (possibly relative) controlURL against the description URL. */
    private fun resolveControlUrl(base: HttpUrl?, raw: String?): String? {
        val path = raw?.trim().orEmpty()
        if (path.isEmpty()) return null
        base?.resolve(path)?.toString()?.let { return it }
        // Without a usable base URL only an already-absolute control URL is acceptable.
        return path.toHttpUrlOrNull()?.toString()
    }

    // UPnP element names are lowerCamelCase, but a few devices vary the casing (UDN/udn), so lookups
    // try an exact match first and then fall back to a case-insensitive one.
    private fun child(parent: Element, name: String): Element? =
        XmlDocuments.child(parent, name)
            ?: XmlDocuments.childElements(parent).firstOrNull { XmlDocuments.localName(it).equals(name, ignoreCase = true) }

    private fun children(parent: Element, name: String): List<Element> {
        val exact = XmlDocuments.children(parent, name)
        return exact.ifEmpty { XmlDocuments.childElements(parent).filter { XmlDocuments.localName(it).equals(name, ignoreCase = true) } }
    }

    private fun childText(parent: Element, name: String): String? =
        child(parent, name)?.textContent?.trim()?.takeIf { it.isNotEmpty() }
}

/**
 * Discovers DLNA MediaRenderers on the local network via SSDP M-SEARCH (UDP multicast), then downloads
 * and parses each device description. The multicast lock and socket live only for one [discover] call.
 */
class SsdpDiscovery(context: Context, private val client: OkHttpClient) {

    private val appContext: Context = context.applicationContext ?: context

    /**
     * Blocking network IO on [Dispatchers.IO]. Returns renderers deduplicated by UDN (falling back to
     * location). Individual unreachable or malformed devices are skipped; network failures yield an empty list.
     */
    suspend fun discover(timeoutMs: Long = 3500L): List<DlnaRenderer> = withContext(Dispatchers.IO) {
        val lock = acquireMulticastLock()
        val responses = try {
            search(timeoutMs)
        } catch (e: IOException) {
            emptyList()
        } catch (e: SecurityException) {
            emptyList()
        } finally {
            runCatching { lock?.release() }
        }
        if (responses.isEmpty()) return@withContext emptyList()
        val locations = responses.map { it.location }.distinct()
        val renderers = coroutineScope {
            locations.map { location ->
                async {
                    try {
                        fetchRenderer(location)
                    } catch (e: IOException) {
                        null
                    } catch (e: SecurityException) {
                        null
                    }
                }
            }.awaitAll()
        }
        renderers.filterNotNull().distinctBy { it.udn.ifBlank { it.location } }
    }

    /** Android only delivers multicast/SSDP traffic reliably while a Wi-Fi multicast lock is held. */
    private fun acquireMulticastLock(): WifiManager.MulticastLock? {
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        return runCatching {
            wifi.createMulticastLock(LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
    }

    /** Send both probes on one socket and collect replies until [timeoutMs] elapses. */
    private suspend fun search(timeoutMs: Long): List<SsdpSearchResponse> {
        val group = InetAddress.getByName(DlnaProtocol.SSDP_ADDRESS)
        val socket = MulticastSocket(0)
        try {
            // Best effort: some Wi-Fi drivers refuse the multicast join but replies still arrive unicast.
            runCatching { socket.joinGroup(InetSocketAddress(group, DlnaProtocol.SSDP_PORT), null) }
            val probes = listOf(
                Ssdp.searchMessage("${DlnaProtocol.MEDIA_RENDERER}:1"),
                Ssdp.searchMessage("ssdp:all"),
            )
            for (probe in probes) {
                val bytes = probe.toByteArray(Charsets.UTF_8)
                socket.send(DatagramPacket(bytes, bytes.size, group, DlnaProtocol.SSDP_PORT))
            }
            return receiveAll(socket, timeoutMs)
        } finally {
            runCatching { socket.close() }
        }
    }

    private suspend fun receiveAll(socket: MulticastSocket, timeoutMs: Long): List<SsdpSearchResponse> {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val responses = ArrayList<SsdpSearchResponse>()
        val buffer = ByteArray(8192)
        while (true) {
            currentCoroutineContext().ensureActive()
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            // Short soTimeout so the loop wakes up near the deadline instead of blocking past it.
            socket.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (e: SocketTimeoutException) {
                break
            }
            val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
            Ssdp.parseResponse(text)?.let { responses.add(it) }
        }
        return responses
    }

    /** GET the description document; returns null for non-2xx responses, bad URLs or non-renderers. */
    private fun fetchRenderer(location: String): DlnaRenderer? {
        val request = runCatching {
            Request.Builder()
                .url(location)
                .header("User-Agent", DlnaProtocol.USER_AGENT)
                .get()
                .build()
        }.getOrNull() ?: return null
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            // OkHttp 4 exposes the body as nullable.
            val body = response.body ?: return null
            val xml = body.string()
            return DlnaDescriptionParser.parse(xml, location)
        }
    }

    private companion object {
        const val LOCK_TAG = "currentmusicx-dlna"
    }
}
