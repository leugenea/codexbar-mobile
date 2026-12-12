package io.github.leugenea.codexbarmobile.account

import io.github.leugenea.codexbarmobile.history.HistoryPartition
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Local addressing only; neither a provider identity nor a runtime capability. */
internal data class AccountStorage(val id: UUID, val credentialSlot: UUID, val legacy: Boolean = false,
    val type: AccountType = AccountType.CODEX) {
    fun historyDirectory(root: File): File {
        check(type == AccountType.CODEX)
        return File(root.canonicalFile, if (legacy) "usage-history" else "usage-history-$id")
    }
    companion object {
        fun fresh(type: AccountType = AccountType.CODEX) = AccountStorage(UUID.randomUUID(), UUID.randomUUID(), type = type)
    }
}

internal enum class AccountType { CODEX, OLLAMA_CLOUD }
internal enum class AdditionConfirmation { PRESENT, ABSENT, UNCONFIRMED }
internal data class CatalogEntry(val storage: AccountStorage, val partition: HistoryPartition?,
    val name: String?, val nameAvailable: Boolean, val ollamaBackgroundPaused: Boolean = false) {
    val type get() = storage.type
    override fun toString() = "CatalogEntry(redacted)"
}
internal data class CatalogRename(val entry: UUID, val name: String?) {
    override fun toString() = "CatalogRename(redacted)"
}
internal enum class CleanupDisposition { REMOVE, RETAIN }
internal data class CatalogDeletion(val entry: UUID?, val operation: UUID,
    val disposition: CleanupDisposition = CleanupDisposition.REMOVE,
    val cancelPartition: HistoryPartition? = null, val type: AccountType = AccountType.CODEX)
internal data class CatalogSnapshot(val legacySlot: UUID, val entries: List<CatalogEntry> = emptyList(),
    val selected: UUID? = null, val rename: CatalogRename? = null, val deletions: List<CatalogDeletion> = emptyList(),
    val candidate: AccountStorage? = null) {
    val physicalDeletions get() = deletions.filter { it.cancelPartition == null }
    override fun toString() = "CatalogSnapshot(redacted)"
}

/** One process-owner storage lane. A rename intent reserves both keys until sidecar settlement. */
internal class AccountCatalog private constructor(private val file: CatalogFile, initial: CatalogSnapshot) {
    private var state = initial
    private enum class Uncertainty { NONE, REQUIRED_IDENTITY, OPTIONAL_METADATA, PEER_SAFE }
    private var uncertainty = Uncertainty.NONE
    private class PendingOllamaResume(val address: AccountStorage, val expected: CatalogSnapshot)
    @Volatile private var pendingOllamaResume: PendingOllamaResume? = null
    private val published = MutableStateFlow(initial)
    val snapshots: StateFlow<CatalogSnapshot> = published
    internal class SelectionEpoch(val removedType: AccountType? = null)
    private val epochs = MutableStateFlow(SelectionEpoch())
    val selectionEpoch: StateFlow<SelectionEpoch> = epochs

    private fun publishConfirmed(snapshot: CatalogSnapshot) {
        val previous = published.value
        if (previous.selected != snapshot.selected) {
            // Record the cause at publication: a watcher may conflate removal and a later selection.
            val removed = previous.selected?.takeIf { id -> snapshot.entries.none { it.storage.id == id } }
            val receipt = previous.physicalDeletions.singleOrNull {
                removed != null && it.entry == removed && it.disposition == CleanupDisposition.REMOVE
            }
            epochs.value = SelectionEpoch(receipt?.type)
        }
        published.value = snapshot
    }
    @Synchronized fun snapshot() = state.copy(entries = state.entries.toList())

    /** An uncertain peer-safe operation cannot change a confirmed Codex binding or prove a target absent. */
    @Synchronized fun backgroundSnapshot(partition: HistoryPartition): CatalogSnapshot? = when (uncertainty) {
        Uncertainty.REQUIRED_IDENTITY -> null
        Uncertainty.PEER_SAFE -> state.takeIf { it.entries.any { entry -> entry.partition == partition } }
        else -> state
    }

