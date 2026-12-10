package io.github.leugenea.codexbarmobile.ollama

import io.github.leugenea.codexbarmobile.UsageReadState
import io.github.leugenea.codexbarmobile.account.AccountStorage
import io.github.leugenea.codexbarmobile.transport.TransportTime

internal sealed interface OllamaConnectResult {
    data object Added : OllamaConnectResult
    data object NameConflict : OllamaConnectResult
    data object StorageFailure : OllamaConnectResult
    data class Pending(val address: AccountStorage) : OllamaConnectResult
    data class VerificationFailed(val result: OllamaBalanceResult) : OllamaConnectResult
}

internal sealed interface OllamaReadProblem {
    data object StorageFailure : OllamaReadProblem
    class Provider(val result: OllamaBalanceResult) : OllamaReadProblem
}

/** A successful response without balance supersedes data, unlike a failed attempt. */
internal class OllamaLiveObservation(
    val balance: OllamaBalance?,
    val observedAt: TransportTime,
    val historyWrite: OllamaHistoryWrite? = null,
)

internal data class OllamaUsage(
    val read: UsageReadState<OllamaLiveObservation, OllamaReadProblem> = UsageReadState(),
    val refreshing: Boolean = false,
) {
    val unauthorized get() = (read.attempt as? OllamaReadProblem.Provider)?.result == OllamaBalanceResult.Unauthorized
    val storageFailure get() = read.attempt == OllamaReadProblem.StorageFailure

    fun observed(observation: OllamaLiveObservation) =
        copy(read = read.succeeded(observation, null, observation.observedAt.monotonicMillis), refreshing = false)

    fun failed(problem: OllamaReadProblem) = copy(read = read.failed(problem), refreshing = false)
}
