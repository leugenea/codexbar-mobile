package io.github.leugenea.codexbarmobile.account

import io.github.leugenea.codexbarmobile.history.HistoryPartition
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HistoryFreeCatalogTest {
    @get:Rule val temporary = TemporaryFolder()
    private val slot = UUID(0, 17)
    private val partition = HistoryPartition(UUID(0, 23))
    private val name = requireNotNull(AccountDisplayName.from("Synthetic shared name"))
    private val type = AccountType.OLLAMA_CLOUD

    @Test fun reservationAndRemovalAreBoundToTypeAndExactAddress() {
        val root = temporary.newFolder()
        val catalog = AccountCatalog.open(root, { slot })
        val codex = catalog.adopt(partition, AccountNameRead.Ready(name))
        val codexOnly = target(root).readBytes()
        val address = requireNotNull(catalog.reserveAddition(name, type))
        val entry = CatalogEntry(address, null, name.text, true)
        val wrongType = address.copy(type = AccountType.CODEX)
        val wrongSlot = address.copy(credentialSlot = UUID(0, 30))
        assertEquals(address, AccountCatalog.open(root, { slot }).snapshot().candidate)
        assertEquals(codex.storage.id, catalog.snapshots.value.selected)
        assertFalse(catalog.select(address.id))
        assertFalse(catalog.discardAddition(wrongType))
        assertFalse(catalog.admitAddition(entry.copy(storage = wrongType, partition = partition)))
        assertThrows(IllegalStateException::class.java) { catalog.admitAddition(entry.copy(partition = partition)) }
        assertTrue(catalog.admitAddition(entry))
        assertEquals(listOf(codex, entry), catalog.snapshots.value.entries)
        assertEquals(address.id, catalog.snapshots.value.selected)
        assertNull(catalog.reserveAddition(name, type))
        assertFalse(catalog.reserveRename(address.id, name))
        assertThrows(IllegalStateException::class.java) { catalog.reconcile(address.id, partition, AccountNameRead.Ready(name)) }
        assertNull(catalog.beginHistoryFreeDeletion(wrongType))
        assertNull(catalog.beginHistoryFreeDeletion(wrongSlot))
        assertThrows(IllegalArgumentException::class.java) { catalog.beginDeletion(address.id) }
        val receipt = requireNotNull(catalog.beginHistoryFreeDeletion(address))
        val reopened = AccountCatalog.open(root, { slot })
        assertEquals(receipt, reopened.beginHistoryFreeDeletion(address))
        assertFalse(reopened.deletionSettlement(receipt.copy(type = AccountType.CODEX))())
        assertFalse(reopened.deletionSettlement(receipt.copy(operation = UUID(0, 31)))())
        assertTrue(reopened.deletionSettlement(receipt, retainCancellation = true)())
        val fallback = reopened.selectionEpoch.value
        assertEquals(AccountType.OLLAMA_CLOUD, fallback.removedType)
        val restored = AccountCatalog.open(root, { slot })
        val saved = restored.snapshot()
        val cancellation = CatalogDeletion(address.id, receipt.operation,
            cancelPartition = HistoryPartition(address.id), type = type)
        assertEquals(listOf(codex), saved.entries)
        assertEquals(codex.storage.id, saved.selected)
        assertTrue(saved.physicalDeletions.isEmpty())
        assertEquals(listOf(cancellation), restored.pendingCancellations())
        assertNull(restored.beginHistoryFreeDeletion(address))

        restored.acknowledgeCancellation(cancellation.copy(type = AccountType.CODEX))
        restored.acknowledgeCancellation(cancellation.copy(operation = UUID(0, 31)))
        restored.acknowledgeCancellation(cancellation.copy(cancelPartition = partition))
        assertEquals(saved, AccountCatalog.open(root, { slot }).snapshot())
        reopened.acknowledgeCancellation(cancellation)
        assertSame(fallback, reopened.selectionEpoch.value)
        assertEquals(saved.copy(deletions = emptyList()), AccountCatalog.open(root, { slot }).snapshot())
        assertArrayEquals(codexOnly, target(root).readBytes())
        assertEquals(0x41433500, java.io.DataInputStream(codexOnly.inputStream()).use { it.readInt() })
    }

    @Test fun replacementBeforeSyncKeepsCandidateAndRemovalPrivateUntilConfirmation() {
        val root = temporary.newFolder()
        val file = CatalogFile(target(root).parentFile!!)
        var failSync = false
        val catalog = AccountCatalog.open(root, { slot }, beforeDirectorySync = { if (failSync) throw IOException("held sync") })
        val codex = catalog.adopt(partition, AccountNameRead.Ready(name))
        val address = requireNotNull(catalog.reserveAddition(name, type))
        val entry = CatalogEntry(address, null, name.text, true)
        failSync = true
        assertThrows(IOException::class.java) { catalog.admitAddition(entry) }
        assertEquals(entry, file.read().entries.last()) // Raw read does not sync.
        assertEquals(listOf(codex), catalog.snapshots.value.entries)
        assertEquals(address, catalog.snapshots.value.candidate)
        assertThrows(IOException::class.java) { catalog.confirmAddition() }
        assertEquals(codex, catalog.backgroundSnapshot(partition)?.entries?.single())
        failSync = false
        assertEquals(address.id, catalog.confirmAddition().selected)
        val receipt = requireNotNull(catalog.beginHistoryFreeDeletion(address))
        val settlement = catalog.deletionSettlement(receipt)
        failSync = true
        assertFalse(settlement())
        assertEquals(listOf(codex), file.read().entries)
        assertEquals(listOf(codex, entry), catalog.snapshots.value.entries)
        assertEquals(listOf(receipt), catalog.snapshots.value.physicalDeletions)
        assertEquals(codex, catalog.backgroundSnapshot(partition)?.entries?.first())
        failSync = false
        assertTrue(settlement())
        assertEquals(file.read(), catalog.snapshots.value)
        assertEquals(codex.storage.id, catalog.snapshots.value.selected)
    }

    @Test fun ollamaRenameUsesExactCatalogAddressAndKeepsUnconfirmedReplacementPrivate() {
        val root = temporary.newFolder()
        val file = CatalogFile(requireNotNull(target(root).parentFile))
        var failBeforeReplacement = false
        var failSync = false
        var replacements = 0
        val catalog = AccountCatalog.open(root, { slot },
            beforeDirectorySync = { if (failSync) throw IOException("held sync") },
            beforeRename = {
                if (failBeforeReplacement) throw IOException("held replacement")
                replacements++
            })
        val codex = catalog.adopt(partition, AccountNameRead.Ready(name))
        val originalName = requireNotNull(AccountDisplayName.from("Synthetic old Ollama name"))
        val address = requireNotNull(catalog.reserveAddition(originalName, type))
        val original = CatalogEntry(address, null, originalName.text, true)
        assertTrue(catalog.admitAddition(original))
        catalog.pauseOllamaBackground(address)
        assertTrue(catalog.select(codex.storage.id))
        val confirmed = catalog.snapshots.value
        val epoch = catalog.selectionEpoch.value
        val expected = confirmed.copy(entries = listOf(codex, original.copy(name = name.text, ollamaBackgroundPaused = true)))
        val writes = replacements

        assertFalse(catalog.renameOllama(address.copy(credentialSlot = codex.storage.credentialSlot), name))
        assertFalse(catalog.renameOllama(address.copy(type = AccountType.CODEX), name))
        assertEquals(writes, replacements)
        failBeforeReplacement = true
        assertThrows(IOException::class.java) { catalog.renameOllama(address, name) }
        assertEquals(confirmed, file.read())
        assertSame(confirmed, catalog.snapshots.value)

        failBeforeReplacement = false
        // Confirm the prior unchanged file before challenging this write's post-replacement sync.
        assertEquals(confirmed, catalog.confirmAddition())
        failSync = true
        assertThrows(IOException::class.java) { catalog.renameOllama(address, name) }
        assertEquals(expected, file.read())
        assertSame(confirmed, catalog.snapshots.value)
        assertSame(epoch, catalog.selectionEpoch.value)
        assertTrue(catalog.permitsOllamaHistory(address))
        assertEquals(codex, catalog.backgroundSnapshot(partition)?.entries?.first())
        assertThrows(IOException::class.java) { catalog.renameOllama(address, name) }
        assertEquals(writes + 1, replacements)
        assertSame(confirmed, catalog.snapshots.value)

        failSync = false
        assertTrue(catalog.renameOllama(address, name))
        assertEquals(writes + 1, replacements) // Exact retry confirms the installed bytes without another write.
        assertSame(epoch, catalog.selectionEpoch.value)
        assertEquals(expected, catalog.snapshots.value)
        assertEquals(expected, AccountCatalog.open(root, { slot }).snapshot())

        val deletion = requireNotNull(catalog.beginHistoryFreeDeletion(address))
        assertFalse(catalog.renameOllama(address, originalName))
        assertTrue(catalog.deletionSettlement(deletion)())
        assertFalse(catalog.renameOllama(address, originalName))
    }

    @Test fun unknownOrAbsentTypedCandidateIdentityDoesNotBecomeCodex() {
        val root = temporary.newFolder()
        AccountCatalog.open(root, { slot })
        for (invalidType in listOf("FUTURE_PROVIDER", null)) {
            val payload = ByteArrayOutputStream()
            DataOutputStream(payload).use { out ->
                out.writeInt(0x41433600)
                out.writeLong(slot.mostSignificantBits); out.writeLong(slot.leastSignificantBits)
                out.writeBoolean(false); out.writeInt(0) // selection and entries
                out.writeBoolean(false); out.writeInt(0) // rename and receipts
                out.writeBoolean(true); out.writeLong(0); out.writeLong(50); out.writeLong(0); out.writeLong(51)
                invalidType?.let(out::writeUTF)
            }
            val bytes = payload.toByteArray()
            DataOutputStream(target(root).outputStream()).use {
                it.write(bytes); it.writeLong(CRC32().apply { update(bytes) }.value)
            }
            assertThrows(Exception::class.java) { AccountCatalog.open(root, { slot }) }
        }
    }

    private fun target(root: File) = File(root.canonicalFile, "account-catalog/catalog")
}