    @Synchronized fun confirmBackgroundIdentity() {
        if (uncertainty == Uncertainty.REQUIRED_IDENTITY) confirmCommit()
    }

    @Synchronized fun adopt(partition: HistoryPartition?, name: AccountNameRead): CatalogEntry {
        confirmedUnchangedPeer(legacyEntry(), partition)?.let { return it }
        confirmIdentity()
        check(state.physicalDeletions.none { it.entry == legacyEntry()?.storage?.id })
        val previous = legacyEntry()
        if (previous != null) return reconcile(previous, partition, name)
        val ready = name as? AccountNameRead.Ready
        val entry = CatalogEntry(AccountStorage(UUID.randomUUID(), state.legacySlot, true), partition,
            ready?.name?.text, ready != null)
        check(insert(entry))
        return entry
    }

    /** Independently fill unknown metadata; never rebind an established history partition. */
    private fun reconcile(previous: CatalogEntry, partition: HistoryPartition?, name: AccountNameRead): CatalogEntry {
        check(partition == null || previous.partition == null || previous.partition == partition)
        val entry = reconcileName(previous, name).copy(partition = previous.partition ?: partition)
        if (entry == previous) return previous
        confirmCommit()
        val confirmed = requireNotNull(this.entry(previous.storage.id))
        if (confirmed != previous) return reconcile(confirmed, partition, name)
        check(!conflicts(entry.storage.id, entry.type, entry.name))
        commit(state.copy(entries = state.entries.map { if (it.storage.id == entry.storage.id) entry else it }))
        return entry
    }

    private fun reconcileName(previous: CatalogEntry, name: AccountNameRead): CatalogEntry {
        // During rename only journal settlement may change the key, on either side of the sidecar write.
        if (previous.nameAvailable || state.rename?.entry == previous.storage.id) return previous
        val ready = name as? AccountNameRead.Ready ?: return previous
        return previous.copy(name = ready.name?.text, nameAvailable = true)
    }

    /** Reserve the exact address before creating any history or credential material. */
    @Synchronized fun reserveAddition(name: AccountDisplayName, type: AccountType): AccountStorage? {
        confirmCommit()
        val address = AccountStorage.fresh(type)
        if (state.candidate != null || conflicts(address.id, type, name.text)) return null
        commit(state.copy(candidate = address), Uncertainty.PEER_SAFE)
        return address
    }

    /** One checked replacement, never insert followed by select. */
    @Synchronized fun admitAddition(entry: CatalogEntry): Boolean {
        confirmCommit()
        if (state.candidate != entry.storage || conflicts(entry.storage.id, entry.type, entry.name)) return false
        check((entry.partition != null) == (entry.type == AccountType.CODEX) && entry.name != null && entry.nameAvailable)
        commit(state.copy(entries = state.entries + entry, selected = entry.storage.id, candidate = null),
            Uncertainty.PEER_SAFE, readback = true)
        return true
    }

    @Synchronized fun confirmAddition(): CatalogSnapshot {
        confirmCommit()
        return state
    }

    fun confirmAddedStorage(address: AccountStorage): AdditionConfirmation {
        val confirmed = try { confirmAddition() } catch (_: Exception) { return AdditionConfirmation.UNCONFIRMED }
        return if (confirmed.entries.any { it.storage == address }) AdditionConfirmation.PRESENT else AdditionConfirmation.ABSENT
    }

    /** Only used after checked physical cleanup of the captured pending address. */
    @Synchronized fun discardAddition(address: AccountStorage): Boolean {
        confirmCommit()
        if (state.candidate != address) return false
        commit(state.copy(candidate = null), Uncertainty.PEER_SAFE)
        return true
    }

