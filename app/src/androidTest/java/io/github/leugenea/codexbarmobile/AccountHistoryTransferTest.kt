package io.github.leugenea.codexbarmobile

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import androidx.activity.result.ActivityResultRegistry
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.leugenea.codexbarmobile.account.AccountNameFile
import io.github.leugenea.codexbarmobile.account.AccountType
import io.github.leugenea.codexbarmobile.account.CatalogEntry
import io.github.leugenea.codexbarmobile.credentials.CredentialEnvelope
import io.github.leugenea.codexbarmobile.history.*
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceResult
import io.github.leugenea.codexbarmobile.ollama.OllamaConnectResult
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryDocument
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryRead
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryStore
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryWrite
import io.github.leugenea.codexbarmobile.ollama.OllamaKeySlot
import io.github.leugenea.codexbarmobile.ollama.OllamaObservation
import io.github.leugenea.codexbarmobile.ollama.toOllamaKey
import io.github.leugenea.codexbarmobile.transport.ReadOperation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.StateFlow
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class AccountHistoryTransferTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val fixture = AccountSelectionFixture()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var scenario: ActivityScenario<MainActivity>
    private val transfers get() = NativeConnection.historyTransfers
    private val a get() = fixture.runtime(fixture.a)
    private val b get() = fixture.runtime(fixture.b)

    @Before fun prepare() { fixture.prepare() }

    @After fun cleanup() {
        try { if (::scenario.isInitialized) scenario.close() } finally { fixture.cleanup() }
    }

    @Test fun nonselectedCodexRenameKeepsSessionHistoryAndSelectionAndStillExports() {
        launch(activate = false)
        settings(b)
        fixture.settle(b)
        val selected = fixture.owner.dashboard().value
        val session = fixture.ready(b)
        val target = fixture.b
        val before = fixture.bytes(target)
        val beforePeer = fixture.bytes(fixture.a)
        val beforeEpoch = fixture.catalog.selectionEpoch.value
        val expected = "Synthetic renamed Codex"
        compose.onNodeWithTag("account-settings").assertExists()
        editLocalName("  $expected  ")
        compose.onNodeWithTag("account-name-save").performClick()
        awaitLocalName(expected)
        assertEquals(target.copy(name = expected), fixture.catalog.entry(target.storage.id))
        assertSame(selected, fixture.owner.dashboard().value)
        assertSame(beforeEpoch, fixture.catalog.selectionEpoch.value)
        assertSame(session, fixture.ready(b))
        val sidecar = "usage-history-${target.storage.id}/${AccountNameFile.FILE_NAME}"
        val after = fixture.bytes(target)
        assertNotEquals(requireNotNull(before[sidecar]), requireNotNull(after[sidecar]))
        assertEquals(before - sidecar, after - sidecar)
        assertEquals(beforePeer, fixture.bytes(fixture.a))
        assertPeer(session, after, emptyMap())
        assertTrue(fixture.aTransport.counts().isEmpty())
        compose.onNodeWithTag("connect").assertDoesNotExist()
        compose.onNodeWithTag("remove-account").assertIsEnabled()
        compose.onNodeWithTag("history-import").assertIsEnabled()
        val request = startPicker("history-export", Intent.ACTION_CREATE_DOCUMENT)
        val export = requireNotNull(transfers.export.pending)
        assertEquals(expected, export.label)
        assertEquals(listOf(1L, 2L, 3L), HistoryExport.decode(export.text, requireNotNull(target.partition)).entries.map { it.id.ordinal })
        val file = File(fixture.directory, "renamed-codex.json")
        deliver(request, file)
        compose.waitUntil(10_000) { !transfers.export.busy.value }
        assertEquals(export.text, file.readText())
        assertTrue(fixture.aTransport.counts().isEmpty() && fixture.bTransport.counts().isEmpty())
    }

    @Test fun nonselectedOllamaRenameKeepsKeyHistoryAndSelectionAndStillExports() {
        val (selected, target) = prepareOllamaTransfers()
        fixture.select(selected)
        val now = fixture.aTransport.clock.now().wall
        assertEquals(OllamaHistoryWrite.STORED, OllamaHistoryStore(fixture.directory).append(target.storage, now, ollamaBalance))
        launchOllamaActivity()
        openAddressedSettings(compose, target.storage.id)
        val projection = fixture.owner.dashboard().value
        val beforeEpoch = fixture.catalog.selectionEpoch.value
        val beforeReads = ollamaReads.get()
        val beforeEnrollments = ollamaEnrollments.get()
        val states = fixture.owner.ollamaUsage.value
        val before = ollamaJson(target)
        val slot = OllamaKeySlot(fixture.directory, fixture.context.packageName, target.storage.credentialSlot)
        val keyFile = File(slot.directory, "key.bin")
        val ciphertext = keyFile.readBytes()

        compose.onNodeWithTag("account-settings").assertExists()
        editLocalName(" \u00a0 ")
        compose.onNodeWithTag("account-name-clear").assertDoesNotExist()
        compose.onNodeWithTag("account-name-save").assertIsNotEnabled()
        compose.onNodeWithTag("account-name-input").performTextReplacement(requireNotNull(selected.name))
        compose.onNodeWithTag("account-name-save").performClick()
        compose.waitUntil(8_000) { compose.onAllNodesWithTag("account-name-error").fetchSemanticsNodes().size == 1 }
        awaitLocalName(requireNotNull(target.name))

        val expected = requireNotNull(fixture.b.name) // Same label is valid across different account types.
        editLocalName(" \u00a0$expected ")
        compose.onNodeWithTag("account-name-save").performClick()
        awaitLocalName(expected)
        compose.waitUntil(8_000) { compose.onAllNodesWithTag("account-name-error").fetchSemanticsNodes().isEmpty() }
        assertEquals(target.copy(name = expected), fixture.catalog.entry(target.storage.id))
        assertSame(projection, fixture.owner.dashboard().value)
        assertSame(beforeEpoch, fixture.catalog.selectionEpoch.value)
        assertEquals(selected.storage.id, fixture.catalog.snapshot().selected)
        assertEquals(states, fixture.owner.ollamaUsage.value)
        assertArrayEquals(ciphertext, keyFile.readBytes())
        assertArrayEquals(OLLAMA_KEY.toByteArray(), requireNotNull(slot.read()).copyBytes())
        assertEquals(before, ollamaJson(target))
        compose.onNodeWithTag("remove-account").assertIsEnabled()
        compose.onNodeWithTag("history-import").assertIsEnabled()
        compose.onNodeWithTag("connect").assertTextEquals(fixture.context.getString(R.string.ollama_replace_key)).assertIsEnabled()
        compose.onNodeWithTag("ollama-recovery-dialog").assertDoesNotExist()
        compose.onNodeWithTag("open-browser").assertDoesNotExist()
        compose.onNodeWithTag("device-code").assertDoesNotExist()
        val request = startPicker("history-export", Intent.ACTION_CREATE_DOCUMENT)
        assertEquals(expected, requireNotNull(transfers.export.pending).label)
        val file = File(fixture.directory, "renamed-ollama.json")
        deliver(request, file)
        compose.waitUntil(10_000) { !transfers.export.busy.value }
        assertEquals(before, file.readText())
        assertEquals(beforeReads, ollamaReads.get())
        assertEquals(beforeEnrollments, ollamaEnrollments.get())
        assertTrue(fixture.aTransport.counts().isEmpty() && fixture.bTransport.counts().isEmpty())
    }

    @Test fun retainedOllamaSaveCannotWriteDuringRemovalOrRetargetSameNamedSuccessor() {
        val (selected, target) = prepareOllamaTransfers()
        fixture.select(selected)
        launchOllamaActivity()
        openAddressedSettings(compose, target.storage.id)
        editLocalName("Synthetic stale rename")
        val lateSave = displayedAction("account-name-save")
        assertFalse(fixture.receipt("same ID with wrong slot cannot rename") {
            fixture.owner.renameOllama(target.storage.copy(credentialSlot = selected.storage.credentialSlot), "Wrong slot")
        })
        assertNotNull(fixture.catalog.beginHistoryFreeDeletion(target.storage))
        compose.waitUntil(8_000) { compose.onAllNodesWithTag("account-name-save").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("account-name-edit").assertDoesNotExist()
        compose.onNodeWithTag("history-export").assertDoesNotExist()
        compose.runOnIdle { lateSave() }
        assertFalse(fixture.receipt("retiring exact address cannot rename") {
            fixture.owner.renameOllama(target.storage, "Retiring target")
        })
        assertEquals(target, fixture.catalog.entry(target.storage.id))
        compose.onNodeWithTag("remove-account").performScrollTo().performClick()
        compose.onNodeWithTag("remove-account-confirm").performClick()
        compose.waitUntil(8_000) { fixture.catalog.snapshots.value.entries.none { it.storage == target.storage } }
        compose.awaitRoute("accounts-sheet", true, "Removing the addressed Ollama account reopens Accounts")
        assertNull(fixture.catalog.entry(target.storage.id))
        val successor = addOllama(requireNotNull(target.name))
        assertNotEquals(target.storage, successor.storage)
        openAddressedSettings(compose, successor.storage.id)
        compose.runOnIdle { lateSave() }
        assertFalse(fixture.receipt("removed address cannot rename its successor") {
            fixture.owner.renameOllama(target.storage, "Retired target")
        })
        awaitLocalName(requireNotNull(target.name))
        assertEquals(successor, fixture.catalog.entry(successor.storage.id))
        editLocalName("Synthetic successor rename")
        compose.onNodeWithTag("account-name-save").performClick()
        awaitLocalName("Synthetic successor rename")
    }

    private fun editLocalName(input: String) {
        compose.onNodeWithTag("account-name-edit").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithTag("account-name-input").performTextReplacement(input)
    }

    private fun awaitLocalName(expected: String) = compose.waitUntil(8_000) {
        compose.onAllNodes(hasTestTag("account-name") and hasText(expected)).fetchSemanticsNodes().size == 1
    }

    @Test fun ollamaSafRoundTripReplacesOnlyAddressedHistoryWithoutChangingLiveQuotaOrRequestingIt() {
        val (source, destination) = prepareOllamaTransfers()
        fixture.select(source) // Settings writes to destination while source remains selected.
        val now = fixture.aTransport.clock.now().wall
        val store = OllamaHistoryStore(fixture.directory)
        val legacy = OllamaBalance.Legacy(OllamaBalance.Window(BigDecimal("81.2500"), now), null, null)
        val monthly = OllamaBalance.Monthly(null, BigDecimal("245.6500"), now, null, BigDecimal.ZERO)
        assertEquals(OllamaHistoryWrite.STORED, store.append(source.storage, now, legacy))
        assertEquals(OllamaHistoryWrite.STORED, store.append(source.storage, now.minusNanos(1), monthly))
        assertEquals(OllamaHistoryWrite.STORED, store.append(destination.storage, now, monthly))
        launchOllamaActivity()
        val initialDestination = ollamaJson(destination)
        val usage = fixture.owner.ollamaUsage.value
        val beforeCodex = fixture.bytes(fixture.a)
        val beforeRequests = fixture.aTransport.requests.get()
        val beforeOllama = ollamaReads.get()
        val beforeEnrollments = ollamaEnrollments.get()

        openAddressedSettings(compose, source.storage.id)
        val save = startPicker("history-export", Intent.ACTION_CREATE_DOCUMENT)
        scenario.recreate()
        assertRestoredWithoutCustomNonConfig(setOf(save))
        val file = File(fixture.directory, "ollama-round-trip.json")
        deliver(save, file)
        compose.waitUntil(10_000) { !transfers.export.busy.value }
        val exported = file.readText()
        assertEquals(ollamaJson(source), exported)
        listOf(source.name!!, source.storage.id.toString(), source.storage.credentialSlot.toString(), OLLAMA_KEY).forEach {
            assertFalse("No identifier or credential in export", exported.contains(it))
        }

        openAddressedSettings(compose, destination.storage.id)
        deliver(startPicker("history-import", Intent.ACTION_OPEN_DOCUMENT), file)
        awaitConfirmation()
        assertEquals(initialDestination, ollamaJson(destination))
        compose.onNodeWithTag("history-import-confirm").performClick()
        awaitImportSlot()
        assertEquals(exported, ollamaJson(destination))
        assertEquals(exported, ollamaJson(source))
        val codexFile = replacement().readText()
        val rejected = listOf(codexFile to HistoryImportOutcome.Invalid, "{" to HistoryImportOutcome.Invalid,
            exported.replace("\"formatVersion\":1", "\"formatVersion\":2") to HistoryImportOutcome.UnsupportedVersion)
        for ((text, expected) in rejected) {
            assertEquals(expected, fixture.receipt("reject file without modifying Ollama history") {
                fixture.owner.importOllamaHistory(destination.storage, text) { true }
            })
            assertEquals(exported, ollamaJson(destination))
        }
        assertEquals(source.storage.id, fixture.catalog.snapshot().selected)
        assertEquals(usage, fixture.owner.ollamaUsage.value)
        assertEquals(beforeCodex, fixture.bytes(fixture.a))
        assertEquals(beforeRequests, fixture.aTransport.requests.get())
        assertEquals(beforeOllama, ollamaReads.get())
        assertEquals(beforeEnrollments, ollamaEnrollments.get())
    }

    @Test fun ollamaPeerImportAfterRecreationDoesNotReloadOrPruneSelectedHistory() {
        val (selected, peer) = prepareOllamaTransfers()
        fixture.select(selected)
        val clock = fixture.aTransport
        val now = clock.clock.now().wall
        val cutoff = now.minus(Duration.ofDays(30))
        val priorPeer = OllamaBalance.Monthly(null, BigDecimal("20.00"), null, null, null)
        assertEquals(OllamaHistoryWrite.STORED, OllamaHistoryStore(fixture.directory).append(peer.storage, now, priorPeer))
        // A live Add result masks cold fallback. Keep one synthetic cold read pending across recreation.
        fixture.receipt("close the owner with Add verification cached") { fixture.owner.shutdown() }
        val release = CompletableDeferred<Unit>()
        fixture.ollamaRead = { ollamaReads.incrementAndGet(); release.await(); OllamaBalanceResult.Unavailable }
        fixture.start()
        val expectedHeldReads = ollamaReads.get() + 1
        val observer = fixture.observer()
        try {
            launchOllamaActivity()
            awaitOllamaTransferUi("initial selected read is held and no fallback exists") {
                ollamaReads.get() == expectedHeldReads && fixture.owner.ollamaUsage.value[selected.storage]?.refreshing == true &&
                    compose.onAllNodesWithTag("ollama-from-local-history").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithTag("ollama-status").assertTextEquals("Loading quotas…")
            assertOllamaPeerImportIsolation(selected, peer, now, cutoff)
        } finally {
            release.complete(Unit)
            fixture.stop(observer)
        }
    }

    private fun assertOllamaPeerImportIsolation(selected: CatalogEntry, peer: CatalogEntry, now: Instant, cutoff: Instant) {
        val clock = fixture.aTransport
        val beforeReads = ollamaReads.get()

        fun openPicker(entry: CatalogEntry): Int {
            openAddressedSettings(compose, entry.storage.id)
            val request = startPicker("history-import", Intent.ACTION_OPEN_DOCUMENT)
            scenario.recreate()
            assertRestoredWithoutCustomNonConfig(setOf(request))
            return request
        }

        fun confirm(request: Int, name: String, sample: OllamaObservation): String {
            val text = OllamaHistoryDocument.encode(listOf(sample))
            val file = File(fixture.directory, name).apply { writeText(text) }
            deliver(request, file)
            awaitConfirmation()
            compose.onNodeWithTag("history-import-confirm").performClick()
            awaitImportSlot()
            return text
        }

        val boundary = OllamaBalance.Legacy(null, OllamaBalance.Window(BigDecimal("61.250"), now), null)
        val chart = "ollama-current-WEEKLY"
        fun awaitSelectedFallback(percent: String) = awaitOllamaTransferUi("selected weekly fallback shows $percent") {
            compose.onAllNodes(hasTestTag("$chart-percent") and hasText(percent)).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodesWithTag("ollama-from-local-history").fetchSemanticsNodes().size == 1 &&
                compose.onAllNodesWithTag("$chart-plot").fetchSemanticsNodes().size == 1
        }
        val first = openPicker(selected)
        awaitOllamaTransferUi("recreated Usage shows no selected fallback before import") {
            compose.onAllNodesWithTag("ollama-usage").fetchSemanticsNodes().size == 1 &&
                compose.onAllNodesWithTag("ollama-from-local-history").fetchSemanticsNodes().isEmpty()
        }
        confirm(first, "selected-boundary.json", OllamaObservation(cutoff, boundary))
        awaitSelectedFallback("39% used") // A's import reloads its visible inline quota.

        val peerPicker = openPicker(peer)
        awaitSelectedFallback("39% used") // Recreated A has loaded that sample while still within retention.
        assertEquals(selected.storage.id, fixture.catalog.snapshot().selected)
        clock.advance(1) // Only a new read of A can now prune its boundary sample.
        val peerBalance = OllamaBalance.Monthly(BigDecimal("93.75"), null, null, null, null)
        val peerText = confirm(peerPicker, "peer-replacement.json", OllamaObservation(now, peerBalance))
        assertEquals(peerText, ollamaJson(peer))
        compose.onNodeWithTag("$chart-percent").assertTextEquals("39% used")
        compose.onNodeWithTag("$chart-plot").assertExists()
        val selectedDatabase = File(OllamaHistoryStore.directory(fixture.directory, selected.storage), "history.db")
        SQLiteDatabase.openDatabase(selectedDatabase.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
            db.rawQuery("SELECT observed_seconds, observed_nanos FROM observations", null).use {
                assertTrue("Peer import must not prune A's now-expired observation", it.moveToFirst())
                assertEquals(cutoff.epochSecond, it.getLong(0))
                assertEquals(cutoff.nano, it.getInt(1))
                assertFalse(it.moveToNext())
            }
        }

        val weekly = OllamaBalance.Legacy(null, OllamaBalance.Window(BigDecimal("33.250"), now), null)
        val selectedText = OllamaHistoryDocument.encode(listOf(OllamaObservation(now, weekly)))
        assertEquals(HistoryImportOutcome.Imported, fixture.receipt("replace the still-displayed account again") {
            fixture.owner.importOllamaHistory(selected.storage, selectedText) { true }
        })
        awaitSelectedFallback("67% used")
        assertEquals(selectedText, ollamaJson(selected))
        assertEquals(beforeReads, ollamaReads.get())
        assertEquals(selected.storage.id, fixture.catalog.snapshot().selected)
    }

    @Test fun ollamaPendingImportCannotTargetSameNamedSuccessorAfterRemovalAndRecreation() {
        val (source, destination) = prepareOllamaTransfers()
        fixture.select(source)
        launchOllamaActivity()
        val now = fixture.aTransport.clock.now().wall
        val file = File(fixture.directory, "stale-ollama-import.json")
        file.writeText(OllamaHistoryDocument.encode(listOf(OllamaObservation(now, ollamaBalance))))
        openAddressedSettings(compose, destination.storage.id)
        val pending = startPicker("history-import", Intent.ACTION_OPEN_DOCUMENT)
        scenario.recreate()
        assertRestoredWithoutCustomNonConfig(setOf(pending))
        assertTrue(fixture.receipt("remove the unselected original destination") { fixture.owner.removeHistoryFree(destination.storage) })
        assertEquals(HistoryImportOutcome.Unavailable(HistoryUnavailable.PARTITION_REVOKED), fixture.receipt("reject retired address") {
            fixture.owner.importOllamaHistory(destination.storage, file.readText()) { true }
        })
        val successor = addOllama(requireNotNull(destination.name))
        assertNotEquals(destination.storage, successor.storage)
        assertTrue(transfers.importPicker.busy.value)
        deliver(pending, file)
        awaitImportSlot()
        compose.onNodeWithTag("history-import-confirm").assertDoesNotExist()
        assertEquals(OllamaHistoryDocument.encode(emptyList()), ollamaJson(successor))
        assertFalse(OllamaHistoryStore.directory(fixture.directory, destination.storage).exists())

        openAddressedSettings(compose, successor.storage.id)
        val fresh = startPicker("history-import", Intent.ACTION_OPEN_DOCUMENT)
        scenario.recreate()
        assertRestoredWithoutCustomNonConfig(setOf(fresh))
        awaitOllamaTransferUi("the exact successor remains selected after its picker recreates") {
            fixture.owner.dashboard().value?.id == successor.storage.id &&
                compose.onAllNodesWithTag("ollama-usage").fetchSemanticsNodes().size == 1
        }
        assertEquals(OllamaHistoryDocument.encode(emptyList()), ollamaJson(successor))
        deliver(fresh, file)
        awaitConfirmation()
        compose.onNodeWithTag("history-import-confirm").performClick()
        awaitImportSlot()
        assertEquals(file.readText(), ollamaJson(successor))
        assertEquals(OllamaHistoryDocument.encode(emptyList()), ollamaJson(source))
        assertFalse(OllamaHistoryStore.directory(fixture.directory, destination.storage).exists())
    }

    private fun awaitOllamaTransferUi(label: String, condition: () -> Boolean) {
        try { compose.waitUntil(10_000, condition = condition) }
        catch (failure: ComposeTimeoutException) {
            throw AssertionError("$label: selected=${fixture.owner.dashboard().value?.id}, " +
                "Ollama=${fixture.owner.ollamaUsage.value}, reads=${ollamaReads.get()}", failure)
        }
    }

    @Test fun permanentlyFinishedActivityReleasesBothPickerSlotsForSameProcessRelaunch() {
        launch()
        settings(a)
        val originalTransfers = transfers
        val oldImport = startPicker("history-import", Intent.ACTION_OPEN_DOCUMENT)
        val oldExport = startPicker("history-export", Intent.ACTION_CREATE_DOCUMENT)
        lateinit var oldRegistry: ActivityResultRegistry
        scenario.onActivity {
            oldRegistry = it.activityResultRegistry
            it.finish()
        }
        scenario.close()
        awaitImportSlot()
        assertFalse(transfers.export.busy.value)
        assertNull(transfers.importPicker.pending)
        assertNull(transfers.export.pending)

        scenario = ActivityScenario.launch(MainActivity::class.java)
        awaitConnectionScreen(compose, a)
        assertSame(originalTransfers, transfers)
        scenario.onActivity { assertNotSame(oldRegistry, it.activityResultRegistry) }
        settings(a)
        val newImport = startPicker("history-import", Intent.ACTION_OPEN_DOCUMENT)
        val newExport = startPicker("history-export", Intent.ACTION_CREATE_DOCUMENT)
        val pendingImport = requireNotNull(transfers.importPicker.pending)
        val pendingExport = requireNotNull(transfers.export.pending)
        val source = replacement()
        val abandoned = File(fixture.directory, "abandoned-export.json")
        compose.runOnIdle {
            oldRegistry.dispatchResult(oldImport, Activity.RESULT_OK, Intent().setData(Uri.fromFile(source)))
            oldRegistry.dispatchResult(oldExport, Activity.RESULT_OK, Intent().setData(Uri.fromFile(abandoned)))
        }
        assertSame(pendingImport, transfers.importPicker.pending)
        assertSame(pendingExport, transfers.export.pending)
        assertFalse(abandoned.exists())
        val destination = File(fixture.directory, "relaunched-export.json")
        deliver(newExport, destination)
        compose.waitUntil(10_000) { !transfers.export.busy.value }
        assertEquals(pendingExport.text, destination.readText())
        deliver(newImport, source)
        awaitConfirmation()
        compose.onNodeWithTag("history-import-cancel").performClick()
        awaitImportSlot()
    }

    @Test fun firstCommittedSuccessorDashboardDoesNotProjectPredecessorLiveQuotaOrReset() {
        val activeA = AtomicReference<PresentedUsage>()
        val firstB = AtomicReference<PresentedUsage>()
        val activeB = AtomicReference<PresentedUsage>()
        val previous = MainActivity.historyUiObserver
        MainActivity.historyUiObserver = object : HistoryUiObserver {
            override fun snapshots(source: StateFlow<HistoryGraphSnapshot>) = source
            override fun projected(source: HistoryGraphSnapshot, display: HistoryGraphSnapshot, now: Instant?) = Unit
            override fun dashboardProjected(selection: DashboardSelection, live: PresentedUsage) {
                when (selection.id) {
                    fixture.a.storage.id -> {
                        if (live.observation != null) activeA.compareAndSet(null, live)
                    }
                    fixture.b.storage.id -> {
                        firstB.compareAndSet(null, live)
                        if (live.observation != null) activeB.set(live)
                    }
                }
            }
        }
        try {
            launch()
            compose.waitUntil(10_000) { activeA.get() != null }
            val predecessor = activeA.get().windows.first()
            assertNotNull(predecessor.percent)
            assertNotNull(predecessor.reset)
            fixture.bTransport.heldPath = ReadOperation.USAGE.path
            fixture.select(fixture.b)
            fixture.await("B's first live quota request held") { fixture.bTransport.liveHeldCall(ReadOperation.USAGE.path) != null }
            compose.waitUntil(10_000) { firstB.get() != null }
            val first = firstB.get()
            assertNull(first.observation) // Also the observation passed to the pace comparison.
            assertTrue(first.windows.all { it.percent == null && it.reset == null })
            assertNull(activeB.get())
            fixture.bTransport.releaseHeld()
            awaitSelected(fixture.b)
            compose.waitUntil(10_000) { activeB.get() != null }
            val successor = activeB.get().windows.first()
            assertNotNull(successor.percent)
            assertNotEquals(predecessor.percent, successor.percent)
        } finally {
            fixture.bTransport.releaseHeld()
            MainActivity.historyUiObserver = previous
        }
    }

    @Test fun delayedPickersCrossSelectionAndRecreationWithoutRetargetingOrReusingAnUndrainedSlot() {
        launch()
        assertReads(fixture.aTransport, 1L, "Initial A selection")
        val originalA = fixture.owner.dashboard().value!!
        val sourceA = access(a)
        val file = replacement()
        val destination = File(fixture.directory, "delayed-export.json")
        val exportMessage = fixture.context.getString(R.string.history_export_account_success, fixture.a.name)
        val toast = AtomicReference<String>()
        instrumentation.uiAutomation.setOnAccessibilityEventListener { event ->
            if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                event.text.any { it.toString() == exportMessage }) toast.set(exportMessage)
        }
        try {
            settings(a)
            val open = startPicker("history-import", Intent.ACTION_OPEN_DOCUMENT)
            val export = startPicker("history-export", Intent.ACTION_CREATE_DOCUMENT)
            val detached = requireNotNull(transfers.export.pending).text
            val document = HistoryExport.decode(detached, sourceA.partition)
            assertEquals(sourceA.exportHistory(document.appVersion, document.exportedAt), detached)
            assertEquals(fixture.a.name, transfers.export.pending?.label)
            for (secret in listOf(fixture.a.name!!, fixture.b.name!!, fixture.a.storage.id.toString(),
                fixture.b.storage.id.toString(), sourceA.partition.value.toString(), "synthetic-A-access")) {
                assertFalse("No local identity in JSON", detached.contains(secret))
            }

            select(fixture.b)
            val peer = fixture.ready(b)
            val bytesB = fixture.bytes(fixture.b)
            val requestsB = fixture.bTransport.counts()
            assertReads(fixture.bTransport, 1L, "Initial B selection")
            val beforeRecreation = outstandingCodes()
            assertEquals(setOf(open, export), beforeRecreation)
            scenario.recreate()
            awaitConnectionScreen(compose, b)
            assertRestoredWithoutCustomNonConfig(beforeRecreation)
            settings(b)
            compose.onNodeWithTag("history-import").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithTag("history-export").performScrollTo().assertIsNotEnabled()
            assertAppTransferProgress("history-export-progress", "The app is exporting a history file…")
            deliver(export, destination)
            compose.waitUntil(10_000) { !transfers.export.busy.value && toast.get() == exportMessage }
            assertEquals(detached, destination.readText(Charsets.UTF_8))
            compose.onNodeWithTag("history-export").assertIsEnabled()

            assertReads(fixture.aTransport, 1L, "Before returning to A")
            reselectA()
            assertReads(fixture.aTransport, 2L, "After returning to A")
            assertFalse(originalA.isCurrent())
            assertSame(a, fixture.owner.dashboard().value!!.controller)
            settings(a)
            compose.onNodeWithTag("history-import").performScrollTo().assertIsNotEnabled()
            val before = fixture.bytes(fixture.a)
            deliver(open, file)
            awaitImportSlot()
            compose.onNodeWithTag("history-import-confirm").assertDoesNotExist()
            assertEquals(before, fixture.bytes(fixture.a))

            val successor = startPicker("history-import", Intent.ACTION_OPEN_DOCUMENT)
            returnDashboard(compose, a)
            scenario.recreate()
            awaitConnectionScreen(compose, a)
            assertRestoredWithoutCustomNonConfig(setOf(successor))
            deliver(successor, file)
            awaitConfirmation()
            compose.onNodeWithTag("account-settings").assertDoesNotExist()
            compose.onNodeWithText(fixture.context.getString(R.string.history_import_account_confirmation, fixture.a.name))
                .assertIsDisplayed()
            compose.onNodeWithTag("history-import-cancel").performClick()
            awaitImportSlot()
            assertEquals(before, fixture.bytes(fixture.a))
            assertPeer(peer, bytesB, requestsB)
            assertReads(fixture.aTransport, 2L, "After picker delivery, recreation and cancellation")
        } finally { instrumentation.uiAutomation.setOnAccessibilityEventListener(null) }
    }

    @Test fun staleConfirmationCannotReturnAndAdmittedSQLiteReplacementSettlesOnlyOnA() {
        val hold = holdReplacement(beforeAdmission = false)
        launch()
        val file = replacement()
        val originalA = fixture.ready(a)
        choose(file)
        val oldConfirm = displayedAction("history-import-confirm")
        val oldCancel = displayedAction("history-import-cancel")
        select(fixture.b)
        awaitImportSlot()
        compose.onNodeWithTag("history-import-confirm").assertDoesNotExist()
        val unselectedBytes = fixture.bytes(fixture.b)
        compose.runOnIdle { oldConfirm(); oldCancel() }
        assertEquals(unselectedBytes, fixture.bytes(fixture.b))
        reselectA()
        val beforeA = fixture.bytes(fixture.a)
        compose.runOnIdle { oldConfirm() }
        assertEquals(beforeA, fixture.bytes(fixture.a))

        choose(file)
        compose.runOnIdle { oldCancel(); oldConfirm() }
        compose.onNodeWithTag("history-import-confirm").assertIsDisplayed()
        assertNull(hold.outcome.get())
        val accessA = access(a)
        hold.armed.set(true)
        try {
            compose.onNodeWithTag("history-import-confirm").performClick()
            hold.gate.await("confirmation reached A transaction before SQLite commit")
            assertTrue(transfers.importing.value)
            select(fixture.b)
            val peer = fixture.ready(b)
            val bytesB = fixture.bytes(fixture.b)
            val requestsB = fixture.bTransport.counts()
            scenario.recreate()
            awaitConnectionScreen(compose, b)
            assertTrue(transfers.importing.value)
            hold.gate.release()
            awaitImportSlot()
            assertEquals(HistoryImportOutcome.Imported, hold.outcome.get())
            assertSame(originalA, fixture.ready(a))
            assertEquals(file.readText(), accessA.exportHistory("replacement", Instant.EPOCH))
            assertPeer(peer, bytesB, requestsB)
            assertEquals(4L, fixture.aTransport.requests.get())
        } finally { hold.gate.release() }
    }

    @Test fun removalBeforeNativeWriteAdmissionRejectsImportAndStillAllowsDetachedExport() {
        val hold = holdReplacement(beforeAdmission = true)
        launch()
        settings(a)
        val pendingExport = startPicker("history-export", Intent.ACTION_CREATE_DOCUMENT)
        val detached = requireNotNull(transfers.export.pending).text
        val initiating = a
        choose(replacement())
        hold.armed.set(true)
        try {
            compose.onNodeWithTag("history-import-confirm").performClick()
            hold.gate.await("confirmed A import reached native pre-admission cut")
            initiating.signOut()
            fixture.phase(initiating, ConnectionPhase.SIGNING_OUT)
            hold.gate.release()
            awaitImportSlot()
            assertEquals(HistoryImportOutcome.Unavailable(HistoryUnavailable.PARTITION_REVOKED), hold.outcome.get())
            fixture.phase(initiating, ConnectionPhase.SIGNED_OUT)
            awaitSelected(fixture.b)
            fixture.assertRemoved(fixture.a)
            val peer = fixture.ready(b)
            val bytesB = fixture.bytes(fixture.b)
            val requestsB = fixture.bTransport.counts()
            compose.onNodeWithTag("history-import-confirm").assertDoesNotExist()
            val destination = File(fixture.directory, "removed-export.json")
            deliver(pendingExport, destination)
            compose.waitUntil(10_000) { !transfers.export.busy.value }
            assertEquals(detached, destination.readText())
            assertPeer(peer, bytesB, requestsB)
        } finally { hold.gate.release() }
    }

    @Test fun returnedImportReservesSettingsDialogsUntilConfirmationAndStillAllowsAddressedRemoval() {
        val readReady = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()
        launch(activate = false, importTransfers = HistoryTransfers { context, uri, maxBytes ->
            val text = readHistoryDocument(context, uri, maxBytes)
            readReady.complete(Unit)
            releaseRead.await()
            text
        })
        try {
            fixture.phase(a, ConnectionPhase.RESTORED)
            settings(b)
            fixture.phase(b, ConnectionPhase.RESTORED)
            val target = fixture.b
            val controller = b
            val lifetime = fixture.ready(controller)
            val beforeA = fixture.bytes(fixture.a)
            val epoch = fixture.catalog.selectionEpoch.value
            val file = replacement(target)
            fun assertImportedHistory() {
                val readback = fixture.receipt("read back B through its dormant local history port", controller) {
                    controller.exportLocalHistory("replacement", Instant.EPOCH) { it === lifetime.generation }
                }
                assertEquals(file.readText(), readback)
            }
            compose.onNodeWithTag("remove-account").performScrollTo().assertIsEnabled()
            val staleRemove = displayedAction("remove-account")
            compose.onNodeWithTag("account-name-edit").performScrollTo().assertIsEnabled()
            val staleEdit = displayedAction("account-name-edit")
            val request = startPicker("history-import", Intent.ACTION_OPEN_DOCUMENT)
            val pending = transfers.importPicker.pending as HistoryImportPicker.Codex
            assertSame(controller, pending.access.controller)
            assertSame(lifetime.generation, pending.target.generation)
            assertEquals(target.partition, pending.target.partition)
            deliver(request, file)
            try {
                compose.waitUntil("B's original picker delivered and the document read is held", 8_000) { readReady.isCompleted }
            } catch (error: ComposeTimeoutException) {
                throw AssertionError("Hold B document read: busy=${transfers.importPicker.busy.value}, " +
                    "pickerPending=${transfers.importPicker.pending != null}, confirmation=${transfers.confirmation.value != null}", error)
            }
            assertTrue(transfers.importPicker.busy.value)
            assertNull(transfers.importPicker.pending)
            assertNull(transfers.confirmation.value)
            assertTrue(pending.isCurrent())

            fun assertRemovalBlocked() {
                compose.onNodeWithTag("settings-address-${target.storage.id}").assertExists()
                val remove = compose.onNodeWithTag("remove-account").performScrollTo().assertIsDisplayed()
                remove.performTouchInput { click() }
                compose.runOnIdle { staleRemove(); staleEdit() }
                compose.onNodeWithTag("remove-account-confirm").assertDoesNotExist()
                compose.onNodeWithTag("account-name-input").assertDoesNotExist()
                remove.assertIsNotEnabled()
                compose.onNodeWithTag("account-name-edit").assertIsNotEnabled()
                assertAppTransferProgress("history-import-progress", "The app is importing a history file…")
                compose.onNodeWithTag("history-import-confirm").assertDoesNotExist()
            }
            assertRemovalBlocked()
            pressFocusedBack(compose, "settings-address-${target.storage.id}")
            compose.awaitRoute("accounts-sheet", true, "Back from B returns to Accounts during B's held read")
            settings(a)
            assertAppTransferProgress("history-import-progress", "The app is importing a history file…")
            compose.onNodeWithTag("history-import").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithTag("remove-account").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithTag("account-name-edit").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithTag("history-import-confirm").assertDoesNotExist()
            assertTrue(transfers.importPicker.busy.value && pending.isCurrent())
            assertSame(epoch, fixture.catalog.selectionEpoch.value)
            scenario.recreate()
            awaitConnectionScreen(compose, a)
            assertRestoredWithoutCustomNonConfig(emptySet())
            settings(controller)
            assertRemovalBlocked()
            assertTrue(transfers.importPicker.busy.value && pending.isCurrent())
            assertSame(epoch, fixture.catalog.selectionEpoch.value)

            releaseRead.complete(Unit)
            compose.awaitRoute("history-import-confirm", true, "Held B document reaches its original confirmation")
            assertSame(pending, requireNotNull(transfers.confirmation.value).picker)
            compose.onNodeWithTag("remove-account").assertIsNotEnabled()
            compose.onNodeWithTag("remove-account-confirm").assertDoesNotExist()
            compose.onNodeWithTag("history-import-confirm").performClick()
            compose.waitUntil("B's confirmed document settles and releases the import slot", 10_000) {
                !transfers.importPicker.busy.value && !transfers.importing.value && transfers.confirmation.value == null
            }
            compose.awaitRoute("history-import-confirm", false, "B import finishes without a competing dialog")
            compose.onNodeWithTag("history-import-progress").assertDoesNotExist()
            assertImportedHistory()
            assertSame(lifetime, fixture.ready(controller))
            assertEquals(beforeA, fixture.bytes(fixture.a))

            compose.onNodeWithTag("remove-account").performScrollTo().assertIsEnabled().performClick()
            compose.awaitRoute("remove-account-confirm", true, "Removal can open after import settles")
            compose.onNodeWithTag("remove-account-cancel").performClick()
            compose.awaitRoute("remove-account-confirm", false, "Cancel preserves the imported account")
            assertImportedHistory()
            compose.onNodeWithTag("remove-account").performClick()
            compose.onNodeWithTag("remove-account-confirm").performClick()
            fixture.phase(controller, ConnectionPhase.SIGNED_OUT)
            fixture.await("B's addressed removal is published") { fixture.catalog.entry(target.storage.id) == null }
            fixture.assertRemoved(target)
            assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
            assertEquals(beforeA, fixture.bytes(fixture.a))
            assertTrue(fixture.aTransport.counts().isEmpty() && fixture.bTransport.counts().isEmpty())
        } finally { releaseRead.complete(Unit) }
    }

    @Test fun nonselectedSettingsExportAndImportUseOnlyBLocalStorageAndRemainBoundAcrossBackAndRecreation() {
        launch(activate = false)
        fixture.phase(a, ConnectionPhase.RESTORED)
        settings(b)
        fixture.phase(b, ConnectionPhase.RESTORED)
        val beforeA = fixture.bytes(fixture.a)
        val partitionB = requireNotNull(fixture.b.partition)
        val originalExport = startPicker("history-export", Intent.ACTION_CREATE_DOCUMENT)
        val detached = requireNotNull(transfers.export.pending)
        assertEquals(fixture.b.name, detached.label)
        assertEquals(listOf(1L, 2L, 3L), HistoryExport.decode(detached.text, partitionB).entries.map { it.id.ordinal })
        val file = replacement()
        val request = startPicker("history-import", Intent.ACTION_OPEN_DOCUMENT)
        returnDashboard(compose, a)
        scenario.recreate()
        awaitConnectionScreen(compose, a)
        assertRestoredWithoutCustomNonConfig(setOf(request, originalExport))
        val destination = File(fixture.directory, "nonselected-export.json")
        deliver(originalExport, destination)
        compose.waitUntil(10_000) { !transfers.export.busy.value }
        assertEquals(detached.text, destination.readText())
        deliver(request, file)
        awaitConfirmation()
        compose.onNodeWithTag("accounts-sheet").assertDoesNotExist()
        compose.onNodeWithTag("add-account-dialog").assertDoesNotExist()
        compose.onNodeWithText(fixture.context.getString(R.string.history_import_account_confirmation, fixture.b.name))
            .assertIsDisplayed()
        compose.onNodeWithTag("history-import-confirm").performClick()
        awaitImportSlot()

        settings(b)
        val readback = startPicker("history-export", Intent.ACTION_CREATE_DOCUMENT)
        val actual = HistoryExport.decode(requireNotNull(transfers.export.pending).text, partitionB)
        val expected = HistoryExport.decode(file.readText(), partitionB)
        assertEquals("B replacement entry count", expected.entries.size, actual.entries.size)
        expected.entries.zip(actual.entries).forEach { (expectedEntry, actualEntry) ->
            assertArrayEquals("B replacement observation ${expectedEntry.id.ordinal}",
                HistoryEncoding.entry(expectedEntry), HistoryEncoding.entry(actualEntry))
        }
        assertEquals(expected.state, actual.state)
        deliver(readback, File(fixture.directory, "nonselected-readback.json"))
        compose.waitUntil(10_000) { !transfers.export.busy.value }
        assertEquals(fixture.a.storage.id, fixture.owner.dashboard().value?.id)
        assertEquals(beforeA, fixture.bytes(fixture.a))
        assertTrue(fixture.aTransport.counts().isEmpty())
        assertTrue(fixture.bTransport.counts().isEmpty())
        assertEquals(ConnectionPhase.RESTORED, b.state.value.phase)
    }

    @Test fun unconfirmedBImportIsInvalidatedByCommittedDashboardABAWhileSettingsStayOnB() {
        launch()
        settings(b)
        val request = startPicker("history-import", Intent.ACTION_OPEN_DOCUMENT)
        deliver(request, replacement())
        awaitConfirmation()
        val pending = requireNotNull(transfers.confirmation.value)
        val confirm = displayedAction("history-import-confirm")
        select(fixture.b)
        reselectA()
        awaitImportSlot()
        assertEquals(fixture.a.storage.id, fixture.owner.dashboard().value?.id)
        compose.onNodeWithTag("settings-address-${fixture.b.storage.id}").assertExists()
        val beforeB = fixture.bytes(fixture.b)
        compose.runOnIdle { confirm() }
        awaitImportSlot()
        val picker = pending.picker as HistoryImportPicker.Codex
        // Also challenge the owner fence as if the original command had queued before the ABA.
        assertEquals(HistoryImportOutcome.Unavailable(HistoryUnavailable.PARTITION_REVOKED),
            fixture.receipt("stale B ticket rejected on the owner lane") {
                b.importHistory(picker.target, pending.text, Instant.now(), picker.access.local, picker.isCurrent)
            })
        assertEquals(beforeB, fixture.bytes(fixture.b))
        assertReads(fixture.aTransport, 2L, "A dashboard selection only")
        assertReads(fixture.bTransport, 1L, "B dashboard selection only")
    }

    @Test fun admittedDormantBImportSurvivesDashboardSwitchWhileLocalHistoryReopens() {
        // Select a third entry at the cut: selecting B would itself write quota history to B.
        val cTransport = NavigationTransport()
        val c = fixture.seedAddressed("C", cTransport)
        assertTrue(fixture.catalog.select(fixture.a.storage.id)) // Passive setup, not owner activation.
        val bPath = fixture.b.storage.historyDirectory(fixture.directory)
        val reopen = fixture.gate()
        val armed = AtomicBoolean()
        val nativeAdmissions = AtomicInteger()
        val outcome = AtomicReference<HistoryImportOutcome>()
        fixture.decorateHistory = { path, storage ->
            if (path != bPath) storage else object : HistoryLifetimeStorage by storage {
                override fun restore(): HistoryLifetimeOutcome {
                    // This is reached from the admitted import, before the real local restore.
                    if (armed.compareAndSet(true, false)) reopen.pause("B import local history reopen")
                    return observeImport(storage.restore(), outcome)
                }
            }
        }
        fixture.hooks = { path -> object : HistoryStorageHooks {
            override fun beforeWriteAdmission() { if (path == bPath) nativeAdmissions.incrementAndGet() }
        } }
        launch(activate = false)
        fixture.phase(a, ConnectionPhase.RESTORED)
        val originalB = b
        settings(originalB)
        fixture.phase(originalB, ConnectionPhase.RESTORED)
        val sessionB = fixture.ready(originalB)
        // Settings never registers B as a foreground observer. Drive B's controller lifecycle
        // directly, without selecting or activating it, so the last detach pauses real storage.
        val observerB = Any()
        originalB.usageForeground(observerB, true, refreshOnGain = false)
        fixture.settle(originalB)
        assertEquals(fixture.b.partition, requireNotNull(originalB.historyCapability(sessionB.generation)).partition)
        originalB.usageForeground(observerB, false)
        fixture.settle(originalB)
        assertNull("B storage is unbound before picker preparation", originalB.historyCapability(sessionB.generation))
        assertSame(sessionB, fixture.ready(originalB))
        assertTrue(fixture.aTransport.counts().isEmpty())
        assertTrue(fixture.bTransport.counts().isEmpty())
        val originalA = fixture.owner.dashboard().value!!
        assertEquals(fixture.a.storage.id, originalA.id)
        val beforeA = fixture.bytes(fixture.a)
        val file = replacement()
        val request = startPicker("history-import", Intent.ACTION_OPEN_DOCUMENT)
        assertNull("Picker preparation released B's dormant storage port", originalB.historyCapability(sessionB.generation))
        deliver(request, file)
        awaitConfirmation()
        val ticket = requireNotNull(transfers.confirmation.value).picker as HistoryImportPicker.Codex
        assertSame(originalB, ticket.access.controller)
        assertSame(sessionB.generation, ticket.target.generation)
        assertEquals(fixture.b.partition, ticket.target.partition)
        assertTrue(ticket.access.local)
        assertTrue(ticket.isCurrent())
        val afterCSelection = try {
            armed.set(true)
            compose.onNodeWithTag("history-import-confirm").performClick()
            reopen.await("owner admitted B import and is waiting for its local reopen")
            assertTrue(transfers.importing.value)
            assertEquals(0, nativeAdmissions.get())
            assertTrue(fixture.aTransport.counts().isEmpty())
            assertTrue(fixture.bTransport.counts().isEmpty())

            select(c)
            assertFalse("A→C revoked the captured pending epoch", ticket.isCurrent())
            assertTrue(transfers.importing.value)
            assertEquals(0, nativeAdmissions.get())
            assertReads(cTransport, 1L, "C explicit selection only")
            assertTrue(fixture.aTransport.counts().isEmpty())
            assertTrue(fixture.bTransport.counts().isEmpty())
            fixture.bytes(c)
        } finally { reopen.release() }

        awaitImportSlot()
        assertEquals(HistoryImportOutcome.Imported, outcome.get())
        assertEquals(1, nativeAdmissions.get())
        assertSame(sessionB, fixture.ready(originalB))
        assertNull("B storage is unbound again after import", originalB.historyCapability(sessionB.generation))
        assertEquals(file.readText(), fixture.receipt("exact replacement including B continuation") {
            originalB.exportLocalHistory("replacement", Instant.EPOCH) { it === sessionB.generation }
        })
        compose.onNodeWithTag("settings-address-${fixture.b.storage.id}").assertExists()
        assertEquals(c.storage.id, fixture.owner.dashboard().value?.id)
        assertEquals(beforeA, fixture.bytes(fixture.a))
        assertEquals("C retains only its selection's changes", afterCSelection, fixture.bytes(c))
        assertReads(cTransport, 1L, "C explicit selection only, including after import/readback")
        assertTrue(fixture.aTransport.counts().isEmpty())
        assertTrue(fixture.bTransport.counts().isEmpty())
    }

    private class HeldReplacement(val gate: SelectionGate) {
        val armed = AtomicBoolean()
        val outcome = AtomicReference<HistoryImportOutcome>()
    }

    private fun holdReplacement(beforeAdmission: Boolean): HeldReplacement {
        val hold = HeldReplacement(fixture.gate())
        val aPath = fixture.a.storage.historyDirectory(fixture.directory)
        fixture.decorateHistory = { path, storage ->
            if (path != aPath) storage else object : HistoryLifetimeStorage by storage {
                override fun restore(): HistoryLifetimeOutcome = observeImport(storage.restore(), hold.outcome)
            }
        }
        fixture.hooks = { path -> object : HistoryStorageHooks {
            private fun pause() {
                if (path == aPath && hold.armed.compareAndSet(true, false)) hold.gate.pause("A replacement SQLite cut")
            }
            override fun beforeWriteAdmission() { if (beforeAdmission) pause() }
            override fun beforeCommit() { if (!beforeAdmission) pause() }
        } }
        return hold
    }

    private val ollamaReads = AtomicInteger()
    private val ollamaEnrollments = AtomicInteger()
    private val ollamaBalance = OllamaBalance.Monthly(BigDecimal("17.50"), null, null, null, null)

    private fun prepareOllamaTransfers(): Pair<CatalogEntry, CatalogEntry> {
        fixture.ollamaRead = { ollamaReads.incrementAndGet(); OllamaBalanceResult.Available(ollamaBalance) }
        fixture.enrollOllama = { ollamaEnrollments.incrementAndGet() }
        fixture.start()
        return addOllama("Transfer source") to addOllama("Transfer destination")
    }

    private fun launchOllamaActivity() {
        fixture.installActivity()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        awaitOllamaTransferUi("Ollama Usage mounted after launch") {
            compose.onAllNodesWithTag("ollama-usage").fetchSemanticsNodes().size == 1
        }
    }

    private fun addOllama(name: String): CatalogEntry {
        assertEquals(OllamaConnectResult.Added, fixture.receipt("add synthetic Ollama lifetime") {
            fixture.owner.connectOllama(name, requireNotNull(OLLAMA_KEY.toOllamaKey()))
        })
        return fixture.catalog.snapshot().entries.single { it.type == AccountType.OLLAMA_CLOUD && it.name == name }
    }

    private fun ollamaJson(entry: CatalogEntry) = OllamaHistoryDocument.encode((fixture.receipt("read Ollama history") {
        fixture.owner.readOllamaHistory(entry.storage)
    } as OllamaHistoryRead.Ready).observations)

    private companion object {
        const val OLLAMA_KEY = "synthetic-history-transfer-key"
    }

    private fun launch(activate: Boolean = true, importTransfers: HistoryTransfers? = null) {
        fixture.start()
        fixture.installActivity(transfers = importTransfers)
        // Recreation is not a last-observer STOP/START, which would legitimately refresh quota.
        fixture.observer()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        awaitConnectionScreen(compose, a)
        if (activate) select(fixture.a)
    }

    private fun select(entry: CatalogEntry) { fixture.select(entry); awaitSelected(entry) }

    private fun reselectA() {
        val transport = fixture.aTransport
        transport.heldPath = ReadOperation.USAGE.path
        try {
            // Foreground transfer resumes activated A; the explicit selection joins the same flight.
            fixture.select(fixture.a)
            fixture.receipt("A foreground transfer and explicit selection settled", a) { a.commandsSettled() }
            fixture.await("A reselection has a held quota request") { transport.liveHeldCall(ReadOperation.USAGE.path) != null }
        } finally { transport.releaseHeld() }
        awaitSelected(fixture.a)
    }

    private fun assertReads(transport: NavigationTransport, cycles: Long, step: String) {
        assertEquals(step, mapOf(ReadOperation.USAGE.path to cycles, ReadOperation.RESET_INVENTORY.path to cycles), transport.counts())
    }

    private fun awaitSelected(entry: CatalogEntry) {
        val controller = fixture.runtime(entry)
        compose.waitUntil(10_000) { fixture.owner.dashboard().value?.id == entry.storage.id }
        fixture.phase(controller, ConnectionPhase.OBSERVED)
        val usage = controller.state.value.refresh.usage.success!!.usage
        fixture.await("${entry.name} selected usage durably recorded") {
            fixture.appends.any { it.admission.partition == entry.partition && it.result is HistoryAppendOutcome.Stored &&
                (it.admission.event as? HistoryEvent.Observed)?.usage === usage }
        }
        compose.waitForIdle()
        scenario.onActivity { assertSame(controller, it.connection) }
    }

    private fun access(controller: ConnectionController) = requireNotNull(controller.historyCapability(fixture.ready(controller).generation))
    private fun assertAppTransferProgress(tag: String, text: String) {
        compose.onNodeWithTag(tag).performScrollTo().assertTextEquals(text).assertIsDisplayed()
            .assert(!hasAnyAncestor(hasTestTag("account-history-tools")))
    }

    private fun settings(controller: ConnectionController) =
        openAddressedSettings(compose, if (controller === a) fixture.a.storage.id else fixture.b.storage.id)
    private fun awaitConfirmation() = compose.waitUntil(10_000) { transfers.confirmation.value != null }
    private fun awaitImportSlot() = compose.waitUntil(10_000) {
        !transfers.importPicker.busy.value && !transfers.importing.value && transfers.confirmation.value == null
    }
    private fun displayedAction(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().config[DisplayedAccountAction]

    private fun choose(file: File) {
        settings(a)
        deliver(startPicker("history-import", Intent.ACTION_OPEN_DOCUMENT), file)
        awaitConfirmation()
    }

    private fun replacement(entry: CatalogEntry = fixture.a): File {
        val partition = requireNotNull(entry.partition)
        val reduced = WindowHistory.append(HistoryCursor(partition), HistoryAdmission(partition,
            ObservationId(1), HistoryClock(ClockEpoch(java.util.UUID(0, 88)), 1_000),
            HistoryEvent.Gap(HistoryGap.READ_ERROR))) as HistoryReduction.Applied
        return File(fixture.directory, "replacement.json").apply {
            writeText(HistoryExport.encode(HistoryExportDocument("replacement", Instant.EPOCH, listOf(reduced.entry),
                HistoryRetention.advance(HistoryDiskState(HistoryCursor(partition)), reduced))))
        }
    }

    private fun assertPeer(peer: CredentialEnvelope, bytes: Map<String, List<Byte>>, requests: Map<String, Long>) {
        assertSame(peer, fixture.ready(b))
        assertEquals(bytes, fixture.bytes(fixture.b))
        assertEquals(requests, fixture.bTransport.counts())
        val persisted = fixture.protectedReadback(fixture.b)
        assertArrayEquals(peer.accessToken.copyBytes(), persisted.accessToken.copyBytes())
        assertArrayEquals(requireNotNull(peer.refreshToken).copyBytes(), requireNotNull(persisted.refreshToken).copyBytes())
    }

    // Intercept only the external UI; the real Compose contract launches and the real Activity
    // registry saves/restores its request codes. Deliver a raw Activity Result, not a Compose callback.
    private fun startPicker(tag: String, action: String): Int {
        val before = outstandingCodes()
        val monitor = Instrumentation.ActivityMonitor(IntentFilter(action).apply {
            addDataType(if (action == Intent.ACTION_CREATE_DOCUMENT) "application/json" else "*/*")
            addCategory(Intent.CATEGORY_OPENABLE)
        }, null, true)
        instrumentation.addMonitor(monitor)
        try {
            compose.onNodeWithTag(tag).performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(10_000) { monitor.hits == 1 }
            return (outstandingCodes() - before).single()
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Suppress("DEPRECATION")
    private fun assertRestoredWithoutCustomNonConfig(expected: Set<Int>) {
        // Configuration relaunch, not OS reclamation: the production picker handoff has only
        // saved state available, and the original request codes must belong to the new registry.
        scenario.onActivity { assertNull(it.lastCustomNonConfigurationInstance) }
        assertEquals(expected, outstandingCodes())
    }

    private fun outstandingCodes(): Set<Int> {
        var codes = emptySet<Int>()
        scenario.onActivity { activity ->
            val state = Bundle()
            activity.activityResultRegistry.onSaveInstanceState(state)
            val registered = requireNotNull(state.getStringArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_KEYS"))
            val requestCodes = requireNotNull(state.getIntegerArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_RCS"))
            val launched = requireNotNull(state.getStringArrayList("KEY_COMPONENT_ACTIVITY_LAUNCHED_KEYS"))
            codes = launched.map { key -> requestCodes[registered.indexOf(key)] }.toSet()
        }
        return codes
    }

    private fun deliver(code: Int, file: File) = scenario.onActivity { activity ->
        assertTrue("Original request code must survive selection/recreation", activity.activityResultRegistry.dispatchResult(
            code, Activity.RESULT_OK, Intent().setData(Uri.fromFile(file))))
    }

    private fun observeImport(outcome: HistoryLifetimeOutcome, receipt: AtomicReference<HistoryImportOutcome>): HistoryLifetimeOutcome {
        if (outcome !is HistoryLifetimeOutcome.Bound) return outcome
        val access = outcome.access
        return HistoryLifetimeOutcome.Bound(object : HistoryRuntimeAccess by access {
            override fun importHistory(text: String, now: Instant) = access.importHistory(text, now).also(receipt::set)
        })
    }
}
