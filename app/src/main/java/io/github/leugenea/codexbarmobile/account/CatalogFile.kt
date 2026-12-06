package io.github.leugenea.codexbarmobile.account

import io.github.leugenea.codexbarmobile.credentials.syncDirectory
import io.github.leugenea.codexbarmobile.history.HistoryPartition
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.CRC32

/** Versioned non-secret metadata, beside (never inside) the strict history directory. */
internal class CatalogFile(private val directory: File, private val beforeRename: () -> Unit = {},
    private val beforeDirectorySync: () -> Unit = {}, private val beforeRead: () -> Unit = {}) {
    private val target = File(directory, "catalog")
    fun exists() = target.exists()

    fun read(): CatalogSnapshot {
        require(directory.canonicalFile == directory.absoluteFile && target.canonicalFile == target.absoluteFile)
        beforeRead()
        val bytes = target.readBytes()
        require(bytes.size >= 8)
        val payload = bytes.copyOf(bytes.size - 8)
        val checksum = DataInputStream(ByteArrayInputStream(bytes, bytes.size - 8, 8)).readLong()
        require(CRC32().apply { update(payload) }.value == checksum)
        return DataInputStream(ByteArrayInputStream(payload)).use { input ->
            val version = input.readInt()
            require(version in listOf(V7_MAGIC, V6_MAGIC, V5_MAGIC, V4_MAGIC, V3_MAGIC, V2_MAGIC, LEGACY_MAGIC))
            val slot = input.uuid()
            val selected = if (input.readBoolean()) input.uuid() else null
            val count = input.readInt().also { require(it >= 0) }
            val entries = mutableListOf<CatalogEntry>()
            repeat(count) { entries += input.entry(version) }
            val rename = if (input.readBoolean()) CatalogRename(input.uuid(), input.name()) else null
            val deletions = input.deletions(version, entries)
            val candidate = if (version >= V4_MAGIC && input.readBoolean()) {
                val id = input.uuid()
                val candidateSlot = input.uuid()
                AccountStorage(id, candidateSlot, type = input.addressType(version))
            } else null
            require(input.read() == -1)
            CatalogSnapshot(slot, entries, selected, rename, deletions, candidate).also(::validate)
        }
    }

    fun write(state: CatalogSnapshot) {
        validate(state)
        check(directory.isDirectory || directory.mkdirs())
        require(directory.canonicalFile == directory.absoluteFile)
        val typed = state.entries.any { it.type != AccountType.CODEX } ||
            state.deletions.any { it.type != AccountType.CODEX } ||
            (state.candidate?.type ?: AccountType.CODEX) != AccountType.CODEX
        val ollamaLifecycle = state.entries.any { it.ollamaBackgroundPaused } ||
            state.deletions.any { it.type == AccountType.OLLAMA_CLOUD && it.cancelPartition != null }
        val payload = ByteArrayOutputStream()
        DataOutputStream(payload).use { output ->
            output.writeInt(if (ollamaLifecycle) V7_MAGIC else if (typed) V6_MAGIC else V5_MAGIC)
            output.uuid(state.legacySlot)
            output.writeBoolean(state.selected != null); state.selected?.let { output.uuid(it) }
            output.writeInt(state.entries.size)
            state.entries.forEach {
                output.entry(it)
                if (ollamaLifecycle && it.type == AccountType.OLLAMA_CLOUD) output.writeBoolean(it.ollamaBackgroundPaused)
            }
            output.writeBoolean(state.rename != null)
            state.rename?.let { output.uuid(it.entry); output.name(it.name) }
            output.writeInt(state.deletions.size)
            state.deletions.forEach { receipt ->
                output.writeBoolean(receipt.entry != null); receipt.entry?.let { output.uuid(it) }
                output.uuid(receipt.operation)
                output.writeUTF(receipt.disposition.name)
                output.writeBoolean(receipt.cancelPartition != null)
                receipt.cancelPartition?.let { output.uuid(it.value) }
                if (typed) output.writeUTF(receipt.type.name)
            }
            output.writeBoolean(state.candidate != null)
            state.candidate?.let {
                output.uuid(it.id); output.uuid(it.credentialSlot)
                if (typed) output.writeUTF(it.type.name)
            }
        }
        val bytes = payload.toByteArray()
        val temporary = File.createTempFile("catalog-", ".tmp", directory)
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(bytes)
                DataOutputStream(stream).apply { writeLong(CRC32().apply { update(bytes) }.value); flush() }
                stream.fd.sync()
            }
            beforeRename()
            check(temporary.renameTo(target))
            sync()
        } finally { temporary.delete() }
    }

    /** Retry durability of the current replacement, without rewriting a captured snapshot. */
    fun sync() {
        beforeDirectorySync()
        require(directory.canonicalFile == directory.absoluteFile)
        syncDirectory(directory)
        syncDirectory(directory.parentFile!!)
    }

    private fun validate(state: CatalogSnapshot) {
        require(state.entries.map { it.storage.id }.distinct().size == state.entries.size)
        require(state.entries.map { it.storage.credentialSlot }.distinct().size == state.entries.size)
        val keyed = state.entries.filter { it.name != null }
        require(keyed.map { it.type to it.name }.distinct().size == keyed.size)
        require(state.entries.count { it.storage.legacy } <= 1)
        state.entries.forEach { validateEntry(it, state.legacySlot) }
        checkAvailableAddress(state)
        require(state.selected == null || state.entries.any { it.storage.id == state.selected })
        state.rename?.let { validateRename(it, state.entries) }
        val physical = state.physicalDeletions
        require(physical.map { it.entry }.distinct().size == physical.size)
        require(state.deletions.map { it.operation }.distinct().size == state.deletions.size)
        require(physical.all { receipt ->
            if (receipt.entry == null) receipt.type == AccountType.CODEX
            else state.entries.any { it.storage.id == receipt.entry && it.type == receipt.type } &&
                (receipt.type == AccountType.CODEX || receipt.disposition == CleanupDisposition.REMOVE)
        })
        val settled = state.deletions.filter { it.cancelPartition != null }
        require(settled.all { it.entry != null })
        require(settled.none { receipt -> state.entries.any { it.storage.id == receipt.entry && it.type != receipt.type } })
        val codex = settled.filter { it.type == AccountType.CODEX }
        val cancellations = codex.mapNotNull { it.cancelPartition }.toSet()
        require(cancellations.size == codex.size)
        require(state.entries.none { it.partition?.let(cancellations::contains) == true })
        val ollama = settled.filter { it.type == AccountType.OLLAMA_CLOUD }
        require(ollama.map { it.entry }.distinct().size == ollama.size)
        require(ollama.all { it.disposition == CleanupDisposition.REMOVE && it.cancelPartition?.value == it.entry &&
            state.entries.none { entry -> entry.storage.id == it.entry } && state.candidate?.id != it.entry })
    }

    private fun validateEntry(entry: CatalogEntry, slot: UUID) {
        require(!entry.storage.legacy || entry.storage.credentialSlot == slot)
        if (entry.type != AccountType.CODEX) {
            require(!entry.storage.legacy && entry.storage.credentialSlot != slot && entry.partition == null && entry.name != null)
        }
        require(!entry.ollamaBackgroundPaused || entry.type == AccountType.OLLAMA_CLOUD)
        require(entry.nameAvailable || entry.name == null)
        require(entry.name == null || AccountDisplayName.from(entry.name)?.text == entry.name)
    }

    private fun validateRename(rename: CatalogRename, entries: List<CatalogEntry>) {
        val entry = entries.single { it.storage.id == rename.entry }
        require(entry.type == AccountType.CODEX)
        require(rename.name == null || AccountDisplayName.from(rename.name)?.text == rename.name)
        require(rename.name == null || entries.none {
            it.storage.id != rename.entry && it.type == entry.type && it.name == rename.name
        })
    }

    private fun DataInputStream.deletions(version: Int, entries: List<CatalogEntry>): List<CatalogDeletion> {
        if (version == LEGACY_MAGIC) {
            if (!readBoolean()) return emptyList()
            return listOf(CatalogDeletion(entries.singleOrNull { it.storage.legacy }?.storage?.id, uuid()))
        }
        val count = readInt()
        // A settled receipt can outlive its entry; bound allocation by the remaining payload.
        require(count in 0..(if (version >= V5_MAGIC) available() / MIN_V5_RECEIPT_BYTES else entries.size + 1))
        return List(count) {
            val entry = if (readBoolean()) uuid() else null
            val operation = uuid()
            val disposition = if (version >= V3_MAGIC)
                CleanupDisposition.valueOf(readUTF()) else CleanupDisposition.REMOVE
            val cancellation = if (version >= V5_MAGIC && readBoolean()) HistoryPartition(uuid()) else null
            val type = addressType(version)
            require(version >= V7_MAGIC || type == AccountType.CODEX || cancellation == null)
            CatalogDeletion(entry, operation, disposition, cancellation, type)
        }
    }

    private fun DataInputStream.entry(version: Int): CatalogEntry {
        val id = uuid()
        val slot = uuid()
        val legacy = readBoolean()
        val partition = if (readBoolean()) HistoryPartition(uuid()) else null
        val type = AccountType.valueOf(readUTF())
        require(version >= V6_MAGIC || type == AccountType.CODEX)
        return CatalogEntry(AccountStorage(id, slot, legacy, type), partition, name(), readBoolean(),
            version >= V7_MAGIC && type == AccountType.OLLAMA_CLOUD && readBoolean())
    }

    private fun DataInputStream.addressType(version: Int) =
        if (version >= V6_MAGIC) AccountType.valueOf(readUTF()) else AccountType.CODEX
    private fun DataOutputStream.entry(entry: CatalogEntry) {
        uuid(entry.storage.id); uuid(entry.storage.credentialSlot); writeBoolean(entry.storage.legacy)
        writeBoolean(entry.partition != null); entry.partition?.let { uuid(it.value) }
        writeUTF(entry.type.name); name(entry.name); writeBoolean(entry.nameAvailable)
    }
    private fun DataInputStream.uuid() = UUID(readLong(), readLong())
    private fun DataOutputStream.uuid(value: UUID) { writeLong(value.mostSignificantBits); writeLong(value.leastSignificantBits) }
    private fun DataInputStream.name(): String? = if (readBoolean()) readUTF() else null
    private fun DataOutputStream.name(value: String?) { writeBoolean(value != null); value?.let(::writeUTF) }

    companion object {
        private const val LEGACY_MAGIC = 0x41433100
        private const val V2_MAGIC = 0x41433200
        private const val V3_MAGIC = 0x41433300
        private const val V4_MAGIC = 0x41433400
        private const val V5_MAGIC = 0x41433500
        private const val V6_MAGIC = 0x41433600
        private const val V7_MAGIC = 0x41433700
        private const val MIN_V5_RECEIPT_BYTES = 1 + 16 + 2 + 6 + 1 // flags, operation, UTF length + REMOVE/RETAIN
    }
}


private fun checkAvailableAddress(state: CatalogSnapshot) {
    val candidate = state.candidate ?: return
    require(!candidate.legacy && candidate.id != candidate.credentialSlot && candidate.credentialSlot != state.legacySlot)
    require(state.entries.none { it.storage.id == candidate.id || it.storage.credentialSlot == candidate.credentialSlot })
}
