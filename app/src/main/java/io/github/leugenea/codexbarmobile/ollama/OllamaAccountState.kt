package io.github.leugenea.codexbarmobile.ollama

import io.github.leugenea.codexbarmobile.account.AccountStorage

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
    data class Read(val result: OllamaBalanceResult) : OllamaUsage
}
