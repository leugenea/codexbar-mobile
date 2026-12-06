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
import io.github.leugenea.codexbarmobile.credentials.KeystoreCredentialStore
import io.github.leugenea.codexbarmobile.credentials.SessionGeneration
import io.github.leugenea.codexbarmobile.credentials.SensitiveValue
import io.github.leugenea.codexbarmobile.history.*
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceClient
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceResult
import io.github.leugenea.codexbarmobile.ollama.OllamaConnectResult
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryRead
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryStore
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryWrite
import io.github.leugenea.codexbarmobile.ollama.OllamaKeySlot
import io.github.leugenea.codexbarmobile.ollama.OllamaUsage
import io.github.leugenea.codexbarmobile.transport.TransportClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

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
    private val observers = mutableSetOf<Any>()
    private var selectionWatch: Job? = null
    private val artifacts = AdditionArtifacts(applicationContext, root)
    private val ollamaBalance by lazy {
        ollamaRead ?: OllamaBalanceClient(
            applicationContext.packageManager.getPackageInfo(applicationContext.packageName, 0).versionName ?: "0.1.0",
            clock,
        )::await
    }
    private val ollamaHistory = OllamaHistoryStore(root)
    private val ollamaStates = MutableStateFlow<Map<UUID, OllamaUsage>>(emptyMap())
    val ollamaUsage = ollamaStates.asStateFlow()
    private val ollamaReads = mutableMapOf<UUID, Job>() // process mutation lane
    @Volatile private var ollamaCommit: AccountStorage? = null // exact uncertain admission, no key
    private val recovery = Mutex()
    @Volatile private var addition: PendingAddition? = null
    private var additionActivation: AdditionActivation? = null
    private val cancelling = mutableSetOf<UUID>() // process mutation lane
    private val historyFreeRemovals = mutableMapOf<AccountStorage, AccountCatalog.DeletionSettlement>() // process mutation lane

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
            display(metadata?.snapshots?.value)
            if (metadata != null) selectionWatch = scope.launch(mutations) { watchSelection(metadata) }
        }
        return selected
    }

    private suspend fun watchSelection(metadata: AccountCatalog) {
        metadata.snapshots.collect {
            val pending = addition
            if (pending?.commit != null && it.candidate != pending.address) recoverAddition()
            display(metadata.snapshots.value)
        }
    }

    /** Successor display and network admission follow confirmed durable selection, never precede it. */
    suspend fun select(id: UUID): Boolean = scope.async(mutations) {
        if (closing || addition?.address?.id == id) return@async false
        dashboard()
        val committed = scope.async {
            val saved = catalog?.select(id) == true
            if (saved) afterSelectionCommit(id)
            saved
        }
        if (!try { committed.await() } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { false }) return@async false
        val activation = display(catalog?.snapshots?.value)
        selected.value?.takeIf { it.id == id }?.let { (activation ?: activate(it))?.join() }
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
            ollamaStates.value += address.id to OllamaUsage.Read(result)
            ollamaCommit = address
            val admitted = try { metadata.admitAddition(CatalogEntry(address, null, name.text, true)) } catch (_: Exception) {
                return@withLock settleOllama(metadata, address)
            }
            if (admitted) acceptOllama(metadata) else rejectOllama(metadata, address)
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
        return if (confirmed.entries.any { it.storage == address }) acceptOllama(metadata) else rejectOllama(metadata, address)
    }

    private fun acceptOllama(metadata: AccountCatalog): OllamaConnectResult {
        ollamaCommit = null
        dashboard()
        display(metadata.snapshots.value)
        return OllamaConnectResult.Added
    }

    private fun rejectOllama(metadata: AccountCatalog, address: AccountStorage): OllamaConnectResult {
        ollamaStates.value -= address.id
        // The reservation is kept if artifact removal or catalog durability fails.
        try {
            if (metadata.confirmAddition().candidate == address && artifacts.remove(address)) metadata.discardAddition(address)
        } catch (_: Exception) { /* Exact reservation remains recoverable. */ }
        ollamaCommit = null
        return OllamaConnectResult.StorageFailure
    }

    suspend fun refreshOllama(target: DashboardSelection) = scope.async(mutations) {
        val id = target.id ?: return@async
        val metadata = catalog ?: return@async
        val address = historyFreeSettings(id)?.takeIf { canRefreshOllama(target, it, metadata.snapshots.value) }
            ?: return@async
        if (id in ollamaReads || (ollamaStates.value[id] as? OllamaUsage.Read)?.result == OllamaBalanceResult.Unauthorized)
            return@async
        val key = ollamaKeyRead(artifacts.ollamaSlot(address))
        // Catalog commits (including off-lane select) use this monitor. Keep the final
        // check and enqueue ordered with them, but never hold it while awaiting the response.
        val request = synchronized(metadata) {
            if (!canRefreshOllama(target, address, metadata.snapshots.value)) return@async
            if (key == null) {
                ollamaStates.value += id to OllamaUsage.StorageFailure
                return@async
            }
            ollamaReads[id] = coroutineContext.job
            ollamaStates.value += id to OllamaUsage.Refreshing
            // The balance client enqueues before its first suspension.
            async(start = CoroutineStart.UNDISPATCHED) { ollamaBalance(key) }
        }
        try {
            val result = request.await()
            if (canReadOllama(address)) {
                // Once enqueued, this manual read belongs to its original account even if hidden.
                // Cleanup, settlement and the local write all share this lane without suspension.
                val history = if (result !is OllamaBalanceResult.Available) null
                    else if (!metadata.permitsOllamaHistory(address)) OllamaHistoryWrite.UNAVAILABLE
                    else ollamaHistory.append(address, clock.now().wall, result.balance)
                ollamaStates.value += id to OllamaUsage.Read(result, history)
            }
        } finally {
            ollamaReads.remove(id)
            if (ollamaStates.value[id] == OllamaUsage.Refreshing) ollamaStates.value -= id
        }
    }.await()

    private fun canRefreshOllama(target: DashboardSelection, address: AccountStorage, snapshot: CatalogSnapshot) =
        target.isCurrent() && snapshot.selected == address.id && canReadOllama(address, snapshot)

    /** A local read may outlive the displayed address, but its result cannot follow a switch or retirement. */
    fun canDisplayOllamaHistory(target: DashboardSelection, address: AccountStorage, selectionEpoch: Any): Boolean =
        catalog?.let { target.id == address.id && canRefreshOllama(target, address, it.snapshots.value) &&
            it.selectionEpoch.value === selectionEpoch } == true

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

    /** Addressed management grants no Codex capabilities. */
    fun historyFreeSettings(id: UUID): AccountStorage? =
        confirmedEntry(id)?.storage?.takeIf { !closing && it.type == AccountType.OLLAMA_CLOUD }

    /** Remove key and history only after a durable, exact typed receipt. Failed removals can be retried. */
    suspend fun removeHistoryFree(address: AccountStorage): Boolean = scope.async(mutations) {
        val metadata = catalog?.takeUnless { closing } ?: return@async false
        val settlement = historyFreeRemovals[address] ?: run {
            val receipt = try { metadata.beginHistoryFreeDeletion(address) } catch (_: Exception) { null }
            receipt?.let { metadata.deletionSettlement(it).also { ticket -> historyFreeRemovals[address] = ticket } }
        }
        if (settlement == null) return@async false
        ollamaReads[address.id]?.cancel()
        ollamaStates.value -= address.id
        if (!artifacts.remove(address)) return@async false
        // An installed but unsynced replacement can be missing both the entry and its receipt.
        val removed = settlement.invoke()
        if (removed) historyFreeRemovals.remove(address)
        if (selected.value != null) display(metadata.snapshots.value)?.join()
        removed
    }.await()

    private fun confirmedEntry(id: UUID) = catalog?.snapshots?.value?.let { snapshot ->
        snapshot.entries.singleOrNull { it.storage.id == id }
    }

    suspend fun copyAdditionCode(handle: CodexAddition, expected: AuthState.AwaitingUser, clipboard: DeviceCodeClipboard): Boolean =
        withContext(mutations) {
            val pending = addition?.takeIf { it.handle === handle } ?: return@withContext false
            if (url(pending, expected) == null) return@withContext false
            clipboard.copy(expected.userCode)
        }

    suspend fun registerForeground(): DashboardObserver = withContext(mutations) {
        check(!closing)
        dashboard()
        catalog?.let { recoverCancellations(it) }
        val token = Any()
        observers.add(token)
        selected.value?.controller?.usageForeground(token, true)
        DashboardObserver { withContext(mutations) {
            if (observers.remove(token)) selected.value?.controller?.usageForeground(token, false)
        } }
    }

    @Synchronized private fun display(snapshot: CatalogSnapshot?): Job? {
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
        if (snapshot !== catalog?.snapshots?.value) return null
        if (previous != null && previous.id == id && previous.controller === controller)
            return activateAddition(snapshot, previous)
        val next = DashboardSelection(id, controller, ::currentProjection)
        selected.value = next
        transferDisplay(previous?.controller, next)
        return activateAddition(snapshot, next) ?: activateAfterRemoval(snapshot, next, previous)
    }

    private fun activateAfterRemoval(snapshot: CatalogSnapshot?, next: DashboardSelection, previous: DashboardSelection?): Job? {
        // Capture actual-removal provenance before any asynchronous activation/restoration.
        val removed = previous?.id != null && snapshot?.entries?.none { it.storage.id == previous.id } == true
        return if (removed && next.id != null) activate(next, enroll = false) else null
    }

    private fun activateAddition(snapshot: CatalogSnapshot?, next: DashboardSelection): Job? {
        val pending = additionActivation ?: return null
        // Only a current projection consumes the one shot; unrelated metadata may replace a snapshot.
        additionActivation = null
        val controller = next.controller ?: return null
        if (controller !== pending.controller || !pending.matches(snapshot)) return null
        return scope.launch(mutations) {
            controller.requestSelectedUsage(enroll = false) {
                next.isCurrent() && pending.matches(catalog?.snapshots?.value) &&
                    (controller.session.snapshot() as? SessionResult.Ready)?.envelope?.generation === pending.generation
            }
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
            observers.forEach { old.usageForeground(it, false, retainStorage = true) }
            old.dashboardHidden()
        }
        next.controller?.dashboardDisplay(next::isCurrent)
        // Selection, Add and removal fallback own quota admission; moving an existing
        // STARTED lease only transfers observation, even when the catalog watcher wins.
        if (changed) next.controller?.let { controller ->
            observers.forEach { controller.usageForeground(it, true, refreshOnGain = false) }
        }
    }

    private fun currentProjection() = selected.value.takeUnless { closing }

    private fun activate(target: DashboardSelection, enroll: Boolean = true): Job? = target.controller?.let { controller ->
        scope.launch(mutations) { controller.requestSelectedUsage(enroll, target::isCurrent) }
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
            if (snapshot.deletions.any { it.cancelPartition == target.partition }) {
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
    private fun recoverCancellations(metadata: AccountCatalog, only: HistoryPartition? = null) {
        val cancel = cancelEnrollment ?: return
        scope.launch(mutations) {
            if (closing) return@launch
            val pending = try { metadata.pendingCancellations() } catch (_: Exception) { return@launch }
            pending.forEach { receipt ->
                val partition = requireNotNull(receipt.cancelPartition)
                if ((only != null && partition != only) || !cancelling.add(receipt.operation)) return@forEach
                launch cancelReceipt@{
                    try {
                        if (closing) return@cancelReceipt
                        cancel(BackgroundRefreshTarget(partition))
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
