package io.github.leugenea.codexbarmobile

import android.content.Context
import io.github.leugenea.codexbarmobile.AdditionResult.Rejected
import io.github.leugenea.codexbarmobile.BackgroundRefreshRejection.RETIRING
import io.github.leugenea.codexbarmobile.BackgroundRefreshRejection.STALE_LIFETIME
import io.github.leugenea.codexbarmobile.BackgroundRefreshRejection.STORAGE_UNAVAILABLE
import io.github.leugenea.codexbarmobile.account.*
import io.github.leugenea.codexbarmobile.auth.AuthState
import io.github.leugenea.codexbarmobile.auth.AuthTransport
import io.github.leugenea.codexbarmobile.auth.DeviceCodeAuthenticator
import io.github.leugenea.codexbarmobile.credentials.CredentialStore
import io.github.leugenea.codexbarmobile.credentials.ExistingCredentialWrite
import io.github.leugenea.codexbarmobile.credentials.KeystoreCredentialStore
import io.github.leugenea.codexbarmobile.credentials.SessionGeneration
import io.github.leugenea.codexbarmobile.credentials.SensitiveValue
import io.github.leugenea.codexbarmobile.history.*
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceClient
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceResult
import io.github.leugenea.codexbarmobile.ollama.OllamaConnectResult
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryDocument
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryRead
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryStore
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryWrite
import io.github.leugenea.codexbarmobile.ollama.OllamaKeySlot
import io.github.leugenea.codexbarmobile.ollama.OllamaLiveObservation
import io.github.leugenea.codexbarmobile.ollama.OllamaReadProblem
import io.github.leugenea.codexbarmobile.ollama.OllamaRecoveryAttempt
import io.github.leugenea.codexbarmobile.ollama.OllamaRecoveryResult
import io.github.leugenea.codexbarmobile.ollama.OllamaUsage
import io.github.leugenea.codexbarmobile.transport.RetryAfter
import io.github.leugenea.codexbarmobile.transport.TransportClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import kotlin.coroutines.coroutineContext

