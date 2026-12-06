package io.github.leugenea.codexbarmobile

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.leugenea.codexbarmobile.account.*
import io.github.leugenea.codexbarmobile.credentials.KeystoreCredentialStore
import io.github.leugenea.codexbarmobile.history.HistoryPartition
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryFreeAccountBoundaryTest {
    private val fixture = AccountSelectionFixture()
    private val type = AccountType.OLLAMA_CLOUD

    @After fun cleanup() = fixture.cleanup()

    @Test fun selectionAndRemovalKeepCodexPeerDormantUntilItIsTheActualTarget() {
        fixture.prepare(entries = 1)
        val catalog = fixture.catalog
        val first = save("Synthetic A") // Same label as the legacy Codex peer.
        val second = save("Synthetic history-free peer")
        val credentialSlots = CopyOnWriteArrayList<UUID>()
        val history = CopyOnWriteArrayList<File>()
        val enrollment = CopyOnWriteArrayList<Pair<BackgroundRefreshTarget, Boolean>>()
        fixture.decorateCredential = { slot, store -> store.also { credentialSlots += slot } }
        fixture.decorateHistory = { path, store -> store.also { history += path } }
        fixture.enrollment = { target, enabled -> enrollment += target to enabled }
        val owner = fixture.start()
        val roots = owner.dashboard()
        val observer = fixture.observer()
        assertEquals(second.storage.id, roots.value?.id)
        assertNull(roots.value?.controller)
        assertTrue(credentialSlots.isEmpty()); assertTrue(history.isEmpty())
        val codex = fixture.runtime(fixture.a)
        fixture.phase(codex, ConnectionPhase.RESTORED)
        val peerBytes = fixture.bytes(fixture.a)
        val original = fixture.ready(codex)
        val oldRoot = requireNotNull(roots.value)
        val secondAddress = requireNotNull(owner.historyFreeSettings(second.storage.id))
        fixture.select(first)
        val firstRoot = requireNotNull(roots.value)
        assertEquals(first.storage.id, firstRoot.id)
        assertFalse(oldRoot.isCurrent()); assertTrue(firstRoot.isCurrent())
        assertNull(firstRoot.controller); assertNull(firstRoot.historyContext())
        assertNull(owner.runtime(first.storage.id))
        assertNull(fixture.receipt("no Codex settings for the typed entry") { owner.settings(first.storage.id) })
        assertNull(fixture.receipt("Codex Add refuses the history-free type") { owner.beginAddition(first.name!!, type) })
        assertNull(owner.historyFreeSettings(fixture.a.storage.id))
        val wrongBinding = secondAddress.copy(credentialSlot = UUID.randomUUID())
        assertFalse(fixture.receipt("reject a wrong slot for the exact ID") { owner.removeHistoryFree(wrongBinding) })
        assertTrue(fixture.receipt("remove captured, now nonselected entry") { owner.removeHistoryFree(secondAddress) })
        assertFalse(fixture.receipt("reject stale removal replay") { owner.removeHistoryFree(secondAddress) })
        assertSame(firstRoot, roots.value)
        assertEquals(listOf(fixture.a, first), raw().entries)
        val foreignTarget = BackgroundRefreshTarget(HistoryPartition(first.storage.id))
        assertEquals(BackgroundRefreshOutcome.Rejected(BackgroundRefreshRejection.STALE_LIFETIME),
            fixture.receipt("unmatched worker does not route to selection") { owner.refreshInBackground(foreignTarget, 0) })
        assertEquals(peerBytes, fixture.bytes(fixture.a))
        assertSame(original.generation, fixture.ready(codex).generation)
        val restored = fixture.protectedReadback(fixture.a)
        assertArrayEquals(original.accessToken.copyBytes(), restored.accessToken.copyBytes())
        val originalRefresh = requireNotNull(original.refreshToken) { "The Codex peer must have a refresh token" }
        val restoredRefresh = requireNotNull(restored.refreshToken) { "Protected readback must retain the Codex refresh token" }
        assertArrayEquals(originalRefresh.copyBytes(), restoredRefresh.copyBytes())
        assertEquals(0L, fixture.aTransport.requests.get())
        assertTrue(enrollment.isEmpty())
        assertEquals(listOf(fixture.a.storage.credentialSlot), credentialSlots.toList())
        assertEquals(listOf(fixture.a.storage.historyDirectory(fixture.directory)), history.toList())
        assertNoArtifacts(first.storage); assertNoArtifacts(secondAddress)

        val firstAddress = requireNotNull(owner.historyFreeSettings(first.storage.id))
        assertTrue(fixture.receipt("removal falls back to the actual Codex peer") { owner.removeHistoryFree(firstAddress) })
        fixture.phase(codex, ConnectionPhase.OBSERVED)
        assertSame(codex, roots.value?.controller)
        assertEquals(fixture.a.storage.id, raw().selected)
        assertEquals(2L, fixture.aTransport.requests.get())
        assertTrue("Removal fallback does not enroll its peer", enrollment.isEmpty())
        fixture.stop(observer)
    }

    @Test fun coldOwnerDiscardsTypedReservationAndFallsBackOnlyToTheExactHistoryFreePeer() {
        fixture.prepare(entries = 0)
        val first = save("Synthetic first")
        val second = save("Synthetic second")
        val removal = requireNotNull(fixture.catalog.beginHistoryFreeDeletion(second.storage))
        val pendingName = requireNotNull(AccountDisplayName.from("Synthetic abandoned"))
        val candidate = requireNotNull(fixture.catalog.reserveAddition(pendingName, type))
        // A Codex-shaped file is not owned by the history-free reservation, even at the same ID.
        val foreignDirectory = File(fixture.directory, "usage-history-${candidate.id}")
        assertTrue(foreignDirectory.mkdir())
        val foreignArtifact = File(foreignDirectory, "fixture-marker").apply { writeText("not owned by the candidate") }
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") })
        assertEquals(candidate, fixture.catalog.snapshot().candidate)
        assertEquals(listOf(removal), fixture.catalog.snapshot().physicalDeletions)
        val owner = fixture.start()
        assertTrue(fixture.receipt("recover exact typed reservation") { owner.recoverAddition() })
        assertNull(raw().candidate)
        assertNull(owner.historyFreeSettings(candidate.id))
        assertEquals("not owned by the candidate", foreignArtifact.readText())
        assertFalse(KeystoreCredentialStore.file(fixture.context, candidate.credentialSlot).parentFile!!.exists())
        val roots = owner.dashboard()
        val observer = fixture.observer()
        val secondRoot = requireNotNull(roots.value)
        assertEquals(second.storage.id, secondRoot.id)
        assertTrue(fixture.receipt("remove selected typed entry") { owner.removeHistoryFree(second.storage) })
        assertEquals(first.storage.id, roots.value?.id)
        assertFalse(secondRoot.isCurrent()); assertNull(roots.value?.controller)
        assertEquals(first.storage.id, raw().selected)
        assertTrue(raw().deletions.isEmpty())
        assertTrue(fixture.receipt("remove last typed entry") { owner.removeHistoryFree(first.storage) })
        assertNull(roots.value?.id); assertNull(roots.value?.controller)
        assertNull(raw().selected); assertTrue(raw().entries.isEmpty())
        assertEquals(0L, fixture.aTransport.requests.get())
        assertFalse(File(fixture.directory, "usage-history").exists())
        assertNoArtifacts(first.storage); assertNoArtifacts(second.storage)
        fixture.stop(observer)
    }

    private fun save(label: String): CatalogEntry {
        val name = requireNotNull(AccountDisplayName.from(label))
        val address = requireNotNull(fixture.catalog.reserveAddition(name, type))
        return CatalogEntry(address, null, name.text, true).also { assertTrue(fixture.catalog.admitAddition(it)) }
    }

    private fun raw() = CatalogFile(File(fixture.directory, "account-catalog")).read()

    private fun assertNoArtifacts(address: AccountStorage) {
        assertFalse(File(fixture.directory, "usage-history-${address.id}").exists())
        assertFalse(KeystoreCredentialStore.file(fixture.context, address.credentialSlot).parentFile!!.exists())
        val synthetic = CatalogEntry(address, null, "Synthetic", true)
        assertFalse(fixture.keyExists(synthetic))
    }
}
