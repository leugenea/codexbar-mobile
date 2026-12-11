package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.BackgroundRefreshRejection.RECENT_SUCCESS
import io.github.leugenea.codexbarmobile.BackgroundRefreshRejection.STALE_LIFETIME
import io.github.leugenea.codexbarmobile.BackgroundRefreshRejection.STORAGE_UNAVAILABLE
import io.github.leugenea.codexbarmobile.auth.AuthState
import io.github.leugenea.codexbarmobile.auth.DeviceCodeAuthenticator
import io.github.leugenea.codexbarmobile.credentials.*
import io.github.leugenea.codexbarmobile.history.*
import io.github.leugenea.codexbarmobile.account.*

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

internal enum class ConnectionPhase { RESTORING, IDLE, AUTHENTICATING, READING, OBSERVED, RESTORED, CANCELLED, SIGNING_OUT, SIGNED_OUT, REAUTH_REQUIRED, FAILED }
internal enum class ConnectionProblem { STORAGE, AUTH, READ, BROWSER }

/** Nonpersistable account-operation permission; also used by confirmed removal. */
internal class AccountRemoval

/** Never serialize this state. Diagnostics deliberately omit even the in-memory code. */
internal class ConnectionState(
    val phase: ConnectionPhase,
    val auth: AuthState = AuthState.Idle,
    val observations: FeasibilityObservations? = null,
    val problem: ConnectionProblem? = null,
    val refresh: UsageRefreshState = UsageRefreshState(),
    val operation: AccountRemoval? = null,
) {
    val busy: Boolean get() = phase in setOf(ConnectionPhase.RESTORING, ConnectionPhase.AUTHENTICATING, ConnectionPhase.READING, ConnectionPhase.SIGNING_OUT)
    override fun toString(): String = "ConnectionState(phase=$phase, binding=UNRESOLVED, identity=UNVERIFIED, problem=$problem)"
}

/** Diagnostic-only dispatch ticket for the exact public foreground ingress; never an authority. */
@androidx.annotation.VisibleForTesting(otherwise = androidx.annotation.VisibleForTesting.PACKAGE_PRIVATE)
internal class UsageForegroundCommand(val observer: Any, val foreground: Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<UsageForegroundCommand>
}

/**
 * One retained entry session under the process holder. Commands, request admission and publication
 * runs on one serial coroutine dispatcher. Protected I/O suspends off that dispatcher.
 * Activities only observe/submit commands; finishing the last Activity has no side effect.
 */
