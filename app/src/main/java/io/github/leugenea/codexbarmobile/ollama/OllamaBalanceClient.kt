package io.github.leugenea.codexbarmobile.ollama

import io.github.leugenea.codexbarmobile.credentials.SensitiveValue
import io.github.leugenea.codexbarmobile.transport.BoundedHttpExchange
import io.github.leugenea.codexbarmobile.transport.CancellationHandle
import io.github.leugenea.codexbarmobile.transport.ProviderHttpRequest
import io.github.leugenea.codexbarmobile.transport.ReadDeadline
import io.github.leugenea.codexbarmobile.transport.RetryAfter
import io.github.leugenea.codexbarmobile.transport.SystemTransportClock
import io.github.leugenea.codexbarmobile.transport.TransportClock
import io.github.leugenea.codexbarmobile.transport.TransportFailure
import io.github.leugenea.codexbarmobile.transport.TransportResult
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

internal sealed interface OllamaBalanceResult {
    data class Available(val balance: OllamaBalance) : OllamaBalanceResult
    data object Unavailable : OllamaBalanceResult
    data object Malformed : OllamaBalanceResult
    data object Unauthorized : OllamaBalanceResult
    data class RateLimited(val retryAfter: RetryAfter) : OllamaBalanceResult
    data class HttpFailure(val status: Int) : OllamaBalanceResult
    data class TransportError(val category: TransportFailure) : OllamaBalanceResult
}

/** One explicit balance read; no credential storage, fallback endpoint, or application retry. */
internal class OllamaBalanceClient(
    appVersion: String,
    private val clock: TransportClock = SystemTransportClock,
    calls: (OkHttpClient, Request) -> Call = { client, request -> client.newCall(request) },
) {
    private val exchange = BoundedHttpExchange(
        appVersion, clock, calls = calls, readResponseBody = { it == 200 },
        networkInterceptor = { chain ->
            val response = chain.proceed(chain.request())
            // OkHttp handles 503 Retry-After even when connection retries are disabled.
            if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
        },
    )

    fun read(apiKey: SensitiveValue, terminal: (OllamaBalanceResult) -> Unit): CancellationHandle =
        exchange.execute(ProviderHttpRequest.Get(balanceUrl, apiKey), ReadDeadline.after(clock.now())) {
            terminal(project(it))
        }

    suspend fun await(key: SensitiveValue): OllamaBalanceResult = suspendCancellableCoroutine { continuation ->
        if (!continuation.isActive) return@suspendCancellableCoroutine
        // The exchange delivers at most one terminal, even when cancellation races completion.
        val handle = read(key) { continuation.resume(it) }
        continuation.invokeOnCancellation { handle.cancel() }
    }

    private fun project(result: TransportResult): OllamaBalanceResult = when (result) {
        is TransportResult.Failure -> OllamaBalanceResult.TransportError(result.category)
        is TransportResult.Response -> when (result.status) {
            200 -> OllamaBalanceParser.parse(result.body)
            401 -> OllamaBalanceResult.Unauthorized
            429 -> OllamaBalanceResult.RateLimited(result.retryAfter)
            else -> OllamaBalanceResult.HttpFailure(result.status)
        }
    }

    private companion object {
        val balanceUrl = "https://ollama.com/api/balance".toHttpUrl()
    }
}
