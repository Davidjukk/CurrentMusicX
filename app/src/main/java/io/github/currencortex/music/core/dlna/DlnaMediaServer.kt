package io.github.currencortex.music.core.dlna

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Enumeration
import java.util.concurrent.ConcurrentHashMap

private const val MEDIA_PATH_PREFIX = "/dlna/media/"
private const val MAX_LINE_LENGTH = 8 * 1024
private const val SOCKET_TIMEOUT_MS = 20_000
private const val COPY_BUFFER_SIZE = 16 * 1024
private const val REQUEST_LINE_PATTERN = "\\s+"
private val EXCLUDED_INTERFACE_PREFIXES = listOf("rmnet", "ccmni", "pdp", "tun", "ppp", "ipsec", "sit", "dummy")
private val PREFERRED_INTERFACE_PREFIXES = listOf("wlan", "wifi", "eth", "ap", "swlan", "en")

/** A single resolved byte range; both ends are inclusive. */
internal data class ByteRange(val start: Long, val endInclusive: Long) {
    val length: Long get() = endInclusive - start + 1
}

internal object HttpRange {
    /**
     * Parse a single HTTP Range header ("bytes=a-b", "bytes=a-", "bytes=-n"), clamped to [totalLength] when known.
     * Returns null when the header is absent, malformed, multi-range, a suffix without a known total,
     * or unsatisfiable (start >= total). [ByteRange.endInclusive] is never below start.
     */
    fun parse(header: String?, totalLength: Long?): ByteRange? {
        val raw = header?.trim().orEmpty()
        if (raw.isEmpty() || !raw.startsWith("bytes=", ignoreCase = true)) return null
        val spec = raw.substring("bytes=".length).trim()
        if (spec.isEmpty() || spec.contains(',')) return null
        // A negative total means "unknown"; an empty resource satisfies no range at all.
        val total = totalLength?.takeIf { it >= 0L }
        if (total != null && total == 0L) return null
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startPart = spec.substring(0, dash).trim()
        val endPart = spec.substring(dash + 1).trim()
        if (startPart.isEmpty()) {
            // Suffix form: the last n bytes, which needs a known total to resolve.
            val suffix = digitsToLong(endPart) ?: return null
            if (total == null || suffix <= 0L) return null
            return ByteRange((total - suffix).coerceAtLeast(0L), total - 1)
        }
        val start = digitsToLong(startPart) ?: return null
        if (total != null && start >= total) return null
        if (endPart.isEmpty()) {
            return ByteRange(start, if (total != null) total - 1 else Long.MAX_VALUE)
        }
        val requestedEnd = digitsToLong(endPart) ?: return null
        if (requestedEnd < start) return null
        return ByteRange(start, if (total != null) minOf(requestedEnd, total - 1) else requestedEnd)
    }

    /** Digits-only non-negative Long; rejects signs, blanks and overflow. */
    private fun digitsToLong(text: String): Long? {
        if (text.isEmpty() || !text.all { it in '0'..'9' }) return null
        return text.toLongOrNull()
    }
}

internal object DlnaMime {
    private const val DEFAULT_MIME = "audio/mpeg"
    private val MIME_BY_KEY = mapOf(
        "flac" to "audio/flac",
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "mp4" to "audio/mp4",
        "aac" to "audio/aac",
        "ogg" to "audio/ogg",
        "oga" to "audio/ogg",
        "opus" to "audio/ogg",
        "wav" to "audio/wav",
        "ape" to "audio/ape",
        "wma" to "audio/x-ms-wma",
        "aiff" to "audio/aiff",
        "aif" to "audio/aiff",
    )

    /**
     * Prefer [format] (e.g. "flac", "mp3", "m4a", ...), else the URL path extension (query/fragment ignored),
     * fallback "audio/mpeg".
     */
    fun guess(format: String, url: String): String {
        MIME_BY_KEY[normalize(format)]?.let { return it }
        val path = url.substringBefore('#').substringBefore('?')
        val fileName = path.substringAfterLast('/')
        val extension = if ('.' in fileName) normalize(fileName.substringAfterLast('.')) else ""
        return MIME_BY_KEY[extension] ?: DEFAULT_MIME
    }