    /** Internal storage enrollment only; does not construct or activate another account runtime. */
    @Synchronized fun insert(entry: CatalogEntry): Boolean {
        check(entry.type == AccountType.CODEX)
        confirmCommit()
        val reserved = state.candidate
        if (reserved?.id == entry.storage.id || reserved?.credentialSlot == entry.storage.credentialSlot) return false
        if (state.entries.any { it.storage.id == entry.storage.id || it.storage.credentialSlot == entry.storage.credentialSlot }) return false
        if (conflicts(entry.storage.id, entry.type, entry.name)) return false
        check(entry.name == null || AccountDisplayName.from(entry.name)?.text == entry.name)
        check(!entry.storage.legacy || legacyEntry() == null)
        val selected = if (entry.storage.legacy && state.selected == null) entry.storage.id else state.selected
        commit(state.copy(entries = state.entries + entry, selected = selected))
        return true
    }

    @Synchronized fun entry(id: UUID) = state.entries.singleOrNull { it.storage.id == id }

    @Synchronized fun reconcile(id: UUID, partition: HistoryPartition?, name: AccountNameRead): CatalogEntry {
        confirmedUnchangedPeer(entry(id), partition)?.let { return it }
        confirmIdentity()
        check(state.physicalDeletions.none { it.entry == id })
        return reconcile(requireNotNull(entry(id)).also { check(it.type == AccountType.CODEX) }, partition, name)
    }

    @Synchronized fun legacyEntry() = state.entries.singleOrNull { it.storage.legacy }

    @Synchronized fun reserveRename(id: UUID, name: AccountDisplayName?): Boolean {
        val entry = renameTarget(id, name) ?: return false
        if (entry.type != AccountType.CODEX || state.rename != null) return false
        commit(state.copy(rename = CatalogRename(id, name?.text)))
        return true
    }

    /** Ollama has no name sidecar. Settle the same admitted metadata change in one replacement. */
    @Synchronized fun renameOllama(address: AccountStorage, name: AccountDisplayName): Boolean {
        if (address.type != AccountType.OLLAMA_CLOUD) return false
        val entry = renameTarget(address.id, name) ?: return false
        if (entry.storage != address) return false
        if (entry.name != name.text) {
            commit(state.copy(entries = renamedEntries(address.id, name.text)), Uncertainty.OPTIONAL_METADATA,
                readback = true)
        }
        return true
    }

    private fun renameTarget(id: UUID, name: AccountDisplayName?): CatalogEntry? {
        confirmCommit()
        val entry = entry(id) ?: return null
        return entry.takeUnless { state.physicalDeletions.any { it.entry == id } || conflicts(id, it.type, name?.text) }
    }

    private fun renamedEntries(id: UUID, name: String?) = state.entries.map {
        if (it.storage.id == id) it.copy(name = name, nameAvailable = true) else it
    }

    @Synchronized fun finishRename(id: UUID) {
        val pending = requireNotNull(state.rename)
        check(pending.entry == id)
        confirmCommit()
        if (state.rename == null) { check(entry(id)?.name == pending.name); return }
        check(state.rename == pending)
        commit(state.copy(entries = renamedEntries(id, pending.name), rename = null), Uncertainty.OPTIONAL_METADATA)
    }

    @Synchronized fun beginDeletion(id: UUID? = legacyEntry()?.storage?.id,
        disposition: CleanupDisposition = CleanupDisposition.REMOVE): CatalogDeletion {
        confirmCommit()
        require(id == null || entry(id)?.type == AccountType.CODEX)
        return reserveDeletion(id, disposition, AccountType.CODEX)
    }

    /** An exact pause clear changes neither the selection nor any continuing peer's binding. */
    @Synchronized fun permitsOllamaHistory(address: AccountStorage, continuingPeer: Boolean = true): Boolean =
        hasOllamaAddress(address) && (uncertainty == Uncertainty.NONE || uncertainty == Uncertainty.OPTIONAL_METADATA ||
            (continuingPeer && pendingOllamaResume?.let { it.address != address } == true))

