package io.github.leugenea.codexbarmobile

import android.content.ActivityNotFoundException
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.leugenea.codexbarmobile.account.CatalogEntry
import io.github.leugenea.codexbarmobile.history.HistoryAppendOutcome
import io.github.leugenea.codexbarmobile.transport.ReadOperation
import io.github.leugenea.codexbarmobile.transport.TransportResult
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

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

    @Test fun pristineAccountsAndAddBeforeAuthAreDormantAndBackRestoresDashboard() {
        fixture.prepare(0)
        device.apply(false, 1f)
        launch().use { scenario ->
            device.observe(compose, scenario, landscape = false, dark = false, font = 1f)
            click("open-drawer")
            compose.onNodeWithTag("drawer-LOCAL_HISTORY_DETAILS").assertIsDisplayed()
            compose.onNodeWithTag("drawer-CONNECTION_DETAILS").assertIsDisplayed()
            compose.onNodeWithTag("drawer-ACCOUNTS").assertTextEquals("Accounts").performClick()
            compose.onNodeWithText("No saved Codex accounts").assertIsDisplayed()
            compose.onNodeWithTag("connect").assertDoesNotExist()
            assertPlatformScreenshot(compose, "accounts-empty", "route-title")
            compose.onNodeWithTag("accounts-add").assertTextEquals("Add account").assertIsEnabled().performClick()
            compose.onNodeWithTag("add-account-name").assertIsDisplayed()
            compose.onNodeWithTag("add-account-submit").assertIsNotEnabled()
            compose.onNodeWithTag("add-open-browser").assertDoesNotExist()
            pressBack()
            compose.onNodeWithTag("accounts-screen").assertIsDisplayed()
            pressBack()
            compose.onNodeWithTag("dashboard").assertExists()
            compose.onNodeWithTag("account-picker").assertIsNotEnabled()
            assertNull(fixture.catalog.snapshot().selected)
            assertNull(fixture.catalog.snapshot().candidate)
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
            val label = "Codex (Unnamed local account)"
            compose.onNodeWithTag(row(fixture.a)).assertHasClickAction().assertTextEquals(label).assertIsDisplayed()
            val icon = compose.onNodeWithTag("account-row-icon", useUnmergedTree = true).fetchSemanticsNode()
            assertFalse(icon.config.contains(SemanticsProperties.ContentDescription))
            assertTrue(icon.boundsInRoot.right < compose.onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left)
            assertPlatformScreenshot(compose, "accounts-one-unnamed", "route-title")
            openAddressedSettings(compose, fixture.a.storage.id)
            compose.onNodeWithTag("account-name").assertTextEquals("Unnamed local account")
            assertNoReads()
        }
    }

    @Test fun unconfirmedNameDoesNotHideTheSavedAccountOrResolveItThroughSelection() {
        fixture.prepare(bNameAvailable = false)
        launch().use {
            openAccounts(compose)
            compose.onNodeWithTag(row(fixture.b)).assertTextEquals("Codex (Local account · name unavailable)")
                .assertHasClickAction()
            openAddressedSettings(compose, fixture.b.storage.id)
            fixture.phase(fixture.runtime(fixture.b), ConnectionPhase.RESTORED)
            compose.onNodeWithTag("account-name").assertTextEquals("Synthetic B")
            assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
            assertNoReads()
        }
    }

    @Test fun rowsManageExactAliasesButOnlyDropdownSelectsAndRequestsEachPeerOncePerChange() {
        fixture.prepare()
        device.apply(false, 1f)
        launch().use { scenario ->
            fixture.observer() // Keep recreation separate from authorized resume traffic.
            device.observe(compose, scenario, landscape = false, dark = false, font = 1f)
            openAccounts(compose)
            val rowA = compose.onNodeWithTag(row(fixture.a)).assertTextEquals("Codex (Synthetic A)")
            val rowB = compose.onNodeWithTag(row(fixture.b)).assertTextEquals("Codex (Synthetic B)")
            assertTrue(rowA.fetchSemanticsNode().boundsInRoot.bottom <= rowB.fetchSemanticsNode().boundsInRoot.top)
            assertPlatformScreenshot(compose, "accounts-two", "route-title")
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
            // Catalog publication and Compose idleness do not hand input focus back from the editor/IME.
            compose.onNodeWithTag("account-name-input").assertDoesNotExist()
            awaitActivityBackTarget(scenario)
            pressBack()
            waitForTag("accounts-screen")
            rowB.assertIsDisplayed().assertTextEquals("Codex (Alias B)")
            assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
            click("details-back")
            click("account-picker")
            compose.onNodeWithTag(pick(fixture.a)).assertIsSelected()
            compose.onNodeWithTag(pick(fixture.b)).assertIsNotSelected().assertTextEquals("Codex (Alias B)")
            assertPlatformScreenshot(compose, "accounts-dashboard-dropdown", pick(fixture.b))
            assertNoReads()
            click(pick(fixture.b)); awaitSelected(fixture.b)
            click("account-picker")
            compose.onNodeWithTag(pick(fixture.b)).assertIsSelected()
            click(pick(fixture.b)) // Committed row dismisses without another request.
            assertPair(fixture.bTransport, 1L)
            click("account-picker"); click(pick(fixture.a)); awaitSelected(fixture.a)
            click("account-picker"); click(pick(fixture.b)); awaitSelected(fixture.b)
            assertPair(fixture.aTransport, 1L)
            assertPair(fixture.bTransport, 2L)
            openAddressedSettings(compose, fixture.a.storage.id)
            assertEquals(fixture.b.storage.id, fixture.catalog.snapshot().selected)
            scenario.recreate()
            awaitConnectionScreen(compose, b)
            compose.onNodeWithTag("dashboard").assertExists()
            compose.onNodeWithTag("account-picker").assertContentDescriptionEquals("Switch dashboard account · selected: Codex (Alias B)")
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
            var density = 0f
            var usableBottom = 0
            scenario.onActivity {
                val decor = it.window.decorView
                density = it.resources.displayMetrics.density
                val insets = requireNotNull(ViewCompat.getRootWindowInsets(decor))
                    .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                usableBottom = decor.height - insets.bottom
            }
            val footer = compose.onNodeWithTag("accounts-add").assertIsDisplayed().assertHasClickAction()
            val before = footer.fetchSemanticsNode().boundsInRoot
            assertTrue("Effective narrow root", compose.onRoot().fetchSemanticsNode().boundsInRoot.width / density <= 330f)
            assertTrue("Fixed footer inside navigation insets", before.height >= 48 * density && before.bottom <= usableBottom)
            assertPlatformScreenshot(compose, "accounts-long-narrow-dark-large-font", "route-title")
            compose.onNodeWithTag("accounts-list").performScrollToIndex(entries.lastIndex)
            compose.onNodeWithTag(row(entries.last())).assertIsDisplayed().assertHasClickAction()
            assertEquals(before, footer.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
            assertPlatformScreenshot(compose, "accounts-long-scrolled-narrow-dark-large-font", row(entries.last()))
            openAddressedSettings(compose, entries.last().storage.id)
            pressBack()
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
            openAccounts(compose)
            click("accounts-add")
            submit("Abandoned local alias")
            waitForTag("add-open-browser")
            fixture.await("exact candidate poll is held") { fixture.aTransport.liveHeldCall(poll) != null }
            val held = requireNotNull(fixture.aTransport.liveHeldCall(poll))
            pressBack()
            compose.onNodeWithTag("add-account-dialog").assertDoesNotExist()
            fixture.await("dismissed candidate is cancelled and removed") { held.cancelled && fixture.catalog.snapshot().candidate == null }
            assertEquals(listOf(fixture.a.storage.id), fixture.catalog.snapshot().entries.map { it.storage.id })
            assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
            assertEquals(0L, fixture.aTransport.gets.get())
            assertEquals(0L, fixture.bTransport.requests.get())
            assertTrue(enrollments.isEmpty())
            compose.onNodeWithTag("accounts-screen").assertIsDisplayed()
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
            openAccounts(compose)
            click("accounts-add")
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
            compose.onNodeWithTag(row(added)).assertTextEquals("Codex (Synthetic Other Alias)")
            assertEquals(listOf(original, pending.id), fixture.catalog.snapshot().entries.map { it.storage.id })
            assertArrayEquals(fixture.protectedReadback(fixture.a).accessToken.copyBytes(), fixture.protectedReadback(added).accessToken.copyBytes())
            assertEquals(pending.id, fixture.catalog.snapshot().selected)
            assertEquals(mapOf(code to 2L, poll to 2L, exchange to 1L,
                ReadOperation.USAGE.path to 1L, ReadOperation.RESET_INVENTORY.path to 1L), fixture.aTransport.counts())
            assertTrue(fixture.bTransport.counts().isEmpty())
            assertEquals(listOf(BackgroundRefreshTarget(requireNotNull(added.partition))), enrollments.toList())
            click("details-back")
            compose.onNodeWithTag("account-picker").assertContentDescriptionEquals("Switch dashboard account · selected: Codex (Synthetic Other Alias)")
        }
    }

    private fun launch(): ActivityScenario<MainActivity> {
        fixture.enrollment = { target, enabled -> if (enabled) enrollments += target }
        fixture.start()
        fixture.installActivity()
        return ActivityScenario.launch(MainActivity::class.java).also { awaitConnectionScreen(compose, fixture.owner.dashboard().value!!.controller) }
    }

    private fun awaitSelected(entry: CatalogEntry) {
        fixture.await("committed dashboard switch") { fixture.owner.dashboard().value?.id == entry.storage.id }
        val controller = fixture.runtime(entry)
        fixture.phase(controller, ConnectionPhase.OBSERVED)
        val observation = controller.state.value.refresh.usage.success!!.usage
        fixture.await("selected quota reached original history") {
            fixture.appends.any { it.admission.partition == entry.partition && it.result is HistoryAppendOutcome.Stored &&
                (it.admission.event as? io.github.leugenea.codexbarmobile.history.HistoryEvent.Observed)?.usage === observation }
        }
        assertEquals(entry.storage.id, fixture.catalog.snapshot().selected)
        compose.waitForIdle()
    }

    private fun click(tag: String, scroll: Boolean = false) {
        val node = compose.onNodeWithTag(tag)
        if (scroll) node.performScrollTo()
        node.performClick()
    }
    private fun pressBack() {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
    }
    private fun awaitActivityBackTarget(scenario: ActivityScenario<MainActivity>) {
        var focused = false
        var imeVisible: Boolean? = null
        try {
            compose.waitUntil(8_000) {
                scenario.onActivity {
                    val decor = it.window.decorView
                    focused = decor.hasWindowFocus()
                    imeVisible = ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime())
                }
                focused && imeVisible == false
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError("Settings window did not regain Back after rename: focused=$focused, imeVisible=$imeVisible", failure)
        }
    }
    private fun submit(alias: String) {
        compose.onNodeWithTag("add-account-name").performTextReplacement(alias)
        click("add-account-submit")
    }
    private fun waitForTag(tag: String) = compose.waitUntil(8_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
    private fun assertNoReads() {
        assertEquals(0L, fixture.aTransport.requests.get())
        assertEquals(0L, fixture.bTransport.requests.get())
        assertTrue(enrollments.isEmpty())
    }
    private fun assertPair(transport: NavigationTransport, count: Long) = assertEquals(
        mapOf(ReadOperation.USAGE.path to count, ReadOperation.RESET_INVENTORY.path to count), transport.counts())
    private fun row(entry: CatalogEntry) = "account-row-${entry.storage.id}"
    private fun pick(entry: CatalogEntry) = "account-pick-${entry.storage.id}"
}
