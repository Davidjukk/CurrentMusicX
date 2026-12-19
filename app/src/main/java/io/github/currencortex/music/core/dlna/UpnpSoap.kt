package io.github.currencortex.music.core.dlna

import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Node
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Playback position reported by AVTransport.GetPositionInfo; both values are 0 when unknown. */
data class DlnaPlaybackPosition(val positionMs: Long, val durationMs: Long)

/** SOAP 1.1 envelope builder/parser for UPnP control calls. Pure string/DOM logic, no Android dependencies. */
object SoapMessages {
    private const val SOAP_ENVELOPE_NS = "http://schemas.xmlsoap.org/soap/envelope/"
    private const val SOAP_ENCODING_NS = "http://schemas.xmlsoap.org/soap/encoding/"

    /** Build the SOAP envelope for [action] on [serviceType]; every argument value is XML-escaped. */
    fun envelope(serviceType: String, action: String, arguments: List<Pair<String, String>>): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        append("<s:Envelope xmlns:s=\"").append(SOAP_ENVELOPE_NS)
        append("\" s:encodingStyle=\"").append(SOAP_ENCODING_NS).append("\">")
        append("<s:Body><u:").append(action).append(" xmlns:u=\"").append(XmlDocuments.escapeText(serviceType)).append("\">")
        for ((name, value) in arguments) {
            append('<').append(name).append('>').append(XmlDocuments.escapeText(value)).append("</").append(name).append('>')
        }
        append("</u:").append(action).append("></s:Body></s:Envelope>")
    }

    /**
     * Parse a SOAP response into a map of the *Response element's direct children (localName -> trimmed text).
     * Throws [DlnaException] for a SOAP Fault or an unparseable document.
     */
    fun parseResponse(xml: String): Map<String, String> {
        val document = runCatching { XmlDocuments.parse(xml) }.getOrNull()
            ?: throw DlnaException("播放设备返回了无法解析的响应")
        val body = XmlDocuments.firstDescendant(document, "Body")
            ?: throw DlnaException("播放设备返回了无法解析的响应")
        val response = XmlDocuments.childElements(body).firstOrNull()
            ?: throw DlnaException("播放设备返回了空响应")
        if (XmlDocuments.localName(response) == "Fault") {
            throw parseFault(xml) ?: DlnaException("播放设备返回了未知错误")
        }
        val result = LinkedHashMap<String, String>()
        for (element in XmlDocuments.childElements(response)) {
            result[XmlDocuments.localName(element)] = element.textContent?.trim().orEmpty()
        }
        return result
    }

    /**
     * Extract a UPnP error (<UPnPError><errorCode>..</errorCode><errorDescription>..</errorDescription></UPnPError>).
     * Returns null when the document is malformed or carries no numeric error code.
     */
    fun parseFault(xml: String): DlnaException? {
        val document = runCatching { XmlDocuments.parse(xml) }.getOrNull() ?: return null
        // Prefer the UPnPError element; fall back to a document-wide search for devices that wrap it differently.
        val errorScope: Node = XmlDocuments.firstDescendant(document, "UPnPError") ?: document.documentElement ?: return null
        val code = XmlDocuments.firstDescendant(errorScope, "errorCode")?.textContent?.trim()?.toIntOrNull() ?: return null
        val description = XmlDocuments.firstDescendant(errorScope, "errorDescription")?.textContent?.trim().orEmpty()
        return DlnaException("设备返回错误 $code：$description", code)
    }
}

/** UPnP AVTransport duration/position time format ("H:MM:SS[.fff]"). */
object UpnpTime {
    // Hours may have any number of digits; minutes/seconds are 1-2 digits and validated to be < 60 below.
    private val DURATION_PATTERN = Regex("(\\d+):(\\d{1,2}):(\\d{1,2})(?:\\.(\\d+))?")

    /** Parse "H:MM:SS" / "HH:MM:SS.mmm" into milliseconds; null for blank, NOT_IMPLEMENTED or invalid input. */
    fun parse(value: String?): Long? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return null
        val match = DURATION_PATTERN.matchEntire(text) ?: return null
        val hours = match.groupValues[1].toLongOrNull() ?: return null
        val minutes = match.groupValues[2].toLongOrNull() ?: return null
        val seconds = match.groupValues[3].toLongOrNull() ?: return null
        if (minutes > 59L || seconds > 59L) return null
        // Fractional seconds: ".5" -> 500 ms, ".123456" -> 123 ms (truncated to millisecond precision).
        val fraction = match.groupValues[4]
        val millis = if (fraction.isEmpty()) {
            0L
        } else {
            fraction.take(3).padEnd(3, '0').toLongOrNull() ?: return null
        }
        // Reject absurd hour counts that would overflow the millisecond arithmetic.
        if (hours > Long.MAX_VALUE / 3_600_000L) return null
        return ((hours * 60L + minutes) * 60L + seconds) * 1000L + millis
    }

    /** Format milliseconds as "HH:MM:SS"; negative values are clamped to zero. */
    fun format(milliseconds: Long): String {
        val totalSeconds = milliseconds.coerceAtLeast(0L) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, seconds)
    }
}

/**
 * Minimal UPnP SOAP client. Intentionally free of Android imports so it can be exercised by JVM unit tests.
 *
 * Transport failures (connect refused/timeout, dropped socket) are retried a couple of times with a
 * short backoff before surfacing, so a brief Wi‑Fi hiccup never tears down an active cast.
 */