/** Retains concrete Codex stacks; addressing never retires, selects or activates a peer. */
internal class AccountRuntimeOwner(
    context: Context,
    initialCatalog: AccountCatalog?,
    private val transport: AuthTransport,
    private val clock: TransportClock,
    private val pause: suspend (Long) -> Unit,
    private val enrollment: (BackgroundRefreshTarget, Boolean) -> Unit = { _, _ -> },
    private val credentials: (Context, UUID) -> CredentialStore = ::KeystoreCredentialStore,
    private val historyStorage: (File) -> HistoryLifetimeStorage = { SQLiteHistoryLifetimeStorage(SQLiteHistoryStore(it)) },
    private val openCatalog: (() -> AccountCatalog)? = null,
    private val beforeAdditionDisplay: () -> Unit = {},
    // Compatibility fixtures without an acknowledged scheduler keep the original notification seam.
    private val cancelEnrollment: (suspend (BackgroundRefreshTarget) -> Unit)? = null,
    // A hosted regression can hold the off-lane caller after durable publication, outside the catalog lock.
    private val afterSelectionCommit: suspend (UUID) -> Unit = {},
    ollamaRead: (suspend (SensitiveValue) -> OllamaBalanceResult)? = null,
    private val ollamaKeyRead: (OllamaKeySlot) -> SensitiveValue? = OllamaKeySlot::read,
    private val enrollOllama: (suspend (UUID) -> Unit)? = null,
    private val cancelOllamaEnrollment: (suspend (UUID) -> Unit)? = null,
) {
    // Retain only application-scoped context. Native fixtures supply a storage-isolating
    // ContextWrapper here, so preserve Context rather than casting it to Application.
    private val applicationContext: Context = context.applicationContext
    private val root = applicationContext.noBackupFilesDir.canonicalFile
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutations = Dispatchers.IO.limitedParallelism(1)
    private val runtimes = mutableMapOf<UUID, ConnectionController>()
    private val slots = mutableSetOf<UUID>()
    private var legacyController: ConnectionController? = null
    private var unavailableLegacy: ConnectionController? = null
    private val catalogs = kotlinx.coroutines.flow.MutableStateFlow(initialCatalog ?: tryOpenCatalog())
    val catalogMetadata: kotlinx.coroutines.flow.StateFlow<AccountCatalog?> = catalogs
    private val catalog get() = catalogs.value
    @Volatile private var closing = false
    private val selected = kotlinx.coroutines.flow.MutableStateFlow<DashboardSelection?>(null)
    private val observers = RefreshLeases()
    private var selectionWatch: Job? = null
    private val artifacts = AdditionArtifacts(applicationContext, root)
    private val ollamaBalance by lazy {
        ollamaRead ?: OllamaBalanceClient(
            applicationContext.packageManager.getPackageInfo(applicationContext.packageName, 0).versionName ?: "0.1.0",
            clock,
        )::await
    }
    private val ollamaHistory = OllamaHistoryStore(root)
    private val ollamaStates = MutableStateFlow<Map<AccountStorage, OllamaUsage>>(emptyMap())
    val ollamaUsage = ollamaStates.asStateFlow()
    // Keep each continuing address's token even when another account imports or emissions coalesce.
    private val ollamaReplacementTokens = MutableStateFlow<Map<AccountStorage, Any>>(emptyMap())
    val ollamaHistoryReplacements = ollamaReplacementTokens.asStateFlow()
    // Exact Ollama lifetimes, all on the process mutation lane.
    private val ollamaReads = mutableMapOf<AccountStorage, OllamaFlight>()
    private val ollamaRecoveryOwner = Any()
    private val ollamaRecoveries = mutableMapOf<AccountStorage, OllamaRecoveryAttempt>()
    private val ollamaRetryAfter = mutableMapOf<AccountStorage, Long>()
    private val pendingOllamaPauses = mutableSetOf<AccountStorage>()
    private val ollamaEnrolled = mutableSetOf<AccountStorage>()
    @Volatile private var ollamaCommit: AccountStorage? = null // exact uncertain admission, no key
    private val recovery = Mutex()
    @Volatile private var addition: PendingAddition? = null
    private var additionActivation: AdditionActivation? = null
    private val cancelling = mutableSetOf<UUID>() // process mutation lane
    private val historyFreeRemovals = mutableMapOf<AccountStorage, OllamaRemoval>() // process mutation lane

    init {
        catalog?.let { recoverCancellations(it) }
        if (catalog?.snapshots?.value?.candidate != null) scope.launch(mutations) { recoverAddition() }
    }

    /** Returns no handle for an invalid/conflicting name or an occupied/fenced Add slot. */
    suspend fun beginAddition(input: String, type: AccountType): CodexAddition? {
        if (type != AccountType.CODEX) return null
        val name = AccountDisplayName.from(input) ?: return null
        // The process owns the transaction even when the caller detaches after submitting it.
        return scope.async(mutations) { reserveCodexAddition(name) }.await()
    }

    private suspend fun reserveCodexAddition(name: AccountDisplayName): CodexAddition? = recovery.withLock {
        val metadata = catalog ?: return@withLock null
        if (closing || addition != null || ollamaCommit != null || !removeOrphan(metadata)) return@withLock null
        if (closing) return@withLock null
        val address = try { metadata.reserveAddition(name, AccountType.CODEX) } catch (_: Exception) {
            removeOrphan(metadata)
            null
        } ?: return@withLock null
        dashboard()
        val handle = CodexAddition(this)
        val controller = try { create(address, pendingAddition = true) } catch (_: Exception) { null }
        if (controller == null) {
            removeOrphan(metadata, address)
            return@withLock null
        }
        val pending = PendingAddition(address, controller, handle)
        addition = pending
        pending.job = scope.launch(mutations, start = CoroutineStart.UNDISPATCHED) { runAddition(metadata, pending, name) }
        handle
    }

    private suspend fun runAddition(metadata: AccountCatalog, pending: PendingAddition, name: AccountDisplayName) {
        val outcome = try {
            when (val prepared = pending.controller.prepareAddition(name, pending.handle::report)) {
                is PreparedAddition.Ready -> {
                    withContext(Dispatchers.IO) { artifacts.sync(pending.address) }
                    admitAddition(metadata, pending, prepared, name)
                }
                PreparedAddition.AuthFailure -> Rejected.AUTH
                PreparedAddition.StorageFailure -> Rejected.STORAGE
            }
        } catch (cancelled: CancellationException) {
            pending.cancellation ?: Rejected.CANCELLED
        } catch (_: Exception) {
            Rejected.STORAGE
        }
        if (outcome != null) {
            pending.cancellation = outcome
            if (pending.handle.auth.value !is AuthState.Failed) pending.handle.report(AuthState.Idle)
            withContext(NonCancellable) { rejectAddition(metadata, pending, outcome) }
        }
    }

    private fun admitAddition(metadata: AccountCatalog, pending: PendingAddition, prepared: PreparedAddition.Ready,
        name: AccountDisplayName): Rejected? {
        val entry = CatalogEntry(pending.address, prepared.partition, name.text, true)
        pending.commit = AdditionCommit(entry, prepared)
        pending.handle.report(AuthState.Idle)
        val admitted = try { metadata.admitAddition(entry) } catch (_: Exception) {
            // May already be installed. Current readback + durability, not the exception, decide.
            return settleAddition(metadata, pending)
        }
        if (!admitted) return Rejected.CONFLICT
        acceptAddition(pending, prepared)
        return null
    }

    private fun settleAddition(metadata: AccountCatalog, pending: PendingAddition): Rejected? {
        val commit = requireNotNull(pending.commit)
        val confirmed = try { metadata.confirmAddition() } catch (_: Exception) {
            pending.handle.awaitingDurability()
            return null
        }
        if (confirmed.entries.none { it.storage == commit.entry.storage }) return Rejected.STORAGE
        acceptAddition(pending, commit.prepared)
        return null
    }

    @Synchronized private fun acceptAddition(pending: PendingAddition, prepared: PreparedAddition.Ready) {
        runtimes[pending.address.id] = pending.controller
        addition = null
        pending.controller.acceptAddition(prepared)
        additionActivation = AdditionActivation(requireNotNull(pending.commit).entry, pending.controller, prepared.envelope.generation)
        val snapshot = catalog?.snapshots?.value
        beforeAdditionDisplay()
        display(snapshot)
        pending.handle.complete(AdditionResult.Added(pending.address.id))
    }

    private suspend fun rejectAddition(metadata: AccountCatalog, pending: PendingAddition, rejection: Rejected) {
        // If native close failed, release the drained runtime but keep the durable owner for retry.
        val closed = runCatching { pending.controller.shutdown() }.isSuccess
        if (closed) removeOrphan(metadata, pending.address)
        synchronized(this) {
            slots.remove(pending.address.credentialSlot)
            addition = null
        }
        pending.handle.complete(rejection)
    }

    /** Reattach only to a fenced commit; lookup itself never retries or admits another Add. */
    fun additionAwaitingDurability(): CodexAddition? =
        addition?.handle?.takeIf { !closing && it.durabilityPending.value }

    /** Startup/explicit retry. Uncertain live admission keeps its original runtime, never a second one. */
    suspend fun recoverAddition(expected: CodexAddition? = null): Boolean = scope.async(mutations) {
        recovery.withLock {
            if (closing || ollamaCommit != null) return@withLock false
            val pending = addition
            if (expected != null && pending?.handle !== expected) return@withLock false
            val metadata = catalog ?: recoverCatalog() ?: return@withLock false
            if (pending == null) return@withLock removeOrphan(metadata)
            if (pending.job?.isCompleted != true || pending.commit == null) return@withLock false
            settleAddition(metadata, pending)?.let { rejectAddition(metadata, pending, it) }
            addition == null && metadata.snapshots.value.candidate == null
        }
    }.await()

    private fun tryOpenCatalog(): AccountCatalog? {
        return try { openCatalog?.invoke() } catch (_: Exception) { null }
    }

    /** A scheduled recovery can publish storage without opening a dashboard or peer runtime. */
    private fun recoverCatalog(observeDashboard: Boolean = true): AccountCatalog? {
        val confirmed = tryOpenCatalog() ?: return null
        synchronized(this) {
            if (closing) return null
            catalogs.value = confirmed
            recoverCancellations(confirmed)
            if (observeDashboard) dashboard()
        }
        return confirmed
    }

    private suspend fun removeOrphan(metadata: AccountCatalog, expected: AccountStorage? = null): Boolean {
        return try {
            val address = metadata.confirmAddition().candidate
            if (address == null) true
            else if (expected != null && address != expected) false
            else if (!withContext(Dispatchers.IO) { artifacts.remove(address) }) false
            else metadata.discardAddition(address)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    suspend fun cancelAddition(handle: CodexAddition, expected: AuthState.AwaitingUser? = null): Boolean = withContext(mutations) {
        val pending = addition?.takeIf { !closing && it.handle === handle && it.commit == null && it.cancellation == null }
            ?: return@withContext false
        if (expected != null && url(pending, expected) == null) return@withContext false
        pending.cancellation = if (expected == null) Rejected.CANCELLED else Rejected.BROWSER
        pending.handle.report(AuthState.Idle)
        pending.job?.cancel()
        true
    }

    suspend fun additionUrl(handle: CodexAddition, expected: AuthState.AwaitingUser): String? = withContext(mutations) {
        addition?.takeIf { it.handle === handle }?.let { url(it, expected) }
    }

    private fun url(pending: PendingAddition, expected: AuthState.AwaitingUser): String? =
        if (!closing && pending.handle.auth.value === expected) pending.controller.verificationForAddition(expected) else null

    private class PendingAddition(val address: AccountStorage, val controller: ConnectionController, val handle: CodexAddition) {
        var job: Job? = null
        var commit: AdditionCommit? = null
        var cancellation: Rejected? = null
    }

    private class AdditionCommit(val entry: CatalogEntry, val prepared: PreparedAddition.Ready)

    private class AdditionActivation(val entry: CatalogEntry, val controller: ConnectionController,
        val generation: SessionGeneration) {
        fun matches(snapshot: CatalogSnapshot?): Boolean {
            snapshot ?: return false
            val id = entry.storage.id
            return snapshot.selected == id && snapshot.physicalDeletions.none { it.entry == id } &&
                snapshot.entries.any { it.storage == entry.storage && it.partition == entry.partition }
        }
    }

    /** Dormant observation; the original compatibility ingress remains independent. */
    @Synchronized fun dashboard(): kotlinx.coroutines.flow.StateFlow<DashboardSelection?> {
        if (selectionWatch == null) {
            val metadata = catalog
            display(metadata?.snapshots?.value, passive = true)
            if (metadata != null) selectionWatch = scope.launch(mutations) { watchSelection(metadata) }
        }
        return selected
    }

    private suspend fun watchSelection(metadata: AccountCatalog) {
        // After conflation A -> B -> A can replay an equal snapshot but never an equal epoch.
        metadata.snapshots.combine(metadata.selectionEpoch) { _, _ -> Unit }.collect {
            val pending = addition
            if (pending?.commit != null && metadata.snapshots.value.candidate != pending.address) recoverAddition()
            display(metadata.snapshots.value)
        }
    }

    /** Successor display and network admission follow confirmed durable selection, never precede it. */
    suspend fun select(id: UUID): Boolean = scope.async(mutations) {
        if (closing || addition?.address?.id == id) return@async false
        dashboard()
        val metadata = catalog ?: return@async false
        val committed = scope.async {
            // Return the epoch committed by this command, not a later A -> B -> A selection.
            val epoch = synchronized(metadata) { if (metadata.select(id)) metadata.selectionEpoch.value else null }
            if (epoch != null) afterSelectionCommit(id)
            epoch
        }
        val epoch = try {
            committed.await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (epoch == null) return@async false
        val activation = display(catalog?.snapshots?.value)
        selected.value?.takeIf { it.id == id }?.let {
            (activation ?: activate(it, epoch = epoch))?.join()
            refreshForegroundOllama(metadata, it, epoch)
        }
        true
    }.await()

    /** Addressed management does not select, acquire foreground interest or request the provider. */
    suspend fun settings(id: UUID): AccountSettingsHandle? {
        val entry = confirmedEntry(id)?.takeIf { it.type == AccountType.CODEX } ?: return null
        // A peer catalog operation can confirm this Add before the owner adopts it.
        // Wait for that exact handle; opening settings must not retry or activate it.
        val pending = addition?.takeIf { it.address == entry.storage }?.handle
        if (pending != null && pending.result() != AdditionResult.Added(id)) return null
        val current = { !closing && confirmedEntry(id)?.storage == entry.storage }
        return withContext(mutations) {
            if (!current()) return@withContext null
            val controller = runtime(id) ?: return@withContext null
            AccountSettingsHandle(id, controller, current)
        }
    }

    suspend fun connectOllama(input: String, key: SensitiveValue): OllamaConnectResult = withContext(mutations) {
        val name = AccountDisplayName.from(input) ?: return@withContext OllamaConnectResult.NameConflict
        val metadata = catalog?.takeUnless { closing || addition != null || ollamaCommit != null }
            ?: return@withContext OllamaConnectResult.StorageFailure
        if (metadata.snapshots.value.entries.any { it.type == AccountType.OLLAMA_CLOUD && it.name == name.text })
            return@withContext OllamaConnectResult.NameConflict
        val result = ollamaBalance(key)
        if (result !is OllamaBalanceResult.Available) return@withContext OllamaConnectResult.VerificationFailed(result)
        val observedAt = clock.now()
        recovery.withLock {
            if (closing || addition != null || ollamaCommit != null || !removeOrphan(metadata))
                return@withLock OllamaConnectResult.StorageFailure
            ensureActive()
            val address = try { metadata.reserveAddition(name, AccountType.OLLAMA_CLOUD) } catch (_: Exception) {
                // No key has been staged; a later confirmation can discard exactly this reservation.
                return@withLock OllamaConnectResult.StorageFailure
            } ?: return@withLock OllamaConnectResult.NameConflict
            // No suspension after reserving. The catalog protects this exact scope through process interruption.
            if (!saveOllamaKey(address, key)) return@withLock rejectOllama(metadata, address)
            ollamaStates.value += address to OllamaUsage().observed(OllamaLiveObservation(result.balance, observedAt))
            ollamaCommit = address
            val admitted = try { metadata.admitAddition(CatalogEntry(address, null, name.text, true)) } catch (_: Exception) {
                return@withLock settleOllama(metadata, address)
            }
            if (admitted) acceptOllama(metadata, address) else rejectOllama(metadata, address)
        }
    }

    private fun saveOllamaKey(address: AccountStorage, key: SensitiveValue): Boolean = try {
        artifacts.ollamaSlot(address).write(key).also { if (it) artifacts.sync(address) }
    } catch (_: Exception) { false }

    fun pendingOllamaAddition(): AccountStorage? = ollamaCommit.takeUnless { closing }

    suspend fun confirmOllamaAddition(address: AccountStorage): OllamaConnectResult = scope.async(mutations) {
        recovery.withLock {
            val metadata = catalog?.takeUnless { closing || ollamaCommit != address }
                ?: return@withLock OllamaConnectResult.StorageFailure
            settleOllama(metadata, address)
        }
    }.await()

    private fun settleOllama(metadata: AccountCatalog, address: AccountStorage): OllamaConnectResult {
        val confirmed = try { metadata.confirmAddition() } catch (_: Exception) { return OllamaConnectResult.Pending(address) }
        return if (confirmed.entries.any { it.storage == address }) acceptOllama(metadata, address) else rejectOllama(metadata, address)
    }

    private fun acceptOllama(metadata: AccountCatalog, address: AccountStorage): OllamaConnectResult {
        ollamaCommit = null
        enrollOllama(metadata, address, keyConfirmed = true)
        dashboard()
        display(metadata.snapshots.value)
        return OllamaConnectResult.Added
    }

    private fun rejectOllama(metadata: AccountCatalog, address: AccountStorage): OllamaConnectResult {
        ollamaStates.value -= address
        // The reservation is kept if artifact removal or catalog durability fails.
        try {
            if (metadata.confirmAddition().candidate == address && artifacts.remove(address)) metadata.discardAddition(address)
        } catch (_: Exception) { /* Exact reservation remains recoverable. */ }
        ollamaCommit = null
        return OllamaConnectResult.StorageFailure
    }

    private fun enrollOllama(metadata: AccountCatalog, address: AccountStorage, keyConfirmed: Boolean = false) {
        val enroll = enrollOllama ?: return
        if (address in ollamaEnrolled || !canReadOllama(address) || !metadata.permitsOllamaHistory(address, continuingPeer = false) ||
            metadata.entry(address.id)?.ollamaBackgroundPaused == true || ollamaCommit == address) return
        if (!keyConfirmed && ollamaKeyRead(artifacts.ollamaSlot(address)) == null) return
        ollamaEnrolled += address
        // Submit before any removal on this lane can enqueue cancellation for the same lifetime.
        scope.launch(mutations, start = CoroutineStart.UNDISPATCHED) {
            try {
                enroll(address.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ollamaEnrolled.remove(address) // Another foreground registration can try again.
            }
        }
    }

    private class OllamaFlight {
        var manual = false
        var foreground = false
        lateinit var job: Job
        val workers = mutableSetOf<Job>()

        fun retain(manual: Boolean, foreground: Boolean, worker: Job?) {
            this.manual = this.manual || manual
            this.foreground = this.foreground || foreground
            if (worker != null) workers += worker
        }
    }

    private class SelectedOllamaRead(val target: DashboardSelection, val epoch: Any, val foreground: Boolean)

    private fun refreshForegroundOllama(metadata: AccountCatalog, target: DashboardSelection, epoch: Any) {
        if (target.controller != null) return
        val address = target.id?.let(::historyFreeSettings) ?: return
        startOllamaRead(metadata, address, SelectedOllamaRead(target, epoch, foreground = true))
    }

    suspend fun refreshOllama(target: DashboardSelection) {
        scope.async(mutations) {
            val metadata = catalog ?: return@async
            val address = target.id?.let(::historyFreeSettings) ?: return@async
            startOllamaRead(metadata, address, SelectedOllamaRead(target, target.epoch, foreground = false))?.job?.join()
        }.await()
    }

    /** No dashboard or peer key lookup on cold ingress. SQLite settlement precedes opportunity completion. */
    suspend fun refreshOllamaInBackground(lifetime: UUID) = withContext(mutations) {
        if (closing) return@withContext
        val metadata = catalog ?: recoverCatalog(observeDashboard = false) ?: return@withContext
        val snapshot = try { metadata.snapshotForOllamaWorker(lifetime) } catch (_: Exception) { return@withContext }
        val address = snapshot.entries.singleOrNull { it.type == AccountType.OLLAMA_CLOUD && it.storage.id == lifetime }?.storage
        if (address == null) {
            // Live ticket covers an installed but unsynced final replacement. Cold replay uses the typed receipt.
            historyFreeRemovals.keys.singleOrNull { it.id == lifetime }?.let { finishHistoryFreeRemoval(metadata, it) }
            recoverCancellations(metadata, onlyOllama = lifetime)
            return@withContext
        }
        if (snapshot.physicalDeletions.any { it.entry == lifetime }) {
            removeOllama(metadata, address)
            return@withContext
        }
        val worker = coroutineContext.job
        val flight = startOllamaRead(metadata, address, selection = null, worker = worker) ?: return@withContext
        try {
            // join propagates cancellation of this waiter, not cancellation of the owner flight by removal.
            flight.job.join()
        } finally {
            flight.workers.remove(worker)
            if (!hasOllamaInterest(flight)) flight.job.cancel()
        }
    }

    internal suspend fun ollamaReadInterests(address: AccountStorage) = withContext(mutations) {
        ollamaReads[address]?.let { it.manual to it.workers.size }
    }

    private fun startOllamaRead(metadata: AccountCatalog, address: AccountStorage, selection: SelectedOllamaRead?,
        worker: Job? = null): OllamaFlight? {
        val manual = selection?.foreground == false
        val foreground = selection?.foreground == true
        if (selection != null && ollamaStates.value[address]?.unauthorized == true) return null
        worker?.ensureActive()
        if (!manual && !admitsOllamaBackground(metadata, address)) return null
        if (!canAdmitOllama(metadata, address, selection)) return null
        val existing = ollamaReads[address]
        val slot = refreshSlot(existing?.job)
        if (slot == RefreshSlot.DRAIN) return null // Ollama never queues or replaces a draining read.
        if (slot == RefreshSlot.START && !needsOllamaRead(address, foreground)) return null
        val key = if (slot == RefreshSlot.START) ollamaKeyRead(artifacts.ollamaSlot(address)) else null
        var admitted: OllamaFlight? = null
        RefreshAuthority(metadata) { canAdmitOllama(metadata, address, selection) }.admit {
            worker?.ensureActive()
            when (refreshSlot(existing?.job)) {
                RefreshSlot.DRAIN -> Unit
                RefreshSlot.JOIN -> admitted = requireNotNull(existing).also { it.retain(manual, foreground, worker) }
                RefreshSlot.START -> {
                    if (!needsOllamaRead(address, foreground)) return@admit
                    val flight = OllamaFlight().also { it.retain(manual, foreground, worker) }
                    admitted = enqueueOllamaRead(metadata, address, flight, key)
                }
            }
        }
        return admitted
    }

    private fun enqueueOllamaRead(metadata: AccountCatalog, address: AccountStorage, flight: OllamaFlight,
        key: SensitiveValue?): OllamaFlight? {
        val previous = ollamaStates.value[address]
        if (key == null) {
            ollamaStates.value += address to (previous ?: OllamaUsage()).failed(OllamaReadProblem.StorageFailure)
            return null
        }
        ollamaReads[address] = flight
        val reading = (previous ?: OllamaUsage()).copy(refreshing = true)
        ollamaStates.value += address to reading
        flight.job = scope.async(mutations, start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = ollamaBalance(key)
                synchronized(metadata) {
                    ensureActive()
                    if (ollamaReads[address] === flight && hasOllamaInterest(flight)) settleOllamaRead(metadata, address, result)
                }
            } finally {
                // Cancellation restores only this flight's pending state, never a removed lifetime.
                if (ollamaReads.remove(address, flight) && ollamaStates.value[address] === reading) {
                    ollamaStates.value = if (previous == null) ollamaStates.value - address
                        else ollamaStates.value + (address to previous)
                }
            }
        }
        return flight
    }

    private fun hasOllamaInterest(flight: OllamaFlight) =
        flight.manual || (flight.foreground && observers.active) || flight.workers.any { it.isActive }

    private fun canAdmitOllama(metadata: AccountCatalog, address: AccountStorage, selection: SelectedOllamaRead?): Boolean {
        if (selection != null) {
            if (!selectedRefreshAllowed(metadata, selection.target, selection.epoch, selection.foreground) ||
                !canReadOllama(address, metadata.snapshots.value)) return false
            if (!selection.foreground) return !metadata.isOllamaResumeUnconfirmed(address)
        }
        return ollamaCommit != address && canReadOllama(address) && metadata.permitsOllamaHistory(address) &&
            metadata.entry(address.id)?.ollamaBackgroundPaused == false
    }

    private fun needsOllamaRead(address: AccountStorage, foreground: Boolean): Boolean {
        if (!foreground) return true
        // Only a live provider success is fresh. Never infer freshness from local SQLite rows.
        val read = ollamaStates.value[address]?.read ?: return true
        return !read.recentSuccess(clock.now().monotonicMillis, UsageRefresh.STALE_MILLIS, failed = read.attempt != null)
    }

    private fun admitsOllamaBackground(metadata: AccountCatalog, address: AccountStorage): Boolean {
        if (address in pendingOllamaPauses) {
            persistOllamaPause(metadata, address)
            return false
        }
        val notBefore = ollamaRetryAfter[address] ?: return true
        if (clock.now().monotonicMillis < notBefore) return false
        ollamaRetryAfter.remove(address)
        return true
    }

    private fun persistOllamaPause(metadata: AccountCatalog, address: AccountStorage) {
        try {
            if (metadata.pauseOllamaBackground(address)) pendingOllamaPauses.remove(address)
        } catch (_: Exception) { /* Keep this lifetime fenced in memory until the next opportunity. */ }
    }

    private fun settleOllamaRead(metadata: AccountCatalog, address: AccountStorage, result: OllamaBalanceResult) {
        if (!canReadOllama(address) || metadata.isOllamaResumeUnconfirmed(address)) return
        if (result == OllamaBalanceResult.Unauthorized) {
            pendingOllamaPauses += address
            persistOllamaPause(metadata, address)
        }
        val retryAfter = (result as? OllamaBalanceResult.RateLimited)?.retryAfter as? RetryAfter.NotBefore
        if (retryAfter != null) {
            ollamaRetryAfter[address] = maxOf(ollamaRetryAfter[address] ?: 0L, retryAfter.monotonicMillis)
        }
        val previous = requireNotNull(ollamaStates.value[address])
        val read = when (result) {
            is OllamaBalanceResult.Available -> {
                val observedAt = clock.now()
                val history = if (metadata.permitsOllamaHistory(address)) ollamaHistory.append(address, observedAt.wall, result.balance)
                    else OllamaHistoryWrite.UNAVAILABLE
                previous.observed(OllamaLiveObservation(result.balance, observedAt, history))
            }
            OllamaBalanceResult.Unavailable -> previous.observed(OllamaLiveObservation(null, clock.now()))
            else -> previous.failed(OllamaReadProblem.Provider(result))
        }
        ollamaStates.value += address to read
    }

    fun ollamaDisplayTime() = clock.now()

    /** A local read may outlive the displayed address, but its result cannot follow a switch or retirement. */
    fun canDisplayOllamaHistory(target: DashboardSelection, address: AccountStorage, selectionEpoch: Any): Boolean =
        catalog?.let { target.id == address.id && selectedRefreshAllowed(it, target, selectionEpoch) &&
            canReadOllama(address, it.snapshots.value) } == true

    private fun canReadOllama(address: AccountStorage, snapshot: CatalogSnapshot? = catalog?.snapshots?.value) =
        !closing && snapshot != null && snapshot.entries.any { it.storage == address } &&
            snapshot.physicalDeletions.none { it.entry == address.id }

    /** Addressed, bounded local readback; never touches credentials, selection, or the provider. */
    suspend fun readOllamaHistory(address: AccountStorage): OllamaHistoryRead = withContext(mutations) {
        val metadata = catalog ?: return@withContext OllamaHistoryRead.Unavailable
        when {
            address.type != AccountType.OLLAMA_CLOUD || !canReadOllama(address) -> OllamaHistoryRead.NotAddressable
            !metadata.permitsOllamaHistory(address) -> OllamaHistoryRead.Unavailable
            else -> ollamaHistory.read(address, clock.now().wall)
        }
    }

    fun canTransferOllamaHistory(address: AccountStorage): Boolean =
        isOllamaSettingsCurrent(address)

    /** Validate the detached file before admission; only the captured lifetime can receive it. */
    suspend fun importOllamaHistory(address: AccountStorage, text: String, canAdmit: () -> Boolean): HistoryImportOutcome {
        val revoked = HistoryImportOutcome.Unavailable(HistoryUnavailable.PARTITION_REVOKED)
        if (!canAdmit() || !canTransferOllamaHistory(address)) return revoked
        val observations = try {
            withContext(Dispatchers.Default) { OllamaHistoryDocument.decode(text) }
        } catch (_: UnsupportedHistoryVersion) {
            return HistoryImportOutcome.UnsupportedVersion
        } catch (_: HistoryImportTooLarge) {
            return HistoryImportOutcome.TooLarge
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return HistoryImportOutcome.Invalid
        }
        return withContext(mutations) {
            val metadata = catalog ?: return@withContext revoked
            synchronized(metadata) {
                if (!canAdmit() || !canTransferOllamaHistory(address) || !metadata.permitsOllamaHistory(address)) return@synchronized revoked
                // No suspension between exact-address admission and settlement. Append and removal
                // serialize on this same lane; no provider or scheduler work is acquired here.
                if (ollamaHistory.replace(address, observations, clock.now().wall) != OllamaHistoryWrite.STORED) {
                    return@synchronized HistoryImportOutcome.Unavailable(HistoryUnavailable.WRITE_FAILURE)
                }
                ollamaReplacementTokens.value += address to Any()
                HistoryImportOutcome.Imported
            }
        }
    }

    /** Addressed management grants no Codex capabilities. */
    fun historyFreeSettings(id: UUID): AccountStorage? =
        confirmedEntry(id)?.storage?.takeIf { !closing && it.type == AccountType.OLLAMA_CLOUD }

    fun isOllamaSettingsCurrent(address: AccountStorage): Boolean =
        address.type == AccountType.OLLAMA_CLOUD && canReadOllama(address)

    fun captureOllamaRecovery(address: AccountStorage, selectionEpoch: Any, screenCurrent: () -> Boolean): OllamaRecoveryAttempt? {
        val metadata = catalog ?: return null
        return OllamaRecoveryAttempt(address, selectionEpoch, ollamaRecoveryOwner, screenCurrent)
            .takeIf { canRecoverOllama(metadata, it) }
    }

    private fun canRecoverOllama(metadata: AccountCatalog, attempt: OllamaRecoveryAttempt): Boolean =
        catalog === metadata && attempt.ownerToken === ollamaRecoveryOwner && attempt.isCurrent() &&
            metadata.selectionEpoch.value === attempt.selectionEpoch && isOllamaSettingsCurrent(attempt.address)

    suspend fun replaceOllamaKey(attempt: OllamaRecoveryAttempt, key: SensitiveValue): OllamaRecoveryResult {
        val waiter = coroutineContext.job
        // Validation still belongs to the caller. After final admission, return the actual
        // settlement, not prompt cancellation from switching back to the caller dispatcher.
        return withContext(NonCancellable) {
            withContext(mutations) { validateOllamaReplacement(attempt, key, waiter) }
        }
    }

    private suspend fun validateOllamaReplacement(attempt: OllamaRecoveryAttempt, key: SensitiveValue, waiter: Job): OllamaRecoveryResult {
        val metadata = catalog ?: return OllamaRecoveryResult.Obsolete
        val address = attempt.address
        if (!waiter.isActive || !canRecoverOllama(metadata, attempt) || !attempt.claim() ||
            ollamaRecoveries[address]?.let { canRecoverOllama(metadata, it) } == true) return OllamaRecoveryResult.Obsolete
        ollamaRecoveries[address] = attempt
        try {
            val result = withContext(waiter) { ollamaBalance(key) }
            return synchronized(metadata) {
                if (!waiter.isActive || !canRecoverOllama(metadata, attempt) || ollamaRecoveries[address] !== attempt)
                    OllamaRecoveryResult.Obsolete
                else if (result !is OllamaBalanceResult.Available) OllamaRecoveryResult.Rejected(result)
                else commitOllamaReplacement(metadata, attempt, key, result, waiter)
            }
        } finally { ollamaRecoveries.remove(address, attempt) }
    }

    private fun commitOllamaReplacement(metadata: AccountCatalog, attempt: OllamaRecoveryAttempt, key: SensitiveValue,
        result: OllamaBalanceResult.Available, waiter: Job): OllamaRecoveryResult {
        val address = attempt.address
        if (!metadata.permitsOllamaRecovery(address)) return OllamaRecoveryResult.KeyKept
        var retired: OllamaFlight? = null
        val write = artifacts.ollamaSlot(address).replace(key) {
            if (!canRecoverOllama(metadata, attempt) || !metadata.permitsOllamaRecovery(address) ||
                !waiter.isActive || ollamaRecoveries[address] !== attempt || !attempt.admitCommit()) false
            else {
                // No suspension on the mutation lane between detaching the exact flight and settling the file.
                retired = ollamaReads.remove(address)
                true
            }
        }
        return when (write) {
            ExistingCredentialWrite.ABANDONED -> OllamaRecoveryResult.Obsolete
            ExistingCredentialWrite.OLD, ExistingCredentialWrite.OLD_UNSYNCED -> {
                retired?.let { ollamaReads[address] = it }
                if (write == ExistingCredentialWrite.OLD) OllamaRecoveryResult.KeyKept else OllamaRecoveryResult.OldKeyUnconfirmed
            }
            ExistingCredentialWrite.NEW, ExistingCredentialWrite.NEW_UNSYNCED -> {
                retired?.job?.cancel()
                ollamaRetryAfter.remove(address)
                pendingOllamaPauses.remove(address)
                // Verification updates live facts, but isn't an ordinary sample or enrollment opportunity.
                ollamaStates.value += address to OllamaUsage().observed(OllamaLiveObservation(result.balance, clock.now()))
                if (write == ExistingCredentialWrite.NEW_UNSYNCED) OllamaRecoveryResult.NewKeyUnconfirmed
                else if (resumeOllamaBackground(metadata, address)) OllamaRecoveryResult.Replaced
                else OllamaRecoveryResult.BackgroundUnconfirmed
            }
        }
    }

    private fun resumeOllamaBackground(metadata: AccountCatalog, address: AccountStorage): Boolean {
        // Retry only this address's pause clear, never a catalog mutation left by a callback.
        repeat(2) {
            try { return metadata.resumeOllamaBackground(address) } catch (_: Exception) { /* Exact address only. */ }
        }
        return false
    }

    /** Only the captured continuing Ollama address may change its catalog label. */
    suspend fun renameOllama(address: AccountStorage, input: String): Boolean = scope.async(mutations) {
        if (!isOllamaSettingsCurrent(address)) return@async false
        val name = AccountDisplayName.from(input) ?: return@async false
        try { catalog?.renameOllama(address, name) == true } catch (_: Exception) { false }
    }.await()

    /** Remove key and history only after a durable, exact typed receipt. Failed removals can be retried. */
    suspend fun removeHistoryFree(address: AccountStorage): Boolean = scope.async(mutations) {
        val metadata = catalog?.takeUnless { closing } ?: return@async false
        val removed = removeOllama(metadata, address)
        if (removed && selected.value != null) display(metadata.snapshots.value)?.join()
        removed
    }.await()

    private class OllamaRemoval(val settlement: AccountCatalog.DeletionSettlement) {
        var erased = false
    }

    private fun removeOllama(metadata: AccountCatalog, address: AccountStorage): Boolean {
        if (address !in historyFreeRemovals) {
            val receipt = try { metadata.beginHistoryFreeDeletion(address) } catch (_: Exception) { null } ?: return false
            historyFreeRemovals[address] = OllamaRemoval(metadata.deletionSettlement(receipt,
                retainCancellation = cancelOllamaEnrollment != null) { recoverCancellations(metadata, onlyOllama = address.id) })
        }
        ollamaReplacementTokens.value -= address
        ollamaReads[address]?.job?.cancel()
        ollamaStates.value -= address
        return finishHistoryFreeRemoval(metadata, address)
    }

    private fun finishHistoryFreeRemoval(metadata: AccountCatalog, address: AccountStorage): Boolean {
        val removal = historyFreeRemovals[address] ?: return false
        if (!removal.erased) {
            // An unmatched worker can only retry the final catalog barrier, not physical deletion.
            if (metadata.snapshots.value.entries.none { it.storage == address } || !artifacts.remove(address)) return false
            removal.erased = true
        }
        if (!removal.settlement()) return false
        historyFreeRemovals.remove(address)
        ollamaEnrolled.remove(address)
        ollamaRetryAfter.remove(address)
        pendingOllamaPauses.remove(address)
        return true
    }

    private fun confirmedEntry(id: UUID) = catalog?.snapshots?.value?.let { snapshot ->
        snapshot.entries.singleOrNull { it.storage.id == id }
    }

    suspend fun copyAdditionCode(handle: CodexAddition, expected: AuthState.AwaitingUser, clipboard: DeviceCodeClipboard): Boolean =
        withContext(mutations) {
            val pending = addition?.takeIf { it.handle === handle } ?: return@withContext false
            if (url(pending, expected) == null) return@withContext false
            clipboard.copy(expected.userCode)
        }

    suspend fun registerForeground(lifetime: Job? = null): DashboardObserver {
        val token = Any()
        try {
            withContext(mutations) { acquireForeground(token, lifetime) }
        } catch (cancelled: CancellationException) {
            // STOP may win the return dispatch after the owner already installed the token.
            withContext(NonCancellable) { releaseForeground(token) }
            throw cancelled
        }
        return DashboardObserver { releaseForeground(token) }
    }

    private fun acquireForeground(token: Any, lifetime: Job?) {
        check(!closing)
        dashboard()
        catalog?.let { metadata ->
            recoverCancellations(metadata)
            // Preserve upgrade enrollment of eligible saved accounts, independent of dashboard admission.
            if (enrollOllama != null) {
                metadata.snapshots.value.entries.filter { it.type == AccountType.OLLAMA_CLOUD }
                    .forEach { enrollOllama(metadata, it.storage) }
            }
        }
        val metadata = catalog
        val confirmed = metadata?.let { synchronized(it) { it.snapshots.value to it.selectionEpoch.value } }
        // START can beat the watcher to the confirmed selection. Display alone never triggers a read.
        val displayed = selected.value
        if (confirmed != null && (confirmed.first.selected != displayed?.id ||
            displayed?.epoch !== confirmed.second)) display(confirmed.first)
        val first = observers.acquire(token, lifetime)
        val target = selected.value ?: return
        val controller = target.controller
        if (controller != null) {
            val authority = selectedAuthority(metadata, target, target.epoch, foregroundOnly = true)
            controller.usageForeground(token, true, lifetime = lifetime, authority = authority)
        } else if (first && metadata != null && confirmed != null) {
            refreshForegroundOllama(metadata, target, confirmed.second)
        }
    }

    private suspend fun releaseForeground(token: Any): Unit = withContext(mutations) {
        val last = observers.release(token) ?: return@withContext
        selected.value?.controller?.usageForeground(token, false)
        if (last) ollamaReads.values.forEach { flight ->
            flight.foreground = false
            if (!hasOllamaInterest(flight)) flight.job.cancel()
        }
    }

    @Synchronized private fun display(snapshot: CatalogSnapshot?, passive: Boolean = false): Job? {
        if (closing) return null
        val id = snapshot?.selected
        val entry = if (snapshot == null || id == null) null else snapshot.entries.single { it.storage.id == id }
        val previous = selected.value
        val controller = when {
            // Going from a history-free selection to no saved target does not bootstrap Codex.
            entry == null -> if (previous != null && previous.controller == null) null else legacy()
            entry.type != AccountType.CODEX -> null
            else -> displayController(entry) ?: return null
        }
        val metadata = catalog
        val epoch = if (metadata != null) synchronized(metadata) {
            if (snapshot !== metadata.snapshots.value) return null
            metadata.selectionEpoch.value
        } else this // Stable authority only for the no-catalog legacy display.
        if (previous != null && previous.id == id && previous.controller === controller && previous.epoch === epoch)
            return activateAddition(snapshot, previous)
        val next = DashboardSelection(id, controller, epoch, ::currentProjection)
        selected.value = next
        transferDisplay(previous?.controller, next)
        return activateAddition(snapshot, next) ?: activateAfterRemoval(metadata, snapshot, next, previous, passive)
    }

    private fun activateAfterRemoval(metadata: AccountCatalog?, snapshot: CatalogSnapshot?, next: DashboardSelection,
        previous: DashboardSelection?, passive: Boolean): Job? {
        if (next.id == null) return null
        if (next.controller == null) {
            val epoch = next.epoch as? AccountCatalog.SelectionEpoch ?: return null
            // Initial dashboard construction is passive, including after worker-first catalog recovery.
            if (passive || metadata == null || !epoch.afterRemoval || !observers.active) return null
            // Keep the committed display and epoch; never look up a newer selection in this job.
            return scope.launch(mutations) { refreshForegroundOllama(metadata, next, epoch) }
        }
        // Keep the existing Codex fallback, including its dormant-Codex rule.
        val removed = previous?.id != null && snapshot?.entries?.none { it.storage.id == previous.id } == true
        // A worker can settle an Ollama removal while the dashboard watcher is still installed after STOP.
        return if (removed) activate(next, enroll = false, foregroundOnly = previous?.controller == null) else null
    }

    private fun activateAddition(snapshot: CatalogSnapshot?, next: DashboardSelection): Job? {
        val pending = additionActivation ?: return null
        // Only a current projection consumes the one shot; unrelated metadata may replace a snapshot.
        additionActivation = null
        val controller = next.controller ?: return null
        if (controller !== pending.controller || !pending.matches(snapshot)) return null
        return scope.launch(mutations) {
            val metadata = catalog ?: return@launch
            val authority = RefreshAuthority(metadata) {
                selectedRefreshAllowed(metadata, next, next.epoch) && pending.matches(metadata.snapshots.value) &&
                    (controller.session.snapshot() as? SessionResult.Ready)?.envelope?.generation === pending.generation
            }
            controller.requestSelectedUsage(enroll = false, authority = authority)
        }
    }

    private fun displayController(entry: CatalogEntry): ConnectionController? {
        val id = entry.storage.id
        if (addition?.address?.id == id) return null
        return synchronized(this) {
            runtimes[id] ?: if (entry.storage.legacy) legacy() else runtime(id)
        }
    }

    private fun transferDisplay(previous: ConnectionController?, next: DashboardSelection) {
        val changed = previous !== next.controller
        if (changed) previous?.let { old ->
            observers.registrations.forEach { (token, _) -> old.usageForeground(token, false, retainStorage = true) }
            old.dashboardHidden()
        }
        val metadata = catalog
        val authority = selectedAuthority(metadata, next, next.epoch, foregroundOnly = true)
        next.controller?.dashboardDisplay(next::isCurrent, authority)
        // Selection, Add and removal fallback own quota admission; moving an existing
        // STARTED lease only transfers observation, even when the catalog watcher wins.
        if (changed) next.controller?.let { controller ->
            observers.registrations.forEach { (token, lifetime) ->
                controller.usageForeground(token, true, refreshOnGain = false, lifetime = lifetime, authority = authority)
            }
        }
    }

    private fun currentProjection() = selected.value.takeUnless { closing }

    /** The same durable selection and projection authorize either provider on the final owner lane. */
    private fun selectedRefreshAllowed(metadata: AccountCatalog?, target: DashboardSelection, epoch: Any,
        foregroundOnly: Boolean = false): Boolean {
        if (!target.isCurrent() || catalog !== metadata || (foregroundOnly && !observers.active)) return false
        val snapshot = metadata?.snapshots?.value
        val currentEpoch = metadata?.selectionEpoch?.value ?: this
        return epoch === target.epoch && epoch === currentEpoch && snapshot?.selected == target.id &&
            snapshot?.physicalDeletions?.none { it.entry == target.id } != false
    }

    private fun selectedAuthority(metadata: AccountCatalog?, target: DashboardSelection, epoch: Any, foregroundOnly: Boolean) =
        RefreshAuthority(metadata ?: this) { selectedRefreshAllowed(metadata, target, epoch, foregroundOnly) }

    fun refreshCodex(target: DashboardSelection, refreshSession: Boolean) {
        val authority = selectedAuthority(catalog, target, target.epoch, foregroundOnly = false)
        target.controller?.readUsage(target::isCurrent, authority, refreshSession)
    }

    private fun activate(target: DashboardSelection, enroll: Boolean = true, foregroundOnly: Boolean = false,
        epoch: Any = target.epoch): Job? = target.controller?.let { controller ->
        val authority = selectedAuthority(catalog, target, epoch, foregroundOnly)
        scope.launch(mutations) { controller.requestSelectedUsage(enroll, foregroundOnly, authority) }
    }

    /** Resolve from the catalog, never from display. Old WorkSpecs have only the partition UUID. */
    suspend fun refreshInBackground(target: BackgroundRefreshTarget, minimumSuccessAgeMillis: Long): BackgroundRefreshOutcome =
        withContext(mutations) {
            if (closing) return@withContext BackgroundRefreshOutcome.Rejected(RETIRING)
            val metadata = catalog ?: recoverCatalog(observeDashboard = false)
                ?: return@withContext BackgroundRefreshOutcome.Rejected(STORAGE_UNAVAILABLE)
            try { metadata.confirmBackgroundIdentity() } catch (_: Exception) {
                return@withContext BackgroundRefreshOutcome.Rejected(STORAGE_UNAVAILABLE)
            }
            val snapshot = metadata.backgroundSnapshot(target.partition)
                ?: return@withContext BackgroundRefreshOutcome.Rejected(STORAGE_UNAVAILABLE)
            refreshFromSnapshot(metadata, snapshot, target, minimumSuccessAgeMillis)
        }

    private suspend fun refreshFromSnapshot(metadata: AccountCatalog, snapshot: CatalogSnapshot,
        target: BackgroundRefreshTarget, minimumSuccessAgeMillis: Long): BackgroundRefreshOutcome {
        val matches = snapshot.entries.filter { it.partition == target.partition }
        if (matches.size > 1) return BackgroundRefreshOutcome.Rejected(STORAGE_UNAVAILABLE)
        val entry = matches.singleOrNull()
        val controller = if (entry == null) {
            // A live originating ticket may still need to publish the resolved storage failure.
            val recovered = recoverUnmatchedSettlement(metadata, target)
            if (snapshot.deletions.any { it.type == AccountType.CODEX && it.cancelPartition == target.partition }) {
                recoverCancellations(metadata, target.partition)
                return recovered ?: BackgroundRefreshOutcome.Rejected(RETIRING)
            }
            if (recovered != null) return recovered
            when (unmatchedLegacy(metadata, snapshot, target.partition)) {
                UnmatchedLegacy.RETIRED -> return BackgroundRefreshOutcome.Rejected(STALE_LIFETIME)
                UnmatchedLegacy.UNKNOWN -> return BackgroundRefreshOutcome.Rejected(STORAGE_UNAVAILABLE)
                UnmatchedLegacy.CONTINUING -> synchronized(this) { if (closing) null else legacy() }
            }
        } else synchronized(this) { if (closing) null else runtime(entry.storage.id) }
        if (controller == null)
            return BackgroundRefreshOutcome.Rejected(STORAGE_UNAVAILABLE)
        if (entry != null) {
            val receipt = snapshot.physicalDeletions.singleOrNull { it.entry == entry.storage.id }
            val recovering = controller.recoverBackgroundDeletion(target, receipt?.disposition) {
                when {
                    closing -> false
                    receipt == null -> backgroundBinding(metadata, target, entry.storage)
                    else -> metadata.backgroundSnapshot(target.partition)?.deletions?.contains(receipt) == true
                }
            }
            // Only durable settlement can cancel when routing to this exact cleanup.
            if (receipt != null || recovering) return BackgroundRefreshOutcome.Rejected(RETIRING)
        }
        val outcome = controller.refreshInBackground(target, minimumSuccessAgeMillis) {
            !closing && backgroundBinding(metadata, target, entry?.storage)
        }
        // IDLE or a different restored lifetime does not prove retirement for unmatched work.
        if (outcome == BackgroundRefreshOutcome.Rejected(STALE_LIFETIME) &&
            (entry == null || !canCancel(metadata, target, entry.storage)))
            return BackgroundRefreshOutcome.Rejected(STORAGE_UNAVAILABLE)
        return outcome
    }

    /** The entry/receipt can disappear on confirmation, but its originating controller is retained. */
    private suspend fun recoverUnmatchedSettlement(metadata: AccountCatalog, target: BackgroundRefreshTarget): BackgroundRefreshOutcome? {
        val controllers = synchronized(this) { (runtimes.values + listOfNotNull(legacyController)).distinct() }
        val matches = controllers.mapNotNull { controller ->
            controller.pendingCatalogSettlement(target.partition)?.let { controller to it }
        }
        if (matches.isEmpty()) return null
        val (controller, ticket) = matches.singleOrNull() ?: return BackgroundRefreshOutcome.Rejected(STORAGE_UNAVAILABLE)
        if (closing || metadata.backgroundSnapshot(target.partition)?.entries?.none { it.partition == target.partition } != true)
            return BackgroundRefreshOutcome.Rejected(STORAGE_UNAVAILABLE)
        controller.resumeCatalogSettlement(ticket)
        // Even here only the original callback, not the worker's ordinary stale path, may cancel.
        return BackgroundRefreshOutcome.Rejected(RETIRING)
    }

    private enum class UnmatchedLegacy { RETIRED, CONTINUING, UNKNOWN }

    private fun unmatchedLegacy(metadata: AccountCatalog, snapshot: CatalogSnapshot, partition: HistoryPartition): UnmatchedLegacy {
        val legacy = snapshot.entries.singleOrNull { it.storage.legacy }
        if (snapshot.physicalDeletions.any { it.entry == null || it.entry == legacy?.storage?.id }) return UnmatchedLegacy.UNKNOWN
        // Addressed entries enter with a partition and lose it only after settlement. A bound
        // legacy entry therefore completes the catalog's account of continuing lifetimes.
        val decision = if (legacy?.partition != null) UnmatchedLegacy.RETIRED else {
            val files = HistoryFiles(File(root, "usage-history"), HistoryStorageLimits())
            when (files.confirmedPhase(partition)) {
                HistoryBindingPhase.ACTIVE -> UnmatchedLegacy.CONTINUING
                HistoryBindingPhase.EMPTY -> if (legacy == null &&
                    KeystoreCredentialStore.confirmsDeletion(applicationContext, snapshot.legacySlot)) UnmatchedLegacy.RETIRED
                    else UnmatchedLegacy.UNKNOWN
                else -> UnmatchedLegacy.UNKNOWN
            }
        }
        return decision.takeIf { metadata.backgroundSnapshot(partition) == snapshot } ?: UnmatchedLegacy.UNKNOWN
    }

    private fun canCancel(metadata: AccountCatalog, target: BackgroundRefreshTarget, address: AccountStorage): Boolean {
        val snapshot = metadata.backgroundSnapshot(target.partition) ?: return false
        return snapshot.entries.none { it.partition == target.partition &&
            (it.storage != address || snapshot.physicalDeletions.any { receipt -> receipt.entry == it.storage.id }) }
    }


    private fun backgroundBinding(metadata: AccountCatalog, target: BackgroundRefreshTarget, address: AccountStorage?): Boolean {
        val snapshot = metadata.backgroundSnapshot(target.partition) ?: return false
        val entry = snapshot.entries.singleOrNull { it.partition == target.partition } ?: return false
        return (if (address == null) entry.storage.legacy else entry.storage == address) &&
            snapshot.physicalDeletions.none { it.entry == entry.storage.id } && addition?.address != entry.storage
    }

    /** The process owns the ACK even if WorkManager stops the worker that found the receipt. */
    private fun recoverCancellations(metadata: AccountCatalog, only: HistoryPartition? = null, onlyOllama: UUID? = null) {
        if (cancelEnrollment == null && cancelOllamaEnrollment == null) return
        scope.launch(mutations) {
            if (closing) return@launch
            val pending = try { metadata.pendingCancellations() } catch (_: Exception) { return@launch }
            pending.forEach { receipt ->
                val partition = requireNotNull(receipt.cancelPartition)
                val codex = receipt.type == AccountType.CODEX
                if (codex && (cancelEnrollment == null || onlyOllama != null || (only != null && partition != only))) return@forEach
                if (!codex && (cancelOllamaEnrollment == null || only != null ||
                        (onlyOllama != null && partition.value != onlyOllama))) return@forEach
                if (!cancelling.add(receipt.operation)) return@forEach
                launch cancelReceipt@{
                    try {
                        if (closing) return@cancelReceipt
                        if (codex) requireNotNull(cancelEnrollment).invoke(BackgroundRefreshTarget(partition))
                        else requireNotNull(cancelOllamaEnrollment).invoke(partition.value)
                        ensureActive()
                        metadata.acknowledgeCancellation(receipt)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Leave the receipt for process/foreground recovery or the next exact worker.
                    } finally {
                        cancelling.remove(receipt.operation)
                    }
                }
            }
        }
    }

    /** Compatibility ingress, including the empty installation before legacy adoption. */
    @Synchronized fun legacy(): ConnectionController {
        check(!closing)
        if (catalog == null) return unavailableLegacy ?: create(null).also { unavailableLegacy = it }
        return legacyController ?: create(null).also { legacyController = it }
    }

    /** Exact immutable catalog address. Unknown/removed IDs never acquire another runtime. */
    @Synchronized fun runtime(id: UUID): ConnectionController? {
        check(!closing)
        if (addition?.address?.id == id) return null
        val entry = catalog?.entry(id)?.takeIf { it.type == AccountType.CODEX } ?: return null
        return runtimes.getOrPut(id) { if (entry.storage.legacy) legacy() else create(entry.storage) }
    }

    @Synchronized private fun create(address: AccountStorage?, pendingAddition: Boolean = false): ConnectionController {
        check(address == null || address.type == AccountType.CODEX)
        val metadata = catalog
        val knownSlot = address?.credentialSlot ?: metadata?.snapshot()?.legacySlot
        val slot = knownSlot ?: UUID.randomUUID()
        check(slot !in slots) { "Credential slot already owned" }
        val store = credentials(applicationContext, slot)
        val directory = address?.historyDirectory(root) ?: File(root, "usage-history")
        val history = metadata?.let {
            HistoryLifetimeCoordinator(CatalogHistoryStorage(historyStorage(directory), it, address,
                retainCancellation = cancelEnrollment != null) { partition ->
                if (cancelEnrollment == null) enrollment(BackgroundRefreshTarget(partition), false)
                else recoverCancellations(it, partition)
            })
        }
        return ConnectionController(store, DeviceCodeAuthenticator(transport, store, clock, pause),
            NativeFeasibilityReader(transport, clock, pause), scope, storageReady = knownSlot != null,
            mutationDispatcher = mutations, refreshClock = clock,
            history = history,
            backgroundEnrollment = { target ->
                if (!closing && metadata != null && backgroundBinding(metadata, target, address)) enrollment(target, true)
            },
            savedAccount = { if (address == null) metadata?.legacyEntry() != null else metadata?.entry(address.id) != null },
            pendingAddition = pendingAddition).also { slots.add(slot) }
    }


    suspend fun shutdown() {
        val pending = withContext(mutations) {
            closing = true
            ollamaReplacementTokens.value = emptyMap()
            recovery.withLock { addition?.also { if (it.commit == null) it.job?.cancel() } }
        }
        pending?.job?.join()
        if (pending != null && addition === pending) {
            try { pending.controller.shutdown() } finally {
                addition = null
                pending.handle.complete(Rejected.STORAGE)
            }
        }
        val controllers = synchronized(this) {
            closing = true
            (runtimes.values + listOfNotNull(legacyController, unavailableLegacy)).distinct()
        }
        selectionWatch?.cancelAndJoin()
        controllers.forEach { it.close() }
        controllers.forEach { it.shutdown() }
        scope.coroutineContext[Job]?.cancelAndJoin()
    }
}