    private fun normalize(value: String): String = value.trim().removePrefix(".").lowercase()
}

/**
 * Tiny HTTP/1.1 media proxy for DLNA renderers.
 *
 * Serves `GET|HEAD /dlna/media/{id}` on an ephemeral port bound to all interfaces. Published media that points at
 * `http(s)://` is fetched with [client] (forwarding Range and adding [requestHeaders]); `content://` and `file://`
 * sources are streamed straight from the device with single-range support. Every response carries
 * `Connection: close`.
 */
class DlnaMediaServer(
    context: Context,
    private val client: OkHttpClient,
    private val requestHeaders: (HttpUrl) -> Map<String, String> = { emptyMap() },
) : Closeable {
    private val appContext: Context = context.applicationContext ?: context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serverSocket = ServerSocket(0)
    private val media = ConcurrentHashMap<String, DlnaMedia>()
    @Volatile
    private var closed = false

    init {
        scope.launch { acceptLoop() }
    }

    /** Replaces any previously published media with [item] under [mediaId]. */
    fun publish(mediaId: String, item: DlnaMedia) {
        media.clear()
        media[mediaId] = item
    }

    fun clear() {
        media.clear()
    }

    /** LAN URL a renderer can fetch, or null when no site-local IPv4 address is available. */
    fun mediaUrl(mediaId: String): String? {
        val host = lanAddress() ?: return null
        return "http://$host:${serverSocket.localPort}$MEDIA_PATH_PREFIX$mediaId"
    }

    /** Best-effort pick of the Wi-Fi / Ethernet IPv4 address of this device. */
    fun lanAddress(): String? {
        val raw = try {
            NetworkInterface.getNetworkInterfaces()
        } catch (_: SocketException) {
            return null
        }
        val interfaces: Enumeration<NetworkInterface> = raw ?: return null
        val candidates = ArrayList<Pair<String, String>>()
        for (iface in interfaces) {
            val name = iface.name ?: continue
            if (EXCLUDED_INTERFACE_PREFIXES.any { name.startsWith(it, ignoreCase = true) }) continue
            val usable = runCatching {
                iface.isUp && !iface.isLoopback && !iface.isVirtual && !iface.isPointToPoint
            }.getOrDefault(false)
            if (!usable) continue
            val addresses = runCatching { iface.inetAddresses.toList() }.getOrDefault(emptyList())
            for (address in addresses) {
                if (address !is Inet4Address) continue
                if (address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress) continue
                if (!address.isSiteLocalAddress) continue
                val host = address.hostAddress ?: continue
                candidates += name to host
            }
        }
        if (candidates.isEmpty()) return null
        for (prefix in PREFERRED_INTERFACE_PREFIXES) {
            candidates.firstOrNull { it.first.startsWith(prefix, ignoreCase = true) }?.let { return it.second }
        }
        return candidates.first().second
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { serverSocket.close() }
        scope.cancel()
        media.clear()
    }

    // ---- Accept loop -------------------------------------------------------------------------

    private suspend fun acceptLoop() {
        while (currentCoroutineContext().isActive && !closed) {
            val socket: Socket? = try {
                serverSocket.accept()
            } catch (_: IOException) {
                null
            }
            if (socket == null) {
                if (closed || serverSocket.isClosed) break
                // Transient accept failure; back off briefly instead of spinning.
                delay(50)
                continue
            }
            if (closed) {
                runCatching { socket.close() }
                break
            }
            // Each connection is isolated: a failure must never stop the accept loop.
            scope.launch { runCatching { socket.use { handleConnection(it) } } }
        }
    }

    // ---- HTTP request handling ---------------------------------------------------------------

    private fun handleConnection(socket: Socket) {
        socket.soTimeout = SOCKET_TIMEOUT_MS
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())
        val request = try {
            readRequest(input)
        } catch (_: LineTooLongException) {
            writeSimple(output, 400, "Bad Request", "Request line too long")
            return
        } ?: return
        val headOnly = request.method == "HEAD"
        if (request.method != "GET" && request.method != "HEAD") {
            writeSimple(
                output,
                405,
                "Method Not Allowed",
                "Method Not Allowed",
                headOnly = false,
                extraHeaders = listOf("Allow" to "GET, HEAD"),
            )
            return
        }
        val path = request.target.substringBefore('?').substringBefore('#')
        val mediaId = if (path.startsWith(MEDIA_PATH_PREFIX)) path.substring(MEDIA_PATH_PREFIX.length) else null
        val item = mediaId?.takeIf { it.isNotEmpty() }?.let { media[it] }
        if (item == null) {
            writeSimple(output, 404, "Not Found", "Not Found", headOnly)
            return
        }
        val rangeHeader = request.headers["range"]
        try {
            when (item.url.substringBefore("://", "").lowercase()) {
                "http", "https" -> serveRemote(item, rangeHeader, headOnly, output)
                "content" -> serveContent(item, rangeHeader, headOnly, output)
                "file" -> serveFile(item, rangeHeader, headOnly, output)
                else -> writeSimple(output, 404, "Not Found", "Not Found", headOnly)
            }
            output.flush()
        } catch (_: IOException) {
            // Client disconnected or a write failed; the response may be partially sent already.
        }
    }

    /** Reads the request line and headers; returns null on an empty/EOF or garbled first line. */
    private fun readRequest(input: InputStream): HttpRequest? {
        val reader = LineReader(input)
        val requestLine = reader.readLine() ?: return null
        val parts = requestLine.trim().split(Regex(REQUEST_LINE_PATTERN))
        if (parts.size < 2) return null
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().lowercase()
            if (name.isEmpty() || headers.containsKey(name)) continue
            headers[name] = line.substring(colon + 1).trim()
        }
        return HttpRequest(parts[0].uppercase(), parts[1], headers)
    }

    // ---- Remote (http/https) media -----------------------------------------------------------

    private fun serveRemote(item: DlnaMedia, rangeHeader: String?, headOnly: Boolean, output: OutputStream) {
        val url = item.url.toHttpUrlOrNull()
        if (url == null) {
            writeSimple(output, 502, "Bad Gateway", "Invalid media URL", headOnly)
            return
        }
        val request = try {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", DlnaProtocol.USER_AGENT)
                .header("Accept", "*/*")
            for ((name, value) in requestHeaders(url)) builder.header(name, value)
            if (!rangeHeader.isNullOrBlank()) builder.header("Range", rangeHeader)
            builder.build()
        } catch (_: IllegalArgumentException) {
            writeSimple(output, 502, "Bad Gateway", "Invalid upstream headers", headOnly)
            return
        }
        val response = try {
            client.newCall(request).execute()
        } catch (_: IOException) {
            writeSimple(output, 502, "Bad Gateway", "Upstream unreachable", headOnly)
            return
        }
        response.use { upstream ->
            val body = upstream.body
            if (!upstream.isSuccessful || body == null) {
                writeSimple(output, 502, "Bad Gateway", "Upstream HTTP ${upstream.code}", headOnly)
                return
            }
            val partial = upstream.code == 206
            val headers = ArrayList<Pair<String, String>>(8)
            headers += "Content-Type" to item.mimeType
            headers += "Accept-Ranges" to "bytes"
            headers += "transferMode.dlna.org" to "Streaming"
            headers += "contentFeatures.dlna.org" to DlnaProtocol.DLNA_CONTENT_FEATURES
            upstream.header("Content-Range")?.let { headers += "Content-Range" to it }
            val contentLength = body.contentLength()
            if (contentLength >= 0L) headers += "Content-Length" to contentLength.toString()
            writeHead(output, if (partial) 206 else 200, if (partial) "Partial Content" else "OK", headers)
            if (headOnly) return
            try {
                body.byteStream().use { input -> input.copyTo(output, COPY_BUFFER_SIZE) }
                output.flush()
            } catch (_: IOException) {
                // Renderer closed the connection mid-stream; headers are already on the wire.
            }
        }
    }

    // ---- Local content:// media --------------------------------------------------------------

    private fun serveContent(item: DlnaMedia, rangeHeader: String?, headOnly: Boolean, output: OutputStream) {
        val uri = Uri.parse(item.url)
        val descriptor = try {
            appContext.contentResolver.openAssetFileDescriptor(uri, "r")
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
        if (descriptor == null) {
            writeSimple(output, 404, "Not Found", "Media not found", headOnly)
            return
        }
        descriptor.use { afd ->
            // Negative AFD length means unknown; such sources are always served whole without Content-Length.
            val total = afd.length.takeIf { it >= 0L }
            val plan = planLocal(total, rangeHeader)
            val stream = try {
                afd.createInputStream()
            } catch (_: IOException) {
                null
            }
            if (stream == null) {
                writeSimple(output, 404, "Not Found", "Media not found", headOnly)
                return
            }
            stream.use { input ->
                if (!headOnly && plan.start > 0L) {
                    val skipped = try {
                        skipFully(input, plan.start)
                    } catch (_: IOException) {
                        false
                    }
                    if (!skipped) {
                        writeSimple(output, 404, "Not Found", "Media not found", headOnly)
                        return
                    }
                }
                writeLocalHead(output, item, plan)
                if (!headOnly) streamLocal(input, output, plan.contentLength)
            }
        }
    }

    // ---- Local file:// media -----------------------------------------------------------------

    private fun serveFile(item: DlnaMedia, rangeHeader: String?, headOnly: Boolean, output: OutputStream) {
        val path = Uri.parse(item.url).path
        if (path.isNullOrEmpty()) {
            writeSimple(output, 404, "Not Found", "Media not found", headOnly)
            return
        }
        val file = File(path)
        val stream = if (file.isFile && file.canRead()) {
            try {
                FileInputStream(file)
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            }
        } else {
            null
        }
        if (stream == null) {
            writeSimple(output, 404, "Not Found", "Media not found", headOnly)
            return
        }
        stream.use { input ->
            val channel = input.channel
            val total = try {
                channel.size()
            } catch (_: IOException) {
                -1L
            }
            if (total < 0L) {
                writeSimple(output, 404, "Not Found", "Media not found", headOnly)
                return
            }
            val plan = planLocal(total, rangeHeader)
            if (!headOnly && plan.start > 0L) {
                try {
                    channel.position(plan.start)
                } catch (_: IOException) {
                    writeSimple(output, 404, "Not Found", "Media not found", headOnly)
                    return
                }
            }
            writeLocalHead(output, item, plan)
            if (!headOnly) streamLocal(input, output, plan.contentLength)
        }
    }

    /** Decides between a full 200 body and a 206 range; ranges are honoured only when the total is known. */
    private fun planLocal(totalLength: Long?, rangeHeader: String?): LocalPlan {
        val known = totalLength?.takeIf { it >= 0L }
        if (known != null && known > 0L && rangeHeader != null) {
            val range = HttpRange.parse(rangeHeader, known)
            if (range != null) return LocalPlan(range.start, range.endInclusive, known, partial = true)
        }
        return if (known != null) {
            LocalPlan(0L, known - 1, known, partial = false)
        } else {
            LocalPlan(0L, null, null, partial = false)
        }
    }

    private fun writeLocalHead(output: OutputStream, item: DlnaMedia, plan: LocalPlan) {
        val headers = ArrayList<Pair<String, String>>(8)
        headers += "Content-Type" to item.mimeType
        headers += "Accept-Ranges" to "bytes"
        headers += "transferMode.dlna.org" to "Streaming"
        headers += "contentFeatures.dlna.org" to DlnaProtocol.DLNA_CONTENT_FEATURES
        val end = plan.endInclusive
        val total = plan.totalLength
        if (plan.partial && end != null && total != null) {
            headers += "Content-Range" to "bytes ${plan.start}-$end/$total"
        }
        plan.contentLength?.let { headers += "Content-Length" to it.toString() }
        writeHead(output, if (plan.partial) 206 else 200, if (plan.partial) "Partial Content" else "OK", headers)
    }

    private fun streamLocal(input: InputStream, output: OutputStream, maxBytes: Long?) {
        try {
            copyLimited(input, output, maxBytes)
            output.flush()
        } catch (_: IOException) {
            // Headers were already sent; a renderer closing early mid-body is normal.
        }
    }

    // ---- Stream helpers ----------------------------------------------------------------------

    /** Copies at most [maxBytes] (or until EOF when null); throws IOException for the caller to swallow. */
    private fun copyLimited(input: InputStream, output: OutputStream, maxBytes: Long?) {
        var remaining = maxBytes ?: Long.MAX_VALUE
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        while (remaining > 0L) {
            val want = minOf(remaining, buffer.size.toLong()).toInt()
            val read = input.read(buffer, 0, want)
            if (read <= 0) break
            output.write(buffer, 0, read)
            remaining -= read.toLong()
        }
    }

    /** Advances [input] by exactly [count] bytes; false when the stream ends early. */
    private fun skipFully(input: InputStream, count: Long): Boolean {
        var remaining = count
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
                continue
            }
            // Some content streams report 0 from skip(); fall back to reading and discarding.
            val want = minOf(remaining, buffer.size.toLong()).toInt()
            val read = input.read(buffer, 0, want)
            if (read <= 0) return false
            remaining -= read.toLong()
        }
        return true
    }

    // ---- Response writers --------------------------------------------------------------------

    /** Writes the status line and headers; `Connection: close` is always appended here. */
    private fun writeHead(output: OutputStream, code: Int, reason: String, headers: List<Pair<String, String>>) {
        val text = StringBuilder(256)
        text.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        for ((name, value) in headers) {
            text.append(name).append(": ").append(value).append("\r\n")
        }
        // The proxy keeps no keep-alive state, so every response closes its connection.
        text.append("Connection: close\r\n\r\n")
        output.write(text.toString().toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    /** Writes a small plain-text error response; never throws. */
    private fun writeSimple(
        output: OutputStream,
        code: Int,
        reason: String,
        message: String,
        headOnly: Boolean = false,
        extraHeaders: List<Pair<String, String>> = emptyList(),
    ) {
        val body = message.toByteArray(Charsets.UTF_8)
        val headers = ArrayList<Pair<String, String>>(extraHeaders.size + 2)
        headers += extraHeaders
        headers += "Content-Type" to "text/plain; charset=utf-8"
        headers += "Content-Length" to body.size.toString()
        try {
            writeHead(output, code, reason, headers)
            if (!headOnly) {
                output.write(body)
                output.flush()
            }
        } catch (_: IOException) {
            // The client is already gone; nothing left to do.
        }
    }

    // ---- Private types -----------------------------------------------------------------------

    private data class HttpRequest(val method: String, val target: String, val headers: Map<String, String>)

    /** Planned local response: byte window [start]..[endInclusive] plus length metadata. */
    private data class LocalPlan(
        val start: Long,
        val endInclusive: Long?,
        val totalLength: Long?,
        val partial: Boolean,
    ) {
        /** Body length, or null when the total is unknown (no Content-Length header). */
        val contentLength: Long? get() = endInclusive?.let { it - start + 1 }
    }

    private class LineTooLongException : Exception()

    /** Buffered byte-wise line reader capped at [limit] bytes per line (CRLF or LF terminated). */
    private class LineReader(private val input: InputStream, private val limit: Int = MAX_LINE_LENGTH) {
        fun readLine(): String? {
            val buffer = ByteArrayOutputStream(128)
            while (true) {
                val byte = input.read()
                if (byte == -1) {
                    if (buffer.size() == 0) return null
                    return String(buffer.toByteArray(), Charsets.ISO_8859_1).removeSuffix("\r")
                }
                if (byte == '\n'.code) {
                    return String(buffer.toByteArray(), Charsets.ISO_8859_1).removeSuffix("\r")
                }
                if (buffer.size() >= limit) throw LineTooLongException()
                buffer.write(byte)
            }
        }
    }
}