internal class ConnectionController(
    private val store: CredentialStore,
    private val authenticator: DeviceCodeAuthenticator,
    reader: NativeFeasibilityReader,
    scope: CoroutineScope,
    private val storageReady: Boolean = true,
    private val mutationDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val storageWaitMillis: Long = 5_000L,
    private val storageDispatcher: CoroutineDispatcher = Dispatchers.IO,
    refreshClock: io.github.leugenea.codexbarmobile.transport.TransportClock = reader.clock,
    private val history: HistoryLifetimeCoordinator? = null,
    historyQueueCapacity: Int = 16,
    private val backgroundEnrollment: (BackgroundRefreshTarget) -> Unit = {},
    private val savedAccount: () -> Boolean = { false },
    pendingAddition: Boolean = false,
) {
    private val ownerJob = SupervisorJob(scope.coroutineContext[Job])
    private val ownerScope = CoroutineScope(scope.coroutineContext + ownerJob + mutationDispatcher)
    private val mutableAccountRemoval = MutableStateFlow(AccountRemoval())
    private val mutableState = MutableStateFlow(ConnectionState(ConnectionPhase.RESTORING, operation = accountRemoval))
    val state: StateFlow<ConnectionState> = mutableState
    private val mutableName = MutableStateFlow<AccountNameState?>(null)
    internal val accountName: StateFlow<AccountNameState?> = mutableName
    private var nameWrite: Deferred<Boolean>? = null
    internal val session = reader.session(store, ownerScope, storageDispatcher, ::sessionInvalidated, ::removeHistory)
    private val authenticatedReader = AuthenticatedProviderReader(session, reader)
    private var work: Job? = null
    private var revision = 0L
    internal val accountRemovalPermissions: StateFlow<AccountRemoval> = mutableAccountRemoval
    internal val accountRemoval: AccountRemoval get() = mutableAccountRemoval.value
    internal val hasSavedAccount: Boolean get() = savedAccount()
    private var generation: SessionGeneration? = null
    private var deletion: Deferred<CredentialResult<Unit>>? = null
    private var historyDeletion: Deferred<HistoryDeleteOutcome>? = null
    private var historyCleanup: HistoryDeletion? = null
    private var historyRestore: Job? = null
    private var historyImport: Deferred<HistoryImportOutcome>? = null
    private var backgroundHistoryInterests = 0
    private var localHistoryInterests = 0
    private var pauseAfterLocalHistory = false
    private var backgroundSession: SessionGeneration? = null
    private var retryRestoreAt: Long? = null
    private var closed = false
    private val stopped = CompletableDeferred<Unit>()
    private val historyRecorder = UsageHistoryRecorder(ownerScope, storageDispatcher, historyQueueCapacity)
    internal val historySnapshots = historyRecorder.state
    private val usageRefresh = UsageRefresh(ownerScope, refreshClock, ::refreshUsage, ::refreshChanged)

    init { if (!pendingAddition) work = ownerScope.launch { restore() } }

    /** Called only by the owner's private candidate operation; no session or quota authority yet. */
    internal suspend fun prepareAddition(name: AccountDisplayName,
        report: (AuthState) -> Unit): PreparedAddition = coroutineScope {
        val coordinator = requireNotNull(history)
        val active = store.openSession().also { generation = it; coordinator.open(it) }
        if (!withContext(storageDispatcher) { coordinator.stage(active) }) return@coroutineScope PreparedAddition.StorageFailure
        val terminal = try { authenticateAddition(active, report) } finally { authenticator.cancel() }
        if (terminal !is AuthState.Connected) return@coroutineScope PreparedAddition.AuthFailure
        val credentials = withContext(storageDispatcher) { store.read(terminal.generation) }
        if (credentials !is CredentialResult.Success) return@coroutineScope PreparedAddition.StorageFailure
        val partition = withContext(storageDispatcher) { coordinator.activateAddition(active, name) }
            ?: return@coroutineScope PreparedAddition.StorageFailure
        PreparedAddition.Ready(terminal, credentials.value, partition)
    }

    private suspend fun CoroutineScope.authenticateAddition(active: SessionGeneration, report: (AuthState) -> Unit): AuthState {
        authenticator.start(this, active)
        return authenticator.state.first {
            if (it !is AuthState.Connected) report(it)
            it is AuthState.Connected || it is AuthState.Failed || it == AuthState.Cancelled
        }
    }

    internal fun verificationForAddition(expected: AuthState.AwaitingUser): String? =
        expected.verificationUrl.takeIf { authenticator.canCopyUserCode(expected) }

    /** Called on the same owner lane after catalog durability, before exposing this controller. */
    internal fun acceptAddition(prepared: PreparedAddition.Ready) {
        session.adopt(prepared.envelope)
        publishName()
        publish(0, ConnectionState(ConnectionPhase.RESTORED, prepared.auth))
        enrollBackground(prepared.envelope.generation)
    }

    private suspend fun restore(owner: Long = 0) {
        retryRestoreAt = null
        if (!storageReady) { publish(owner, storageFailure()); return }
        val restoredGeneration = store.openSession().also { generation = it }
        val restored = ownerScope.async(storageDispatcher) { store.read(restoredGeneration) }.await()
        if (!current(owner)) return
        when (restored) {
            is CredentialResult.Success -> {
                restoreHistory(restoredGeneration)
                if (!completeHistoryRestoration(owner, restoredGeneration)) return
                session.adopt(restored.value)
                publishName()
                publish(owner, ConnectionState(ConnectionPhase.RESTORED))
                if (usageRefresh.hasForegroundObservers) resumeHistory()
            }
            is CredentialResult.Failure -> restoreFailure(owner, restored)
        }
    }

    private suspend fun restoreFailure(owner: Long, result: CredentialResult.Failure) {
        val phase = when (result.category) {
            CredentialFailure.MISSING -> missingCredentials()
            CredentialFailure.KEY_LOST, CredentialFailure.CORRUPT -> {
                removeCredentials()
                if (awaitDeletion()) ConnectionPhase.REAUTH_REQUIRED else ConnectionPhase.FAILED
            }
            else -> { retryRestoreAt = owner; ConnectionPhase.FAILED }
        }
        publish(owner, ConnectionState(phase, problem = if (phase == ConnectionPhase.IDLE) null else ConnectionProblem.STORAGE))
    }

    private suspend fun restoreHistory(active: SessionGeneration) {
        history?.open(active)
        ownerScope.async(storageDispatcher) { history?.restore(active) }.await()
        pauseHistoryIfUnobserved()
        bindHistory(active)
    }

    /** Continue only for the captured lifetime; interrupted removal uses one combined barrier. */
    private suspend fun completeHistoryRestoration(owner: Long, active: SessionGeneration): Boolean {
        if (!current(owner) || generation !== active || !store.isActive(active) || cleanupPending()) return false
        if (history?.catalogReady == false) {
            // A failed required catalog commit also closes an already-adopted session.
            // Retirement preserves settled storage; existing uncertain-rotation quarantine remains.
            val failedOwner = if (session.snapshot() is SessionResult.Ready) retire() else owner
            retryRestoreAt = failedOwner
            publish(failedOwner, storageFailure())
            return false
        }
        if (history?.requiresRemoval != true) return true
        usageRefresh.reset()
        removeCredentials()
        publish(owner, if (awaitDeletion()) ConnectionState(ConnectionPhase.REAUTH_REQUIRED) else storageFailure())
        return false
    }

    private suspend fun missingCredentials(): ConnectionPhase {
        if (history == null) return ConnectionPhase.IDLE
        removeCredentials()
        return if (!awaitDeletion()) ConnectionPhase.FAILED
            else if (savedAccount()) ConnectionPhase.REAUTH_REQUIRED else ConnectionPhase.IDLE
    }

    /** M4a-5/#8 seam: capture with the exact adopted runtime generation, never a slot UUID. */
    internal fun historyCapability(active: SessionGeneration): HistoryRuntimeAccess? =
        if (store.isActive(active)) history?.capability(active) else null

    internal val historyAvailability: HistoryAvailability
        get() = history?.availability ?: HistoryAvailability.UNAVAILABLE

    private fun removeHistory(disposition: CleanupDisposition = CleanupDisposition.RETAIN) {
        mutableAccountRemoval.value = AccountRemoval()
        mutableName.value = null
        backgroundSession = null
        backgroundHistoryInterests = 0
        val coordinator = history ?: return
        if (historyDeletion != null && !removesRetainedCleanup(disposition)) return
        historyRecorder.retire()
        val reserved = coordinator.beginDeletion(disposition).also { historyCleanup = it }
        historyDeletion = ownerScope.async(storageDispatcher) { reserved.complete() }
    }

    private fun removesRetainedCleanup(disposition: CleanupDisposition) =
        disposition == CleanupDisposition.REMOVE && historyCleanup?.catalogSettled == true && historyCleanup?.disposition == CleanupDisposition.RETAIN

    private fun command(context: CoroutineContext = EmptyCoroutineContext, action: suspend () -> Unit) {
        ownerScope.launch(context) { if (!closed) action() }
    }

    fun connect() = connect(accountRemoval)

    /** Capture from the rendered state, not whichever lifetime receives a delayed click. */
    internal fun connect(expected: AccountRemoval?) = command {
        if (expected !== accountRemoval) return@command
        if (!storageReady || mutableState.value.busy || cleanupPending()) return@command
        // A healthy explicit replacement removes its old local identity; reauthorization keeps it.
        // Capture before retirement can quarantine an unfinished rotation and clear the session.
        val disposition = if (session.snapshot() is SessionResult.Ready) CleanupDisposition.REMOVE else CleanupDisposition.RETAIN
        val owner = retire(disposition)
        retryFailedDeletion()
        removeCredentials(disposition)
        updateState(ConnectionState(ConnectionPhase.AUTHENTICATING))
        work = ownerScope.launch { login(owner, disposition) }
    }

    private suspend fun login(owner: Long, disposition: CleanupDisposition) {
        if (!awaitCleanup(owner, disposition)) { publish(owner, storageFailure()); return }
        if (!current(owner)) return
        historyDeletion = null // The preceding combined barrier has actually settled.
        val next = store.openSession().also { generation = it; history?.open(it) }
        ownerScope.async(storageDispatcher) { history?.stage(next) }.await()
        if (!current(owner)) return
        authenticator.start(ownerScope, next)
        val terminal = authenticator.state.first { auth ->
            publish(owner, ConnectionState(ConnectionPhase.AUTHENTICATING, auth))
            auth is AuthState.Connected || auth is AuthState.Failed || auth == AuthState.Cancelled
        }
        if (terminal !is AuthState.Connected) {
            publish(owner, ConnectionState(ConnectionPhase.FAILED, terminal, problem = ConnectionProblem.AUTH))
            return
        }
        connected(owner, terminal)
    }

    private suspend fun connected(owner: Long, terminal: AuthState.Connected) {
        val credentials = ownerScope.async(storageDispatcher) { store.read(terminal.generation) }.await()
        if (!current(owner)) return
        when (credentials) {
            is CredentialResult.Failure -> {
                removeCredentials()
                awaitDeletion()
                publish(owner, storageFailure())
            }
            is CredentialResult.Success -> {
                ownerScope.async(storageDispatcher) { history?.activate(terminal.generation) }.await()
                if (!current(owner)) return
                if (!completeHistoryRestoration(owner, terminal.generation)) return
                session.adopt(credentials.value)
                publishName()
                pauseHistoryIfUnobserved()
                bindHistory(terminal.generation)
                publish(owner, ConnectionState(ConnectionPhase.RESTORED, terminal))
                enrollBackground(terminal.generation)
                usageRefresh.request()
            }
        }
    }

    fun readUsage(refreshSession: Boolean = false) = command { requestUsage(refreshSession) }

    /** A dashboard gesture is valid only on its captured root, before read or enrollment. */
    internal fun readUsage(current: () -> Boolean, authority: RefreshAuthority? = null, refreshSession: Boolean = false) = command {
        if (authority != null) authority.admit { requestUsage(refreshSession, authority = authority) }
        else if (current()) requestUsage(refreshSession)
    }

    private fun requestUsage(refreshSession: Boolean, selection: Boolean = false, enroll: Boolean = true,
        authority: RefreshAuthority? = null) {
        if (cleanupPending() || session.snapshot() !is SessionResult.Ready) return
        if (enroll) generation?.let(::enrollBackground)
        usageRefresh.request(refreshSession, explicit = true, selection = selection, authority = authority)
    }

    private fun enrollBackground(active: SessionGeneration) {
        val partition = history?.lifetime(active) ?: return
        backgroundEnrollment(BackgroundRefreshTarget(partition))
    }

    /** Capture for enrollment only after protected restoration; construction/launch stays dormant. */
    internal suspend fun backgroundRefreshTarget(): BackgroundRefreshTarget? = withContext(mutationDispatcher) {
        val owner = revision
        if (mutableState.value.phase == ConnectionPhase.RESTORING) work?.join()
        if (!current(owner) || cleanupPending()) return@withContext null
        val ready = session.snapshot() as? SessionResult.Ready ?: return@withContext null
        history?.lifetime(ready.envelope.generation)?.let(::BackgroundRefreshTarget)
    }

    /** Read only on the process mutation lane; this is not a physical-deletion failure. */
    internal fun pendingCatalogSettlement(partition: HistoryPartition): HistoryDeletion? =
        historyCleanup?.takeIf { !closed && it.pendingCatalogPartition == partition }

    /** The exact ticket already passed both physical barriers when it attempted catalog settlement. */
    internal suspend fun resumeCatalogSettlement(ticket: HistoryDeletion) {
        if (closed || historyCleanup !== ticket || ticket.pendingCatalogPartition == null) return
        val owner = revision
        val settlement = ownerScope.async {
            if (!settleDeletionCatalog(ticket)) return@async
            val state = mutableState.value
            if (historyCleanup === ticket && state.phase == ConnectionPhase.FAILED && state.problem == ConnectionProblem.STORAGE) {
                val phase = if (ticket.disposition == CleanupDisposition.REMOVE) ConnectionPhase.SIGNED_OUT else ConnectionPhase.REAUTH_REQUIRED
                publish(owner, ConnectionState(phase))
            }
        }
        withTimeoutOrNull(storageWaitMillis) { settlement.await() }
    }

    /** Only the exact receipt or this controller's failed ticket for the same partition can retry cleanup. */
    internal suspend fun recoverBackgroundDeletion(expected: BackgroundRefreshTarget, receiptDisposition: CleanupDisposition?,
        stillAddressed: () -> Boolean): Boolean =
        withContext(mutationDispatcher) {
            if (closed || !stillAddressed()) return@withContext false
            val disposition = receiptDisposition ?: historyCleanup?.takeIf {
                it.partition == expected.partition && it.failed()
            }?.disposition ?: return@withContext false
            if (receiptDisposition != null) {
                retryBackgroundRestore()
                if (mutableState.value.phase == ConnectionPhase.RESTORING) {
                    work?.join()
                    return@withContext true
                }
            }
            if (cleanupPending() || mutableState.value.phase != ConnectionPhase.FAILED ||
                mutableState.value.problem != ConnectionProblem.STORAGE) return@withContext true
            val owner = revision
            retryFailedDeletion()
            removeCredentials(disposition)
            publish(owner, ConnectionState(ConnectionPhase.SIGNING_OUT))
            work = ownerScope.launch {
                publish(owner, if (awaitDeletion()) ConnectionState(ConnectionPhase.REAUTH_REQUIRED) else storageFailure())
            }
            work?.join()
            true
        }

    /** A worker supplies its enrolled lifetime. It never retries auth as an explicit user action. */
    internal suspend fun refreshInBackground(expected: BackgroundRefreshTarget, minimumSuccessAgeMillis: Long = 0,
        stillAddressed: () -> Boolean = { true }): BackgroundRefreshOutcome = withContext(mutationDispatcher) {
        // An unconfirmed catalog provides no evidence that an enrolled lifetime is stale.
        if (!storageReady) return@withContext BackgroundRefreshOutcome.Rejected(STORAGE_UNAVAILABLE)
        retryBackgroundRestore()
        val owner = revision
        if (mutableState.value.phase == ConnectionPhase.RESTORING) work?.join()
        val active = resolveBackgroundGeneration(owner, expected)
            ?: return@withContext backgroundRejection(owner, expected)
        if (!stillAddressed()) return@withContext BackgroundRefreshOutcome.Rejected(STORAGE_UNAVAILABLE)
        if (usageRefresh.recentSuccess(minimumSuccessAgeMillis))
            return@withContext BackgroundRefreshOutcome.Rejected(RECENT_SUCCESS)
        val interest = BackgroundRefreshInterest(
            if (history?.lifetime(active) == expected.partition) usageRefresh.retainBackgroundFlight() else null)
        acquireBackgroundHistory(active)
        val settlement = ownerScope.async(start = CoroutineStart.UNDISPATCHED) {
            try { completeBackgroundRefresh(owner, active, expected, interest, stillAddressed) }
            finally { historyRecorder.settled(); releaseBackgroundHistory(active) }
        }
        try { settlement.await() }
        finally {
            interest.attached = false
            interest.flight?.let { usageRefresh.releaseBackground(it) }
        }
    }

    private fun retryBackgroundRestore() {
        // A failed quarantine/cleanup is never a reason to open a fresh generation.
        if (closed || retryRestoreAt != revision || historyDeletion != null || cleanupPending()) return
        val owner = revision
        retryRestoreAt = null
        publish(owner, ConnectionState(ConnectionPhase.RESTORING))
        work = ownerScope.launch { restore(owner) }
    }

    private suspend fun resolveBackgroundGeneration(owner: Long, expected: BackgroundRefreshTarget): SessionGeneration? {
        val active = protectedBackgroundGeneration(owner) ?: return null
        // Legacy metadata may not yet identify a lifetime. Recheck storage without
        // acquiring network/recorder interest or treating an unknown binding as stale.
        if (history?.confirmedLifetime(active) == null) {
            resumeHistory()
            try { historyRestore?.join() } finally {
                if (!usageRefresh.hasForegroundObservers && backgroundHistoryInterests == 0) pauseHistoryRuntime()
            }
        }
        return backgroundGeneration(owner, expected)
    }

    private suspend fun completeBackgroundRefresh(owner: Long, active: SessionGeneration,
        expected: BackgroundRefreshTarget, interest: BackgroundRefreshInterest, stillAddressed: () -> Boolean): BackgroundRefreshOutcome {
        historyRestore?.join()
        if (backgroundGeneration(owner, expected) !== active) return backgroundRejection(owner, expected)
        if (!interest.attached || !stillAddressed()) return BackgroundRefreshOutcome.Rejected(STORAGE_UNAVAILABLE)
        // A retained flight already owns its recording receipt, which may await a successor rebind.
        if (interest.flight == null && historyCapability(active)?.partition != expected.partition)
            return BackgroundRefreshOutcome.Rejected(STORAGE_UNAVAILABLE)
        bindHistory(active)
        interest.flight = interest.flight ?: usageRefresh.background()
        val admitted = interest.flight ?: return deferredBackground()
        val result = admitted.result.await() ?: return backgroundRejection(owner, expected)
        return settledBackgroundRefresh(owner, active, expected, result)
    }

    private suspend fun settledBackgroundRefresh(owner: Long, active: SessionGeneration, expected: BackgroundRefreshTarget,
        result: RefreshReadCompletion): BackgroundRefreshOutcome {
        val recorded = result.recording.await()
        return if (backgroundGeneration(owner, expected) !== active)
            backgroundRejection(owner, expected)
        else BackgroundRefreshOutcome.Completed(result.observations, recorded)
    }

    private fun protectedBackgroundGeneration(owner: Long): SessionGeneration? {
        if (!current(owner) || cleanupPending()) return null
        val ready = session.snapshot() as? SessionResult.Ready ?: return null
        return ready.envelope.generation.takeIf(store::isActive)
    }

    private fun backgroundGeneration(owner: Long, expected: BackgroundRefreshTarget) =
        protectedBackgroundGeneration(owner)?.takeIf { history?.confirmedLifetime(it) == expected.partition }

    private fun backgroundRejection(owner: Long, expected: BackgroundRefreshTarget): BackgroundRefreshOutcome.Rejected {
        val confirmed = protectedBackgroundGeneration(owner)?.let { history?.confirmedLifetime(it) }
        val ended = current(owner) && mutableState.value.phase in setOf(ConnectionPhase.IDLE, ConnectionPhase.SIGNED_OUT, ConnectionPhase.REAUTH_REQUIRED)
        return BackgroundRefreshOutcome.Rejected(if (ended || (confirmed != null && confirmed != expected.partition))
            STALE_LIFETIME else STORAGE_UNAVAILABLE)
    }

    private fun acquireBackgroundHistory(active: SessionGeneration) {
        check(backgroundSession == null || backgroundSession === active)
        backgroundSession = active
        backgroundHistoryInterests++
        historyRecorder.background(true)
        resumeHistory()
    }

    private fun releaseBackgroundHistory(active: SessionGeneration) {
        if (backgroundSession !== active) return
        check(backgroundHistoryInterests > 0)
        backgroundHistoryInterests--
        historyRecorder.background(false)
        if (backgroundHistoryInterests == 0) backgroundSession = null
        if (!usageRefresh.hasForegroundObservers && backgroundHistoryInterests == 0) pauseHistoryRuntime()
    }

    private fun pauseHistoryIfUnobserved() {
        if (!usageRefresh.foregroundEligible && backgroundHistoryInterests == 0) pauseHistoryRuntime()
    }

    private fun pauseHistoryRuntime() {
        if (localHistoryInterests == 0) history?.pauseRuntime() else pauseAfterLocalHistory = true
    }

    private fun deferredBackground() = BackgroundRefreshOutcome.Rejected(
        if (usageRefresh.deferredUntilMillis != null) BackgroundRefreshRejection.DEFERRED else BackgroundRefreshRejection.RETIRING,
        usageRefresh.deferredUntilMillis)

    /** Process-owned storage interests can outlive a cancelled network waiter. */
    @androidx.annotation.VisibleForTesting(otherwise = androidx.annotation.VisibleForTesting.NONE)
    internal suspend fun backgroundRefreshInterests(): Int = withContext(mutationDispatcher) { backgroundHistoryInterests }

    @androidx.annotation.VisibleForTesting(otherwise = androidx.annotation.VisibleForTesting.NONE)
    internal suspend fun backgroundRefreshNetworkInterests(): Int = withContext(mutationDispatcher) { usageRefresh.backgroundInterests }

    internal fun dashboardDisplay(current: () -> Boolean, pollAuthority: RefreshAuthority) = command {
        historyRecorder.displayHost(current)
        usageRefresh.bindDashboardPoll(pollAuthority)
    }

    internal fun dashboardHidden() = command {
        usageRefresh.deselect()
        historyRecorder.foreground(usageRefresh.hasForegroundObservers, retainStorage = true)
    }

    /** Recheck dashboard authority after restoration; foreground-only fallback cannot bypass STOP when deferred. */
    internal suspend fun requestSelectedUsage(enroll: Boolean, foregroundOnly: Boolean = false, authority: RefreshAuthority) {
        withContext(mutationDispatcher) {
            if (mutableState.value.phase == ConnectionPhase.RESTORING) work?.join()
            authority.admit { requestUsage(false, selection = !foregroundOnly, enroll = enroll, authority = authority) }
        }
    }

    /** Observer identities keep one Activity from cancelling another visible Activity. */
    fun usageForeground(observer: Any, foreground: Boolean, retainStorage: Boolean = false,
        refreshOnGain: Boolean = true, lifetime: Job? = null, authority: RefreshAuthority? = null) =
        command(UsageForegroundCommand(observer, foreground)) {
        usageRefresh.foreground(observer, foreground, refreshOnGain, lifetime, authority)
        historyRecorder.foreground(usageRefresh.hasForegroundObservers, retainStorage)
        if (!retainStorage) pauseHistoryIfUnobserved()
        if (foreground) resumeHistory()
        (session.snapshot() as? SessionResult.Ready)?.envelope?.generation?.let(::bindHistory)
    }

    private fun resumeHistory() {
        val active = (session.snapshot() as? SessionResult.Ready)?.envelope ?: return
        if (cleanupPending() || history?.needsRestoration(active.generation) != true) return
        history.resumeRuntime()
        if (historyRestore?.isActive == true) return
        val owner = revision
        historyRestore = ownerScope.launch(start = CoroutineStart.LAZY) {
            ownerScope.async(storageDispatcher) { history.restore(active.generation) }.await()
            historyRestore = null
            if (!completeHistoryRestoration(owner, active.generation)) return@launch
            // Admit a necessary successor before publishing null access as no longer pending.
            if ((usageRefresh.hasForegroundObservers || backgroundHistoryInterests > 0)
                && historyAvailability == HistoryAvailability.UNAVAILABLE) resumeHistory()
            bindHistory(active.generation)
            if (mutableName.value != null) publishName()
        }.also { it.start() }
    }

    private fun bindHistory(active: SessionGeneration) {
        if ((usageRefresh.hasForegroundObservers || backgroundHistoryInterests > 0) && store.isActive(active))
            historyRecorder.bind(active, historyCapability(active), historyRestore?.isActive == true)
    }

    internal fun queryHistory(query: HistoryGraphQuery) = command { historyRecorder.query(query) }

    internal fun observeHistory(request: HistoryPresentationRequest, expected: HistoryDisplayContext) = command {
        historyRecorder.observe(request, expected)
    }

    /** Local SAF interest pins only the existing storage port, never the quota observer or recorder admission. */
    private suspend fun <T> withLocalHistory(active: SessionGeneration, block: suspend () -> T?): T? {
        if (closed || cleanupPending() || generation !== active || history == null) return null
        if (!usageRefresh.hasForegroundObservers && backgroundHistoryInterests == 0 && historyCapability(active) == null)
            pauseAfterLocalHistory = true
        localHistoryInterests++
        try {
            resumeHistory()
            historyRestore?.join()
            if (closed || cleanupPending() || generation !== active) return null
            return block()
        } finally {
            localHistoryInterests--
            if (localHistoryInterests == 0 && pauseAfterLocalHistory) {
                pauseAfterLocalHistory = false
                if (!usageRefresh.hasForegroundObservers && backgroundHistoryInterests == 0) history.pauseRuntime()
            }
        }
    }

    internal suspend fun exportLocalHistory(appVersion: String, at: java.time.Instant,
        allowed: (SessionGeneration) -> Boolean): String? = withContext(mutationDispatcher) {
        val active = generation?.takeIf(allowed) ?: return@withContext null
        withLocalHistory(active) export@{
            if (!allowed(active)) return@export null
            val access = historyCapability(active) ?: return@export null
            val result = withContext(storageDispatcher) { access.exportHistory(appVersion, at) }
            result.takeIf { generation === active && historyCapability(active) === access && !closed }
        }
    }

    internal suspend fun localHistoryImportTarget(allowed: (SessionGeneration) -> Boolean): HistoryImportTarget? =
        withContext(mutationDispatcher) {
            val active = generation?.takeIf(allowed) ?: return@withContext null
            withLocalHistory(active) {
                if (!allowed(active)) null else historyCapability(active)?.let { HistoryImportTarget(active, it.partition) }
            }
        }

    /** Prepare while foreground authority is live, before SAF temporarily backgrounds the app. */
    internal suspend fun exportHistory(appVersion: String, exportedAt: java.time.Instant,
        canPrepare: (SessionGeneration) -> Boolean = { true }): String? = withContext(mutationDispatcher) {
        val active = generation?.takeIf(canPrepare) ?: return@withContext null
        if (closed || cleanupPending() || !usageRefresh.hasForegroundObservers) return@withContext null
        val access = historyCapability(active) ?: return@withContext null
        val encoded = withContext(storageDispatcher) { access.exportHistory(appVersion, exportedAt) }
        encoded.takeIf { generation === active && historyCapability(active) === access && !closed }
    }

    internal suspend fun historyImportTarget(canPrepare: (SessionGeneration) -> Boolean = { true }): HistoryImportTarget? = withContext(mutationDispatcher) {
        val active = generation?.takeIf(canPrepare) ?: return@withContext null
        if (closed || cleanupPending() || !usageRefresh.hasForegroundObservers) return@withContext null
        historyCapability(active)?.let { HistoryImportTarget(active, it.partition) }
    }

    /** SAF may retire runtime access, but must never redirect a predecessor file to a new login. */
    internal suspend fun importHistory(target: HistoryImportTarget, text: String, now: java.time.Instant,
        local: Boolean = false, canAdmit: () -> Boolean = { true }): HistoryImportOutcome = withContext(mutationDispatcher) {
        if (!canAdmit()) return@withContext HistoryImportOutcome.Unavailable(HistoryUnavailable.PARTITION_REVOKED)
        if (historyImport?.isActive == true) return@withContext HistoryImportOutcome.Unavailable(HistoryUnavailable.WRITE_FAILURE)
        // The selection check and admission share the owner lane. Once admitted, only
        // the original controller's generation/partition and existing recorder fences apply.
        ownerScope.async(start = CoroutineStart.UNDISPATCHED) {
            ensureActive()
            if (!local) performHistoryImport(target, text, now)
            else withLocalHistory(target.generation) {
                performHistoryImport(target, text, now, local = true)
            } ?: HistoryImportOutcome.Unavailable(HistoryUnavailable.PARTITION_REVOKED)
        }.also { historyImport = it }.await()
    }

    private suspend fun performHistoryImport(target: HistoryImportTarget, text: String, now: java.time.Instant, local: Boolean = false): HistoryImportOutcome {
        historyRestore?.join()
        val access = historyCapability(target.generation)
        if (closed || cleanupPending() || generation !== target.generation || access?.partition != target.partition) {
            return HistoryImportOutcome.Unavailable(HistoryUnavailable.PARTITION_REVOKED)
        }
        return historyRecorder.importHistory(requireNotNull(access), text, now, local)
    }

    internal fun currentHistoryDisplayContext() = historyRecorder.currentDisplayContext()

    private fun publishName() {
        mutableName.value = history?.nameState ?: AccountNameState(storageFailed = true)
    }

    /** The callback carries its original edit authority; never reacquire it inside delayed work. */
    internal fun renameAccount(edit: AccountNameEdit, input: String) = command {
        if (mutableName.value?.edit !== edit || !store.isActive(edit.generation) || cleanupPending()) return@command
        val owner = revision
        val previous = nameWrite
        val writing = ownerScope.async(storageDispatcher) {
            previous?.join()
            history?.editName(edit, input) == true
        }
        nameWrite = writing
        ownerScope.launch {
            writing.await()
            if (current(owner) && mutableName.value?.edit === edit) publishName()
        }
    }

    private fun refreshChanged(refresh: UsageRefreshState) {
        historyRecorder.metadata(refresh)
        val previous = mutableState.value
        val phase = if (previous.phase == ConnectionPhase.READING && !refresh.refreshing) ConnectionPhase.OBSERVED else previous.phase
        updateState(ConnectionState(phase, previous.auth, refresh.observations, previous.problem, refresh))
    }

    private suspend fun refreshUsage(refreshSession: Boolean, explicit: Boolean,
        observed: (EndpointObservation) -> Unit, admissionDeferred: (Long) -> Unit): RefreshReadCompletion? {
        if (cleanupPending()) return null
        val active = session.snapshot() as? SessionResult.Ready ?: return null
        val owner = revision
        val auth = AuthState.Connected(active.envelope.generation)
        if (explicit) session.retryTransient()
        publish(owner, ConnectionState(ConnectionPhase.READING, auth, usageRefresh.state.observations,
            refresh = usageRefresh.state))
        val result = if (refreshSession) session.refresh(active.envelope, session.deadline()) else null
        bindHistory(active.envelope.generation)
        val admission = historyRecorder.capture(active.envelope.generation)
        val facts = observe(owner, auth, { observation ->
            observed(observation) // B2 cancellation/epoch check precedes subordinate sampling.
            if (current(owner) && store.isActive(active.envelope.generation)) historyRecorder.accept(admission, observation)
        }, admissionDeferred, result as? SessionResult.Failed)
        if (!admission.delivered) admission.completion.complete(HistoryRecordingOutcome.NotObserved)
        return RefreshReadCompletion(facts, admission.completion)
    }

    private suspend fun observe(owner: Long, auth: AuthState, observed: (EndpointObservation) -> Unit,
        admissionDeferred: (Long) -> Unit,
        refreshFailure: SessionResult.Failed? = null): FeasibilityObservations {
        val facts = if (refreshFailure == null) authenticatedReader.read(observed, admissionDeferred) else FeasibilityObservations(
            EndpointObservation(io.github.leugenea.codexbarmobile.transport.ReadOperation.USAGE, error = refreshFailure.problem.readError()),
            EndpointObservation(io.github.leugenea.codexbarmobile.transport.ReadOperation.RESET_INVENTORY, error = refreshFailure.problem.readError()),
        ).also { observed(it.usage); observed(it.inventory) }
        if (current(owner) && session.snapshot() !is SessionResult.Failed) publish(owner, observedState(auth, facts))
        return facts
    }

    /** A10 terminal settlement must outlive the lifecycle-cancellable usage waiter. */
    private fun sessionInvalidated() {
        val owner = revision
        usageRefresh.reset()
        publish(owner, ConnectionState(ConnectionPhase.READING))
        ownerScope.launch {
            val removed = awaitDeletion()
            publish(owner, if (removed) ConnectionState(ConnectionPhase.REAUTH_REQUIRED, problem = ConnectionProblem.AUTH)
                else storageFailure())
        }
    }

    private fun observedState(auth: AuthState, facts: FeasibilityObservations) =
        ConnectionState(ConnectionPhase.OBSERVED, auth, usageRefresh.state.observations,
            problem = if (facts.successful) null else ConnectionProblem.READ, refresh = usageRefresh.state)

    /** Identity admission and clipboard write have no suspension on the existing serial owner lane. */
    internal suspend fun copyDeviceCode(expected: AuthState.AwaitingUser, clipboard: DeviceCodeClipboard): Boolean =
        withContext(mutationDispatcher) {
            if (closed || mutableState.value.auth !== expected || !authenticator.canCopyUserCode(expected)) return@withContext false
            clipboard.copy(expected.userCode)
        }

    /** Reuse exact code identity, generation and poll-deadline admission for the fixed URL. */
    internal suspend fun verificationUrl(expected: AuthState.AwaitingUser): String? = withContext(mutationDispatcher) {
        if (closed || mutableState.value.auth !== expected || !authenticator.canCopyUserCode(expected)) null
        else expected.verificationUrl
    }

    fun cancel() {
        val expected = accountRemoval
        command { if (expected === accountRemoval) cancelTo(ConnectionState(ConnectionPhase.CANCELLED)) }
    }
    internal fun cancel(expected: AccountRemoval?) = command {
        val awaiting = mutableState.value.auth as? AuthState.AwaitingUser
        if (awaiting != null && !authenticator.canCopyUserCode(awaiting)) return@command
        if (expected === accountRemoval && mutableState.value.phase == ConnectionPhase.AUTHENTICATING)
            cancelTo(ConnectionState(ConnectionPhase.CANCELLED))
    }

    internal fun browserFailed(expected: AuthState.AwaitingUser) = command {
        if (mutableState.value.auth === expected && authenticator.canCopyUserCode(expected))
            cancelTo(ConnectionState(ConnectionPhase.FAILED, problem = ConnectionProblem.BROWSER))
    }

    private fun cancelTo(terminal: ConnectionState) {
        if (mutableState.value.phase in setOf(ConnectionPhase.RESTORING, ConnectionPhase.SIGNING_OUT)) return
        if (cleanupPending() && mutableState.value.phase == ConnectionPhase.FAILED) return
        val owner = retire()
        if (cleanupPending()) {
            updateState(ConnectionState(ConnectionPhase.SIGNING_OUT))
            work = ownerScope.launch {
                publish(owner, if (awaitDeletion()) terminal else storageFailure())
            }
        } else updateState(terminal)
    }

    fun signOut() = signOut(null)

    /** A delayed confirmation may remove only the lifetime it originally captured. */
    internal fun signOut(expected: AccountRemoval?) = command {
        if (expected != null && expected !== accountRemoval) return@command
        if (!storageReady) { updateState(storageFailure()); return@command }
        val owner = retire(CleanupDisposition.REMOVE)
        retryFailedDeletion()
        removeCredentials(CleanupDisposition.REMOVE)
        updateState(ConnectionState(ConnectionPhase.SIGNING_OUT))
        work = ownerScope.launch {
            val removed = awaitCleanup(owner, CleanupDisposition.REMOVE)
            publish(owner, if (removed) ConnectionState(ConnectionPhase.SIGNED_OUT) else storageFailure())
        }
    }

    /** Settle the original ticket unchanged before reserving a later explicit removal. */
    private suspend fun awaitCleanup(owner: Long, disposition: CleanupDisposition): Boolean {
        if (!awaitDeletion() || !current(owner)) return false
        if (!removesRetainedCleanup(disposition)) return true
        removeCredentials(disposition)
        return awaitDeletion()
    }

    private suspend fun retryFailedDeletion() {
        if (cleanupPending()) return
        val state = mutableState.value
        if (state.phase != ConnectionPhase.FAILED || state.problem != ConnectionProblem.STORAGE) return
        // A timeout is not a durable failure. A successful ticket stays exactly once.
        val credentialFailed = deletion?.await() is CredentialResult.Failure || session.removalFailed()
        val historyFailed = historyDeletion?.await()?.successful() == false
        if (!credentialFailed && !historyFailed) return
        session.retryRemoval()
        deletion = null
        historyDeletion = null
        history?.retryDeletion()
        generation = store.openSession()
    }

    /** Reserve synchronously on the owner lane; the independent owner child performs I/O once. */
    private fun removeCredentials(disposition: CleanupDisposition = CleanupDisposition.RETAIN) {
        removeHistory(disposition)
        val active = generation ?: return
        val admitted = store.admitDeletion(active)
        generation = null
        if (admitted !is CredentialResult.Success) return
        val previous = deletion
        deletion = ownerScope.async(storageDispatcher) {
            previous?.await()
            admitted.value.complete()
        }
    }

    private suspend fun awaitDeletion(): Boolean {
        val credentialRemoval = deletion
        val historyRemoval = historyDeletion
        val cleanup = historyCleanup
        return withTimeoutOrNull(storageWaitMillis) {
            val sessionRemoved = session.awaitRemoval()
            val credentialsRemoved = credentialRemoval?.await() !is CredentialResult.Failure
            val historyRemoved = historyRemoval?.await()?.successful() != false
            if (!sessionRemoved || !credentialsRemoved || !historyRemoved) false
            else settleDeletionCatalog(cleanup) || cleanup?.catalogSettled == true
        } ?: false
    }

    private suspend fun settleDeletionCatalog(ticket: HistoryDeletion?): Boolean =
        ownerScope.async(storageDispatcher) { ticket?.completeCatalog() != false }.await()

    private fun cleanupPending() = deletion?.isCompleted == false || historyDeletion?.isCompleted == false || session.removalPending()

    private fun retire(disposition: CleanupDisposition = CleanupDisposition.RETAIN): Long {
        mutableAccountRemoval.value = AccountRemoval()
        revision++
        usageRefresh.reset()
        work?.cancel()
        authenticator.cancel()
        backgroundSession = null
        backgroundHistoryInterests = 0
        historyRecorder.retire()
        history?.retire()
        mutableName.value = null
        session.retire(disposition)
        return revision
    }

    private fun current(owner: Long) = !closed && revision == owner
    private fun publish(owner: Long, state: ConnectionState) { if (current(owner)) updateState(state) }
    private fun updateState(state: ConnectionState) {
        mutableState.value = ConnectionState(state.phase, state.auth, state.observations, state.problem, state.refresh, accountRemoval)
    }
    private fun storageFailure() = ConnectionState(ConnectionPhase.FAILED, problem = ConnectionProblem.STORAGE)

    /** Test/process shutdown only, never Activity.onDestroy/ViewModel.onCleared. */
    fun close() = command {
        closed = true
        retire()
        usageRefresh.close()
        updateState(ConnectionState(ConnectionPhase.CANCELLED))
        ownerScope.launch {
            try {
                drainStorage()
                stopped.complete(Unit)
            } catch (failure: Exception) {
                stopped.completeExceptionally(failure)
            } finally {
                ownerJob.cancel()
            }
        }
    }

    private suspend fun drainStorage() {
        // Do not clear a holder while an old deletion can still erase its successor.
        deletion?.join()
        session.awaitShutdown()
        historyDeletion?.join()
        historyRecorder.settled()
        historyImport?.join()
        nameWrite?.join()
        // A cancelled stage/activation waiter can leave its process-owned child running.
        history?.let { coordinator -> withContext(storageDispatcher) { coordinator.close() } }
    }

    internal suspend fun commandsSettled() {
        val receipt = CompletableDeferred<Unit>()
        ownerScope.launch { receipt.complete(Unit) }
        receipt.await()
    }

    /** Completion receipt for the owner continuation, including a resumed runtime rebind. */
    @androidx.annotation.VisibleForTesting(otherwise = androidx.annotation.VisibleForTesting.NONE)
    internal suspend fun historyRestorationSettled() = withContext(mutationDispatcher) {
        while (true) {
            val pending = historyRestore ?: break
            pending.join()
            if (historyRestore === pending) break
        }
    }

    internal suspend fun shutdown() {
        close()
        try { stopped.await() } finally { ownerJob.join() }
    }
}