    // Manual preflight must not wait on a catalog write before reading the key.
    // Final admission rechecks this same fence under RefreshAuthority's catalog monitor.
    fun isOllamaResumeUnconfirmed(address: AccountStorage): Boolean = pendingOllamaResume?.address == address

    @Synchronized fun snapshotForOllamaWorker(id: UUID): CatalogSnapshot {
        // Only a continuing saved lifetime can use this read path. Cleanup keeps its existing barrier.
        val address = entry(id)?.storage
        if (pendingOllamaResume != null && address != null && hasOllamaAddress(address)) return state
        return confirmAddition()
    }

    /** Read-only admission: recovery must not reconcile another operation's catalog write. */
    @Synchronized fun permitsOllamaRecovery(address: AccountStorage): Boolean =
        (uncertainty == Uncertainty.NONE || pendingOllamaResume?.address == address) && hasOllamaAddress(address)

    private fun hasOllamaAddress(address: AccountStorage): Boolean =
        address.type == AccountType.OLLAMA_CLOUD && entry(address.id)?.storage == address &&
            state.physicalDeletions.none { it.entry == address.id }

    @Synchronized fun pauseOllamaBackground(address: AccountStorage): Boolean {
        // The owner retains this exact 401 fence for retry; never write a pause from stale state.
        if (pendingOllamaResume != null) return false
        confirmCommit()
        if (permitsOllamaHistory(address)) setOllamaBackgroundPaused(address, true)
        return true
    }

    @Synchronized fun resumeOllamaBackground(address: AccountStorage): Boolean {
        if (!permitsOllamaRecovery(address)) return false
        if (!confirmOllamaResume(address) || uncertainty != Uncertainty.NONE || !hasOllamaAddress(address)) return false
        setOllamaBackgroundPaused(address, false)
        return true
    }

    /** After key admission, settle only the exact prior pause clear (or its unchanged predecessor). */
    private fun confirmOllamaResume(address: AccountStorage): Boolean {
        val pending = pendingOllamaResume ?: return uncertainty == Uncertainty.NONE
        if (pending.address != address) return false
        val observed = file.read()
        if (pendingOllamaResume !== pending || (observed != pending.expected && observed != state)) return false
        file.sync()
        // Do not publish a stale readback if a callback already reconciled or superseded it.
        if (pendingOllamaResume !== pending) return false
        settleCommit(observed)
        return true
    }

    private fun setOllamaBackgroundPaused(address: AccountStorage, paused: Boolean) {
        val entry = requireNotNull(entry(address.id))
        if (entry.ollamaBackgroundPaused != paused) {
            commit(state.copy(entries = state.entries.map {
                if (it == entry) it.copy(ollamaBackgroundPaused = paused) else it
            }), Uncertainty.PEER_SAFE, readback = true, ollamaResume = address.takeUnless { paused })
        }
    }

    @Synchronized fun beginHistoryFreeDeletion(address: AccountStorage): CatalogDeletion? {
        if (address.type != AccountType.OLLAMA_CLOUD) return null
        confirmCommit()
        if (entry(address.id)?.storage != address) return null
        return reserveDeletion(address.id, CleanupDisposition.REMOVE, address.type)
    }

    private fun reserveDeletion(id: UUID?, disposition: CleanupDisposition, type: AccountType): CatalogDeletion {
        state.physicalDeletions.singleOrNull { it.entry == id }?.let { return it }
        val receipt = CatalogDeletion(id, UUID.randomUUID(), disposition, type = type)
        commit(state.copy(deletions = state.deletions + receipt), uncertaintyFor(type))
        return receipt
    }

    /** Retained by one history ticket; only its own attempted removal can authorize a sync retry. */
    fun deletionSettlement(receipt: CatalogDeletion, retainCancellation: Boolean = false,
        onSettled: (HistoryPartition) -> Unit = {}) = DeletionSettlement(receipt, retainCancellation, onSettled)

