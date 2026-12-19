package io.github.currencortex.music.core.dlna

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.TimeUnit

class DlnaSoapClientRetryTest {

    private fun transportInfoResponse(state: String) =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>" +
            "<u:GetTransportInfoResponse xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
            "<CurrentTransportState>$state</CurrentTransportState>" +
            "</u:GetTransportInfoResponse></s:Body></s:Envelope>"

    private fun client() = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .connectTimeout(500, TimeUnit.MILLISECONDS)
        .readTimeout(500, TimeUnit.MILLISECONDS)
        .callTimeout(1, TimeUnit.SECONDS)
        .build()

    @Test
    fun transientTransportFailuresAreRetriedBeforeGivingUp() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(MockResponse().setBody(transportInfoResponse("PLAYING")))
            val soap = UpnpSoapClient(client(), maxRetries = 2, retryDelayMs = { 1L })
            val result = soap.invoke(
                server.url("/control").toString(),
                "urn:schemas-upnp-org:service:AVTransport:1",
                "GetTransportInfo",
                listOf("InstanceID" to "0"),
            )
            assertEquals("PLAYING", result["CurrentTransportState"])
            assertEquals(3, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun exhaustedRetriesSurfaceFriendlyTransientError() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            repeat(3) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) }
            val soap = UpnpSoapClient(client(), maxRetries = 2, retryDelayMs = { 1L })
            try {
                soap.invoke(
                    server.url("/control").toString(),
                    "urn:schemas-upnp-org:service:AVTransport:1",
                    "GetTransportInfo",
                    listOf("InstanceID" to "0"),
                )
                fail("expected DlnaException")
            } catch (e: DlnaException) {
                assertTrue(e.transient)
                assertNotNull(e.message)
                assertTrue(e.message!!.startsWith("无法连接播放设备"))
                assertFalse(e.message!!.contains("failed to connect"))
            }
            assertEquals(3, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun deviceFaultIsNotRetried() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val fault = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><s:Fault>" +
                "<faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>" +
                "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">" +
                "<errorCode>401</errorCode><errorDescription>Invalid Action</errorDescription>" +
                "</UPnPError></detail></s:Fault></s:Body></s:Envelope>"
            server.enqueue(MockResponse().setResponseCode(500).setBody(fault))
            val soap = UpnpSoapClient(client(), maxRetries = 2, retryDelayMs = { 1L })
            try {
                soap.invoke(
                    server.url("/control").toString(),
                    "urn:schemas-upnp-org:service:AVTransport:1",
                    "Bogus",
                )
                fail("expected DlnaException")
            } catch (e: DlnaException) {
                assertEquals(401, e.errorCode)
                assertFalse(e.transient)
            }
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}
