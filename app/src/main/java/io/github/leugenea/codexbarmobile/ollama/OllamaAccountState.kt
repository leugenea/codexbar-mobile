package io.github.leugenea.codexbarmobile.ollama

import io.github.leugenea.codexbarmobile.account.AccountStorage
import io.github.leugenea.codexbarmobile.transport.TransportTime

internal sealed interface OllamaConnectResult {
    data object Added : OllamaConnectResult
    data object NameConflict : OllamaConnectResult
    data object StorageFailure : OllamaConnectResult
    data class Pending(val address: AccountStorage) : OllamaConnectResult
    data class VerificationFailed(val result: OllamaBalanceResult) : OllamaConnectResult
}

internal sealed interface OllamaUsage {
    data object Refreshing : OllamaUsage
    data object StorageFailure : OllamaUsage
    // Null means no write was attempted (verification or unsuccessful refresh).
    // Identity distinguishes completed manual reads even if a transport reuses its result.
    class Read(val result: OllamaBalanceResult, val observedAt: TransportTime?, val historyWrite: OllamaHistoryWrite? = null) : OllamaUsage
}