    internal inner class DeletionSettlement(private val receipt: CatalogDeletion, private val retainCancellation: Boolean,
        private val onSettled: (HistoryPartition) -> Unit) {
        private var attempted = false
        private var applied = false
        @Volatile var pendingPartition: HistoryPartition? = null
            private set

        operator fun invoke(): Boolean = synchronized(this@AccountCatalog) {
            try { confirmCommit() } catch (_: Exception) { return@synchronized false }
            val settled = if (applied || (attempted && receipt !in state.deletions)) syncDeletion()
            else {
                val pending = receipt in state.deletions
                attempted = pending
                if (pending) pendingPartition = deletionLifetime(receipt)
                val complete = completeDeletion(receipt, retainCancellation)
                // Required-identity failures can already have re-read the installed replacement.
                applied = pending && receipt !in state.deletions
                complete
            }
            // Only this ticket consumed the exact binding; a failed sync keeps its intent.
            if (settled) pendingPartition?.also { partition ->
                pendingPartition = null
                if (receipt.type == AccountType.OLLAMA_CLOUD || state.entries.none { it.partition == partition }) onSettled(partition)
            }
            settled
        }
    }

    private fun deletionLifetime(receipt: CatalogDeletion): HistoryPartition? {
        val entry = receipt.entry?.let(::entry) ?: return null
        // The typed receipt reuses the UUID field. Ollama IDs and key slots are never rebound.
        if (receipt.type == AccountType.OLLAMA_CLOUD) return HistoryPartition(entry.storage.id)
        return entry.partition?.takeIf { partition -> state.entries.count { it.partition == partition } == 1 }
    }

    private fun syncDeletion(): Boolean = try { file.sync(); true } catch (_: Exception) { false }

    /** Called only with the adapter's captured receipt after BOTH deletion barriers. */
    @Synchronized fun completeDeletion(receipt: CatalogDeletion?): Boolean = completeDeletion(receipt, retainCancellation = false)

    private fun completeDeletion(receipt: CatalogDeletion?, retainCancellation: Boolean): Boolean = try {
        confirmCommit()
        if (receipt == null) state.physicalDeletions.isEmpty()
        else if (receipt !in state.physicalDeletions) false
        else {
            val id = receipt.entry
            val entries = settledEntries(receipt)
            val selected = if (state.selected == id && receipt.disposition == CleanupDisposition.REMOVE)
                entries.firstOrNull()?.storage?.id else state.selected
            // Publish the removed/unbound entry and the exact cancellation authority in one replacement.
            val cancellation = if (retainCancellation) deletionLifetime(receipt)?.let {
                receipt.copy(cancelPartition = it)
            } else null
            commit(state.copy(entries = entries,
                selected = selected,
                rename = state.rename.takeUnless { it?.entry == id },
                deletions = state.deletions - receipt + listOfNotNull(cancellation)),
                uncertaintyFor(receipt.type), readback = cancellation != null)
            true
        }
    } catch (_: Exception) { false }

    /** Read only confirmed exact cancellation authority; never infer it from a missing entry. */
    @Synchronized fun pendingCancellations(): List<CatalogDeletion> {
        if (state.deletions.none { it.cancelPartition != null } &&
            published.value.deletions.none { it.cancelPartition != null }) return emptyList()
        confirmCommit()
        return state.deletions.filter { it.cancelPartition != null }
    }

    /** An ACK is metadata-only: it must not erase a peer or a later receipt. */
    @Synchronized fun acknowledgeCancellation(receipt: CatalogDeletion) {
        confirmCommit()
        if (receipt.cancelPartition != null && receipt in state.deletions) {
            commit(state.copy(deletions = state.deletions - receipt), Uncertainty.OPTIONAL_METADATA, readback = true)
        }
    }

