package io.github.leugenea.codexbarmobile.ollama

import io.github.leugenea.codexbarmobile.credentials.SensitiveValue
import io.github.leugenea.codexbarmobile.transport.ReadDeadline
import io.github.leugenea.codexbarmobile.transport.ResponseBody
import io.github.leugenea.codexbarmobile.transport.RetryAfter
import io.github.leugenea.codexbarmobile.transport.TransportFailure
import io.github.leugenea.codexbarmobile.transport.TransportTime
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class OllamaBalanceClientTest {
    @Test fun usesFixedHttpsGetWithBearerHeaderAndBoundedNoRedirectPolicy() {
        val wire = Wire()
        val result = wire.read {
            reply(200, """{"included":{"balance_usd":0},"opaque":"$FAKE_KEY"}""")
        }
        val available = result as OllamaBalanceResult.Available
        assertTrue(available.balance is OllamaBalance.Monthly)
        assertEquals("Available(balance=OllamaBalance(redacted))", result.toString())
        assertEquals("https://ollama.com/api/balance", wire.request.url.toString())
        assertEquals("GET", wire.request.method)
        assertNull(wire.request.body)
        assertEquals("Bearer $FAKE_KEY", wire.request.header("Authorization"))
        assertEquals("application/json", wire.request.header("Accept"))
        assertFalse(wire.http.followRedirects)
        assertFalse(wire.http.followSslRedirects)
        assertFalse(wire.http.retryOnConnectionFailure)
        assertEquals(ReadDeadline.MAX_DURATION_MILLIS, wire.http.callTimeoutMillis.toLong())
        assertEquals(ReadDeadline.MAX_DURATION_MILLIS, wire.http.readTimeoutMillis.toLong())
        assertEquals(TimeUnit.MILLISECONDS.toNanos(ReadDeadline.MAX_DURATION_MILLIS), wire.call.timeout().timeoutNanos())
    }

    @Test fun statusAndRetryAfterSurviveOversizedOrUnparseableErrorBodies() {
        val oversized = "x".repeat(ResponseBody.MAX_BYTES + 1)
        assertEquals(OllamaBalanceResult.Unauthorized, Wire().read { reply(401, oversized) })
        assertEquals(OllamaBalanceResult.RateLimited(RetryAfter.NotBefore(2200)),
            Wire().read { reply(429, oversized, "Retry-After" to "2") })
        assertEquals(OllamaBalanceResult.RateLimited(RetryAfter.Invalid),
            Wire().read { reply(429, FAKE_KEY, "Retry-After" to FAKE_KEY) })
        assertEquals(OllamaBalanceResult.RateLimited(RetryAfter.Missing), Wire().read { reply(429, FAKE_KEY) })
        assertEquals(OllamaBalanceResult.HttpFailure(302),
            Wire().read { reply(302, FAKE_KEY, "Location" to "https://elsewhere.invalid/") })
        assertEquals(OllamaBalanceResult.HttpFailure(403), Wire().read { reply(403, FAKE_KEY) })
        assertEquals(OllamaBalanceResult.HttpFailure(503), Wire().read { reply(503, FAKE_KEY) })
    }

    @Test fun serviceUnavailableWithZeroRetryAfterDoesNotRepeatTheGet() {
        assertSingleResponse(503, "0", OllamaBalanceResult.HttpFailure(503))
    }

    @Test fun serviceUnavailableWithOverflowingRetryAfterRemainsAnHttpFailure() {
        assertSingleResponse(503, "2147483648", OllamaBalanceResult.HttpFailure(503))
    }

    @Test fun rateLimitRetryAfterStillReachesTheParser() {
        assertSingleResponse(429, "2", OllamaBalanceResult.RateLimited(RetryAfter.NotBefore(2200)))
    }

    @Test fun mapsMalformedUnavailableOversizedAndNetworkFailuresWithoutRawContent() {
        assertEquals(OllamaBalanceResult.Malformed, Wire().read { reply(200, FAKE_KEY) })
        assertEquals(OllamaBalanceResult.Unavailable, Wire().read { reply(200, "{}") })
        assertEquals(OllamaBalanceResult.TransportError(TransportFailure.BODY_TOO_LARGE), Wire().read {
            reply(200, "x".repeat(ResponseBody.MAX_BYTES + 1))
        })
        val network = Wire().read { fail() }
        assertEquals(OllamaBalanceResult.TransportError(TransportFailure.NETWORK), network)
        assertFalse(network.toString().contains(FAKE_KEY))
    }

    @Test fun cancellationWinsOverLateResponseWithoutAnotherDelivery() {
        val wire = Wire()
        val results = mutableListOf<OllamaBalanceResult>()
        val handle = wire.client.read(key) { results.add(it) }
        handle.cancel()
        assertTrue(wire.call.isCanceled())
        wire.call.reply(200, "{}")
        assertEquals(listOf(OllamaBalanceResult.TransportError(TransportFailure.CANCELLED)), results)
    }

    @Test fun invalidBearerHeaderFailsBeforeCallCreation() {
        val client = OllamaBalanceClient("0.1.0") { _, _ -> error("An invalid key must not reach the wire") }
        val results = mutableListOf<OllamaBalanceResult>()
        val badKey = SensitiveValue.copyOf("$FAKE_KEY\ninvalid".toByteArray())
        client.read(badKey) { results.add(it) }
        assertEquals(listOf(OllamaBalanceResult.TransportError(TransportFailure.INVALID_RESPONSE)), results)
    }

    private fun assertSingleResponse(status: Int, retryAfter: String, expected: OllamaBalanceResult) {
        MockWebServer().apply { start() }.use { server ->
            server.enqueue(MockResponse.Builder().code(status).addHeader("Retry-After", retryAfter).build())
            // A sentinel response makes an unintended follow-up finish rather than hang.
            server.enqueue(MockResponse.Builder().code(403).build())
            val client = OllamaBalanceClient("0.1.0", { TransportTime(Instant.EPOCH, 200) }) { http, request ->
                http.newCall(request.newBuilder().url(server.url(request.url.encodedPath)).build())
            }
            val results = LinkedBlockingQueue<OllamaBalanceResult>()
            val handle = client.read(key) { results.add(it) }
            try {
                val result = results.poll(5, TimeUnit.SECONDS)
                assertEquals("Wire request count for $status with Retry-After: $retryAfter", 1, server.requestCount)
                assertEquals("Terminal result for $status with Retry-After: $retryAfter", expected, result)
            } finally {
                handle.cancel()
            }
        }
    }

    private class Wire {
        lateinit var http: OkHttpClient
        lateinit var request: Request
        lateinit var call: FakeCall
        val client = OllamaBalanceClient("0.1.0", { TransportTime(Instant.EPOCH, 200) }) { http, request ->
            check(!::call.isInitialized)
            this.http = http
            this.request = request
            FakeCall(http.newCall(request)).also { call = it }
        }

        fun read(respond: FakeCall.() -> Unit): OllamaBalanceResult {
            val results = mutableListOf<OllamaBalanceResult>()
            client.read(key) { results.add(it) }
            call.respond()
            assertTrue(call.isCanceled())
            return results.single()
        }
    }

    private class FakeCall(private val delegate: Call) : Call by delegate {
        private lateinit var callback: Callback
        override fun enqueue(responseCallback: Callback) { callback = responseCallback }

        fun reply(status: Int, body: String, header: Pair<String, String>? = null) {
            val builder = Response.Builder().request(request()).protocol(Protocol.HTTP_1_1)
                .code(status).message(FAKE_KEY).body(body.toResponseBody())
            header?.let { builder.header(it.first, it.second) }
            callback.onResponse(this, builder.build())
        }

        fun fail() { callback.onFailure(this, IOException(FAKE_KEY)) }
    }

    private companion object {
        const val FAKE_KEY = "synthetic-key-do-not-send"
        val key = SensitiveValue.copyOf(FAKE_KEY.toByteArray())
    }
}
