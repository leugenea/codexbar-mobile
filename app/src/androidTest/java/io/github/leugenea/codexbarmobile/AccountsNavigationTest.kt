package io.github.leugenea.codexbarmobile

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.os.SystemClock
import android.view.MotionEvent
import android.view.KeyEvent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.leugenea.codexbarmobile.account.AccountCatalog
import io.github.leugenea.codexbarmobile.account.AccountDisplayName
import io.github.leugenea.codexbarmobile.account.AccountType
import io.github.leugenea.codexbarmobile.account.CatalogEntry
import io.github.leugenea.codexbarmobile.account.CatalogFile
import io.github.leugenea.codexbarmobile.account.CatalogSnapshot
import io.github.leugenea.codexbarmobile.account.LegacyAccountSeed
import io.github.leugenea.codexbarmobile.credentials.KeystoreCredentialStore
import io.github.leugenea.codexbarmobile.history.HistoryAppendOutcome
import io.github.leugenea.codexbarmobile.history.HistoryEvent
import io.github.leugenea.codexbarmobile.history.HistoryExport
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceResult
import io.github.leugenea.codexbarmobile.ollama.OllamaConnectResult
import io.github.leugenea.codexbarmobile.ollama.toOllamaKey
import io.github.leugenea.codexbarmobile.transport.ReadOperation
import io.github.leugenea.codexbarmobile.transport.TransportResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class AccountsNavigationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val fixture = AccountSelectionFixture()
    private val device = HistoryAcceptanceSettings()
    private val oldBrowser = MainActivity.browserLauncher
    private val enrollments = CopyOnWriteArrayList<BackgroundRefreshTarget>()

    @After fun cleanup() {
        MainActivity.browserLauncher = oldBrowser
        try { fixture.cleanup() } finally { device.restore() }
    }

    @Test fun capturedDashboardRefreshDoesNotReadOrEnrollAfterSelectingAnotherAccount() {
        fixture.prepare()
        launch().use {
            val a = fixture.runtime(fixture.a)
            val b = fixture.runtime(fixture.b)
            fixture.phase(a, ConnectionPhase.RESTORED)
            val oldRefresh = dashboardRefreshAction()
            assertNoReads()
            assertTrue(enrollments.isEmpty())

            click("account-picker"); click(row(fixture.b)); awaitSelected(fixture.b)
            val targetB = BackgroundRefreshTarget(requireNotNull(fixture.b.partition))
            assertPair(fixture.bTransport, 1L)
            assertEquals(listOf(targetB), enrollments.toList())

            compose.runOnIdle { oldRefresh() }
            fixture.settle(a); fixture.settle(b)
            assertTrue(fixture.aTransport.counts().isEmpty())
            assertPair(fixture.bTransport, 1L)
            assertEquals(listOf(targetB), enrollments.toList())

            val currentRefresh = dashboardRefreshAction()
            fixture.aTransport.advance(1000)
            compose.runOnIdle { assertTrue(currentRefresh()) }
            fixture.phase(b, ConnectionPhase.OBSERVED)
            assertTrue(fixture.aTransport.counts().isEmpty())
            assertPair(fixture.bTransport, 2L)
            assertEquals(listOf(targetB, targetB), enrollments.toList())

            // Exercise the real selected Codex route with a held pull, not the captured action.
            val port = fixture.bTransport
            port.usageBody = NavigationTransport.USAGE.replace("12.375", "77.49")
            port.heldPath = ReadOperation.USAGE.path
            try {
                pullDashboardRefresh(compose)
                awaitNavigation("selected Codex pull reaches only B and shows the shared indicator") {
                    port.liveHeldCall(ReadOperation.USAGE.path) != null &&
                        compose.onAllNodesWithTag("dashboard-refresh-indicator").fetchSemanticsNodes().size == 1
                }
                assertDashboardRefreshIndicator(compose)
                assertDashboardRefreshAction(compose, enabled = false)
                val heldUsage = port.liveHeldCall(ReadOperation.USAGE.path)
                repeat(2) { pullDashboardRefresh(compose) }
                settleConnectionCommands(compose, b, "held selected Codex pull does not enqueue another read")
                assertSame(heldUsage, port.liveHeldCall(ReadOperation.USAGE.path))
                assertEquals(3L, port.counts()[ReadOperation.USAGE.path])
                assertNoOllamaHistoryShortcut(compose)
                compose.onNodeWithTag("dashboard-status").assertDoesNotExist()
                compose.onNodeWithTag("live-five-hour-percent").assertTextEquals("63% used")
                compose.onNodeWithTag("live-weekly-percent").assertTextEquals("88% used")
                assertTrue(fixture.aTransport.counts().isEmpty())
            } finally { port.releaseHeld() }
            awaitNavigation("B completes its pull and clears the shared indicator") {
                !b.state.value.refresh.refreshing &&
                    compose.onAllNodesWithTag("dashboard-refresh-indicator").fetchSemanticsNodes().isEmpty() &&
                    compose.onAllNodes(hasTestTag("live-five-hour-percent") and hasText("77% used")).fetchSemanticsNodes().size == 1
            }
            assertDashboardRefreshAction(compose, enabled = true)
            assertTrue(fixture.aTransport.counts().isEmpty())
            assertPair(port, 3L)
            assertEquals(listOf(targetB, targetB, targetB), enrollments.toList())
        }
    }

    @Test fun usageTilesAndIndicatorFollowThePickerDuringHeldOllamaPull() {
        fixture.prepare(entries = 1)
        val key = requireNotNull("synthetic-usage-tiles-key".toOllamaKey())
        val ollamaReads = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val legacy = OllamaBalance.Legacy(OllamaBalance.Window(BigDecimal("30"), null),
            OllamaBalance.Window(BigDecimal("40"), null), BigDecimal("3.5"))
        val monthly = OllamaBalance.Monthly(BigDecimal("7.25"), BigDecimal("20"), null, null, BigDecimal("11.5"))
        fixture.ollamaRead = { presented ->
            assertArrayEquals(key.copyBytes(), presented.copyBytes())
            val balance = if (ollamaReads.incrementAndGet() == 1) legacy else { release.await(); monthly }
            OllamaBalanceResult.Available(balance)
        }
        val owner = fixture.start()
        val ollama = fixture.receipt("save the synthetic Ollama account") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic Ollama", key))
            fixture.catalog.snapshot().entries.single { it.type == AccountType.OLLAMA_CLOUD }
        }
        fixture.installActivity()
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                awaitNavigation("Ollama Usage has two quota charts and a purchased balance") {
                    compose.onAllNodesWithTag("ollama-current-WEEKLY-plot").fetchSemanticsNodes().size == 1
                }
                assertUsageTileOrder("ollama-current-SESSION-card", "ollama-current-WEEKLY-card", "ollama-purchased-credits")
                compose.onNodeWithTag("ollama-current-SESSION-plot").assertExists()
                compose.onNodeWithTag("ollama-current-SESSION-percent").assertTextEquals("70% used")
                compose.onNodeWithTag("ollama-current-WEEKLY-percent").assertTextEquals("60% used")
                compose.onNodeWithTag("ollama-purchased-balance").assertTextEquals("Balance: 3.5 USD")
                compose.onNodeWithTag("banked-disclosure").assertDoesNotExist()
                assertDashboardRefreshAction(compose, enabled = true)
                assertEquals(1, ollamaReads.get())
                assertNoReads()

                pullDashboardRefresh(compose)
                awaitNavigation("the Ollama manual request is held and its indicator is shown") {
                    ollamaReads.get() == 2 && compose.onAllNodesWithTag("dashboard-refresh-indicator").fetchSemanticsNodes().size == 1
                }
                assertDashboardRefreshIndicator(compose)
                click("account-picker"); click(row(fixture.a)); awaitSelected(fixture.a)
                awaitNavigation("Codex charts replace Ollama while its request is still held") {
                    compose.onAllNodesWithTag("history-chart-five-hour").fetchSemanticsNodes().size == 1 &&
                        compose.onAllNodesWithTag("history-chart-weekly").fetchSemanticsNodes().size == 1
                }
                assertTrue(owner.ollamaUsage.value[ollama.storage]?.refreshing == true)
                assertSelectedCodexTiles()
                assertDashboardRefreshAction(compose, enabled = true)
                assertEquals(2, ollamaReads.get())
                assertPair(fixture.aTransport, 1L)
            } finally {
                release.complete(Unit)
            }
            awaitNavigation("the former selection settles its monthly response") {
                owner.ollamaUsage.value[ollama.storage]?.read?.success?.balance is OllamaBalance.Monthly
            }
            assertSelectedCodexTiles()
            click("account-picker"); click(row(ollama))
            awaitNavigation("only the reselected Ollama account shows its monthly allowance and purchased credits") {
                compose.onAllNodesWithText("Included monthly quota").fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodesWithTag("dashboard-refresh-indicator").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithTag("ollama-purchased-balance").assertTextEquals("Balance: 11.5 USD")
            compose.onNodeWithTag("ollama-current-SESSION-card").assertDoesNotExist()
            compose.onNodeWithTag("ollama-current-WEEKLY-card").assertDoesNotExist()
            compose.onNodeWithTag("banked-disclosure").assertDoesNotExist()
            assertEquals(2, ollamaReads.get())
            assertPair(fixture.aTransport, 1L)
        }
    }

    private fun assertSelectedCodexTiles() {
        assertUsageTileOrder("dashboard-FIVE_HOUR", "dashboard-WEEKLY", "banked-disclosure")
        compose.onNodeWithTag("live-five-hour-percent").assertTextEquals("12% used")
        compose.onAllNodes(hasTestTag("ollama-usage") or hasTestTag("ollama-current-SESSION-card") or
            hasTestTag("ollama-current-WEEKLY-card") or hasTestTag("ollama-purchased-credits")).assertCountEquals(0)
        compose.onNodeWithTag("dashboard-refresh-indicator").assertDoesNotExist()
    }

    private fun assertUsageTileOrder(first: String, second: String, third: String) {
        val positions = listOf(first, second, third).map { compose.onNodeWithTag(it).fetchSemanticsNode().positionInRoot.y }
        assertTrue("Usage tile order: $positions", positions.zipWithNext().all { (above, below) -> above < below })
    }

    private fun dashboardRefreshAction(): () -> Boolean {
        assertDashboardRefreshAction(compose, enabled = true)
        return compose.onNodeWithTag("dashboard-refresh").fetchSemanticsNode()
            .config[SemanticsActions.CustomActions].single().action
    }

    @Test fun restoredLegacyAccountContinuesThroughAddSwitchRenameAndLocalRemoval() {
        val originalRuntime = migrateSeedAndReopenCatalog()
        val legacy = fixture.a
        launch().use { scenario ->
            val restored = fixture.runtime(legacy)
            assertNotSame(originalRuntime, restored)
            fixture.phase(restored, ConnectionPhase.RESTORED)
            fixture.settle(restored)
            assertTokens(legacy, LegacyAccountSeed.ACCESS, LegacyAccountSeed.REFRESH)
            assertNoReads()

            val beforeAdd = fixture.bytes(legacy)
            val added = addSecondAccount(legacy)
            assertEquals(beforeAdd, fixture.bytes(legacy))
            assertEquals(0L, fixture.aTransport.gets.get())

            returnDashboard(compose, fixture.runtime(added))
            click("account-picker"); click(row(legacy)); awaitSelected(legacy)
            assertEquals(legacy.storage.id, CatalogFile(File(fixture.directory, "account-catalog")).read().selected)
            assertLegacyObservationContinued(legacy, restored)

            val beforePeerManagement = fixture.bytes(legacy)
            val peer = fixture.runtime(added)
            openAddressedSettings(compose, added.storage.id)
            click("account-name-edit", scroll = true)
            compose.onNodeWithTag("account-name-input").performTextReplacement("Renamed synthetic B")
            click("account-name-save")
            fixture.receipt("B owner publishes the settled rename", peer) {
                peer.accountName.first { it?.name?.text == "Renamed synthetic B" }
            }
            assertEquals(added.copy(name = "Renamed synthetic B"), fixture.catalog.entry(added.storage.id))
            compose.onNodeWithTag("account-name").assertTextEquals("Renamed synthetic B")
            awaitActivityBackTarget(scenario)
            assertTokens(added, "synthetic-B-access", "synthetic-B-refresh")

            removeAddressed(added)
            assertEquals(legacy.storage.id, fixture.owner.dashboard().value?.id)
            assertEquals(listOf(legacy), fixture.catalog.snapshot().entries)
            assertEquals(beforePeerManagement, fixture.bytes(legacy))
            assertTokens(legacy, LegacyAccountSeed.ACCESS, LegacyAccountSeed.REFRESH)

            removeAddressed(legacy)
            fixture.await("last removal publishes empty selection") { fixture.owner.dashboard().value?.id == null }
            navigateUp(compose)
            compose.onNodeWithText("No saved accounts").assertIsDisplayed()
            compose.onNodeWithTag("accounts-add").assertIsEnabled()
            assertEquals(2L, fixture.aTransport.gets.get())
            assertPair(fixture.bTransport, 1L)
        }
    }

    private fun migrateSeedAndReopenCatalog(): ConnectionController {
        val partition = fixture.prepareLegacy()
        val seed = LegacyAccountSeed.export(fixture.directory, partition)
        val slot = fixture.catalog.snapshot().legacySlot
        val protectedFile = KeystoreCredentialStore.file(fixture.context, slot)
        val ciphertext = protectedFile.readBytes()
        val former = fixture.start()
        val controller = requireNotNull(former.dashboard().value?.controller)
        fixture.phase(controller, ConnectionPhase.RESTORED)
        fixture.a = requireNotNull(fixture.catalog.legacyEntry())
        assertEquals(partition, fixture.a.partition)
        assertEquals(LegacyAccountSeed.NAME, fixture.a.name)
        fixture.await("legacy migration selects the sole saved entry") { former.dashboard().value?.id == fixture.a.storage.id }
        fixture.receipt("drain migrated owner before disk readback", controller) { former.shutdown() }

        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing migrated catalog") })
        val migrated = fixture.catalog.snapshot()
        assertEquals(listOf(fixture.a), migrated.entries)
        assertEquals(fixture.a.storage.id, migrated.selected)
        assertEquals(slot, fixture.a.storage.credentialSlot)
        assertArrayEquals(ciphertext, protectedFile.readBytes())
        assertEquals("Retained records and full continuation", seed, LegacyAccountSeed.export(fixture.directory, partition))
        val document = HistoryExport.decode(seed, partition)
        assertEquals(listOf(2L, 3L), document.entries.map { it.id.ordinal })
        assertEquals(3L, document.state.cursor.lastOrdinal)
        fixture.aTransport.advance(4_000) // The next usage sample follows the seed's last wall-clock observation.
        return controller
    }

    private fun addSecondAccount(legacy: CatalogEntry): CatalogEntry {
        fixture.aTransport.tokenResponse = TransportResult.Response.bounded(200,
            """{"access_token":"synthetic-B-access","refresh_token":"synthetic-B-refresh"}""".toByteArray())
        openAccounts(compose)
        compose.onNodeWithTag(row(legacy)).assertTextEquals("Codex", "${LegacyAccountSeed.NAME}")
        openAddAccount(compose)
        submit("Synthetic B")
        fixture.await("Add B durably commits its own entry and clears the candidate") {
            val snapshot = fixture.catalog.snapshot()
            snapshot.candidate == null && snapshot.entries.map { it.name } == listOf(legacy.name, "Synthetic B")
        }
        val added = fixture.catalog.snapshot().entries.single { it.name == "Synthetic B" }
        fixture.b = added // Fixture cleanup must still know this slot after a failed removal assertion.
        assertNotEquals(legacy.storage.credentialSlot, added.storage.credentialSlot)
        assertNotEquals(legacy.partition, added.partition)
        awaitSelected(added)
        awaitNavigation("Add dialog closes after B's adoption") {
            compose.onAllNodesWithTag("add-account-dialog").fetchSemanticsNodes().isEmpty()
        }
        assertTokens(added, "synthetic-B-access", "synthetic-B-refresh")
        return added
    }

    private fun assertLegacyObservationContinued(entry: CatalogEntry, controller: ConnectionController) {
        val partition = requireNotNull(entry.partition)
        val page = fixture.settledDiskPage(entry)
        assertEquals(listOf(2L, 3L), page.entries.take(2).map { it.id.ordinal })
        val observation = requireNotNull(controller.state.value.refresh.usage.success).usage
        val append = fixture.appends.single { it.admission.partition == partition &&
            (it.admission.event as? HistoryEvent.Observed)?.usage === observation }
        assertTrue(append.result is HistoryAppendOutcome.Stored)
        assertTrue(append.admission.id.ordinal > 3L)
        assertEquals(append.admission.id, page.lastAdmitted)
        assertEquals(append.admission.id, page.entries.last().id)
    }

    private fun removeAddressed(entry: CatalogEntry) {
        val controller = fixture.runtime(entry)
        openAddressedSettings(compose, entry.storage.id)
        click("remove-account", scroll = true)
        click("remove-account-confirm")
        fixture.phase(controller, ConnectionPhase.SIGNED_OUT)
        fixture.assertRemoved(entry)
        awaitNavigation("Removed entry's settings no longer resolves: ${entry.storage.id}") {
            compose.onAllNodesWithTag("account-unavailable").fetchSemanticsNodes().size == 1
        }
    }

    private fun assertTokens(entry: CatalogEntry, access: String, refresh: String) {
        val actual = fixture.protectedReadback(entry)
        assertArrayEquals(access.toByteArray(), actual.accessToken.copyBytes())
        assertArrayEquals(refresh.toByteArray(), requireNotNull(actual.refreshToken).copyBytes())
    }

    private fun awaitNavigation(label: String, predicate: () -> Boolean) {
        try { compose.waitUntil(label, 8_000, condition = predicate) }
        catch (failure: ComposeTimeoutException) {
            throw AssertionError("$label: selected=${fixture.catalog.snapshot().selected}, " +
                "Codex=${fixture.owner.dashboard().value?.controller?.state?.value}, Ollama=${fixture.owner.ollamaUsage.value}", failure)
        }
    }

    @Test fun pristineAccountsAndAddBeforeAuthAreDormantAndBackRestoresDashboard() {
        fixture.prepare(0)
        device.apply(false, 1f)
        launch().use { scenario ->
            device.observe(compose, scenario, landscape = false, dark = false, font = 1f)
            compose.onNodeWithTag("dashboard").assertExists()
            assertAccountPickerAbsent(compose)
            click("open-diagnostics")
            compose.onNodeWithTag("diagnostics-LOCAL_HISTORY_DETAILS").assertIsDisplayed()
            compose.onNodeWithTag("diagnostics-CONNECTION_DETAILS").assertIsDisplayed()
            pressFocusedBack(compose, "diagnostics-menu")
            compose.awaitRoute("diagnostics-menu", false, "Close diagnostics before Add")
            compose.onNodeWithText("No saved accounts").assertIsDisplayed()
            compose.onNodeWithTag("connect").assertDoesNotExist()
            assertPlatformScreenshot(compose, "accounts-empty", "route-title")
            compose.onNodeWithTag("accounts-add").assertTextEquals("Add account").assertIsEnabled().performClick()
            compose.onNodeWithTag("add-account-name").assertIsDisplayed()
            compose.onNodeWithTag("add-account-submit").assertIsNotEnabled()
            compose.onNodeWithTag("add-open-browser").assertDoesNotExist()
            pressFocusedBack(compose, "add-account-dialog")
            compose.awaitRoute("add-account-dialog", false, "Back dismisses Add into empty Usage")
            compose.onNodeWithTag("accounts-add").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("route-title").assertTextEquals("Usage")
            assertAccountPickerAbsent(compose)
            assertNull(fixture.catalog.snapshot().selected)
            assertNull(fixture.catalog.snapshot().candidate)
            assertNoReads()
        }
    }

    @Test fun firstConnectionShowsBackgroundRefreshTipAndDismissalSurvivesAccountChanges() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.getSharedPreferences(BACKGROUND_REFRESH_TIP_PREFS, Context.MODE_PRIVATE)
        val previous = preferences.getBoolean(BACKGROUND_REFRESH_TIP_DISMISSED, false)
        val hadPreference = preferences.contains(BACKGROUND_REFRESH_TIP_DISMISSED)
        val previousLauncher = appDetailsLauncher
        val launches = CopyOnWriteArrayList<Intent>()
        try {
            assertTrue(preferences.edit().remove(BACKGROUND_REFRESH_TIP_DISMISSED).commit())
            appDetailsLauncher = { _, intent ->
                launches += intent
                if (launches.size == 1) throw ActivityNotFoundException("Synthetic unavailable app details")
            }
            fixture.prepare(0)
            device.apply(false, 1f)
            val first = launch().use { scenario ->
                device.observe(compose, scenario, landscape = false, dark = false, font = 1f)
                compose.onNodeWithTag("background-refresh-tip").assertDoesNotExist()
                assertNoReads()
                fixture.aTransport.heldPath = ReadOperation.USAGE.path
                val added = connectForBackgroundRefreshTip("Synthetic A")
                assertEquals(listOf(added), fixture.catalog.snapshot().entries)
                fixture.await("first quota response held") { fixture.aTransport.liveHeldCall(ReadOperation.USAGE.path) != null }
                compose.onNodeWithTag("account-picker").assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                compose.onNodeWithTag("background-refresh-tip").assertIsDisplayed() // Connection, not usage success.
                fixture.aTransport.releaseHeld()
                awaitSelected(added)
                assertTrue("No automatic settings launch", launches.isEmpty())
                val before = fixture.aTransport.counts()
                compose.onNodeWithTag("background-refresh-tip").assertIsDisplayed().assertHasNoClickAction()
                val layout = HistoryAcceptanceCapture(compose).label("background-refresh-tip-copy")
                assertEquals("Android may delay background refresh. If history isn’t updating, check the app’s battery settings.",
                    layout.layoutInput.text.text)
                for ((tag, label) in listOf("background-refresh-open-settings" to "Open settings", "background-refresh-dismiss" to "Got it")) {
                    val node = compose.onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled().assertTextEquals(label).fetchSemanticsNode()
                    assertTrue(node.size.height >= 48 * layout.layoutInput.density.density)
                }
                assertPlatformScreenshot(compose, "background-refresh-tip-portrait-light", "background-refresh-tip-copy")

                click("background-refresh-open-settings")
                compose.onNodeWithTag("background-refresh-directions").assertIsDisplayed()
                    .assertTextEquals("In Android Settings, go to Apps > ${context.getString(R.string.app_name)} > Battery.")
                compose.onNodeWithTag("open-diagnostics").assertIsDisplayed().assertIsEnabled()
                click("background-refresh-open-settings")
                compose.onNodeWithTag("background-refresh-directions").assertDoesNotExist()
                assertEquals(2, launches.size)
                launches.forEach { intent ->
                    assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
                    assertEquals(Uri.fromParts("package", context.packageName, null), intent.data)
                    assertNull(intent.component)
                    assertNull(intent.`package`)
                    assertNull(intent.extras)
                    assertNull(intent.categories)
                    assertEquals(0, intent.flags)
                }
                assertFalse(preferences.contains(BACKGROUND_REFRESH_TIP_DISMISSED))
                assertEquals(before, fixture.aTransport.counts())

                click("background-refresh-dismiss")
                compose.onNodeWithTag("background-refresh-tip").assertDoesNotExist()
                assertTrue(preferences.getBoolean(BACKGROUND_REFRESH_TIP_DISMISSED, false))
                scenario.recreate()
                awaitConnectionScreen(compose, fixture.runtime(added))
                compose.onNodeWithTag("background-refresh-tip").assertDoesNotExist()
                added
            }

            // Same app data; reconstruct the owner as well as closing and relaunching the Activity.
            fixture.installActivity { fixture.start() }
            ActivityScenario.launch(MainActivity::class.java).use {
                val restored = fixture.runtime(first)
                awaitConnectionScreen(compose, restored)
                fixture.phase(restored, ConnectionPhase.RESTORED)
                compose.onNodeWithTag("background-refresh-tip").assertDoesNotExist()
                val second = connectForBackgroundRefreshTip("Synthetic B")
                assertNotEquals(first.storage.id, second.storage.id)
                awaitSelected(second)
                compose.onNodeWithTag("background-refresh-tip").assertDoesNotExist()
                fixture.aTransport.advance(1_000)
                click("account-picker"); click(row(first)); awaitSelected(first)
                compose.onNodeWithTag("background-refresh-tip").assertDoesNotExist()
                assertEquals("Only the two user taps launch settings", 2, launches.size)
            }
        } finally {
            appDetailsLauncher = previousLauncher
            val edit = preferences.edit()
            if (hadPreference) edit.putBoolean(BACKGROUND_REFRESH_TIP_DISMISSED, previous)
            else edit.remove(BACKGROUND_REFRESH_TIP_DISMISSED)
            assertTrue(edit.commit())
        }
    }

    private fun connectForBackgroundRefreshTip(alias: String): CatalogEntry {
        openAddAccount(compose)
        submit(alias)
        fixture.await("confirmed and adopted $alias") {
            val selected = fixture.owner.dashboard().value?.id
            fixture.catalog.snapshot().entries.any { it.name == alias && it.storage.id == selected }
        }
        val entry = fixture.catalog.snapshot().entries.single { it.name == alias }
        awaitNavigation("Add dialog closes after $alias connects") {
            compose.onAllNodesWithTag("add-account-dialog").fetchSemanticsNodes().isEmpty()
        }
        if (compose.hasRoute("accounts-sheet")) {
            compose.onNode(hasTestTag("background-refresh-tip") and hasAnyAncestor(hasTestTag("accounts-sheet")),
                useUnmergedTree = true).assertDoesNotExist()
            dismissAccounts(compose)
        }
        compose.onNodeWithTag("dashboard").assertExists()
        return entry
    }

    @Test fun unavailableCatalogIsNotEmptyAndRecoveryExposesTheConfirmedAccountWithoutReads() {
        fixture.prepare(1)
        val available = AtomicBoolean(false)
        val root = AccountRuntimeOwner(fixture.context, null, fixture.transport, fixture.aTransport.clock, fixture.aTransport::pause,
            openCatalog = { if (available.get()) fixture.catalog else throw IOException("Synthetic unavailable catalog") })
        fixture.installActivity { root }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.awaitRoute("accounts-unavailable", true, "Render catalog unavailable rather than empty")
            compose.onNodeWithTag("accounts-empty").assertDoesNotExist()
            compose.onNodeWithTag("accounts-add").assertDoesNotExist()
            assertAccountPickerAbsent(compose)
            available.set(true)
            assertTrue(fixture.receipt("recover existing catalog via its owner") { root.recoverAddition() })
            compose.awaitRoute("account-picker", true, "Confirmed account becomes selectable after catalog recovery")
            fixture.await("recovered selection adopted") { root.dashboard().value?.id == fixture.a.storage.id }
            compose.onNodeWithTag("accounts-unavailable").assertDoesNotExist()
            openAccounts(compose)
            compose.onNodeWithTag(row(fixture.a)).assertIsSelected()
            assertNoReads()
        }
    }

    @Test fun oneUnnamedAccountKeepsAnAccessibleRowInCatalogOrder() {
        fixture.prepare(1)
        device.apply(false, 1f)
        launch().use { scenario ->
            device.observe(compose, scenario, landscape = false, dark = false, font = 1f)
            val controller = fixture.runtime(fixture.a)
            fixture.phase(controller, ConnectionPhase.RESTORED)
            controller.renameAccount(requireNotNull(controller.accountName.value?.edit), "")
            fixture.await("confirmed unnamed catalog entry") {
                fixture.catalog.snapshots.value.entries.single().let { it.nameAvailable && it.name == null }
            }
            openAccounts(compose)
            val label = "Unnamed local account"
            compose.onNodeWithTag(row(fixture.a)).assertHasClickAction().assertTextEquals("Codex", label).assertIsSelected().assertIsDisplayed()
            compose.onNodeWithTag(gear(fixture.a)).assertContentDescriptionEquals("Settings for Codex ($label)").assertHasClickAction()
            val inRow = hasAnyAncestor(hasTestTag(row(fixture.a)))
            val icon = compose.onNode(hasTestTag("account-row-icon") and inRow, useUnmergedTree = true)
                .assertIsDisplayed().fetchSemanticsNode()
            assertFalse(icon.config.contains(SemanticsProperties.ContentDescription))
            val rowLabel = compose.onNode(hasTestTag("account-row-label") and inRow, useUnmergedTree = true)
                .assertTextEquals(label).assertIsDisplayed().fetchSemanticsNode()
            assertTrue(icon.boundsInRoot.right < rowLabel.boundsInRoot.left)
            assertPlatformScreenshot(compose, "accounts-one-unnamed", "accounts-title")
            openAddressedSettings(compose, fixture.a.storage.id)
            compose.onNodeWithTag("account-name").assertTextEquals("Unnamed local account")
            assertNoReads()
        }
    }

    @Test fun duplicateFallbackLabelsKeepDistinctRowAndGearIdentityAcrossRecreation() {
        fixture.prepare()
        launch().use { scenario ->
            for (entry in listOf(fixture.a, fixture.b)) {
                val controller = fixture.runtime(entry)
                fixture.phase(controller, ConnectionPhase.RESTORED)
                controller.renameAccount(requireNotNull(controller.accountName.value?.edit), "")
                fixture.await("exact name cleared") { fixture.catalog.entry(entry.storage.id)?.name == null }
            }
            scenario.recreate()
            openAccounts(compose)
            val entryB = fixture.b
            for (entry in listOf(fixture.a, entryB)) {
                compose.onNodeWithTag(row(entry)).assertTextEquals("Codex", "Unnamed local account").assertHasClickAction()
                compose.onNodeWithTag(gear(entry)).assertContentDescriptionEquals("Settings for Codex (Unnamed local account)")
                    .assertHasClickAction()
            }
            compose.onNodeWithTag(row(fixture.a)).assertIsSelected()
            compose.onNodeWithTag(row(entryB)).assertIsNotSelected()
            val staleRow = compose.onNodeWithTag(row(entryB)).fetchSemanticsNode().config[DisplayedAccountAction]
            val staleGear = compose.onNodeWithTag(gear(entryB)).fetchSemanticsNode().config[DisplayedAccountAction]
            openAddressedSettings(compose, entryB.storage.id)
            assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
            assertNoReads()
            navigateUp(compose)
            compose.awaitRoute("accounts-sheet", true, "Settings Up restores the duplicate-label sheet")
            compose.runOnIdle { staleRow(); staleGear() }
            compose.onNodeWithTag("accounts-sheet").assertIsDisplayed()
            compose.onNodeWithTag(row(fixture.a)).assertIsSelected()
            assertNoReads()
            click(row(entryB))
            awaitSelected(entryB)
            assertPair(fixture.bTransport, 1L)
        }
    }

    @Test fun scrimAndSwipeDismissTheSheetWithoutRequestingUsage() {
        fixture.prepare(1)
        launch().use {
            openAccounts(compose)
            val sheet = compose.onNodeWithTag("accounts-sheet").assertIsDisplayed().fetchSemanticsNode()
            val view = (sheet.root as ViewRootForTest).view
            val origin = IntArray(2)
            compose.runOnUiThread { view.getLocationOnScreen(origin) }
            val scrimY = origin[1] + sheet.boundsInRoot.top / 2f
            assertTrue("A one-row sheet leaves a tappable scrim", sheet.boundsInRoot.top > 0f)
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, origin[0] + sheet.boundsInRoot.center.x, scrimY, 0)
                try { InstrumentationRegistry.getInstrumentation().sendPointerSync(event) } finally { event.recycle() }
            }
            compose.awaitRoute("accounts-sheet", false, "Scrim tap dismisses Accounts")
            openAccounts(compose)
            compose.onNodeWithTag("accounts-sheet").performTouchInput {
                swipeDown(startY = 2f, endY = bottom - 2f)
            }
            compose.awaitRoute("accounts-sheet", false, "Swipe dismisses Accounts")
            compose.onNodeWithTag("account-picker").assertIsDisplayed()
            assertNoReads()
        }
    }

    @Test fun unconfirmedNameDoesNotHideTheSavedAccountOrResolveItThroughSelection() {
        fixture.prepare(bNameAvailable = false)
        launch().use {
            openAccounts(compose)
            compose.onNodeWithTag(row(fixture.b)).assertTextEquals("Codex", "Local account · name unavailable")
                .assertHasClickAction()
            openAddressedSettings(compose, fixture.b.storage.id)
            fixture.phase(fixture.runtime(fixture.b), ConnectionPhase.RESTORED)
            compose.onNodeWithTag("account-name").assertTextEquals("Synthetic B")
            assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
            assertNoReads()
        }
    }

    @Test fun gearManagesExactAliasAndOnlyRowSelectionRequestsEachPeerOncePerChange() {
        fixture.prepare()
        device.apply(false, 1f)
        launch().use { scenario ->
            fixture.observer() // Keep recreation separate from authorized resume traffic.
            device.observe(compose, scenario, landscape = false, dark = false, font = 1f)
            openAccounts(compose)
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
            val rowA = compose.onNodeWithTag(row(fixture.a)).assertTextEquals("Codex", "Synthetic A")
            val rowB = compose.onNodeWithTag(row(fixture.b)).assertTextEquals("Codex", "Synthetic B")
            assertTrue(rowA.fetchSemanticsNode().boundsInRoot.bottom <= rowB.fetchSemanticsNode().boundsInRoot.top)
            assertPlatformScreenshot(compose, "accounts-two", "accounts-title")
            openAddressedSettings(compose, fixture.b.storage.id)
            val focusedGear = hasTestTag(gear(fixture.b)) and hasAnyAncestor(hasTestTag("accounts-sheet")) and isFocused()
            // Exercise system Back before the editor can give the IME first refusal.
            pressFocusedBack(compose, "settings-address-${fixture.b.storage.id}")
            compose.awaitRoute("accounts-sheet", true, "Settings Back returns to Accounts before editing")
            awaitNavigation("Settings Back restores keyboard focus to B's gear") {
                compose.onAllNodes(focusedGear).fetchSemanticsNodes().size == 1
            }
            openAddressedSettings(compose, fixture.b.storage.id)
            val b = fixture.runtime(fixture.b)
            fixture.phase(b, ConnectionPhase.RESTORED)
            click("account-name-edit", scroll = true)
            compose.onNodeWithTag("account-name-input").performTextReplacement("Alias B")
            click("account-name-save")
            fixture.await("exact B rename") {
                fixture.catalog.snapshots.value.entries.single { it.storage.id == fixture.b.storage.id }.name == "Alias B"
            }
            assertEquals(fixture.a.name, fixture.catalog.snapshots.value.entries.first().name)
            compose.onNodeWithTag("account-name-input").assertDoesNotExist()
            navigateUp(compose)
            compose.awaitRoute("accounts-sheet", true, "Settings Up returns to Accounts after rename")
            rowB.assertIsDisplayed().assertTextEquals("Codex", "Alias B")
            awaitNavigation("Settings Up restores keyboard focus to B's gear") {
                compose.onAllNodes(focusedGear).fetchSemanticsNodes().size == 1
            }
            assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
            dismissAccounts(compose)
            awaitNavigation("Sheet Back restores keyboard focus to the Usage selector") {
                compose.onAllNodes(hasTestTag("account-picker") and isFocused()).fetchSemanticsNodes().size == 1
            }
            assertPlatformScreenshot(compose, "accounts-dashboard-picker-closed", "account-picker")
            click("account-picker")
            compose.onNodeWithTag(row(fixture.a)).assertIsSelected()
            compose.onNodeWithTag(row(fixture.b)).assertIsNotSelected().assertTextEquals("Codex", "Alias B")
            assertPlatformScreenshot(compose, "accounts-dashboard-sheet", row(fixture.b))
            assertNoReads()
            click(row(fixture.b)); awaitSelected(fixture.b)
            click("account-picker")
            compose.onNodeWithTag(row(fixture.b)).assertIsSelected()
            click(row(fixture.b)) // Committed row dismisses without another request.
            assertPair(fixture.bTransport, 1L)
            click("account-picker"); click(row(fixture.a)); awaitSelected(fixture.a)
            click("account-picker"); click(row(fixture.b)); awaitSelected(fixture.b)
            assertPair(fixture.aTransport, 1L)
            assertPair(fixture.bTransport, 2L)
            openAddressedSettings(compose, fixture.a.storage.id)
            assertEquals(fixture.b.storage.id, fixture.catalog.snapshot().selected)
            scenario.recreate()
            awaitConnectionScreen(compose, b)
            compose.onNodeWithTag("dashboard").assertExists()
            compose.onNodeWithTag("account-picker").assertContentDescriptionEquals("Open Accounts · selected: Codex (Alias B)")
            assertPair(fixture.aTransport, 1L)
            assertPair(fixture.bTransport, 2L)
        }
    }

    @Test fun longAccountsListScrollsWithoutMovingItsLargeFontFooterInsideInsets() {
        fixture.prepare()
        for (index in 3..17) fixture.seedAddressed("Long local name $index for the same synthetic Codex service")
        val entries = fixture.catalog.snapshot().entries
        assertTrue(fixture.catalog.select(fixture.a.storage.id)) // Passive initial state; not a quota command.
        device.narrowPhone()
        device.apply(true, 2f)
        launch().use { scenario ->
            device.observe(compose, scenario, landscape = false, dark = true, font = 2f)
            openAccounts(compose)
            val footer = compose.onNodeWithTag("accounts-add").assertIsDisplayed().assertHasClickAction()
            val before = footer.fetchSemanticsNode().boundsInRoot
            val window = (compose.onNodeWithTag("accounts-sheet").fetchSemanticsNode().root as ViewRootForTest).view
            compose.runOnUiThread {
                val density = window.resources.displayMetrics.density
                val insets = requireNotNull(ViewCompat.getRootWindowInsets(window))
                    .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                assertEquals("Effective narrow sheet", 320f, window.width / density, 3f)
                assertTrue("Fixed footer inside navigation insets", before.height >= 48 * density && before.bottom <= window.height - insets.bottom)
            }
            assertPlatformScreenshot(compose, "accounts-long-narrow-dark-large-font", "accounts-title")
            compose.onNodeWithTag("accounts-list").performScrollToIndex(entries.lastIndex)
            compose.onNodeWithTag(row(entries.last())).assertIsDisplayed().assertHasClickAction()
            assertEquals(before, footer.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
            assertPlatformScreenshot(compose, "accounts-long-scrolled-narrow-dark-large-font", row(entries.last()))
            openAddressedSettings(compose, entries.last().storage.id)
            pressFocusedBack(compose, "route-title")
            compose.awaitRoute("accounts-sheet", true, "Settings Back restores scrolled Accounts sheet")
            compose.onNodeWithTag(row(entries.last())).assertIsDisplayed()
            assertEquals(before, footer.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
            assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
            assertNoReads()
        }
    }

    @Test fun leavingDeviceSignInCancelsThatCandidateWithoutEnrollingOrChangingSelection() {
        fixture.prepare(1)
        val poll = "/api/accounts/deviceauth/token"
        fixture.aTransport.heldPath = poll
        launch().use {
            openAddAccount(compose)
            // Use the alias field's accessibility edit without performTextReplacement's focus request.
            // This test needs Back to dismiss the dialog, not to interact with a keyboard.
            val alias = AnnotatedString("Abandoned local alias")
            val name = compose.onNodeWithTag("add-account-name").assertIsNotFocused()
            name.performSemanticsAction(SemanticsActions.SetText) { assertTrue(it(alias)) }
            name.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, alias)).assertIsNotFocused()
            click("add-account-submit")
            compose.waitUntil("Device sign-in offers the browser", 8_000) {
                compose.onAllNodesWithTag("add-open-browser").fetchSemanticsNodes().size == 1
            }
            fixture.await("exact candidate poll is held") { fixture.aTransport.liveHeldCall(poll) != null }
            val held = requireNotNull(fixture.aTransport.liveHeldCall(poll))
            pressFocusedBack(compose, "add-account-dialog")
            compose.waitUntil("Back dismisses the device sign-in dialog", 8_000) {
                compose.onAllNodesWithTag("add-account-dialog").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithTag("add-account-dialog").assertDoesNotExist()
            fixture.await("dismissed candidate is cancelled and removed") { held.cancelled && fixture.catalog.snapshot().candidate == null }
            assertEquals(listOf(fixture.a.storage.id), fixture.catalog.snapshot().entries.map { it.storage.id })
            assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
            assertEquals(0L, fixture.aTransport.gets.get())
            assertEquals(0L, fixture.bTransport.requests.get())
            assertTrue(enrollments.isEmpty())
            compose.onNodeWithTag("accounts-sheet").assertIsDisplayed()
        }
    }

    @Test fun rejectedAddKeepsSelectionAndSuccessfulAddReattachesAndActivatesDurableAliasExactlyOnce() {
        fixture.prepare(1)
        val poll = "/api/accounts/deviceauth/token"
        val code = "/api/accounts/deviceauth/usercode"
        val exchange = "/oauth/token"
        fixture.aTransport.tokenResponse = TransportResult.Response.bounded(200,
            """{"access_token":"synthetic-A-access","refresh_token":"synthetic-A-refresh"}""".toByteArray())
        fixture.aTransport.heldPath = poll
        launch().use { scenario ->
            val original = fixture.a.storage.id
            openAddAccount(compose)
            submit("Synthetic A")
            waitForTag("add-account-error")
            assertEquals(original, fixture.catalog.snapshot().selected)
            assertNoReads()
            submit("Synthetic Other Alias")
            waitForTag("add-open-browser")
            fixture.await("first candidate poll is held") { fixture.aTransport.liveHeldCall(poll) != null }
            MainActivity.browserLauncher = { _, _ -> throw ActivityNotFoundException("Synthetic rejection") }
            click("add-open-browser")
            waitForTag("add-account-error")
            assertEquals(listOf(original), fixture.catalog.snapshot().entries.map { it.storage.id })
            assertNull(fixture.catalog.snapshot().candidate)
            assertEquals(mapOf(code to 1L, poll to 1L), fixture.aTransport.counts())
            assertTrue(enrollments.isEmpty())

            submit("Synthetic Other Alias")
            waitForTag("add-open-browser")
            fixture.await("successor candidate poll is held") { fixture.aTransport.liveHeldCall(poll) != null }
            val pending = requireNotNull(fixture.catalog.snapshot().candidate)
            scenario.recreate()
            waitForTag("add-open-browser")
            compose.onNodeWithTag("add-account-name").assertDoesNotExist()
            assertEquals(pending, fixture.catalog.snapshot().candidate)
            assertEquals(mapOf(code to 2L, poll to 2L), fixture.aTransport.counts())
            fixture.aTransport.releaseHeld()
            fixture.await("addition adopts its original address") { fixture.owner.dashboard().value?.id == pending.id }
            val added = fixture.catalog.snapshot().entries.single { it.storage.id == pending.id }
            awaitSelected(added)
            compose.awaitRoute("accounts-sheet", true, "Recreated Add restores its originating sheet on success")
            compose.onNodeWithTag(row(added)).assertTextEquals("Codex", "Synthetic Other Alias")
            assertEquals(listOf(original, pending.id), fixture.catalog.snapshot().entries.map { it.storage.id })
            assertArrayEquals(fixture.protectedReadback(fixture.a).accessToken.copyBytes(), fixture.protectedReadback(added).accessToken.copyBytes())
            assertEquals(pending.id, fixture.catalog.snapshot().selected)
            assertEquals(mapOf(code to 2L, poll to 2L, exchange to 1L,
                ReadOperation.USAGE.path to 1L, ReadOperation.RESET_INVENTORY.path to 1L), fixture.aTransport.counts())
            assertTrue(fixture.bTransport.counts().isEmpty())
            assertEquals(listOf(BackgroundRefreshTarget(requireNotNull(added.partition))), enrollments.toList())
            dismissAccounts(compose)
            compose.onNodeWithTag("account-picker").assertContentDescriptionEquals("Open Accounts · selected: Codex (Synthetic Other Alias)")
        }
    }

    @Test fun failedAddConfirmationReopensTheSameCandidateFromANewActivityWithoutSigningInAgain() {
        fixture.prepare(1)
        val blocked = AtomicBoolean()
        val failedSyncs = AtomicInteger()
        val replacements = AtomicInteger()
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") },
            beforeRename = { replacements.incrementAndGet() }, beforeDirectorySync = {
                if (blocked.get()) {
                    failedSyncs.incrementAndGet()
                    throw IOException("Synthetic Add replacement not synced")
                }
            })
        val raw = CatalogFile(File(fixture.directory, "account-catalog"))
        val exchange = CodexAdditionFixture.EXCHANGE
        val authOnly = mapOf("/api/accounts/deviceauth/usercode" to 1L, CodexAdditionFixture.POLL to 1L, exchange to 1L)
        val atFirstUsage = CompletableDeferred<CatalogSnapshot>()
        fixture.aTransport.usageAdmission = { atFirstUsage.complete(fixture.catalog.snapshots.value) }
        fixture.aTransport.heldPath = exchange
        val original = fixture.a
        val candidate = launch().use {
            openAddAccount(compose)
            submit("Synthetic awaiting confirmation")
            fixture.await("exact candidate reached token exchange") { fixture.aTransport.liveHeldCall(exchange) != null }
            val reserved = requireNotNull(fixture.catalog.snapshots.value.candidate)
            assertEquals(1, replacements.get()) // Reservation only.
            blocked.set(true)
            fixture.aTransport.releaseHeld()
            waitForTag("add-account-retry")
            assertEquals(reserved.id, raw.read().selected) // Raw replacement, without confirming durability.
            val initialFailures = failedSyncs.get()
            assertTrue(initialFailures >= 2)
            click("add-account-retry")
            fixture.await("explicit retry reached the still-failing directory barrier") { failedSyncs.get() > initialFailures }
            compose.onNodeWithTag("add-account-retry").assertIsDisplayed()
            compose.onNodeWithTag("add-account-cancel").assertTextEquals("Close").performClick()
            compose.onNodeWithTag("add-account-dialog").assertDoesNotExist()
            dismissAccounts(compose)
            compose.onNodeWithTag("dashboard").assertExists()
            assertEquals(reserved, fixture.catalog.snapshots.value.candidate)
            assertEquals(listOf(original), fixture.catalog.snapshots.value.entries)
            assertEquals(original.storage.id, fixture.owner.dashboard().value?.id)
            assertNull(fixture.owner.runtime(reserved.id))
            assertEquals(authOnly, fixture.aTransport.counts())
            assertTrue(enrollments.isEmpty())
            reserved
        }

        // A fresh Activity has neither the previous ViewModel nor its dialog state.
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitConnectionScreen(compose, fixture.runtime(original))
            openAddAccount(compose)
            waitForTag("add-account-retry")
            compose.onNodeWithTag("add-account-name").assertDoesNotExist()
            compose.onNodeWithTag("add-open-browser").assertDoesNotExist()
            assertEquals(candidate, fixture.catalog.snapshots.value.candidate)
            assertEquals(authOnly, fixture.aTransport.counts())
            blocked.set(false)
            click("add-account-retry")
            val admitted = fixture.receipt("first Usage saw confirmed selection") { atFirstUsage.await() }
            val added = admitted.entries.single { it.storage == candidate }
            awaitSelected(added)
            compose.waitUntil(8_000) { compose.onAllNodesWithTag("add-account-dialog").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag(row(added)).assertTextEquals("Codex", "Synthetic awaiting confirmation")
            assertEquals(candidate.id, admitted.selected)
            assertEquals(listOf(original, added), admitted.entries)
            assertNull(admitted.candidate)
            assertEquals(admitted, raw.read())
            assertEquals(2, replacements.get()) // One reservation, one selection; retries only confirm.
            assertEquals(authOnly + mapOf(ReadOperation.USAGE.path to 1L, ReadOperation.RESET_INVENTORY.path to 1L), fixture.aTransport.counts())
            assertTrue(fixture.bTransport.counts().isEmpty())
            assertEquals(listOf(BackgroundRefreshTarget(requireNotNull(added.partition))), enrollments.toList())
        }
    }

    @Test fun publishedRecoveredAddOpensExactSettingsBeforeOwnerAdoptionAndResolvesInPlace() {
        recoveredAddSettings(leaveBeforeAdoption = false)
    }

    @Test fun abandonedRecoveredAddSettingsCannotTakeOverAnotherAccountRoute() {
        recoveredAddSettings(leaveBeforeAdoption = true)
    }

    private fun recoveredAddSettings(leaveBeforeAdoption: Boolean) {
        fixture.prepare(1)
        val failSync = AtomicBoolean()
        val replacements = AtomicInteger()
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") },
            beforeRename = { replacements.incrementAndGet() }, beforeDirectorySync = {
                if (failSync.get()) throw IOException("Synthetic Add replacement not synced")
            })
        val exchange = CodexAdditionFixture.EXCHANGE
        val authOnly = mapOf("/api/accounts/deviceauth/usercode" to 1L, CodexAdditionFixture.POLL to 1L, exchange to 1L)
        val original = fixture.a
        val alias = "Synthetic confirmed before adoption"
        fixture.aTransport.heldPath = exchange
        val watcherEntered = CompletableDeferred<Unit>()
        val resumeWatcher = CompletableDeferred<Unit>()
        fixture.beforeSelectionWatchDisplay = {
            watcherEntered.complete(Unit)
            resumeWatcher.await()
        }
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            scenario = launch()
            fixture.receipt("selection watcher reached its hold before recovering the Add") { watcherEntered.await() }
            openAccounts(compose)
            val handle = requireNotNull(fixture.receipt("reserve exact Add") { fixture.owner.beginAddition(alias, AccountType.CODEX) })
            fixture.await("exact candidate reached token exchange") { fixture.aTransport.liveHeldCall(exchange) != null }
            val candidate = requireNotNull(fixture.catalog.snapshots.value.candidate)
            failSync.set(true)
            fixture.aTransport.releaseHeld()
            fixture.await("original Add is waiting for durability") { handle.durabilityPending.value }
            val raw = CatalogFile(File(fixture.directory, "account-catalog"))
            assertEquals(candidate.id, raw.read().selected)
            assertEquals(listOf(original), fixture.catalog.snapshots.value.entries)
            compose.onNodeWithTag("account-row-${candidate.id}").assertDoesNotExist()
            assertNull(fixture.receipt("private candidate has no settings") { fixture.owner.settings(candidate.id) })
            assertEquals(authOnly, fixture.aTransport.counts())
            assertTrue(enrollments.isEmpty())

            val peerName = requireNotNull(AccountDisplayName.from(requireNotNull(original.name)))
            failSync.set(false)
            // The real same-name peer rename confirms the installed Add and finishes both
            // of its writes before the test drives UI. Only the watcher is suspended.
            fixture.receipt("confirm the installed Add with the peer rename") {
                withContext(Dispatchers.IO) {
                    assertTrue(fixture.catalog.reserveRename(original.storage.id, peerName))
                    fixture.catalog.finishRename(original.storage.id)
                }
            }
            val snapshot = fixture.catalog.snapshots.value
            val added = snapshot.entries.single { it.storage == candidate }
            assertEquals(candidate.id, snapshot.selected)
            assertNull(snapshot.candidate)
            assertSame(handle, fixture.owner.additionAwaitingDurability())
            assertEquals(original.storage.id, fixture.owner.dashboard().value?.id)
            assertNull(fixture.owner.runtime(candidate.id))

            awaitNavigation("Recovered Add row is displayed before adoption: ${candidate.id}") {
                compose.onNodeWithTag(row(added)).isDisplayed()
            }
            click(gear(added))
            awaitNavigation("Recovered Add Settings is displayed as resolving before adoption: ${candidate.id}") {
                compose.onNodeWithTag("account-settings-resolving").isDisplayed()
            }
            compose.onNodeWithTag("account-unavailable").assertDoesNotExist()
            compose.onNodeWithTag("settings-address-${original.storage.id}").assertDoesNotExist()
            compose.onNodeWithTag("account-settings").assertDoesNotExist()
            if (leaveBeforeAdoption) {
                click("details-back")
                compose.onNodeWithTag("accounts-sheet").assertIsDisplayed()
                click(gear(original))
                awaitNavigation("Original Settings is displayed while Add adoption is still held: ${original.storage.id}") {
                    compose.onNodeWithTag("settings-address-${original.storage.id}").isDisplayed()
                }
            }
            assertEquals(authOnly, fixture.aTransport.counts())
            assertTrue(enrollments.isEmpty())

            resumeWatcher.complete(Unit)
            assertEquals(AdditionResult.Added(candidate.id), fixture.receipt("original Add adopted") { handle.result() })
            awaitSelected(added)
            val settingsId = if (leaveBeforeAdoption) original.storage.id else candidate.id
            val otherId = if (leaveBeforeAdoption) candidate.id else original.storage.id
            waitForTag("settings-address-$settingsId") // No navigation after adoption.
            compose.onNodeWithTag("settings-address-$otherId").assertDoesNotExist()
            compose.onNodeWithTag("account-name-edit").assertIsEnabled()
            compose.onNodeWithTag("account-unavailable").assertDoesNotExist()
            val resolved = fixture.receipt("settings bound to exact adopted runtime") { fixture.owner.settings(candidate.id) }
            assertSame(fixture.owner.dashboard().value?.controller, resolved?.controller)
            assertEquals(listOf(original, added), fixture.catalog.snapshots.value.entries)
            assertEquals(candidate.id, fixture.catalog.snapshots.value.selected)
            assertEquals(4, replacements.get()) // One Add reservation + admission, one peer rename reservation + settlement.
            assertEquals(authOnly + mapOf(ReadOperation.USAGE.path to 1L, ReadOperation.RESET_INVENTORY.path to 1L), fixture.aTransport.counts())
            assertTrue(fixture.bTransport.counts().isEmpty())
            assertEquals(listOf(BackgroundRefreshTarget(requireNotNull(added.partition))), enrollments.toList())
        } finally {
            resumeWatcher.complete(Unit)
            scenario?.close()
        }
    }

    private fun launch(): ActivityScenario<MainActivity> {
        fixture.enrollment = { target, enabled -> if (enabled) enrollments += target }
        fixture.start()
        fixture.installActivity()
        return ActivityScenario.launch(MainActivity::class.java).also {
            awaitConnectionScreen(compose, requireNotNull(fixture.owner.dashboard().value?.controller))
        }
    }

    private fun awaitSelected(entry: CatalogEntry) {
        fixture.await("committed dashboard switch") { fixture.owner.dashboard().value?.id == entry.storage.id }
        val controller = fixture.runtime(entry)
        fixture.phase(controller, ConnectionPhase.OBSERVED)
        val observation = controller.state.value.refresh.usage.success!!.usage
        fixture.await("selected quota reached original history") {
            fixture.appends.any { it.admission.partition == entry.partition && it.result is HistoryAppendOutcome.Stored &&
                (it.admission.event as? HistoryEvent.Observed)?.usage === observation }
        }
        assertEquals(entry.storage.id, fixture.catalog.snapshot().selected)
        compose.waitForIdle()
    }

    private fun click(tag: String, scroll: Boolean = false) {
        val node = compose.onNodeWithTag(tag)
        if (scroll) node.performScrollTo()
        node.performClick()
    }
    private fun awaitActivityBackTarget(scenario: ActivityScenario<MainActivity>) {
        var focused = false
        var imeVisible: Boolean? = null
        try {
            compose.waitUntil("Settings Activity window ready for Back", 8_000) {
                scenario.onActivity {
                    val decor = it.window.decorView
                    focused = decor.hasWindowFocus()
                    imeVisible = ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime())
                }
                focused && imeVisible == false
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError("Activity window is not ready for Back: focused=$focused, imeVisible=$imeVisible", failure)
        }
    }
    private fun submit(alias: String) {
        compose.onNodeWithTag("add-account-name").performTextReplacement(alias)
        click("add-account-submit")
    }
    private fun waitForTag(tag: String) = compose.awaitRoute(tag, true, "Accounts navigation reaches $tag")
    private fun assertNoReads() {
        assertEquals(0L, fixture.aTransport.requests.get())
        assertEquals(0L, fixture.bTransport.requests.get())
        assertTrue(enrollments.isEmpty())
    }
    private fun assertPair(transport: NavigationTransport, count: Long) = assertEquals(
        mapOf(ReadOperation.USAGE.path to count, ReadOperation.RESET_INVENTORY.path to count), transport.counts())
    private fun row(entry: CatalogEntry) = "account-row-${entry.storage.id}"
    private fun gear(entry: CatalogEntry) = "account-gear-${entry.storage.id}"
}