    private fun settledEntries(receipt: CatalogDeletion): List<CatalogEntry> =
        if (receipt.disposition == CleanupDisposition.REMOVE) state.entries.filterNot { it.storage.id == receipt.entry }
        else state.entries.map { if (it.storage.id == receipt.entry) it.copy(partition = null) else it }

    /** Exact local address only. An idempotent explicit selection still confirms durability. */
    @Synchronized fun select(id: UUID): Boolean {
        confirmCommit()
        val entry = entry(id) ?: return false
        if (state.selected != id) commit(state.copy(selected = id), uncertaintyFor(entry.type))
        return true
    }

    private fun conflicts(id: UUID, type: AccountType, name: String?): Boolean {
        if (name == null) return false // Unnamed legacy/candidate state has no user key yet.
        if (state.entries.any { it.storage.id != id && it.type == type && it.name == name }) return true
        val pending = state.rename ?: return false
        val owner = state.entries.single { it.storage.id == pending.entry }
        return pending.entry != id && owner.type == type && pending.name == name
    }

    private fun uncertaintyFor(type: AccountType) =
        if (type == AccountType.CODEX) Uncertainty.REQUIRED_IDENTITY else Uncertainty.PEER_SAFE

    private fun commit(next: CatalogSnapshot, onFailure: Uncertainty = Uncertainty.REQUIRED_IDENTITY,
        readback: Boolean = false, ollamaResume: AccountStorage? = null) {
        // Never overwrite an uncertain replacement from stale memory.
        check(uncertainty == Uncertainty.NONE)
        try {
            file.write(next)
            if (readback) check(file.read() == next)
            state = next
            publishConfirmed(next)
        }
        catch (failure: Exception) {
            uncertainty = onFailure
            // Give an exact pause clear retry authority only over its candidate or unchanged predecessor.
            val pending = ollamaResume?.let { PendingOllamaResume(it, next) }
            pendingOllamaResume = pending
            try {
                val observed = file.read()
                if (pendingOllamaResume === pending && pending != null && observed != next && observed != state)
                    pendingOllamaResume = null
                // Peer-safe operations retain the last confirmed binding until durability is confirmed.
                if (onFailure == Uncertainty.REQUIRED_IDENTITY) state = observed
            } catch (_: Exception) { /* Fenced until confirmed readback. */ }
            throw failure
        }
    }

    /** Add and history-free operations cannot change a saved Codex binding. */
    private fun confirmedUnchangedPeer(peer: CatalogEntry?, observed: HistoryPartition?): CatalogEntry? {
        if (uncertainty != Uncertainty.PEER_SAFE || peer?.partition == null) return null
        if (observed != null && observed != peer.partition) return null
        return peer.takeUnless { state.physicalDeletions.any { deletion -> deletion.entry == it.storage.id } }
    }

    private fun confirmIdentity() {
        if (uncertainty != Uncertainty.OPTIONAL_METADATA) confirmCommit()
    }

    /** Never admit a write from stale RAM or publish an unsynced replacement. */
    private fun confirmCommit() {
        if (uncertainty == Uncertainty.NONE) return
        val confirmed = file.read()
        file.sync()
        settleCommit(confirmed)
    }

    private fun settleCommit(confirmed: CatalogSnapshot) {
        state = confirmed
        uncertainty = Uncertainty.NONE
        pendingOllamaResume = null
        publishConfirmed(confirmed)
    }

    companion object {
        fun open(root: File, legacySession: () -> UUID, beforeDirectorySync: () -> Unit = {},
            beforeRename: () -> Unit = {}, beforeRead: () -> Unit = {}): AccountCatalog {
            // Resolve the application root alias, not a redirected catalog child.
            val file = CatalogFile(File(root.canonicalFile, "account-catalog"), beforeRename, beforeDirectorySync, beforeRead)
            val initial = if (file.exists()) file.read().also { file.sync() }
                else CatalogSnapshot(legacySession()).also(file::write)
            return AccountCatalog(file, initial)
        }
    }
}