class UpnpSoapClient(
    private val client: OkHttpClient,
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val retryDelayMs: (attempt: Int) -> Long = { attempt -> 400L * (1L shl attempt.coerceIn(0, 3)) },
) {

    /**
     * Invoke [action] on [serviceType] at [controlUrl]. Returns the response arguments keyed by their
     * element local name. Non-2xx responses surface as UPnP faults, transport failures as [DlnaException].
     */
    suspend fun invoke(
        controlUrl: String,
        serviceType: String,
        action: String,
        arguments: List<Pair<String, String>> = emptyList(),
    ): Map<String, String> {
        val request = try {
            Request.Builder()
                .url(controlUrl)
                .header("Content-Type", "text/xml; charset=utf-8")
                .header("SOAPACTION", "\"$serviceType#$action\"")
                .header("User-Agent", DlnaProtocol.USER_AGENT)
                .post(SoapMessages.envelope(serviceType, action, arguments).toRequestBody(XML_MEDIA_TYPE))
                .build()
        } catch (e: IllegalArgumentException) {
            throw DlnaException("播放设备的控制地址无效")
        }
        var lastError: IOException? = null
        val attempts = maxRetries.coerceAtLeast(0) + 1
        for (attempt in 0 until attempts) {
            try {
                val (code, text) = execute(request)
                if (code in 200..299) return SoapMessages.parseResponse(text)
                // UPnP devices send SOAP faults with HTTP 500; keep the UPnP error code when present.
                val fault = SoapMessages.parseFault(text)
                if (fault != null) {
                    // 501 Action Failed is often transient (device busy switching tracks).
                    if (fault.errorCode == 501) {
                        throw DlnaException(fault.message.orEmpty(), fault.errorCode, transient = true, cause = fault)
                    }
                    throw fault
                }
                throw DlnaException("设备返回错误 HTTP $code", transient = code >= 500)
            } catch (e: IOException) {
                lastError = e
                if (attempt + 1 < attempts) delay(retryDelayMs(attempt))
            }
        }
        throw DlnaException(CONNECT_FAILED_MESSAGE, transient = true, cause = lastError)
    }

    /** One cancellable HTTP round-trip; cancellation aborts the in-flight socket instead of waiting for a timeout. */
    private suspend fun execute(request: Request): Pair<Int, String> = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching { response.use { it.code to it.body?.string().orEmpty() } }
                if (!continuation.isActive) return
                result.fold(
                    onSuccess = { continuation.resume(it) },
                    onFailure = { continuation.resumeWithException(it as? IOException ?: IOException(it)) },
                )
            }
        })
    }

    private companion object {
        const val DEFAULT_MAX_RETRIES = 2
        const val CONNECT_FAILED_MESSAGE = "无法连接播放设备，请确认设备已开机并与手机处于同一 Wi‑Fi"
        val XML_MEDIA_TYPE = "text/xml; charset=utf-8".toMediaType()
    }
}

/**
 * Typed AVTransport facade over [UpnpSoapClient].
 * Every AVTransport action targets InstanceID "0"; response keys are matched case-insensitively.
 */
class DlnaDeviceClient(private val soap: UpnpSoapClient) {

    suspend fun setAvTransportUri(renderer: DlnaRenderer, uri: String, metadata: String) {
        av(renderer, "SetAVTransportURI", "InstanceID" to "0", "CurrentURI" to uri, "CurrentURIMetaData" to metadata)
    }

    suspend fun play(renderer: DlnaRenderer) {
        av(renderer, "Play", "InstanceID" to "0", "Speed" to "1")
    }

    suspend fun pause(renderer: DlnaRenderer) {
        av(renderer, "Pause", "InstanceID" to "0")
    }

    suspend fun stop(renderer: DlnaRenderer) {
        av(renderer, "Stop", "InstanceID" to "0")
    }

    suspend fun seek(renderer: DlnaRenderer, positionMs: Long) {
        av(renderer, "Seek", "InstanceID" to "0", "Unit" to "REL_TIME", "Target" to UpnpTime.format(positionMs))
    }

    suspend fun getTransportState(renderer: DlnaRenderer): String? {
        val result = av(renderer, "GetTransportInfo", "InstanceID" to "0")
        return result.lookup("CurrentTransportState")?.takeIf { it.isNotEmpty() }
    }

    suspend fun getPosition(renderer: DlnaRenderer): DlnaPlaybackPosition {
        val result = av(renderer, "GetPositionInfo", "InstanceID" to "0")
        return DlnaPlaybackPosition(
            positionMs = UpnpTime.parse(result.lookup("RelTime")) ?: 0L,
            durationMs = UpnpTime.parse(result.lookup("TrackDuration")) ?: 0L,
        )
    }

    private suspend fun av(renderer: DlnaRenderer, action: String, vararg arguments: Pair<String, String>): Map<String, String> =
        soap.invoke(
            renderer.avTransportControlUrl,
            renderer.avTransportServiceType.ifBlank { "${DlnaProtocol.AV_TRANSPORT}:1" },
            action,
            arguments.toList(),
        )

    // UPnP action results are matched by name; casing is normalized because a few stacks vary it.
    private fun Map<String, String>.lookup(name: String): String? =
        entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.trim()
}
