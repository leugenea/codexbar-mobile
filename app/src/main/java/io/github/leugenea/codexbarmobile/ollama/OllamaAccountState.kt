package io.github.leugenea.codexbarmobile.ollama

import io.github.leugenea.codexbarmobile.UsageReadState
import io.github.leugenea.codexbarmobile.account.AccountStorage
import io.github.leugenea.codexbarmobile.transport.TransportTime
import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface OllamaConnectResult {
    data object Added : OllamaConnectResult
    data object NameConflict : OllamaConnectResult
    data object StorageFailure : OllamaConnectResult
    data class Pending(val address: AccountStorage) : OllamaConnectResult
    data class VerificationFailed(val result: OllamaBalanceResult) : OllamaConnectResult
}

/** A single submission from one settings presentation; never retains the key. */
internal class OllamaRecoveryAttempt(val address: AccountStorage, val selectionEpoch: Any, val ownerToken: Any,
    private val screenCurrent: () -> Boolean) {
    private val live = AtomicBoolean(true)
    private val used = AtomicBoolean()
    fun claim() = used.compareAndSet(false, true)
    fun isCurrent() = live.get() && screenCurrent()
    fun admitCommit() = screenCurrent() && live.compareAndSet(true, false)
    fun revokeBeforeCommit() = live.compareAndSet(true, false)
    fun close() { revokeBeforeCommit() }
}

internal sealed interface OllamaRecoveryResult {
    data object Replaced : OllamaRecoveryResult
    data object Obsolete : OllamaRecoveryResult
    data object KeyKept : OllamaRecoveryResult
    data object OldKeyUnconfirmed : OllamaRecoveryResult
    data object NewKeyUnconfirmed : OllamaRecoveryResult
    data object BackgroundUnconfirmed : OllamaRecoveryResult
    data class Rejected(val result: OllamaBalanceResult) : OllamaRecoveryResult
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
