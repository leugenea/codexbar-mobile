package io.github.leugenea.codexbarmobile

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.LocaleList
import android.os.Parcel
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.github.leugenea.codexbarmobile.account.*
import io.github.leugenea.codexbarmobile.history.HistoryImportOutcome
import io.github.leugenea.codexbarmobile.history.PlotPosition
import io.github.leugenea.codexbarmobile.history.PlotRenderDetail
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceClient
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceResult
import io.github.leugenea.codexbarmobile.ollama.OllamaConnectResult
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryDocument
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryRead
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryStore
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryWrite
import io.github.leugenea.codexbarmobile.ollama.OllamaKeySlot
import io.github.leugenea.codexbarmobile.ollama.OllamaObservation
import io.github.leugenea.codexbarmobile.ollama.OllamaRecoveryResult
import io.github.leugenea.codexbarmobile.transport.RetryAfter
import io.github.leugenea.codexbarmobile.ollama.toOllamaKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.security.KeyStore
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class OllamaAccountFlowTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val fixture = AccountSelectionFixture()
    private val requests = CopyOnWriteArrayList<Int>()
    @Volatile private var reply = Reply(200, LEGACY)
    @Volatile private var accountReplies = emptyMap<Int, Reply>()
    private val client = OllamaBalanceClient("0.1.0") { http, request ->
        check(request.url.toString() == "https://ollama.com/api/balance" && request.method == "GET")
        val account = when (request.header("Authorization")) {
            "Bearer $FIRST" -> 1
            "Bearer $SECOND" -> 2
            "Bearer $REPLACEMENT" -> 3
            else -> error("Unexpected synthetic authorization")
        }
        requests += account
        val scripted = accountReplies[account] ?: reply
        object : Call by http.newCall(request) {
            override fun enqueue(responseCallback: Callback) {
                responseCallback.onResponse(this, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(scripted.status).message("Fixture").body(scripted.body.toResponseBody()).build())
            }
        }
    }

    @After fun cleanup() = fixture.cleanup()

    @Test fun pickerAppearsAfterFirstOllamaSaveAndDisappearsAfterLastRemoval() {
        fixture.prepare(entries = 0)
        fixture.ollamaRead = client::await
        fixture.start()
        fixture.installActivity()
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitEmptyDashboardPicker("pristine dashboard")
            openAddAccount(compose)
            click("add-type-ollama")
            compose.onNodeWithTag("add-account-name").performTextReplacement("Synthetic first")
            submit(FIRST)
            awaitTag("ollama-usage")
            val saved = currentOllama()
            assertEquals("First successful save commits exactly one account", listOf(saved), fixture.catalog.snapshots.value.entries)
            compose.onNodeWithTag("account-picker").assertIsDisplayed().assertIsEnabled().performClick()
            awaitTag("accounts-sheet")
            compose.onNodeWithTag("account-row-${saved.storage.id}").assertIsDisplayed().assertIsSelected().performClick()
            awaitUi("close the sole-account sheet") {
                compose.onAllNodesWithTag("accounts-sheet").fetchSemanticsNodes().isEmpty()
            }

            openAddressedSettings(compose, saved.storage.id)
            click("remove-account")
            click("remove-account-confirm")
            awaitUi("last removal publishes an empty catalog and returns to Usage") {
                fixture.catalog.snapshots.value.entries.isEmpty() &&
                    compose.onAllNodesWithText(fixture.context.getString(R.string.accounts_empty)).fetchSemanticsNodes().size == 1
            }
            awaitEmptyDashboardPicker("dashboard after last removal")
            openAddAccount(compose)
            awaitTag("add-account-dialog")
        }
    }

    private fun awaitEmptyDashboardPicker(step: String) {
        val title = fixture.context.getString(R.string.dashboard_title)
        awaitUi(step) {
            compose.onAllNodes(hasTestTag("route-title") and hasText(title)).fetchSemanticsNodes().size == 1
        }
        assertAccountPickerAbsent(compose)
    }

    @Test fun coldActivityReadsOnlySelectedSavedOllamaAndPublishesLiveBalance() {
        fixture.prepare(entries = 1)
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val first = fixture.receipt("save two keys and durably select the first") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            val selected = currentOllama()
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic peer", key(SECOND)))
            assertTrue(owner.select(selected.storage.id))
            selected
        }
        reopen()
        val peer = fixture.catalog.snapshot().entries.single { it.type == AccountType.OLLAMA_CLOUD && it != first }
        assertEquals("Before START, restoration and display are dormant", listOf(1, 2), requests.toList())
        accountReplies = mapOf(1 to Reply(200, MONTHLY), 2 to Reply(503))
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitUi("selected cold balance is rendered") {
                compose.onAllNodesWithText("Balance: 7.25 USD").fetchSemanticsNodes().size == 1
            }
            assertEquals("Cold START must fetch only the selected account's endpoint", listOf(1, 2, 1), requests.toList())
            assertEquals(first.storage.id, fixture.catalog.snapshot().selected)
            assertEquals(OllamaHistoryWrite.STORED, fixture.owner.ollamaUsage.value[first.storage]?.read?.success?.historyWrite)
            assertEquals(1, history(first.storage).size)
            assertTrue(history(peer.storage).isEmpty())
            assertEquals("The mixed-account launch must not activate Codex", emptyMap<String, Long>(), fixture.aTransport.counts())
        }
    }

    @Test fun failedVerificationPreservesCodexThenExplicitConnectSwitchRelaunchRefreshAndRemove() {
        fixture.prepare(entries = 1)
        fixture.ollamaRead = client::await
        fixture.start()
        fixture.installActivity()
        val second = ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fixture.phase(fixture.runtime(fixture.a), ConnectionPhase.RESTORED)
            fixture.settle(fixture.runtime(fixture.a))
            val codexBefore = fixture.bytes(fixture.a)
            openAddAccount(compose)
            click("add-type-ollama")
            val name = "Synthetic Ollama"
            compose.onNodeWithTag("add-account-name").performTextReplacement(name)
            enterKey(FIRST)
            val field = compose.onNodeWithTag("ollama-key").fetchSemanticsNode().config
            assertTrue("Key field exposes password semantics", field.contains(SemanticsProperties.Password))
            assertFalse("Displayed text does not contain the fixture bearer", field[SemanticsProperties.EditableText].text.contains(FIRST))
            assertTrue("Raw input semantics must be blank", field[SemanticsProperties.InputText].text.isEmpty())
            assertTrue("Autofill cannot save the draft", field[SemanticsProperties.FillableData].textValue.isNullOrEmpty())
            scenario.recreate()
            openAddAccount(compose)
            click("add-type-ollama")
            compose.onNodeWithTag("add-account-name").performTextReplacement(name)
            compose.onNodeWithTag("add-account-submit").assertIsNotEnabled()
            assertTrue(requests.isEmpty())

            val rejected = listOf(Reply(401) to R.string.ollama_invalid_key, Reply(429) to R.string.ollama_rate_limited,
                Reply(503) to R.string.ollama_read_failed, Reply(200, "{}") to R.string.ollama_balance_unavailable)
            rejected.forEachIndexed { index, (response, error) ->
                reply = response
                enterKey(FIRST)
                click("add-account-submit")
                awaitTag("add-account-error")
                compose.onNodeWithTag("add-account-error").assertTextEquals(fixture.context.getString(error))
                compose.onNodeWithTag("add-account-submit").assertIsNotEnabled()
                assertEquals(index + 1, requests.size)
                assertEquals(listOf(fixture.a), fixture.catalog.snapshot().entries)
                assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
                assertNull(fixture.catalog.snapshot().candidate)
                assertFalse(File(fixture.directory, "ollama-credentials").exists())
            }
            assertTrue(codexBefore == fixture.bytes(fixture.a))
            assertEquals(0L, fixture.aTransport.requests.get())

            reply = Reply(200, LEGACY)
            submit(FIRST)
            awaitTag("ollama-usage")
            compose.onNodeWithText("38% used").assertExists()
            compose.onNodeWithTag("ollama-current-WEEKLY-no-info").assertExists()
            compose.onNodeWithText("Five-hour window").assertExists()
            compose.onNodeWithText("Weekly window").assertExists()
            awaitTag("ollama-current-SESSION-reset-relative")
            compose.onNodeWithTag("ollama-current-WEEKLY-reset-relative").assertDoesNotExist()
            compose.onNodeWithText("Purchased credits").assertExists()
            compose.onNodeWithText("Balance: 0 USD").assertExists()
            val first = currentOllama()
            assertNoOllamaHistoryShortcut(compose)
            assertNoCodexAuthority(first)
            assertEncrypted(first, FIRST)
            assertTrue(history(first.storage).isEmpty()) // Add verified, but never samples.
            assertFalse(historyDirectory(first.storage).exists())
            assertEquals(5, requests.size)

            openAddAccount(compose)
            click("add-type-ollama")
            compose.onNodeWithTag("add-account-name").performTextReplacement(name)
            submit(SECOND)
            awaitTag("add-account-error")
            compose.onNodeWithTag("add-account-error").assertTextEquals(fixture.context.getString(R.string.ollama_name_conflict))
            assertEquals(5, requests.size)
            val otherName = "Synthetic other"
            compose.onNodeWithTag("add-account-name").performTextReplacement(otherName)
            reply = Reply(200, MONTHLY)
            submit(SECOND)
            val added = awaitSecondOllamaMonthlyUsage(first, otherName)
            compose.onNodeWithText("Included monthly quota").assertExists()
            compose.onNodeWithText("Balance: 7.25 USD").assertExists()
            compose.onNodeWithText("Allowance: 20 USD").assertExists()
            compose.onNodeWithText("Balance: Unavailable").assertExists()
            compose.onNodeWithText("Period ends (exclusive): Unavailable").assertExists()
            pick(first)
            compose.onNodeWithText("38% used").assertExists()
            assertEquals(6, requests.size) // A fresh Add verification suppresses the selection read.
            assertTrue(history(first.storage).isEmpty())
            assertTrue(history(added.storage).isEmpty())
            assertEncrypted(added, SECOND)
            added
        }

        val first = currentOllama()
        reopen()
        val codexBeforeRefresh = fixture.bytes(fixture.a)
        reply = Reply(429)
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitTag("ollama-usage")
            assertEquals(first.storage.id, fixture.catalog.snapshot().selected)
            readFailure(R.string.ollama_rate_limited)
            assertEquals(listOf(1, 1, 1, 1, 1, 2, 1), requests.toList())
            compose.onNodeWithTag("ollama-observed-at").assertDoesNotExist()
            compose.onNodeWithTag("ollama-purchased-credits").assertDoesNotExist()
            assertDashboardRefreshAction(compose, enabled = true)
            compose.onNodeWithTag("dashboard-refresh-indicator").assertDoesNotExist()
            assertTrue(history(first.storage).isEmpty())
            assertNoOllamaHistoryShortcut(compose)
            reply = Reply(200, MONTHLY)
            refreshFromAccessibility()
            compose.waitUntil(8_000) { compose.onAllNodesWithText("Included monthly quota").fetchSemanticsNodes().size == 1 }
            assertUsageCharts()
            compose.onNodeWithText("Balance: 7.25 USD").assertExists()
            compose.onNodeWithText("Allowance: 20 USD").assertExists()
            reply = Reply(401)
            refreshFromAccessibility()
            status(R.string.ollama_saved_unauthorized)
            compose.onNodeWithTag("ollama-observed-at").assertDoesNotExist()
            compose.onNodeWithTag("ollama-purchased-credits").assertDoesNotExist()
            assertEquals(listOf(1, 1, 1), requests.takeLast(3))
            assertTrue(history(first.storage).single().balance is OllamaBalance.Monthly)
            assertTrue(history(second.storage).isEmpty())
            assertEquals(OllamaHistoryRead.NotAddressable, fixture.receipt("reject a Codex address") {
                fixture.owner.readOllamaHistory(fixture.a.storage)
            })
            assertFalse(File(historyDirectory(first.storage), "history.db").readBytes().toString(Charsets.ISO_8859_1).contains(FIRST))
            assertEquals(codexBeforeRefresh, fixture.bytes(fixture.a))
            assertEquals(first.storage.id, fixture.catalog.snapshot().selected)
            assertEncrypted(first, FIRST)
            assertNoStandaloneRefresh()
            assertDashboardRefreshAction(compose, enabled = false)
            pullDashboardRefresh(compose)
            compose.onNodeWithTag("dashboard-refresh-indicator").assertDoesNotExist()
            assertEquals(9, requests.size)

            openAddressedSettings(compose, second.storage.id)
            compose.onNodeWithTag("dashboard-refresh").assertDoesNotExist()
            compose.onNodeWithTag("account-settings-state").performScrollTo()
                .assertTextEquals("Account saved. Open Usage to check for new data.")
            compose.onNodeWithTag("connect").performScrollTo().assertIsEnabled().assertTextEquals("Replace API key")
            compose.onNodeWithTag("history-export").assertIsEnabled()
            compose.onNodeWithTag("history-import").assertIsEnabled()
            click("remove-account")
            click("remove-account-cancel")
            assertEncrypted(second, SECOND)
            click("remove-account")
            click("remove-account-confirm")
            awaitTag("accounts-sheet")
            assertRemoved(second.storage)
            assertEquals(first.storage.id, fixture.catalog.snapshot().selected)
            assertEncrypted(first, FIRST)
            openAddressedSettings(compose, first.storage.id)
            compose.onNodeWithTag("account-settings-state").performScrollTo()
                .assertTextEquals("Ollama rejected the saved API key. Replace it to read usage.")
            click("remove-account")
            click("remove-account-confirm")
            awaitTag("accounts-sheet")
            assertRemoved(first.storage)
            assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
            assertTrue(fixture.keyExists(fixture.a))
            // Exactly Codex's pre-existing removal fallback policy; no Ollama request.
            assertEquals(9, requests.size)
        }
    }

    @Test fun swipeAndAccessibleRefreshReadOnlySelectedOllamaAndClearItsIndicator() {
        fixture.prepare(entries = 0)
        reply = Reply(200, LEGACY.replace("}},\"purchased\"",
            "},\"weekly\":{\"remaining_percent\":50.51}},\"purchased\""))
        val release = CompletableDeferred<Unit>()
        val hold = AtomicBoolean(false)
        fixture.ollamaRead = { key -> client.await(key).also { if (hold.get()) release.await() } }
        val owner = fixture.start()
        val first = fixture.receipt("add the first synthetic Ollama account") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            currentOllama()
        }
        val second = fixture.receipt("add and select the second synthetic Ollama account") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic second", key(SECOND)))
            currentOllama()
        }
        fixture.installActivity()
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitTag("ollama-usage")
            assertEquals(listOf(1, 2), requests.toList())
            val indicator = compose.onNodeWithTag("dashboard-refresh-indicator")
            indicator.assertDoesNotExist()
            assertDashboardRefreshAction(compose, enabled = true)
            assertNoStandaloneRefresh()
            assertNoOllamaHistoryShortcut(compose)

            reply = Reply(200, MONTHLY)
            hold.set(true)
            try {
                pullDashboardRefresh(compose)
                awaitUi("selected Ollama pull reaches the transport and shows the shared indicator") {
                    requests.size >= 3 && compose.onAllNodesWithTag("dashboard-refresh-indicator").fetchSemanticsNodes().size == 1
                }
                assertDashboardRefreshIndicator(compose)
                compose.onNodeWithTag("ollama-current-SESSION-percent").assertTextEquals("38% used").assertIsDisplayed()
                compose.onNodeWithTag("ollama-current-WEEKLY-percent").assertTextEquals("49% used")
                compose.onNodeWithTag("ollama-purchased-balance").assertTextEquals("Balance: 0 USD")
                compose.onNodeWithTag("ollama-status").assertDoesNotExist()
                assertNoOllamaHistoryShortcut(compose)
                assertDashboardRefreshAction(compose, enabled = false)
                assertNoStandaloneRefresh()
                repeat(2) { pullDashboardRefresh(compose) }
                assertEquals(listOf(1, 2, 2), requests.toList())

                fixture.select(first)
                awaitSelectedOllama(first)
                assertTrue(owner.ollamaUsage.value[second.storage]?.refreshing == true)
                indicator.assertDoesNotExist()
                assertDashboardRefreshAction(compose, enabled = true)
                fixture.select(second)
                awaitTag("dashboard-refresh-indicator")
                assertDashboardRefreshIndicator(compose)
                fixture.select(first)
                awaitSelectedOllama(first)
            } finally {
                release.complete(Unit)
            }
            awaitUi("late success settles only for its original account") {
                owner.ollamaUsage.value[second.storage]?.read?.success?.balance is OllamaBalance.Monthly
            }
            compose.onNodeWithTag("ollama-current-SESSION-percent").assertTextEquals("38% used")
            compose.onNodeWithText("Included monthly quota").assertDoesNotExist()
            fixture.select(second)
            awaitUi("original Ollama target displays the new quota and clears the shared indicator") {
                compose.onAllNodesWithText("Included monthly quota").fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodesWithTag("dashboard-refresh-indicator").fetchSemanticsNodes().isEmpty()
            }
            indicator.assertDoesNotExist()
            assertDashboardRefreshAction(compose, enabled = true)
            assertNoStandaloneRefresh()
            assertEquals(listOf(1, 2, 2), requests.toList())
            assertTrue(history(first.storage).isEmpty())
            assertTrue(history(second.storage).single().balance is OllamaBalance.Monthly)

            val action = dashboardRefreshAction()
            reply = Reply(200, LEGACY)
            hold.set(false)
            compose.runOnIdle { assertTrue(action()) }
            awaitUi("accessible refresh restores the selected legacy quota") {
                compose.onAllNodes(hasTestTag("ollama-current-SESSION-percent") and hasText("38% used")).fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodesWithTag("dashboard-refresh-indicator").fetchSemanticsNodes().isEmpty()
            }
            indicator.assertDoesNotExist()
            assertDashboardRefreshAction(compose, enabled = true)
            assertEquals(listOf(1, 2, 2, 2), requests.toList())
            assertTrue(history(first.storage).isEmpty())
            assertTrue(history(second.storage).last().balance is OllamaBalance.Legacy)

            reply = Reply(503)
            refreshFromAccessibility()
            readFailure(R.string.ollama_read_failed)
            compose.onNodeWithTag("ollama-current-SESSION-percent").assertTextEquals("38% used")
            compose.onNodeWithTag("ollama-purchased-balance").assertTextEquals("Balance: 0 USD")
            assertEquals(2, history(second.storage).size)
        }
    }

    @Test fun visualParityCapturesActualCardsClosedPickersAndAccountsRows() {
        val device = HistoryAcceptanceSettings()
        fixture.prepare(entries = 1)
        reply = Reply(200, LEGACY.replace("\"balance_usd\":0", "\"balance_usd\":7.25"))
        fixture.ollamaRead = client::await
        fixture.aTransport.inventoryBody = """{"available_count":1,"credits":[{"reset_type":"codex_rate_limits",
            "status":"available","expires_at":"2027-01-15T09:00:00Z"}]}"""
        val owner = fixture.start()
        val ollama = fixture.receipt("add a synthetic Ollama account for both provider routes") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic Ollama", key(FIRST)))
            currentOllama()
        }
        fixture.installActivity()
        val preferences = fixture.context.getSharedPreferences(BACKGROUND_REFRESH_TIP_PREFS, Context.MODE_PRIVATE)
        val previous = preferences.all[BACKGROUND_REFRESH_TIP_DISMISSED] as? Boolean
        try {
            assertTrue(preferences.edit().remove(BACKGROUND_REFRESH_TIP_DISMISSED).commit())
            for (narrow in listOf(false, true)) {
                if (narrow) device.narrowPhone()
                val font = if (narrow) 2f else 1f
                for (dark in listOf(false, true)) {
                    device.apply(dark, font)
                    val configuration = "${if (narrow) "narrow" else "normal"}-${if (dark) "dark" else "light"}"
                    val prefix = "provider-parity-$configuration"
                    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                        device.observe(compose, scenario, landscape = false, dark = dark, font = font)
                        awaitTag("ollama-usage")
                        val layout = HistoryAcceptanceCapture(compose)
                        val header = layout.layout(compose.onNodeWithTag("route-title"))
                        val widthDp = compose.onRoot().fetchSemanticsNode().boundsInRoot.width / header.layoutInput.density.density
                        assertEquals(font, header.layoutInput.density.fontScale, 0f)
                        if (narrow) assertEquals(320f, widthDp, 3f) else assertTrue(widthDp > 323f)
                        assertNoStandaloneRefresh()
                        val tip = compose.onNodeWithTag("background-refresh-tip-copy")
                            .assertTextEquals(fixture.context.getString(R.string.background_refresh_tip))
                        tip.assertIsDisplayed()
                        captureClosedPicker(prefix, "ollama", "Ollama Cloud (Synthetic Ollama)")
                        click("account-picker")
                        compose.onNodeWithTag("account-row-${fixture.a.storage.id}").assertTextEquals("Codex", "Synthetic A")
                        compose.onNodeWithTag("account-row-${ollama.storage.id}")
                            .assertTextEquals("Ollama Cloud", "Synthetic Ollama").assertIsSelected().performClick()
                        val purchased = captureDetailsCard(prefix, "ollama-purchased-credits", "Purchased credits", "ollama-purchased-balance")
                        compose.onNodeWithTag("ollama-purchased-balance").assertTextEquals("Balance: 7.25 USD")

                        compose.onNodeWithTag("account-picker").performScrollTo()
                        pick(fixture.a)
                        fixture.phase(fixture.runtime(fixture.a), ConnectionPhase.OBSERVED)
                        awaitTag("dashboard")
                        compose.onNodeWithTag("background-refresh-tip-copy").assertTextEquals(fixture.context.getString(R.string.background_refresh_tip))
                        captureClosedPicker(prefix, "codex", "Codex (Synthetic A)")
                        val banked = captureDetailsCard(prefix, "banked-disclosure", "Banked resets (1)", "banked-disclosure-status")
                        assertEquals(banked, purchased)
                        compose.onNodeWithTag("banked-disclosure-item-0").assertIsDisplayed().assertHasNoClickAction()

                        openAccounts(compose)
                        val codexRow = assertAccountRow(fixture.a, "Codex (Synthetic A)")
                        val ollamaRow = assertAccountRow(ollama, "Ollama Cloud (Synthetic Ollama)")
                        assertEquals(codexRow.first, ollamaRow.first)
                        assertTrue(codexRow.second.bottom <= ollamaRow.second.top)
                        assertPlatformScreenshot(compose, "$prefix-accounts", "account-row-icon",
                            decorativeAccountIcon("account-row-icon", "account-row-${ollama.storage.id}"))
                        // Fixture selection is reset for the next Activity launch; Accounts itself must not select.
                        assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
                        fixture.select(ollama)
                    }
                }
            }
        } finally {
            try { device.restore() } finally {
                val edit = preferences.edit()
                if (previous == null) edit.remove(BACKGROUND_REFRESH_TIP_DISMISSED)
                else edit.putBoolean(BACKGROUND_REFRESH_TIP_DISMISSED, previous)
                assertTrue(edit.commit())
            }
        }
    }

    @SdkSuppress(minSdkVersion = 33)
    @Test fun monthlyAllowanceMatchesUsageDetailsAtNarrowLargeText() {
        if (Build.VERSION.SDK_INT >= 33) exerciseMonthlyAllowanceLayout()
    }

    @RequiresApi(33)
    private fun exerciseMonthlyAllowanceLayout() {
        val device = HistoryAcceptanceSettings()
        fixture.prepare(entries = 0)
        reply = Reply(200, """{"included":{"balance_usd":7.25,"allowance_usd":20,"period":{
            "from":"2027-01-01T00:00:00Z","until":"2027-02-01T00:00:00Z"}},"purchased":{"balance_usd":11.5}}""")
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        fixture.receipt("add a synthetic account with monthly allowance and purchased credits") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic Ollama", key(FIRST)))
        }
        fixture.installActivity()
        val locales = fixture.context.getSystemService(LocaleManager::class.java)
        val original = locales.applicationLocales
        try {
            device.narrowPhone()
            for (locale in listOf(Locale.US, Locale.forLanguageTag("ru-RU"))) {
                locales.applicationLocales = LocaleList(locale)
                for (dark in listOf(false, true)) {
                    device.apply(dark, 2f)
                    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                        device.observe(compose, scenario, landscape = false, dark = dark, font = 2f)
                        scenario.onActivity { assertEquals(locale, it.resources.configuration.locales[0]) }
                        assertMonthlyAllowanceLayout(locale, dark)
                    }
                }
            }
        } finally {
            try { locales.applicationLocales = original } finally { device.restore() }
        }
    }

    private fun assertMonthlyAllowanceLayout(locale: Locale, dark: Boolean) {
        val tag = "ollama-monthly-allowance"
        awaitTag(tag)
        val russian = locale.language == "ru"
        val zone = ZoneId.systemDefault()
        val start = requireNotNull(TimePresentation.timestamp(Instant.parse("2027-01-01T00:00:00Z"), zone, locale))
        val end = requireNotNull(TimePresentation.timestamp(Instant.parse("2027-02-01T00:00:00Z"), zone, locale))
        val expected = if (russian) listOf("Включено в месячную квоту", "Остаток: 7,25 USD", "Лимит: 20 USD",
            "Начало периода: $start", "Конец периода (не включительно): $end")
        else listOf("Included monthly quota", "Balance: 7.25 USD", "Allowance: 20 USD",
            "Period starts: $start", "Period ends (exclusive): $end")
        val inside = hasAnyAncestor(hasTestTag(tag))
        val actions = hasClickAction() or SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)
        val card = compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().assert(!actions)
        compose.onAllNodes(inside and actions, useUnmergedTree = true).assertCountEquals(0)
        assertEquals(expected, compose.onAllNodes(inside and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text))
            .fetchSemanticsNodes().flatMap { it.config[SemanticsProperties.Text] }.map { it.text })

        val layout = HistoryAcceptanceCapture(compose)
        val header = compose.onNodeWithTag("$tag-title").assertTextEquals(expected.first())
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val titleStyle = layout.layout(header).layoutInput
        val density = titleStyle.density.density
        assertEquals(2f, titleStyle.density.fontScale, 0f)
        assertEquals(320f, compose.onRoot().fetchSemanticsNode().boundsInRoot.width / density, 3f)
        val cardBounds = card.fetchSemanticsNode().boundsInRoot
        var previousBottom = header.fetchSemanticsNode().boundsInRoot.bottom
        val detailStyles = expected.drop(1).map { text ->
            val node = compose.onNode(inside and hasText(text))
            val details = layout.layout(node)
            val bounds = node.fetchSemanticsNode().boundsInRoot
            assertEquals("Gap before $text", 12 * density, bounds.top - previousBottom, 1f)
            assertEquals("Left inset of $text", 20 * density, bounds.left - cardBounds.left, 1f)
            assertTrue("Right inset of $text", cardBounds.right - bounds.right >= 20 * density - 1f)
            previousBottom = bounds.bottom
            details.layoutInput.style
        }
        val prefix = "monthly-allowance-${locale.language}-narrow-${if (dark) "dark" else "light"}"
        assertPlatformScreenshot(compose, prefix, "$tag-title")
        assertUsageCharts()

        val purchased = compose.onNodeWithTag("ollama-purchased-credits").performScrollTo().assertIsDisplayed().assert(!actions)
        val purchasedTitle = compose.onNodeWithTag("ollama-purchased-credits-title")
            .assertTextEquals(if (russian) "Купленные кредиты" else "Purchased credits")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val purchasedBalance = compose.onNodeWithTag("ollama-purchased-balance").assert(!actions)
            .assertTextEquals(if (russian) "Остаток: 11,5 USD" else "Balance: 11.5 USD")
        assertEquals(titleStyle.style, layout.layout(purchasedTitle).layoutInput.style)
        val purchasedStyle = layout.layout(purchasedBalance).layoutInput.style
        detailStyles.forEach { assertEquals(purchasedStyle, it) }
        assertTrue(card.fetchSemanticsNode().positionInRoot.y < purchased.fetchSemanticsNode().positionInRoot.y)
    }

    @SdkSuppress(minSdkVersion = 33)
    @Test fun russianUsageAndAccountSurfacesUseSharedCopyAfterExactRename() {
        if (Build.VERSION.SDK_INT >= 33) exerciseRussianAccountSurfaces()
    }

    @RequiresApi(33)
    private fun exerciseRussianAccountSurfaces() {
        fixture.prepare(entries = 1)
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val ollama = fixture.receipt("create an Ollama account with the same local name as Codex") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic A", key(FIRST)))
            currentOllama()
        }
        val at = requireNotNull(owner.ollamaUsage.value[ollama.storage]?.read?.success).observedAt.wall
        fixture.installActivity()
        val locales = fixture.context.getSystemService(LocaleManager::class.java)
        val original = locales.applicationLocales
        val device = HistoryAcceptanceSettings()
        val russian = Locale.forLanguageTag("ru-RU")
        try {
            locales.applicationLocales = LocaleList(russian)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { assertEquals(russian, it.resources.configuration.locales[0]) }
                assertUsageTimestamp(observedLabel(scenario, at, "Данные на "), "Synthetic A", fromHistory = false)
                assertPlatformScreenshot(compose, "ollama-ru-live-usage", "ollama-observed-at")
                assertMixedPicker(ollama, "Synthetic A")

                openAccounts(compose)
                assertMixedAccountRows(ollama, "Synthetic A")
                openAddressedSettings(compose, ollama.storage.id)
                scrollToClick("account-name-edit")
                val renamed = "Новый псевдоним"
                compose.onNodeWithTag("account-name-input").performTextReplacement(renamed)
                click("account-name-save")
                awaitUi("rename the exact Ollama address and close its editor") {
                    fixture.catalog.entry(ollama.storage.id)?.name == renamed &&
                        compose.onAllNodesWithTag("account-name-input").fetchSemanticsNodes().isEmpty()
                }
                scrollToClick("details-back")
                awaitTag("accounts-sheet")
                assertMixedAccountRows(ollama, renamed)
                assertPlatformScreenshot(compose, "ollama-ru-renamed-accounts", "accounts-title")
                dismissAccounts(compose)
                awaitTag("ollama-usage")
                assertMixedPicker(ollama, renamed, capture = true)
                assertEquals(ollama.storage.id, fixture.catalog.snapshot().selected)
                device.narrowPhone()
                device.apply(true, 2f)
                device.observe(compose, scenario, landscape = true, dark = true, font = 2f)
                openAccounts(compose)
                val a = "account-row-${fixture.a.storage.id}"
                val b = "account-row-${ollama.storage.id}"
                compose.onNodeWithTag("accounts-list").performScrollToNode(hasTestTag(a))
                compose.onNodeWithTag(a).assertTextEquals("Codex", "Synthetic A").assertIsNotSelected()
                compose.onNodeWithTag("accounts-list").performScrollToNode(hasTestTag(b))
                compose.onNodeWithTag(b).assertTextEquals("Ollama Cloud", renamed).assertIsSelected()
                compose.onNodeWithTag("account-gear-${ollama.storage.id}")
                    .assertContentDescriptionEquals("Настройки аккаунта: Ollama Cloud ($renamed)").assertHasClickAction()
                compose.onNodeWithTag("accounts-add").assertIsDisplayed().assertIsEnabled()
                assertPlatformScreenshot(compose, "accounts-ru-landscape-dark-large-font", "accounts-title")
                dismissAccounts(compose)
                assertEquals(ollama.storage.id, fixture.catalog.snapshot().selected)
            }
        } finally {
            try { device.restore() } finally { locales.applicationLocales = original }
        }
    }

    private fun assertMixedPicker(ollama: CatalogEntry, name: String, capture: Boolean = false) {
        val label = "Ollama Cloud ($name)"
        compose.onNodeWithTag("account-picker")
            .assertContentDescriptionEquals("Открыть список аккаунтов · выбран: $label").performClick()
        compose.onNodeWithTag("account-row-${fixture.a.storage.id}").assertTextEquals("Codex", "Synthetic A").assertIsNotSelected()
        val item = "account-row-${ollama.storage.id}"
        compose.onNodeWithTag(item).assertTextEquals("Ollama Cloud", name).assertIsSelected()
        if (capture) assertPlatformScreenshot(compose, "ollama-ru-renamed-picker", item)
        click(item)
        compose.onNodeWithTag("accounts-sheet").assertDoesNotExist()
    }

    private fun assertMixedAccountRows(ollama: CatalogEntry, name: String) {
        compose.onNodeWithTag("account-row-${fixture.a.storage.id}").assertTextEquals("Codex", "Synthetic A").assertIsDisplayed()
        compose.onNodeWithTag("account-row-${ollama.storage.id}").assertTextEquals("Ollama Cloud", "$name").assertIsDisplayed()
    }

    private fun captureClosedPicker(prefix: String, provider: String, label: String) {
        compose.onNodeWithTag("accounts-sheet").assertDoesNotExist()
        val picker = compose.onNodeWithTag("account-picker").assertHasClickAction()
            .assertContentDescriptionEquals(fixture.context.getString(R.string.account_picker_current, label)).fetchSemanticsNode()
        val density = HistoryAcceptanceCapture(compose).layout(compose.onNodeWithTag("route-title")).layoutInput.density.density
        assertTrue(picker.size.width >= 48 * density && picker.size.height >= 48 * density)
        val icon = decorativeAccountIcon("account-picker-icon", "account-picker")
        val bounds = icon.fetchSemanticsNode().boundsInRoot
        assertEquals(24 * density, bounds.width, 1f)
        assertEquals(24 * density, bounds.height, 1f)
        assertPlatformScreenshot(compose, "$prefix-$provider-picker", "account-picker-icon", icon)
    }

    private fun captureDetailsCard(prefix: String, tag: String, title: String, detailTag: String): Pair<Float, Float> {
        compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().assertHasNoClickAction()
        val heading = compose.onNodeWithTag("$tag-title").assertTextEquals(title)
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val capture = HistoryAcceptanceCapture(compose)
        val headingLayout = capture.layout(heading)
        val detailLayout = capture.layout(compose.onNodeWithTag(detailTag))
        assertPlatformScreenshot(compose, "$prefix-$tag", "$tag-title")
        return headingLayout.layoutInput.style.fontSize.value to detailLayout.layoutInput.style.fontSize.value
    }

    private fun assertAccountRow(entry: CatalogEntry, label: String): Pair<Float, Rect> {
        val tag = "account-row-${entry.storage.id}"
        val provider = if (entry.type == AccountType.CODEX) "Codex" else "Ollama Cloud"
        val row = compose.onNodeWithTag(tag).assertIsDisplayed().assertHasClickAction().assertTextEquals(provider, requireNotNull(entry.name)).fetchSemanticsNode()
        val gear = compose.onNodeWithTag("account-gear-${entry.storage.id}").assertContentDescriptionEquals("Settings for $label")
            .assertIsDisplayed().assertHasClickAction().fetchSemanticsNode()
        val descendant = hasAnyAncestor(hasTestTag(tag))
        val icon = decorativeAccountIcon("account-row-icon", tag).fetchSemanticsNode()
        val text = compose.onNode(hasTestTag("account-row-label") and descendant, useUnmergedTree = true)
        val layout = HistoryAcceptanceCapture(compose).layout(text)
        val size = 24 * layout.layoutInput.density.density
        for (target in listOf(row, gear)) assertTrue("Distinct row and gear meet the 48dp target", target.size.height >= 2 * size &&
            target.size.width >= 2 * size)
        assertTrue("Settings gear is not inside the selection touch target", row.boundsInRoot.right <= gear.boundsInRoot.left)
        assertEquals(size, icon.boundsInRoot.width, 1f)
        assertEquals(size, icon.boundsInRoot.height, 1f)
        assertTrue(icon.boundsInRoot.right < text.fetchSemanticsNode().boundsInRoot.left)
        assertEquals(row.boundsInRoot.center.y, icon.boundsInRoot.center.y, 1f)
        return layout.layoutInput.style.fontSize.value to row.boundsInRoot
    }

    private fun decorativeAccountIcon(tag: String, parentTag: String): SemanticsNodeInteraction {
        val descendant = hasAnyAncestor(hasTestTag(parentTag))
        compose.onAllNodes(descendant and hasText("O"), useUnmergedTree = true).assertCountEquals(0)
        val icon = compose.onNode(hasTestTag(tag) and descendant, useUnmergedTree = true)
            .assertIsDisplayed().assertHasNoClickAction()
        assertFalse(icon.fetchSemanticsNode().config.contains(SemanticsProperties.ContentDescription))
        return icon
    }

    @Test fun activeCodexRemovalReadsItsExactOllamaSuccessorWithoutEnrollingIt() {
        fixture.prepare(entries = 1)
        val successor = seedOllamaEntry("Synthetic successor")
        assertTrue(fixture.catalog.select(fixture.a.storage.id))
        val enrollments = CopyOnWriteArrayList<java.util.UUID>()
        fixture.enrollOllama = { enrollments += it }
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val observer = fixture.observer()
        try {
            // Make the successor eligible only after STARTED's ordinary upgrade-enrollment pass.
            assertTrue(slot(successor).write(key(FIRST)))
            val original = requireNotNull(owner.dashboard().value)
            val codex = requireNotNull(original.controller)
            fixture.settle(codex)
            assertEquals(fixture.a.storage.id, original.id)
            assertTrue(requests.isEmpty())
            assertTrue(history(successor).isEmpty())

            codex.signOut(codex.accountRemoval)
            fixture.phase(codex, ConnectionPhase.SIGNED_OUT)
            fixture.assertRemoved(fixture.a)
            assertOllamaSuccessorSample(successor)
            assertFalse(original.isCurrent())
            assertTrue("Fallback must not schedule the never-enrolled successor", enrollments.isEmpty())
        } finally {
            fixture.stop(observer)
        }
    }

    @Test fun stoppedTypedRemovalPublishesFallbackWithoutReadingUntilNormalStart() {
        fixture.prepare(entries = 0)
        val successor = seedOllamaEntry("Synthetic successor")
        val unselected = seedOllamaEntry("Synthetic unselected")
        val original = seedOllamaEntry("Synthetic selected")
        assertTrue(slot(successor).write(key(FIRST)))
        assertTrue(slot(unselected).write(key(REPLACEMENT)))
        assertTrue(slot(original).write(key(SECOND)))
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val roots = owner.dashboard()
        assertEquals(original.id, roots.value?.id)
        assertTrue(history(successor).isEmpty()) // Passive projection, then a completed local owner-lane read.
        assertTrue(requests.isEmpty())
        val observer = fixture.observer()
        try {
            assertTrue(fixture.receipt("complete unselected removal while STARTED") { owner.removeHistoryFree(unselected) })
            assertEquals(original.id, roots.value?.id)
            assertEquals(listOf(2), requests.toList())
        } finally {
            fixture.stop(observer)
        }

        assertTrue(fixture.receipt("complete selected removal and fallback dispatch while STOPPED") {
            owner.removeHistoryFree(original)
        })
        assertRemoved(original)
        assertEquals(successor.id, roots.value?.id)
        assertEquals(successor.id, fixture.catalog.snapshot().selected)
        assertTrue(history(successor).isEmpty())
        assertEquals("Only the original STARTED request", listOf(2), requests.toList())

        val resumed = fixture.observer()
        try {
            assertOllamaSuccessorSample(successor, expectedRequests = listOf(2, 1))
        } finally {
            fixture.stop(resumed)
        }
    }

    private fun seedOllamaEntry(label: String): AccountStorage {
        val catalog = fixture.catalog
        val address = requireNotNull(catalog.reserveAddition(requireNotNull(AccountDisplayName.from(label)), AccountType.OLLAMA_CLOUD))
        assertTrue(catalog.admitAddition(CatalogEntry(address, null, label, true)))
        return address
    }

    private fun assertOllamaSuccessorSample(successor: AccountStorage, expectedRequests: List<Int> = listOf(1)) {
        val owner = fixture.owner
        fixture.receipt("exact Ollama successor completed a live read and stored a sample") {
            owner.ollamaUsage.first { it[successor]?.read?.success?.historyWrite == OllamaHistoryWrite.STORED }
        }
        val root = requireNotNull(owner.dashboard().value)
        assertEquals(successor.id, root.id)
        assertEquals(successor.id, fixture.catalog.snapshot().selected)
        assertSame(fixture.catalog.selectionEpoch.value, root.epoch)
        val sample = history(successor).single()
        assertEquals(BigDecimal("62.5"), (sample.balance as OllamaBalance.Legacy).session?.remainingPercent)
        assertEquals(expectedRequests, requests.toList())
    }

    @Test fun confirmedRemovalAndOrphanCleanupDeleteOnlyExactTypedKeysAfterInterruption() {
        fixture.prepare(entries = 0)
        val failAdmission = AtomicBoolean(true)
        val catalogFile = CatalogFile(File(fixture.directory, "account-catalog"))
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") }, beforeDirectorySync = {
            if (failAdmission.get() && catalogFile.read().entries.isNotEmpty()) throw IOException("held admission sync")
        })
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val held = fixture.receipt("first admission has an installed but unconfirmed replacement") {
            owner.connectOllama("Synthetic first", key(FIRST))
        } as OllamaConnectResult.Pending
        val address = held.address
        assertTrue(fixture.catalog.snapshots.value.entries.isEmpty())
        assertEquals(address, catalogFile.read().entries.single().storage)
        assertEquals(OllamaConnectResult.Pending(address), fixture.receipt("retry stays fenced") { owner.confirmOllamaAddition(address) })
        failAdmission.set(false)
        assertEquals(OllamaConnectResult.Added, fixture.receipt("retry confirms the same stored slot") { owner.confirmOllamaAddition(address) })
        assertEquals(1, requests.size)
        assertEncrypted(currentOllama(), FIRST)
        manualRefresh()
        assertEquals(1, history(address).size)

        assertEquals(OllamaConnectResult.Added, fixture.receipt("add a surviving peer") {
            owner.connectOllama("Synthetic second", key(SECOND))
        })
        val peer = currentOllama()
        manualRefresh()
        assertEquals(1, history(peer.storage).size)
        val abandoned = requireNotNull(fixture.catalog.reserveAddition(requireNotNull(AccountDisplayName.from("Synthetic orphan")), AccountType.OLLAMA_CLOUD))
        assertTrue(slot(abandoned).write(key(FIRST)))
        val obstruction = File(historyDirectory(address), "unexpected-child")
        assertTrue(obstruction.mkdir())
        assertFalse(fixture.receipt("history cleanup fails without settling the durable receipt") { owner.removeHistoryFree(address) })
        assertNotNull(fixture.catalog.snapshot().physicalDeletions.singleOrNull { it.entry == address.id })
        assertFalse(aliasExists(address))
        assertTrue(obstruction.delete())
        reopen(install = false)
        assertTrue(fixture.receipt("cold recovery and explicit retry drain the exact reservations") { fixture.owner.recoverAddition() })
        assertNull(fixture.catalog.snapshot().candidate)
        assertRemoved(abandoned)
        val oldRoot = requireNotNull(fixture.owner.dashboard().value)
        assertEquals(peer.storage, fixture.owner.historyFreeSettings(peer.storage.id))
        assertTrue(fixture.receipt("retry deletion from its typed journal") { fixture.owner.removeHistoryFree(address) })
        assertRemoved(address)
        assertSame(oldRoot, fixture.owner.dashboard().value)
        assertEncrypted(peer, SECOND)
        assertEquals(1, history(peer.storage).size)
        assertEquals(OllamaHistoryRead.NotAddressable, fixture.receipt("removed address has no local readback") {
            fixture.owner.readOllamaHistory(address)
        })
        assertEquals(listOf(1, 1, 2, 2), requests.toList())
    }

    @Test fun staleSelectionAndLostKeyCannotSendAReadOrChangeThePeer() {
        fixture.prepare(entries = 0)
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        fixture.receipt("add both synthetic accounts") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            val stale = requireNotNull(owner.dashboard().value)
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic second", key(SECOND)))
            owner.refreshOllama(stale)
            assertEquals(listOf(1, 2), requests.toList())
            val peer = currentOllama()
            val first = fixture.catalog.snapshot().entries.single { it.storage.id == stale.id }
            // Lost alias cannot cause a request, fallback key, or destructive cleanup.
            slot(first.storage).deleteKey()
            assertTrue(owner.select(first.storage.id))
            owner.refreshOllama(requireNotNull(owner.dashboard().value))
            assertTrue(owner.ollamaUsage.value[first.storage]?.storageFailure == true)
            assertEquals(first.storage.id, fixture.catalog.snapshot().selected)
            assertEquals(listOf(first, peer), fixture.catalog.snapshot().entries)
            assertEncrypted(peer, SECOND)
            assertEquals(listOf(1, 2), requests.toList())
        }
    }

    @Test fun durableSelectionDuringKeyReadRejectsStaleRefreshBeforeDashboardCatchesUp() {
        fixture.prepare(entries = 0)
        val selectionSync = fixture.gate()
        val keyRead = fixture.gate()
        val holdSelection = AtomicBoolean(false)
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") }, beforeDirectorySync = {
            if (holdSelection.compareAndSet(true, false)) selectionSync.pause("successor directory sync")
        })
        fixture.ollamaRead = client::await
        fixture.ollamaKeyRead = { slot -> requireNotNull(slot.read()).also { keyRead.pause("protected key read") } }
        val owner = fixture.start()
        fixture.receipt("durable selection overtakes the held key read") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            val first = currentOllama()
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic second", key(SECOND)))
            val second = currentOllama()
            assertTrue(owner.select(first.storage.id))
            val dashboard = owner.dashboard()
            val predecessor = requireNotNull(dashboard.value)
            assertEquals(first.storage.id, predecessor.id)
            val epoch = fixture.catalog.selectionEpoch.value
            assertTrue(owner.canDisplayOllamaHistory(predecessor, first.storage, epoch))
            val before = owner.ollamaUsage.value
            reply = Reply(200, MONTHLY)
            holdSelection.set(true)
            coroutineScope {
                try {
                    val select = async { owner.select(second.storage.id) }
                    // Enter the off-lane commit before the key read blocks the mutation lane.
                    withContext(Dispatchers.IO) { selectionSync.await("successor sync entered") }
                    val stale = async { owner.refreshOllama(predecessor) }
                    withContext(Dispatchers.IO) { keyRead.await("predecessor key read entered") }
                    selectionSync.release()
                    fixture.catalog.snapshots.first { it.selected == second.storage.id }
                    assertSame(predecessor, dashboard.value)
                    assertFalse(owner.canDisplayOllamaHistory(predecessor, first.storage, epoch))
                    assertFalse(owner.canDisplayOllamaHistory(predecessor, second.storage, fixture.catalog.selectionEpoch.value))
                    keyRead.release()
                    stale.await()
                    assertTrue(select.await())
                } finally {
                    selectionSync.release()
                    keyRead.release()
                }
            }
            assertEquals(listOf(1, 2), requests.toList())
            assertEquals(before, owner.ollamaUsage.value)
            val current = requireNotNull(dashboard.value)
            assertEquals(second.storage.id, current.id)
            owner.refreshOllama(current)
            assertEquals(listOf(1, 2, 2), requests.toList())
            assertNotEquals(before[second.storage], owner.ollamaUsage.value[second.storage])
            assertEquals(OllamaHistoryWrite.STORED, owner.ollamaUsage.value[second.storage]?.read?.success?.historyWrite)
            assertFalse(historyDirectory(first.storage).exists())
            assertTrue((owner.readOllamaHistory(second.storage) as OllamaHistoryRead.Ready).observations.single().balance is OllamaBalance.Monthly)
        }
    }

    @Test fun dashboardShowsOnlyTheSelectedReopenedHistoryWhenProviderReadsFail() {
        fixture.prepare(entries = 1)
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val first = fixture.receipt("create and sample the first local account") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            val first = currentOllama()
            val display = requireNotNull(owner.dashboard().value)
            reply = Reply(200, MONTHLY)
            owner.refreshOllama(display)
            reply = Reply(200, LEGACY)
            owner.refreshOllama(display)
            first
        }
        val second = fixture.receipt("create an empty peer and return to the sampled account") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic peer", key(SECOND)))
            currentOllama().also { assertTrue(owner.select(first.storage.id)) }
        }
        reopen()
        reply = Reply(503)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            readFailure(R.string.ollama_read_failed)
            val saved = "ollama-current-SESSION"
            awaitTag("$saved-plot")
            assertUsageCharts(saved)
            compose.onNodeWithTag("ollama-from-local-history").assertTextEquals("From local history")
            compose.onNodeWithTag("$saved-percent").assertTextEquals("38% used")
            compose.onNodeWithTag("$saved-plot").assertContentDescriptionEquals(chartCopy(R.string.usage_chart_key_latest))
            val savedKeys = UsageChartKeyChecks(compose, fixture)
            val rowsInKey = listOf(UsageChartSymbol.LATEST)
            savedKeys.awaitWindow(scenario, first, saved, rowsInKey)
            var density = 0f
            scenario.onActivity { density = it.resources.displayMetrics.density }
            for (back in listOf(true, false)) {
                savedKeys.open(scenario, saved, R.string.live_five_hour, density, rowsInKey)
                savedKeys.closeFromTouch(saved, back)
            }
            savedKeys.open(scenario, saved, R.string.live_five_hour, density, rowsInKey)
            savedKeys.close(saved, back = true)
            compose.onNodeWithTag("ollama-current-WEEKLY-key").assertDoesNotExist()
            assertNoOllamaHistoryShortcut(compose)
            val rows = history(first.storage)
            assertEquals(2, rows.size)
            assertEquals(BigDecimal("7.25"), (rows.first().balance as OllamaBalance.Monthly).includedBalanceUsd)
            assertEquals(BigDecimal("62.5"), (rows.last().balance as OllamaBalance.Legacy).session?.remainingPercent)
            pick(second)
            readFailure(R.string.ollama_read_failed)
            compose.onNodeWithTag("ollama-from-local-history").assertDoesNotExist()
            assertUsageCharts()
            assertTrue(history(second.storage).isEmpty())
            pick(first)
            readFailure(R.string.ollama_read_failed)
            awaitTag("$saved-plot")
            assertUsageCharts(saved)
            assertEquals(listOf(1, 1, 1, 2, 1, 2, 1), requests.toList())
            pick(fixture.a)
            awaitTag("dashboard")
            compose.onNodeWithTag("ollama-usage").assertDoesNotExist()
            pick(first)
            readFailure(R.string.ollama_read_failed)
            awaitTag("$saved-plot")
            assertUsageCharts(saved)
            assertEquals(listOf(1, 1, 1, 2, 1, 2, 1, 1), requests.toList())
            assertUsageTimestamp(observedLabel(scenario, rows.last().observedAt, "Observed at: "), "Synthetic first", fromHistory = true)
            assertPlatformScreenshot(compose, "ollama-usage-saved-timestamp", "ollama-observed-at")
            compose.onNodeWithTag("$saved-percent").performScrollTo()
            assertPlatformScreenshot(compose, "ollama-usage-saved-fallback", "$saved-percent")
        }
    }

    @Test fun resetOnlyLocalFallbackKeepsProvenanceButDoesNotClaimValuesAfterReadFailure() {
        fixture.prepare(entries = 0)
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val at = fixture.aTransport.clock.now().wall.minusSeconds(3_600)
        val saved = OllamaObservation(at, OllamaBalance.Legacy(OllamaBalance.Window(null, at.plusSeconds(7_200)), null, null))
        val name = "Synthetic first"
        fixture.receipt("import a valid reset-only history row") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama(name, key(FIRST)))
            val rows = OllamaHistoryDocument.encode(listOf(saved))
            assertEquals(HistoryImportOutcome.Imported, owner.importOllamaHistory(currentOllama().storage, rows) { true })
        }
        reopen()
        reply = Reply(503)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            readFailure(R.string.ollama_read_failed)
            assertUsageTimestamp(observedLabel(scenario, at, "Observed at: "), name, fromHistory = true)
            compose.onNodeWithTag("ollama-last-known").assertDoesNotExist()
            compose.onNodeWithTag("ollama-stale").assertDoesNotExist()
            for (window in listOf("SESSION", "WEEKLY")) {
                compose.onNodeWithTag("ollama-current-$window-percent").assertDoesNotExist()
                compose.onNodeWithTag("ollama-current-$window-reset-relative").assertDoesNotExist()
            }
            compose.onNodeWithTag("ollama-purchased-balance").assertTextEquals("Balance: Unavailable")
            assertEquals("Only the validation and failed cold read reach the provider", listOf(1, 1), requests.toList())
        }
    }

    @Test fun importedColdMonthlyRowIsLocalOnlyAndSuccessfulNoDataSupersedesIt() {
        fixture.prepare(entries = 0)
        val held = AtomicBoolean(false)
        val release = CompletableDeferred<Unit>()
        fixture.ollamaRead = { token -> client.await(token).also { if (held.compareAndSet(true, false)) release.await() } }
        val owner = fixture.start()
        val observed = fixture.aTransport.clock.now().wall.minusSeconds(3_600)
        val imported = OllamaObservation(observed, OllamaBalance.Monthly(BigDecimal("8.125"), null,
            observed.minusSeconds(600), null, BigDecimal("1E-2147483647")))
        val olderInsertion = OllamaObservation(observed.plusSeconds(60), OllamaBalance.Monthly(BigDecimal("44"),
            BigDecimal("99"), null, observed.plusSeconds(180), BigDecimal("55")))
        // A mixed history could populate all five old series, but the selected Monthly row has no chart.
        val legacyWindow = OllamaBalance.Window(BigDecimal("50"), observed.plusSeconds(180))
        val legacy = OllamaObservation(observed.plusSeconds(120), OllamaBalance.Legacy(legacyWindow, legacyWindow, BigDecimal.ONE))
        val saved = listOf(legacy, olderInsertion, imported)
        val first = fixture.receipt("import source-anonymous history into the selected exact lifetime") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            val first = currentOllama()
            val rows = OllamaHistoryDocument.encode(saved)
            assertEquals(HistoryImportOutcome.Imported, owner.importOllamaHistory(first.storage, rows) { true })
            first
        }
        reopen()
        reply = Reply(503)
        held.set(true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val originalLabel = observedLabel(scenario, observed, "Observed at: ")
            try {
                awaitTag("dashboard-refresh-indicator")
                awaitTag("ollama-from-local-history")
                compose.onNodeWithTag("ollama-status").assertDoesNotExist()
                compose.onNodeWithTag("ollama-from-local-history").assertTextEquals("From local history")
                compose.onNodeWithTag("ollama-observed-at").assertTextEquals(originalLabel)
                compose.onNodeWithText("Included monthly quota").assertExists()
                compose.onNodeWithText("Balance: 8.125 USD").assertExists()
                val insideMonthly = hasAnyAncestor(hasTestTag("ollama-monthly-allowance"))
                compose.onNode(insideMonthly and hasText("Allowance: Unavailable")).assertExists()
                compose.onNode(insideMonthly and hasText("Period ends (exclusive): Unavailable")).assertExists()
                compose.onNodeWithTag("ollama-purchased-balance").assertTextEquals("Balance: 1E-2147483647 USD")
                compose.onNodeWithText("Balance: 44 USD").assertDoesNotExist()
                compose.onNodeWithTag("ollama-current-SESSION-card").assertDoesNotExist()
                compose.onNodeWithTag("ollama-current-WEEKLY-card").assertDoesNotExist()
                assertUsageCharts()
                assertEquals("Only the selected cold account reads", listOf(1, 1), requests.toList())
                assertNull(fixture.owner.ollamaUsage.value[first.storage]?.read?.success)
            } finally { release.complete(Unit) }

            readFailure(R.string.ollama_read_failed)
            compose.onNodeWithTag("ollama-observed-at").assertTextEquals(originalLabel)
            compose.onNodeWithTag("ollama-purchased-balance").assertTextEquals("Balance: 1E-2147483647 USD")
            compose.onNodeWithTag("ollama-last-known").assertTextEquals("Showing last known values")
            compose.onNodeWithTag("ollama-from-local-history").assertTextEquals("From local history")
            compose.onNodeWithTag("ollama-stale").assertDoesNotExist()
            assertNull(fixture.owner.ollamaUsage.value[first.storage]?.read?.success)

            reply = Reply(200, "{}")
            refreshFromAccessibility()
            status(R.string.ollama_balance_unavailable)
            compose.onNodeWithTag("ollama-from-local-history").assertDoesNotExist()
            compose.onNodeWithTag("ollama-observed-at").assertDoesNotExist()
            compose.onNodeWithTag("ollama-purchased-credits").assertDoesNotExist()

            reply = Reply(503)
            refreshFromAccessibility()
            readFailure(R.string.ollama_read_failed)
            compose.onNodeWithTag("ollama-from-local-history").assertDoesNotExist()
            compose.onNodeWithText("Included monthly quota").assertDoesNotExist()
            assertHistoryRows(saved, history(first.storage))
            assertEquals(listOf(1, 1, 1, 1), requests.toList())
        }
    }

    @Test fun retainedMonthlyReadKeepsObservationDuringHeldRefreshAndFailureAcrossAccountSwitch() {
        fixture.prepare(entries = 0)
        val held = AtomicBoolean(false)
        val release = CompletableDeferred<Unit>()
        fixture.ollamaRead = { token -> client.await(token).also { if (held.compareAndSet(true, false)) release.await() } }
        val owner = fixture.start()
        val (first, peer) = fixture.receipt("establish two independent account observations") {
            reply = Reply(200, MONTHLY_WITH_PURCHASED)
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            val first = currentOllama()
            val display = requireNotNull(owner.dashboard().value)
            owner.refreshOllama(display)
            fixture.aTransport.advance(1L) // Keep the peer just inside freshness when A reaches its boundary.
            reply = Reply(200, LEGACY)
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic peer", key(SECOND)))
            val peer = currentOllama()
            assertTrue(owner.select(first.storage.id))
            first to peer
        }
        val original = requireNotNull(owner.ollamaUsage.value[first.storage]?.read?.success)
        fixture.installActivity()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitTag("ollama-observed-at")
            val originalLabel = observedLabel(scenario, original.observedAt.wall, "Updated ")
            fun assertRetained() {
                compose.onNodeWithTag("ollama-observed-at").assertTextEquals(originalLabel)
                compose.onNodeWithText("Balance: 7.25 USD").assertExists()
                compose.onNodeWithText("Allowance: 20 USD").assertExists()
                compose.onNodeWithTag("ollama-purchased-balance").assertTextEquals("Balance: 11.5 USD")
                compose.onNodeWithTag("ollama-from-local-history").assertDoesNotExist()
                assertSame(original, owner.ollamaUsage.value[first.storage]?.read?.success)
            }
            assertRetained()
            assertUsageTimestamp(originalLabel, "Synthetic first", fromHistory = false)
            assertPlatformScreenshot(compose, "ollama-usage-live-timestamp", "ollama-observed-at")
            scenario.moveToState(Lifecycle.State.CREATED)
            fixture.aTransport.advance(UsageRefresh.STALE_MILLIS - 1L)

            reply = Reply(503)
            held.set(true)
            try {
                scenario.moveToState(Lifecycle.State.RESUMED)
                awaitTag("dashboard-refresh-indicator")
                status(R.string.dashboard_stale)
                assertRetained()
                pick(peer)
                awaitTag("ollama-current-SESSION-percent")
                compose.onNodeWithText("Included monthly quota").assertDoesNotExist()
                compose.onNodeWithTag("dashboard-refresh-indicator").assertDoesNotExist()
                release.complete(Unit)
                fixture.await("late failure settles only for its original account") {
                    owner.ollamaUsage.value[first.storage]?.refreshing == false
                }
                compose.onNodeWithTag("ollama-current-SESSION-percent").assertTextEquals("38% used")
                compose.onNodeWithTag("ollama-stale").assertDoesNotExist()
                compose.onNodeWithText(fixture.context.getString(R.string.ollama_read_failed)).assertDoesNotExist()
            } finally { release.complete(Unit) }
            pick(first)
            awaitUi("deliberate return retries stale A without touching the fresh peer") { requests.toList() == listOf(1, 1, 2, 1, 1) }
            readFailure(R.string.ollama_read_failed)
            compose.onNodeWithTag("ollama-stale").assertTextEquals(fixture.context.getString(R.string.dashboard_stale))
            compose.onNodeWithTag("ollama-last-known").assertTextEquals("Showing last known values")
            assertRetained()
            assertEquals(1, history(first.storage).size)

            reply = Reply(200, PERIOD_ONLY)
            refreshFromAccessibility()
            val retryLabel = observedLabel(scenario, fixture.aTransport.clock.now().wall, "Updated ")
            compose.waitUntil(8_000) { compose.onAllNodesWithText(retryLabel).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithTag("ollama-observed-at").assertTextEquals(retryLabel)
            compose.onNodeWithText("Balance: 7.25 USD").assertDoesNotExist()
            compose.onNodeWithText("Allowance: Unavailable").assertExists()
            compose.onNodeWithTag("ollama-purchased-balance").assertTextEquals("Balance: Unavailable")
            compose.onNodeWithText(fixture.context.getString(R.string.dashboard_stale)).assertDoesNotExist()
            assertEquals(listOf(1, 1, 2, 1, 1, 1), requests.toList())
            assertEquals(2, history(first.storage).size)
            assertTrue(history(peer.storage).isEmpty())
        }
    }

    @Test fun staleLegacyQuotaKeepsValueAndObservationButHidesResetAfterWallClockRollback() {
        fixture.prepare(entries = 0)
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val address = fixture.receipt("connect with a known session reset") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            currentOllama().storage
        }
        val original = requireNotNull(owner.ollamaUsage.value[address]?.read?.success)
        fixture.observer() // Keep this test in one STARTED interval while advancing the display clock.
        fixture.installActivity()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val countdown = "ollama-current-SESSION-reset-relative"
            awaitTag(countdown)
            val originalLabel = observedLabel(scenario, original.observedAt.wall, "Updated ")
            compose.onNodeWithTag("ollama-observed-at").assertTextEquals(originalLabel)

            val staleAge = UsageRefresh.STALE_MILLIS + 1L
            fixture.aTransport.advance(staleAge)
            status(R.string.dashboard_stale)
            compose.onNodeWithTag(countdown).assertExists()

            fixture.aTransport.advance(0L, wallDeltaMillis = -staleAge - 60_000L)
            compose.waitUntil(8_000) { compose.onAllNodesWithTag(countdown).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag(countdown).assertDoesNotExist()
            status(R.string.dashboard_stale)
            compose.onNodeWithTag("ollama-current-SESSION-percent").assertTextEquals("38% used")
            compose.onNodeWithTag("ollama-observed-at").assertTextEquals(originalLabel)
            assertSame(original, owner.ollamaUsage.value[address]?.read?.success)
            assertEquals(listOf(1), requests.toList())
            assertEquals(0L, fixture.aTransport.requests.get())
        }
    }

    @Test fun coldDashboardUsesOnlyLastWholeLegacyRowWithoutResetPaceReferenceOrTrend() {
        fixture.prepare(entries = 0)
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val reset = fixture.aTransport.clock.now().wall.plusSeconds(1)
        reply = Reply(200, """{"included":{"weekly":{"remaining_percent":40,"resets_at":"$reset"},"session":{"remaining_percent":20}},"purchased":{"balance_usd":9}}""")
        val address = fixture.receipt("connect with a usable weekly reset") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            currentOllama().storage
        }
        manualRefresh()
        fixture.aTransport.advance(2_000)
        reply = Reply(200, """{"included":{"weekly":{"remaining_percent":25,"resets_at":"$reset"}}}""")
        manualRefresh()
        val observations = history(address)
        assertEquals(2, observations.size)
        val (earlier, saved) = observations
        assertEquals(reset, earlier.observedAt.plusSeconds(1))
        assertEquals(BigDecimal("40"), OllamaMetric.WEEKLY.value(earlier.balance))
        assertEquals(reset, OllamaMetric.WEEKLY.window(earlier.balance)?.resetsAt)
        assertEquals(reset, saved.observedAt.minusSeconds(1))
        assertEquals(BigDecimal("25"), OllamaMetric.WEEKLY.value(saved.balance))
        assertEquals(reset, OllamaMetric.WEEKLY.window(saved.balance)?.resetsAt)

        reopen()
        reply = Reply(503)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            readFailure(R.string.ollama_read_failed)
            val weekly = "ollama-current-WEEKLY"
            awaitTag("$weekly-plot")
            assertUsageCharts(weekly)
            compose.onNodeWithTag("ollama-from-local-history").assertTextEquals("From local history")
            compose.onNodeWithTag("$weekly-plot").assertContentDescriptionEquals(
                chartCopy(R.string.usage_chart_key_latest))
            compose.onNodeWithTag("$weekly-percent").assertTextEquals("75% used")
            compose.onNodeWithTag("$weekly-left").assertTextEquals("25% left")
            compose.onNodeWithTag("ollama-current-SESSION-left").assertDoesNotExist()
            compose.onNodeWithTag("$weekly-pace").assertDoesNotExist()
            compose.onNodeWithTag("$weekly-reset-relative").assertDoesNotExist()
            compose.onNodeWithTag("ollama-current-SESSION-no-info").assertExists()
            compose.onNodeWithTag("ollama-purchased-balance").assertTextEquals("Balance: Unavailable")
            assertQuotaPixels(scenario, weekly, 0.5, 0.75, reference = false)
            assertEquals(listOf(1, 1, 1, 1), requests.toList())
        }
    }

    @Test fun dashboardDistinguishesUnavailableLocalHistoryFromUsableLiveBalanceAndEmptyHistory() {
        fixture.prepare(entries = 0)
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val address = fixture.receipt("create synthetic account and obstruct its history store") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            currentOllama().storage.also { historyDirectory(it).writeText("unexpected synthetic path") }
        }
        fixture.installActivity()
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitTag("ollama-history-unavailable")
            compose.onNodeWithTag("ollama-history-empty").assertDoesNotExist()
            refreshFromAccessibility()
            awaitTag("ollama-history-write-failed")
            compose.onNodeWithText("38% used").assertExists()
            assertTrue(historyDirectory(address).delete())
            reply = Reply(200, PERIOD_ONLY)
            refreshFromAccessibility()
            awaitTag("ollama-purchased-balance")
            awaitUi("period-only row was retained") { fixture.owner.ollamaUsage.value[address]?.refreshing == false }
            val rows = history(address)
            assertNotNull((rows.single().balance as OllamaBalance.Monthly).periodFromInclusive)
            assertUsageCharts()

            reply = Reply(200, LEGACY)
            refreshFromAccessibility()
            awaitTag("ollama-current-SESSION-pace")
            compose.onNodeWithTag("ollama-history-unavailable").assertDoesNotExist()
            compose.onNodeWithTag("ollama-history-write-failed").assertDoesNotExist()
            assertUsageCharts("ollama-current-SESSION")
            compose.onNodeWithTag("ollama-purchased-balance").assertTextEquals("Balance: 0 USD")
            assertEquals(listOf(1, 1, 1, 1), requests.toList())
        }
    }

    @Test fun addressedRecoveryRejectsThenReplacesOnlyItsSavedKeyAndResumesExistingWork() {
        fixture.prepare(entries = 0)
        val verificationEntered = CompletableDeferred<Unit>()
        val validationReleased = CompletableDeferred<Unit>()
        val verificationCancelled = CompletableDeferred<Unit>()
        val holdFirstReplacement = AtomicBoolean(true)
        fixture.ollamaRead = { token ->
            val result = client.await(token)
            if (token.matches(REPLACEMENT) && holdFirstReplacement.compareAndSet(true, false)) {
                try {
                    verificationEntered.complete(Unit)
                    validationReleased.await()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    verificationCancelled.complete(Unit)
                    throw cancelled
                }
            }
            result
        }
        val enrollments = CopyOnWriteArrayList<java.util.UUID>()
        fixture.enrollOllama = { enrollments.add(it) }
        val owner = fixture.start()
        val (target, peer) = addRecoveryAccounts(owner)
        val rows = history(target.storage)
        val before = fixture.catalog.snapshots.value
        val beforeUsage = owner.ollamaUsage.value
        val beforeRequests = requests.toList()
        val beforeEnrollments = enrollments.toList()
        assertTrue("Seed both accounts with an independent durable pause", before.entries.all { it.ollamaBackgroundPaused })
        assertTrue("Seed actual target history", rows.isNotEmpty())
        fixture.installActivity()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openAddressedSettings(compose, target.storage.id)
            openRecovery()
            enterKey(REPLACEMENT)
            assertRedactedRecoveryDraft(scenario)
            scenario.recreate()
            openAddressedSettings(compose, target.storage.id)
            compose.onNodeWithTag("ollama-recovery-dialog").assertDoesNotExist()
            openRecovery()
            compose.onNodeWithTag("ollama-recovery-submit").assertIsNotEnabled()
            assertEquals(beforeRequests, requests.toList())

            try {
                submitRecovery()
                fixture.receipt("replacement read held before commit") { verificationEntered.await() }
                click("ollama-recovery-cancel")
                awaitUi("cancel closes the recovery dialog") {
                    compose.onAllNodesWithTag("ollama-recovery-dialog").fetchSemanticsNodes().isEmpty()
                }
                fixture.receipt("cancel revokes held validation") { verificationCancelled.await() }
                assertSame(beforeUsage, owner.ollamaUsage.value)
                assertEncrypted(target, FIRST)
            } finally { validationReleased.complete(Unit) }

            accountReplies = accountReplies + (3 to Reply(401))
            openRecovery()
            submitRecovery()
            recoveryStatus(R.string.ollama_invalid_key)
            assertEquals(before, fixture.catalog.snapshots.value)
            assertSame("Rejected validation must not publish provider state", beforeUsage, owner.ollamaUsage.value)
            assertHistoryRows(rows, history(target.storage))
            assertEncrypted(target, FIRST)

            accountReplies = accountReplies + (3 to Reply(200, MONTHLY))
            openRecovery()
            submitRecovery()
            recoveryStatus(R.string.ollama_key_replaced)
            val after = AccountCatalog.open(fixture.directory, { error("existing catalog") }).snapshot()
            assertEquals(peer.storage.id, after.selected)
            assertEquals(listOf(target, peer.copy(ollamaBackgroundPaused = true)), after.entries)
            assertEncrypted(target, REPLACEMENT)
            assertEncrypted(peer, SECOND)
            assertHistoryRows(rows, history(target.storage))
            assertFalse(requireNotNull(owner.ollamaUsage.value[target.storage]).unauthorized)
            assertSame(beforeUsage[peer.storage], owner.ollamaUsage.value[peer.storage])
            assertEquals(beforeEnrollments, enrollments.toList())
            assertEquals(beforeRequests + listOf(3, 3, 3), requests.toList())
            fixture.receipt("continuing background opportunity uses only recovered slot") {
                owner.refreshOllamaInBackground(peer.storage.id)
                owner.refreshOllamaInBackground(target.storage.id)
            }
            assertEquals(beforeRequests + listOf(3, 3, 3, 3), requests.toList())
            val refreshedRows = history(target.storage)
            assertEquals(rows.size + 1, refreshedRows.size)
            assertHistoryRows(rows, refreshedRows.dropLast(1))
        }
    }

    @Test fun cancelAfterKeyAdmissionKeepsDialogForPartialSettlement() {
        fixture.prepare(entries = 0)
        val holdSync = AtomicBoolean()
        val syncEntered = CompletableDeferred<Unit>()
        val releaseSync = CountDownLatch(1)
        val syncTimedOut = AtomicBoolean()
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") }, beforeDirectorySync = {
            if (holdSync.get()) {
                syncEntered.complete(Unit)
                if (!releaseSync.await(20, TimeUnit.SECONDS)) syncTimedOut.set(true)
                throw IOException()
            }
        })
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val (target, peer) = addRecoveryAccounts(owner)
        val snapshot = fixture.catalog.snapshots.value
        val epoch = fixture.catalog.selectionEpoch.value
        val requestsBefore = requests.toList()
        fixture.installActivity()
        ActivityScenario.launch(MainActivity::class.java).use {
            openAddressedSettings(compose, target.storage.id)
            openRecovery()
            try {
                holdSync.set(true)
                submitRecovery()
                fixture.receipt("post-admission pause clear enters directory sync") { syncEntered.await() }
                assertEncrypted(target, REPLACEMENT)
                click("ollama-recovery-cancel")
                compose.onNodeWithTag("ollama-recovery-dialog").assertExists()
                compose.onNodeWithTag("ollama-key").assertDoesNotExist()
                compose.onNodeWithTag("ollama-recovery-result").assertDoesNotExist()
                assertSame("A held sync has not published the pause clear", snapshot, fixture.catalog.snapshots.value)
                releaseSync.countDown()
                recoveryStatus(R.string.ollama_resume_unconfirmed)
                compose.onNodeWithTag("ollama-recovery-dialog").assertDoesNotExist()
                assertFalse("Post-admission sync was not released by the test", syncTimedOut.get())
                assertEncrypted(target, REPLACEMENT)
                assertEncrypted(peer, SECOND)
                assertSame(snapshot, fixture.catalog.snapshots.value)
                assertSame(epoch, fixture.catalog.selectionEpoch.value)
                assertEquals(requestsBefore + 3, requests.toList())
            } finally {
                holdSync.set(false)
                releaseSync.countDown()
            }
        }
    }

    private fun addRecoveryAccounts(owner: AccountRuntimeOwner): Pair<CatalogEntry, CatalogEntry> = fixture.receipt("seed exact Ollama recovery targets") {
        assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
        val first = currentOllama()
        owner.refreshOllamaInBackground(first.storage.id)
        assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic peer", key(SECOND)))
        val peer = currentOllama()
        accountReplies = mapOf(1 to Reply(401), 2 to Reply(401))
        owner.refreshOllamaInBackground(first.storage.id)
        owner.refreshOllamaInBackground(peer.storage.id)
        first to peer
    }

    private fun openRecovery() {
        scrollToClick("connect")
        awaitTag("ollama-recovery-dialog")
    }

    private fun submitRecovery() { enterKey(REPLACEMENT); click("ollama-recovery-submit") }

    private fun recoveryStatus(message: Int) {
        val text = fixture.context.getString(message)
        awaitUi("recovery settles: $text") {
            compose.onAllNodes(hasTestTag("ollama-recovery-result") and hasText(text)).fetchSemanticsNodes().size == 1
        }
    }

    private fun assertRedactedRecoveryDraft(scenario: ActivityScenario<MainActivity>) {
        for (unmerged in listOf(false, true)) {
            val config = compose.onNodeWithTag("ollama-key", useUnmergedTree = unmerged).fetchSemanticsNode().config
            assertTrue("Password semantics must remain", config.contains(SemanticsProperties.Password))
            assertFalse("Editable semantics must not expose the fixture bearer",
                config[SemanticsProperties.EditableText].text.contains(REPLACEMENT))
            assertTrue("Raw input semantics must be blank", config[SemanticsProperties.InputText].text.isEmpty())
            assertTrue("Autofill cannot save the draft", config[SemanticsProperties.FillableData].textValue.isNullOrEmpty())
        }
        val saved = bundleOf()
        try {
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.onActivity { InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(it, saved) }
            val parcel = Parcel.obtain()
            try {
                parcel.writeBundle(saved)
                val bytes = parcel.marshall().toString(Charsets.ISO_8859_1)
                for (encoding in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
                    assertFalse("Saved UI state must not contain the fixture bearer",
                        bytes.contains(REPLACEMENT.toByteArray(encoding).toString(Charsets.ISO_8859_1)))
                }
            } finally { parcel.recycle() }
        } finally { scenario.moveToState(Lifecycle.State.RESUMED) }
        awaitTag("connection-screen")
    }

    @Test fun cancelledRoundTripAndRemovedTargetsCannotCommitHeldValidation() {
        fixture.prepare(entries = 0)
        val gate = RecoveryGate()
        fixture.ollamaRead = { token ->
            val result = client.await(token)
            if (token.matches(REPLACEMENT)) gate.hold()
            result
        }
        val owner = fixture.start()
        val (target, peer) = addRecoveryAccounts(owner)
        val rows = history(target.storage)
        val state = owner.ollamaUsage.value
        val before = fixture.catalog.snapshots.value
        verifyHeldRecovery(owner, target.storage, gate, "caller cancellation") { _, cancel -> cancel() }
        assertSame(state, owner.ollamaUsage.value)
        assertEquals(before, fixture.catalog.snapshots.value)
        assertHistoryRows(rows, history(target.storage))
        assertEncrypted(target, FIRST)

        verifyHeldRecovery(owner, target.storage, gate, "dismissed settings presentation") { dismiss, _ -> dismiss() }
        assertSame(state, owner.ollamaUsage.value)
        assertEquals(before, fixture.catalog.snapshots.value)
        assertHistoryRows(rows, history(target.storage))
        assertEncrypted(target, FIRST)

        verifyHeldRecovery(owner, target.storage, gate, "selection A–B–A") { _, _ ->
            assertTrue(owner.select(target.storage.id))
            assertTrue(owner.select(peer.storage.id))
        }
        assertSame(state, owner.ollamaUsage.value)
        assertEquals(before, fixture.catalog.snapshots.value)
        assertHistoryRows(rows, history(target.storage))
        assertEncrypted(target, FIRST)

        lateinit var successor: CatalogEntry
        verifyHeldRecovery(owner, target.storage, gate, "target removal and same-name successor") { _, _ ->
            assertTrue(owner.removeHistoryFree(target.storage))
            accountReplies = emptyMap()
            assertEquals(OllamaConnectResult.Added, owner.connectOllama(requireNotNull(target.name), key(FIRST)))
            successor = currentOllama()
        }
        assertRemoved(target.storage)
        assertNotEquals(target.storage, successor.storage)
        assertEncrypted(successor, FIRST)
        assertEncrypted(peer, SECOND)
        assertEquals(successor.storage.id, fixture.catalog.snapshots.value.selected)
    }

    private fun verifyHeldRecovery(owner: AccountRuntimeOwner, address: AccountStorage, gate: RecoveryGate, step: String,
        during: suspend (() -> Unit, () -> Unit) -> Unit) = fixture.receipt(step) {
        val attempt = captureRecovery(owner, address)
        gate.arm()
        coroutineScope {
            val call = async { owner.replaceOllamaKey(attempt, key(REPLACEMENT)) }
            try {
                gate.entered.await()
                during({ attempt.close() }, { call.cancel() })
            } finally { gate.release.complete(Unit) }
            call.join()
            if (!call.isCancelled) assertEquals(OllamaRecoveryResult.Obsolete, call.await())
        }
    }

    private fun captureRecovery(owner: AccountRuntimeOwner, address: AccountStorage) =
        requireNotNull(owner.captureOllamaRecovery(address, fixture.catalog.selectionEpoch.value) { true })

    private fun io.github.leugenea.codexbarmobile.credentials.SensitiveValue.matches(fixtureKey: String): Boolean {
        val bytes = copyBytes()
        return try { bytes.contentEquals(fixtureKey.toByteArray()) } finally { bytes.fill(0) }
    }

    private class RecoveryGate {
        lateinit var entered: CompletableDeferred<Unit>
        lateinit var release: CompletableDeferred<Unit>
        fun arm() { entered = CompletableDeferred(); release = CompletableDeferred() }
        suspend fun hold() = withContext(NonCancellable) {
            entered.complete(Unit)
            release.await()
        }
    }

    @Test fun heldKeyRecoveryCannotReconcileUnconfirmedSelectionWhenRevoked() {
        fixture.prepare(entries = 0)
        val failSelectionSync = AtomicBoolean()
        val duringUnexpectedSync = AtomicReference<(() -> Unit)?>()
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") }, beforeDirectorySync = {
            if (failSelectionSync.compareAndSet(true, false)) throw IOException()
            duringUnexpectedSync.getAndSet(null)?.invoke()
        })
        val gate = RecoveryGate()
        fixture.ollamaRead = { token ->
            val result = client.await(token)
            if (token.matches(REPLACEMENT)) gate.hold()
            result
        }
        val owner = fixture.start()
        val (target, selected) = addRecoveryAccounts(owner)
        val original = fixture.catalog.snapshots.value
        val epoch = fixture.catalog.selectionEpoch.value
        val usage = owner.ollamaUsage.value
        val keyFile = File(slot(target.storage).directory, "key.bin")
        val ciphertext = keyFile.readBytes()
        val disk = CatalogFile(File(fixture.directory.canonicalFile, "account-catalog"))
        val pending = original.copy(selected = target.storage.id)

        fixture.receipt("held key validation encounters an installed, unconfirmed selection") {
            coroutineScope {
                val attempt = captureRecovery(owner, target.storage)
                gate.arm()
                val recovery = async { owner.replaceOllamaKey(attempt, key(REPLACEMENT)) }
                try {
                    gate.entered.await()
                    failSelectionSync.set(true)
                    assertFalse("Selection's own directory sync must fail after rename", owner.select(target.storage.id))
                    assertEquals(pending, disk.read()) // A raw read cannot supply the missing sync.
                    assertEquals(selected.storage.id, fixture.catalog.snapshots.value.selected)
                    assertSame(epoch, fixture.catalog.selectionEpoch.value)
                    // The old path reaches this cutpoint before its final guard. Revoke in the hook
                    // before fsync returns, without waiting for a call the corrected path must not make.
                    duringUnexpectedSync.set { attempt.close(); recovery.cancel() }
                    gate.release.complete(Unit)
                    recovery.join()
                    assertSame("Recovery must not publish the unrelated selection", original, fixture.catalog.snapshots.value)
                    assertSame(epoch, fixture.catalog.selectionEpoch.value)
                    assertNotNull("Recovery must not attempt unrelated catalog sync", duringUnexpectedSync.get())
                    assertEquals(OllamaRecoveryResult.KeyKept, recovery.await())
                } finally {
                    duringUnexpectedSync.set(null)
                    failSelectionSync.set(false)
                    attempt.close()
                    gate.release.complete(Unit)
                }
            }
        }
        verifyHeldRecovery(owner, target.storage, gate, "revoked caller with unrelated selection still uncertain") { dismiss, cancel ->
            dismiss(); cancel()
        }
        assertSame(original, fixture.catalog.snapshots.value)
        assertSame(epoch, fixture.catalog.selectionEpoch.value)
        assertSame(usage, owner.ollamaUsage.value)
        assertEquals(pending, disk.read())
        assertTrue("The exact old ciphertext is unchanged", keyFile.readBytes().contentEquals(ciphertext))
        assertEncrypted(target, FIRST)

        fixture.receipt("explicit selection owner can settle the installed selection") {
            assertTrue(owner.select(target.storage.id))
        }
        assertEquals(pending, fixture.catalog.snapshots.value)
        assertNotSame(epoch, fixture.catalog.selectionEpoch.value)
        assertTrue("Selection settles without replacing the credential", keyFile.readBytes().contentEquals(ciphertext))
    }

    @Test fun checkedReplacementSurvivesCatalogUncertaintyAndRetrySettlesOnlyItsPause() {
        fixture.prepare(entries = 0)
        var failCatalogSync = false
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") },
            beforeDirectorySync = { if (failCatalogSync) throw IOException() })
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val (target, peer) = addRecoveryAccounts(owner)
        val rows = history(target.storage)
        val peerBefore = owner.ollamaUsage.value[peer.storage]
        failCatalogSync = true
        try {
            assertEquals(OllamaRecoveryResult.BackgroundUnconfirmed, fixture.receipt("catalog rename wins but its sync is unconfirmed") {
                owner.replaceOllamaKey(captureRecovery(owner, target.storage), key(REPLACEMENT))
            })
            assertEncrypted(target, REPLACEMENT)
            assertTrue("Unconfirmed catalog replacement is not published", fixture.catalog.snapshots.value.entries.all { it.ollamaBackgroundPaused })
        } finally { failCatalogSync = false }
        assertEquals(OllamaRecoveryResult.Replaced, fixture.receipt("next explicit verification settles catalog durability") {
            owner.replaceOllamaKey(captureRecovery(owner, target.storage), key(REPLACEMENT))
        })
        assertEquals(listOf(target, peer.copy(ollamaBackgroundPaused = true)), fixture.catalog.snapshots.value.entries)
        assertEquals(peer.storage.id, fixture.catalog.snapshots.value.selected)
        assertSame(peerBefore, owner.ollamaUsage.value[peer.storage])
        assertHistoryRows(rows, history(target.storage))
    }

    @Test fun unconfirmedPauseClearDoesNotInterruptContinuingPeerReadsOrPublishPeerPause() {
        fixture.prepare(entries = 0)
        val failCatalogSync = AtomicBoolean()
        val failedSyncs = AtomicInteger()
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") }, beforeDirectorySync = {
            if (failCatalogSync.get()) {
                failedSyncs.incrementAndGet()
                throw IOException()
            }
        })
        val gate = RecoveryGate()
        val holdPeer = AtomicBoolean()
        fixture.ollamaRead = { token ->
            val result = client.await(token)
            if (token.matches(SECOND) && holdPeer.compareAndSet(true, false)) gate.hold()
            result
        }
        val owner = fixture.start()
        val (target, peer) = fixture.receipt("seed paused recovery target and unpaused selected peer") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            val target = currentOllama()
            accountReplies = mapOf(1 to Reply(401))
            owner.refreshOllamaInBackground(target.storage.id)
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic peer", key(SECOND)))
            val peer = currentOllama()
            owner.refreshOllamaInBackground(peer.storage.id)
            target.storage to peer.storage
        }
        val rows = history(peer)
        val original = fixture.catalog.snapshots.value
        val epoch = fixture.catalog.selectionEpoch.value
        val disk = CatalogFile(File(fixture.directory.canonicalFile, "account-catalog"))
        assertTrue(requireNotNull(fixture.catalog.entry(target.id)).ollamaBackgroundPaused)
        assertFalse(requireNotNull(fixture.catalog.entry(peer.id)).ollamaBackgroundPaused)
        assertTrue("Seed actual peer history", rows.isNotEmpty())
        try {
            fixture.receipt("hold successful peer response over target pause-clear fault") {
                coroutineScope {
                    gate.arm()
                    holdPeer.set(true)
                    val oldPeer = async { owner.refreshOllamaInBackground(peer.id) }
                    try {
                        gate.entered.await()
                        failCatalogSync.set(true)
                        assertEquals(OllamaRecoveryResult.BackgroundUnconfirmed,
                            owner.replaceOllamaKey(captureRecovery(owner, target), key(REPLACEMENT)))
                        assertTrue("Target rename and its retry both hit the imposed fault", failedSyncs.get() >= 2)
                        assertFalse(requireNotNull(disk.read().entries.singleOrNull { it.storage == target }).ollamaBackgroundPaused)
                    } finally { gate.release.complete(Unit) }
                    oldPeer.await()
                }
            }
            val failedAtReplacement = failedSyncs.get()
            val afterHeld = history(peer)
            assertEquals("Held peer success persists during the fault", rows.size + 1, afterHeld.size)
            assertHistoryRows(rows, afterHeld.dropLast(1))
            val requestsAfterHeld = requests.toList()
            fixture.receipt("fresh peer worker with target still fenced") {
                owner.refreshOllamaInBackground(target.id)
                owner.refreshOllamaInBackground(peer.id)
                assertEquals(OllamaHistoryRead.Unavailable, owner.readOllamaHistory(target))
            }
            assertEquals(requestsAfterHeld + 2, requests.toList())
            val afterWorker = history(peer)
            assertEquals("Fresh peer GET persists while the catalog still cannot sync", afterHeld.size + 1, afterWorker.size)
            assertHistoryRows(afterHeld, afterWorker.dropLast(1))

            accountReplies = accountReplies + (2 to Reply(401))
            fixture.receipt("defer peer 401 pause without replaying target sync or another GET") {
                owner.refreshOllamaInBackground(peer.id)
                owner.refreshOllamaInBackground(peer.id)
            }
            assertEquals(requestsAfterHeld + listOf(2, 2), requests.toList())
            assertTrue(requireNotNull(owner.ollamaUsage.value[peer]).unauthorized)
            assertHistoryRows(afterWorker, history(peer))
            assertEquals("Continuing workers and deferred 401 must not attempt a catalog sync", failedAtReplacement, failedSyncs.get())
            assertSame(original, fixture.catalog.snapshots.value)
            assertSame(epoch, fixture.catalog.selectionEpoch.value)
            assertFalse(requireNotNull(disk.read().entries.singleOrNull { it.storage == peer }).ollamaBackgroundPaused)

            failCatalogSync.set(false)
            fixture.receipt("explicit target retry settles own pause; next peer worker persists deferred pause") {
                assertEquals(OllamaRecoveryResult.Replaced, owner.replaceOllamaKey(captureRecovery(owner, target), key(REPLACEMENT)))
                val beforeDeferredWrite = requests.toList()
                owner.refreshOllamaInBackground(peer.id)
                assertEquals(beforeDeferredWrite, requests.toList())
            }
            assertFalse(requireNotNull(fixture.catalog.entry(target.id)).ollamaBackgroundPaused)
            assertTrue(requireNotNull(fixture.catalog.entry(peer.id)).ollamaBackgroundPaused)

            val beforeSelectionFault = requests.toList()
            failCatalogSync.set(true)
            fixture.receipt("an unrelated uncertain selection grants no worker or history permission") {
                assertFalse(owner.select(target.id))
                assertEquals(target.id, disk.read().selected)
                owner.refreshOllamaInBackground(target.id)
                assertEquals(OllamaHistoryRead.Unavailable, owner.readOllamaHistory(target))
            }
            assertEquals(beforeSelectionFault, requests.toList())
            assertEquals(peer.id, fixture.catalog.snapshots.value.selected)
            assertSame(epoch, fixture.catalog.selectionEpoch.value)
        } finally { failCatalogSync.set(false) }
    }

    @Test fun retiredOllamaFlightsCannotRemoveSuccessorFlightOrSetItsBackoffOrPause() {
        fixture.prepare(entries = 0)
        val oldGate = RecoveryGate()
        val newGate = RecoveryGate()
        var holdOld = false
        var holdNew = false
        var oldOutcome: OllamaBalanceResult = OllamaBalanceResult.Unauthorized
        fixture.ollamaRead = { token -> when {
            holdOld && (token.matches(FIRST) || token.matches(REPLACEMENT)) -> {
                val outcome = oldOutcome
                holdOld = false
                oldGate.hold()
                outcome
            }
            holdNew && (token.matches(FIRST) || token.matches(REPLACEMENT)) -> { newGate.hold(); client.await(token) }
            else -> client.await(token)
        } }
        val owner = fixture.start()
        val address = fixture.receipt("create continuing Ollama slot") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            currentOllama().storage
        }
        val lateSuccess = fixture.receipt("prepare a valid synthetic late reply") { client.await(key(FIRST)) }
        assertTrue(lateSuccess is OllamaBalanceResult.Available)
        val outcomes = listOf(OllamaBalanceResult.Unauthorized, OllamaBalanceResult.RateLimited(RetryAfter.NotBefore(Long.MAX_VALUE)),
            lateSuccess)
        for ((index, outcome) in outcomes.withIndex()) {
            val rows = history(address)
            val nextKey = if (index % 2 == 0) REPLACEMENT else FIRST
            fixture.receipt("retire held old flight and let successor finish; iteration $index") {
                coroutineScope {
                    oldGate.arm(); newGate.arm()
                    oldOutcome = outcome
                    holdOld = true
                    val selected = requireNotNull(owner.dashboard().value)
                    val oldManual = async { owner.refreshOllama(selected) }
                    try {
                        oldGate.entered.await()
                        val worker = async { owner.refreshOllamaInBackground(address.id) }
                        while (owner.ollamaReadInterests(address) != (true to 1)) kotlinx.coroutines.yield()
                        val foreground = owner.registerForeground()
                        try {
                            assertEquals(OllamaRecoveryResult.Replaced, owner.replaceOllamaKey(captureRecovery(owner, address), key(nextKey)))
                        } finally { foreground.stop() }
                        holdNew = true
                        val newManual = async { owner.refreshOllama(selected) }
                        newGate.entered.await()
                        oldGate.release.complete(Unit)
                        oldManual.join(); worker.join()
                        assertEquals("Old finally cannot remove the successor's read registration", true to 0,
                            owner.ollamaReadInterests(address))
                        assertTrue(requireNotNull(owner.ollamaUsage.value[address]).refreshing)
                        holdNew = false
                        newGate.release.complete(Unit)
                        newManual.join()
                        owner.refreshOllamaInBackground(address.id)
                    } finally { oldGate.release.complete(Unit); newGate.release.complete(Unit) }
                }
            }
            assertFalse(requireNotNull(fixture.catalog.entry(address.id)).ollamaBackgroundPaused)
            val refreshedRows = history(address)
            assertEquals("Only the two real successor reads append", rows.size + 2, refreshedRows.size)
            assertHistoryRows(rows, refreshedRows.dropLast(2))
        }
    }

    @Test fun cancellingVerificationWhileResponseIsHeldDoesNotCreateAnAccountOrSlot() {
        fixture.prepare(entries = 0)
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        fixture.ollamaRead = {
            entered.complete(Unit)
            try { kotlinx.coroutines.awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        val owner = fixture.start()
        fixture.receipt("cancel an in-memory verification") {
            kotlinx.coroutines.coroutineScope {
                val attempt = async { owner.connectOllama("Synthetic cancelled", key(FIRST)) }
                entered.await()
                attempt.cancel()
                cancelled.await()
            }
        }
        assertTrue(fixture.catalog.snapshot().entries.isEmpty())
        assertNull(fixture.catalog.snapshot().candidate)
        assertFalse(File(fixture.directory, "ollama-credentials").exists())
    }

    @Test fun heldRefreshCannotRecreateRemovedHistoryOrSampleItsSameNameSuccessor() {
        fixture.prepare(entries = 1)
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holdNext = AtomicBoolean(false)
        fixture.ollamaRead = { token ->
            val result = client.await(token)
            if (holdNext.compareAndSet(true, false)) withContext(NonCancellable) {
                held.complete(Unit)
                release.await()
            }
            result
        }
        val owner = fixture.start()
        try {
            fixture.receipt("settle only the exact admitted Ollama lifetime") {
                assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
                val address = currentOllama().storage
                val target = requireNotNull(owner.dashboard().value)
                owner.refreshOllama(target)
                val retained = owner.readOllamaHistory(address) as OllamaHistoryRead.Ready
                assertEquals(1, retained.observations.size)
                val epoch = fixture.catalog.selectionEpoch.value
                assertTrue(owner.canDisplayOllamaHistory(target, address, epoch))
                assertFalse(owner.canDisplayOllamaHistory(target, address.copy(credentialSlot = java.util.UUID.randomUUID()), epoch))
                assertTrue(historyDirectory(address).isDirectory)
                assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic peer", key(SECOND)))
                val peer = currentOllama().storage
                assertTrue(owner.select(address.id))
                holdNext.set(true)
                coroutineScope {
                    val refresh = async { owner.refreshOllama(requireNotNull(owner.dashboard().value)) }
                    try {
                        held.await()
                        assertTrue(owner.ollamaUsage.value[address]?.refreshing == true)
                        assertTrue(owner.removeHistoryFree(address))
                        assertRemoved(address)
                        assertFalse(owner.canDisplayOllamaHistory(target, address, epoch))
                        assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
                        val successor = currentOllama().storage
                        assertNotEquals(address, successor)
                        release.complete(Unit)
                        refresh.join()
                        assertRemoved(address)
                        assertFalse(historyDirectory(successor).exists())
                        assertFalse(historyDirectory(peer).exists())
                        assertNull(owner.ollamaUsage.value[address])
                        assertEquals(OllamaHistoryRead.NotAddressable, owner.readOllamaHistory(address))
                    } finally { release.complete(Unit) }
                }
            }
        } finally { release.complete(Unit) }
        assertEquals(listOf(1, 1, 2, 1, 1), requests.toList())
    }

    @Test fun unavailableHistoryDoesNotReplaceUsableLiveBalanceAndCanRecoverOnNextRefresh() {
        fixture.prepare(entries = 0)
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        fixture.receipt("disk failure is distinct from key or provider failure") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            val address = currentOllama().storage
            val directory = historyDirectory(address)
            directory.writeText("unexpected synthetic path")
            val target = requireNotNull(owner.dashboard().value)
            owner.refreshOllama(target)
            val live = requireNotNull(owner.ollamaUsage.value[address]?.read?.success)
            assertTrue(live.balance is OllamaBalance.Legacy)
            assertEquals(OllamaHistoryWrite.UNAVAILABLE, live.historyWrite)
            assertEquals(OllamaHistoryRead.Unavailable, owner.readOllamaHistory(address))
            assertTrue(directory.delete())
            owner.refreshOllama(target)
            val recorded = requireNotNull(owner.ollamaUsage.value[address]?.read?.success)
            assertEquals(OllamaHistoryWrite.STORED, recorded.historyWrite)
        }
        reopen(install = false)
        assertTrue(history(currentOllama().storage).single().balance is OllamaBalance.Legacy)
        assertEquals(listOf(1, 1, 1), requests.toList()) // Local readback performs no provider read.
    }

    @Test fun dashboardConnectsMeasuredStrokesThroughMissingReadingsInBothWindows() {
        fixture.prepare(entries = 0)
        fixture.ollamaRead = client::await
        val owner = fixture.start()
        val end = Instant.parse("2027-01-15T02:30:00Z")
        val sessionReset = Instant.parse("2027-01-15T05:00:00Z")
        val weeklyReset = end.plusSeconds(302_400)
        fixture.aTransport.advance(0L, wallDeltaMillis = Duration.between(fixture.aTransport.clock.now().wall, end).toMillis())
        reply = Reply(200, """{"included":{
            "session":{"remaining_percent":13,"resets_at":"$sessionReset"},
            "weekly":{"remaining_percent":13,"resets_at":"$weeklyReset"}
            }}""")
        val address = fixture.receipt("connect and record the final live observation") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic Ollama", key(FIRST)))
            owner.refreshOllama(requireNotNull(owner.dashboard().value)) // Verification itself does not append history.
            currentOllama().storage
        }
        val remaining = listOf("85", "72", null, "20")
        val earlier = remaining.mapIndexed { index, value ->
            OllamaObservation(end.minusSeconds((4L - index) * 60_480),
                OllamaBalance.Legacy(null, OllamaBalance.Window(value?.toBigDecimal(), weeklyReset), null))
        } + remaining.mapIndexed { index, value ->
            OllamaObservation(end.minusSeconds((4L - index) * 1_800),
                OllamaBalance.Legacy(OllamaBalance.Window(value?.toBigDecimal(), sessionReset), null, null))
        }
        val rows = earlier + history(address).single()
        fixture.receipt("import both series with a keyed missing middle reading") {
            assertEquals(HistoryImportOutcome.Imported, owner.importOllamaHistory(address, OllamaHistoryDocument.encode(rows)) { true })
        }
        assertHistoryRows(rows, history(address))
        fixture.installActivity()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitTag("ollama-usage")
            for (window in listOf("SESSION", "WEEKLY")) {
                val tag = "ollama-current-$window"
                awaitTag("$tag-pace")
                withQuotaPixels(tag) { pixels ->
                    val primary = scenario.expectedRootColorScheme().primary.toArgb()
                    pixels.sample("solid stroke before missing reading", quotaPosition(0.15, 0.215), primary, true)
                    pixels.sample("solid bridge over missing reading", quotaPosition(0.30, 0.54), primary, true)
                    pixels.sample("solid stroke after missing reading", quotaPosition(0.45, 0.835), primary, true)
                }
            }
        }
    }

    @Test fun dashboardShowsCurrentPaceWithoutJoiningOldResetsOrChangingLongHistory() {
        fixture.prepare(entries = 1)
        fixture.ollamaRead = client::await
        val enrollments = CopyOnWriteArrayList<java.util.UUID>()
        fixture.enrollOllama = { enrollments.add(it) }
        val owner = fixture.start()
        val (first, peer) = fixture.receipt("seed exact accounts with different quota shapes") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic first", key(FIRST)))
            val first = currentOllama()
            owner.refreshOllama(requireNotNull(owner.dashboard().value)) // Different reset at the latest timestamp.
            reply = Reply(200, MONTHLY)
            assertEquals(OllamaConnectResult.Added, owner.connectOllama("Synthetic peer", key(SECOND)))
            val peer = currentOllama()
            assertTrue(owner.select(first.storage.id))
            first to peer
        }
        fixture.installActivity()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val session = "ollama-current-SESSION"
            val weekly = "ollama-current-WEEKLY"
            awaitTag("$session-pace")
            compose.onNodeWithTag("$session-plot").assertContentDescriptionEquals(
                chartCopy(R.string.usage_chart_key_latest, R.string.usage_chart_key_even))
            val at = fixture.aTransport.clock.now().wall
            // The first window has just one point. Another import below gives each current window
            // two eligible x positions and puts an incompatible observation between its measurements.
            assertQuotaPixels(scenario, session, 17.0 / 30.0, 0.375, reference = true)
            val earlierWeekly = OllamaObservation(at.minusSeconds(151_200), OllamaBalance.Legacy(null,
                OllamaBalance.Window(BigDecimal("85"), at.plusSeconds(302_400)), null))
            val earlierSession = OllamaObservation(at.minusSeconds(4_500), OllamaBalance.Legacy(
                OllamaBalance.Window(BigDecimal("35"), at.plusSeconds(9_000)), null, null))
            val preservedHistory = OllamaHistoryDocument.encode(listOf(earlierWeekly, earlierSession) + history(first.storage))
            assertEquals(HistoryImportOutcome.Imported, fixture.receipt("import prior measured points") {
                owner.importOllamaHistory(first.storage, preservedHistory) { true }
            })
            reply = Reply(200, """{"included":{
                "session":{"remaining_percent":25,"resets_at":"2027-01-15T10:30:00Z"},
                "weekly":{"remaining_percent":75,"resets_at":"2027-01-18T20:00:00Z"}
                },"purchased":{"balance_usd":0}}""")
            refreshFromAccessibility()
            awaitTag("$weekly-pace")
            val legend = chartCopy(R.string.usage_chart_key_measured, R.string.usage_chart_key_latest,
                R.string.usage_chart_key_even, R.string.usage_chart_key_trend)
            compose.waitUntil(8_000) { compose.onAllNodes(hasTestTag("$weekly-plot") and hasContentDescription(legend)).fetchSemanticsNodes().size == 1 }
            for ((tag, title, used) in listOf(Triple(session, "Five-hour window", 75), Triple(weekly, "Weekly window", 25))) {
                val card = hasAnyAncestor(hasTestTag("$tag-card"))
                compose.onNode(hasTestTag("$tag-title") and card).assertTextEquals(title)
                    .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
                compose.onNode(hasTestTag("$tag-pace") and card).assertExists()
                compose.onNode(hasTestTag("$tag-percent") and card).assertTextEquals("$used% used")
                compose.onNode(hasTestTag("$tag-plot") and card).assertContentDescriptionEquals(legend)
            }
            compose.onNodeWithTag("$session-pace").assertTextEquals("Above even pace · target 50%")
            compose.onNodeWithTag("$weekly-pace").assertTextEquals("Below even pace · target 50%")
            compose.onNodeWithTag("$session-reset-relative").assertTextEquals("Resets in 2h 30m")
                .assertContentDescriptionEquals("Resets in 2 hours 30 minutes")
            compose.onNodeWithTag("$weekly-reset-relative").assertTextEquals("Resets in 3d 12h")
                .assertContentDescriptionEquals("Resets in 3 days 12 hours")
            assertUsageCharts(session, weekly)
            assertQuotaPixels(scenario, session, 0.5, 0.75, reference = true, trendIntercept = 0.55)
            assertQuotaPixels(scenario, weekly, 0.5, 0.25, reference = true, trendIntercept = 0.05)
            compose.onNodeWithTag("$session-card").performScrollTo()
            assertPlatformScreenshot(compose, "ollama-usage-session-current", "$session-percent")
            compose.onNodeWithTag("$weekly-card").performScrollTo()
            assertPlatformScreenshot(compose, "ollama-usage-weekly-current", "$weekly-percent")
            compose.onNodeWithText("Purchased credits").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Balance: 0 USD").assertExists()
            assertUsageCharts(session, weekly)

            val beforeNavigation = requests.toList()
            val enrollmentsBeforeNavigation = enrollments.toList()
            val codexBefore = fixture.aTransport.requests.get()
            assertNoOllamaHistoryShortcut(compose)
            val rows = history(first.storage)
            assertEquals(4, rows.size)
            openAddressedSettings(compose, first.storage.id)
            compose.onNodeWithTag("dashboard-refresh").assertDoesNotExist()
            for (tag in listOf("history-export", "history-import")) {
                compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().assertIsEnabled()
            }
            pressFocusedBack(compose, "route-title")
            awaitTag("accounts-sheet")
            dismissAccounts(compose)
            awaitTag("ollama-usage")
            awaitTag("$weekly-pace")
            assertUsageCharts(session, weekly)
            assertEquals(beforeNavigation, requests.toList())
            assertEquals(enrollmentsBeforeNavigation, enrollments.toList())
            assertEquals(codexBefore, fixture.aTransport.requests.get())
            assertEquals(preservedHistory, OllamaHistoryDocument.encode(history(first.storage).dropLast(1)))

            assertStaleMeasuredWindows(scenario, session, weekly, at)
            assertEquals(beforeNavigation, requests.toList())
            reply = Reply(200, """{"included":{
                "session":{"remaining_percent":25},
                "weekly":{"remaining_percent":101,"resets_at":"2027-01-18T20:00:00Z"}
                }}""")
            refreshFromAccessibility()
            awaitTag("$weekly-no-info")
            compose.onNodeWithTag("$session-percent").assertTextEquals("75% used")
            compose.onNodeWithTag("$session-reset-relative").assertDoesNotExist()
            compose.onNodeWithTag("$session-plot").assertContentDescriptionEquals(chartCopy(R.string.usage_chart_key_latest))
            assertUsageCharts(session)
            compose.onNodeWithTag("$session-card").performScrollTo()
            assertPlatformScreenshot(compose, "ollama-usage-session-without-reset", "$session-percent")
            compose.onNodeWithTag("account-picker").performScrollTo()
            accountReplies = mapOf(2 to Reply(503)) // A stale peer reads, but failure must keep its monthly data.
            pick(peer)
            readFailure(R.string.ollama_read_failed)
            compose.onNodeWithText("Included monthly quota").assertExists()
            compose.onNodeWithText("Balance: 7.25 USD").assertExists()
            assertUsageCharts()
            assertNoOllamaHistoryShortcut(compose)
            assertTrue(history(peer.storage).isEmpty())
            assertEquals(5, history(first.storage).size)
            assertEquals(listOf(1, 1, 2, 1, 1, 2), requests.toList())
        }
    }

    private fun assertStaleMeasuredWindows(scenario: ActivityScenario<MainActivity>, session: String, weekly: String,
        observed: Instant) {
        val age = UsageRefresh.STALE_MILLIS
        val timestamp = observedLabel(scenario, observed, "Updated ")
        fixture.aTransport.advance(age - 1)
        awaitUi("clock ticks just before staleness") {
            compose.onAllNodes(hasTestTag("$session-reset-relative") and hasText("Resets in 2h 15m"))
                .fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithTag("ollama-status").assertDoesNotExist()
        for (tag in listOf(session, weekly)) compose.onNodeWithTag("$tag-pace").assertExists()
        fixture.aTransport.advance(1)
        status(R.string.dashboard_stale)
        assertUsageCharts(session, weekly)
        for ((tag, y, intercept) in listOf(Triple(session, 0.75, 0.55), Triple(weekly, 0.25, 0.05))) {
            compose.onNodeWithTag("$tag-pace").assertDoesNotExist()
            compose.onNodeWithTag("$tag-plot").assertContentDescriptionEquals(
                chartCopy(R.string.usage_chart_key_measured, R.string.usage_chart_key_latest))
            assertQuotaPixels(scenario, tag, 0.5, y, reference = false, trendIntercept = intercept, expectTrend = false)
        }
        compose.onNodeWithTag("ollama-observed-at").assertTextEquals(timestamp)
        val singletonLabel = observedLabel(scenario, observed, "")
        fixture.aTransport.advance(0L, wallDeltaMillis = -age - 1L)
        for (tag in listOf(session, weekly)) {
            awaitUi("clock rollback leaves only the original $tag observation") {
                compose.onAllNodes(hasTestTag("$tag-first") and hasText(singletonLabel)).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithTag("$tag-last").assertTextEquals(singletonLabel)
        }
        fixture.aTransport.advance(0L, wallDeltaMillis = age + 1L)
        awaitUi("unexpired verified windows restored after the clock catches up") {
            compose.onAllNodesWithTag("$session-reset-relative").fetchSemanticsNodes().size == 1
        }
        for ((tag, resetSeconds, y) in listOf(Triple(session, 9_000L, 0.75), Triple(weekly, 302_400L, 0.25))) {
            val wall = fixture.aTransport.clock.now().wall
            fixture.aTransport.advance(0L, wallDeltaMillis = java.time.Duration.between(wall, observed.plusSeconds(resetSeconds)).toMillis())
            awaitUi("only the observed point remains at $tag reset") {
                compose.onAllNodes(hasTestTag("$tag-first") and hasText(singletonLabel)).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithTag("$tag-last").assertTextEquals(singletonLabel)
            compose.onNodeWithTag("$tag-reset-relative").assertTextEquals(fixture.context.getString(R.string.time_awaiting_refresh))
            val priorIntercept = if (tag == session) 0.55 else 0.05
            assertQuotaPixels(scenario, tag, 0.5, y, reference = false, expiredBridge = priorIntercept + 0.15)
            if (tag == session) assertQuotaPixels(scenario, weekly, 0.5, 0.25, reference = false, trendIntercept = 0.05, expectTrend = false)
        }
        status(R.string.dashboard_stale)
        compose.onNodeWithTag("ollama-observed-at").assertTextEquals(timestamp)
    }

    /** The route uses eager content, so this also counts below-viewport Canvas semantics. */
    private fun assertUsageCharts(vararg tags: String) {
        compose.onNodeWithTag("ollama-usage").assertExists()
        compose.onNodeWithTag("ollama-history").assertDoesNotExist()
        compose.onAllNodes(SemanticsMatcher("chart canvas") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.endsWith("-canvas") == true
        }, useUnmergedTree = true).assertCountEquals(tags.size)
        for (tag in tags) compose.onNodeWithTag("$tag-canvas", useUnmergedTree = true).assertExists()
    }

    private fun quotaPosition(x: Double, y: Double) = PlotPosition.Available(x, y, PlotRenderDetail.APPROXIMATE)

    private fun chartCopy(vararg rows: Int) = rows.joinToString("\n") { fixture.context.getString(it) }

    private fun withQuotaPixels(tag: String, inspect: (HistoryAcceptancePixels) -> Unit) {
        val canvas = compose.onNodeWithTag("$tag-canvas", useUnmergedTree = true).performScrollTo()
            .assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
        val bitmap = canvas.captureToImage().asAndroidBitmap()
        try {
            val density = fixture.context.resources.displayMetrics.density
            assertEquals("Entire canvas is visible", (176 * density + 0.5f).toInt(), bitmap.height)
            val pixels = HistoryAcceptancePixels(bitmap, Rect(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat()), density)
            inspect(pixels)
        } finally { bitmap.recycle() }
    }

    private fun assertQuotaPixels(scenario: ActivityScenario<MainActivity>, tag: String, x: Double, used: Double,
        reference: Boolean, trendIntercept: Double? = null, expectTrend: Boolean = trendIntercept != null,
        expiredBridge: Double? = null) {
        withQuotaPixels(tag) { pixels ->
            val colors = scenario.expectedRootColorScheme()
            val trend = colors.onSurfaceVariant.toArgb()
            if (reference) pixels.dashes(HistoryChartLine(quotaPosition(0.0, 0.0), quotaPosition(1.0, 1.0)), colors.onSurfaceVariant.toArgb())
            else (55..85).forEach { n ->
                val fraction = n / 100.0
                pixels.sample("absent analytical reference", quotaPosition(fraction, fraction), colors.onSurfaceVariant.toArgb(), false)
            }
            val primary = colors.primary.toArgb()
            pixels.sample("current measured usage", quotaPosition(x, used), primary, true)
            // Right of the observed range: no measured line can mask the trend's dash gaps.
            val trendHits = (54..90).count { n ->
                val fraction = n / 100.0
                val y = if (trendIntercept == null) used else trendIntercept + 0.4 * fraction
                pixels.sample("observed trend", quotaPosition(fraction, y), trend, null)
            }
            if (expectTrend) {
                assertTrue("Actual translucent trend pixels: $trendHits", trendHits >= 6)
                assertTrue("Trend must leave actual dash gaps: $trendHits", trendHits <= 31)
            } else assertEquals("No analytical trend", 0, trendHits)
            if (trendIntercept != null) {
                pixels.sample("earlier measured usage", quotaPosition(0.25, trendIntercept + 0.1), primary, true)
                pixels.sample("excluded older reset", quotaPosition(0.5, 0.375), primary, false)
                pixels.sample("solid bridge within current reset", quotaPosition(0.375, trendIntercept + 0.15), primary, true)
            }
            if (expiredBridge != null) {
                pixels.sample("no carryover of the expired window's stroke", quotaPosition(0.375, expiredBridge), primary, false)
            }
        }
    }

    private fun assertNoStandaloneRefresh() {
        val refresh = fixture.context.getString(R.string.dashboard_refresh_action)
        compose.onNodeWithTag("ollama-refresh", useUnmergedTree = true).assertDoesNotExist()
        compose.onAllNodes(hasText(refresh) and hasClickAction()).assertCountEquals(0)
    }

    private fun dashboardRefreshAction(): () -> Boolean {
        assertDashboardRefreshAction(compose, enabled = true)
        return compose.onNodeWithTag("dashboard-refresh").fetchSemanticsNode()
            .config[SemanticsActions.CustomActions].single().action
    }

    private fun refreshFromAccessibility() {
        val refresh = dashboardRefreshAction()
        compose.runOnIdle { assertTrue(refresh()) }
    }

    private fun manualRefresh() = fixture.receipt("selected manual refresh") {
        fixture.owner.refreshOllama(requireNotNull(fixture.owner.dashboard().value))
    }

    private fun historyDirectory(address: AccountStorage) = OllamaHistoryStore.directory(fixture.directory, address)

    private fun assertHistoryRows(expected: List<OllamaObservation>, actual: List<OllamaObservation>) {
        // Independent SQLite reads materialize new objects; the document compares every row field in order.
        assertEquals(OllamaHistoryDocument.encode(expected), OllamaHistoryDocument.encode(actual))
    }

    private fun history(address: AccountStorage): List<OllamaObservation> {
        val result = fixture.receipt("read exact local Ollama history") { fixture.owner.readOllamaHistory(address) }
        assertTrue("Expected available local history, got $result", result is OllamaHistoryRead.Ready)
        return (result as OllamaHistoryRead.Ready).observations
    }

    private fun reopen(install: Boolean = true) {
        fixture.receipt("drain the previous process owner") { fixture.owner.shutdown() }
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") })
        fixture.start()
        if (install) fixture.installActivity()
    }

    private fun key(value: String) = requireNotNull(value.toOllamaKey())
    private fun slot(address: AccountStorage) = OllamaKeySlot(fixture.directory, fixture.context.packageName, address.credentialSlot)
    private fun aliasExists(address: AccountStorage) = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        .containsAlias("${fixture.context.packageName}.ollama-credentials.${address.credentialSlot}")

    private fun assertEncrypted(entry: CatalogEntry, expected: String) {
        val address = entry.storage
        val slot = slot(address)
        assertTrue(aliasExists(address))
        assertTrue("Opaque readback must match the addressed bearer", slot.read()?.copyBytes()?.contentEquals(expected.toByteArray()) == true)
        assertFalse("The ciphertext file must not contain the cleartext bearer", File(slot.directory, "key.bin").readBytes()
            .toString(Charsets.ISO_8859_1).contains(expected))
    }

    private fun assertRemoved(address: AccountStorage) {
        assertFalse(aliasExists(address))
        assertFalse(slot(address).directory.exists())
        assertFalse(historyDirectory(address).exists())
        assertNull(fixture.catalog.entry(address.id))
    }

    private fun assertNoCodexAuthority(entry: CatalogEntry) {
        assertNull(entry.partition)
        assertNull(fixture.owner.runtime(entry.storage.id))
        assertNull(fixture.owner.dashboard().value?.historyContext())
        assertFalse(File(fixture.directory, "usage-history-${entry.storage.id}").exists())
        assertFalse(fixture.keyExists(entry))
    }

    private fun currentOllama() = fixture.catalog.snapshot().let { snapshot ->
        snapshot.entries.single { it.storage.id == snapshot.selected && it.type == AccountType.OLLAMA_CLOUD }
    }

    private fun awaitSecondOllamaMonthlyUsage(first: CatalogEntry, name: String): CatalogEntry {
        val label = fixture.context.getString(R.string.ollama_account_label, name)
        val picker = compose.onAllNodes(hasTestTag("account-picker") and
            hasContentDescription(fixture.context.getString(R.string.account_picker_current, label)))
        val add = compose.onAllNodesWithTag("add-account-dialog")
        val heading = compose.onAllNodes(hasText("Included monthly quota") and
            hasAnyAncestor(hasTestTag("ollama-monthly-allowance")))
        var ready: CatalogEntry? = null
        var last = "not sampled"
        try {
            compose.waitUntil(8_000) {
                val pickerCount = picker.fetchSemanticsNodes().size
                val addCount = add.fetchSemanticsNodes().size
                val headingCount = heading.fetchSemanticsNodes().size
                val snapshot = fixture.catalog.snapshots.value
                val entry = snapshot.entries.singleOrNull {
                    it.type == AccountType.OLLAMA_CLOUD && it.name == name && it.storage.id != first.storage.id
                }
                val catalogSelected = entry?.let { it.storage.id == snapshot.selected } == true
                val ownerSelected = entry?.let { it.storage.id == fixture.owner.dashboard().value?.id } == true
                val monthly = entry?.let { fixture.owner.ollamaUsage.value[it.storage]?.read?.success?.balance } is OllamaBalance.Monthly
                last = "catalogSelected=$catalogSelected, ownerSelected=$ownerSelected, monthly=$monthly, " +
                    "matchingPicker=$pickerCount, addDialog=$addCount, mergedMonthlyHeading=$headingCount"
                ready = entry.takeIf { catalogSelected && ownerSelected && monthly &&
                    pickerCount == 1 && addCount == 0 && headingCount == 1 }
                ready != null
            }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError("Second Ollama Add renders $name Monthly Usage: $last", error)
        }
        return requireNotNull(ready)
    }

    private fun enterKey(value: String) { compose.onNodeWithTag("ollama-key").performTextReplacement(value) }
    private fun submit(value: String) { enterKey(value); click("add-account-submit") }
    private fun click(tag: String) { compose.onNodeWithTag(tag).performClick() }
    private fun scrollToClick(tag: String) { compose.onNodeWithTag(tag).performScrollTo().performClick() }
    private fun awaitUi(step: String, condition: () -> Boolean) {
        try { compose.waitUntil(8_000, condition = condition) }
        catch (error: ComposeTimeoutException) {
            throw AssertionError("$step: selected=${fixture.owner.dashboard().value?.id}, " +
                "saved=${fixture.catalog.snapshots.value.entries.map { it.storage.id }}, " +
                "Ollama=${fixture.owner.ollamaUsage.value}, requests=$requests", error)
        }
    }

    private fun awaitTag(tag: String) = awaitUi("exactly one $tag") { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
    private fun status(id: Int) {
        val expected = fixture.context.getString(id)
        awaitUi("render Ollama status $expected") {
            compose.onAllNodes(hasTestTag("ollama-status") and hasText(expected)).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithTag("ollama-status").assertTextEquals(expected)
    }

    private fun readFailure(reason: Int) {
        status(R.string.dashboard_error)
        val expected = fixture.context.getString(reason)
        val detail = hasAnyAncestor(hasTestTag("ollama-read-status")) and hasText(expected)
        awaitUi("render one Ollama read failure reason: $expected") {
            compose.onAllNodes(detail, useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
    }

    private fun assertUsageTimestamp(expected: String, name: String, fromHistory: Boolean) {
        val insideUsage = hasAnyAncestor(hasTestTag("ollama-usage"))
        awaitTag("ollama-observed-at")
        compose.onNode(hasTestTag("ollama-observed-at") and insideUsage).performScrollTo().assertTextEquals(expected).assertIsDisplayed()
        val accountHeading = hasText("$name · Ollama Cloud") or hasText("Ollama Cloud ($name)")
        compose.onNode(accountHeading and insideUsage, useUnmergedTree = true).assertDoesNotExist()
        val provenance = compose.onNode(hasTestTag("ollama-from-local-history") and insideUsage)
        if (fromHistory) provenance.assertTextEquals("From local history").assertIsDisplayed() else provenance.assertDoesNotExist()
    }

    private fun observedLabel(scenario: ActivityScenario<MainActivity>, at: Instant, prefix: String): String {
        var result: String? = null
        scenario.onActivity { activity ->
            val locale = activity.resources.configuration.locales[0]
            val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMdHHmm")
            val label = requireNotNull(TimePresentation.chartTime(at, ZoneId.systemDefault(), locale, pattern, truncateToHour = false))
            result = prefix + label
        }
        return requireNotNull(result)
    }
    private fun pick(entry: CatalogEntry) {
        openAccounts(compose)
        click("account-row-${entry.storage.id}")
        if (entry.type == AccountType.OLLAMA_CLOUD) awaitSelectedOllama(entry)
        else awaitUi("select Codex ${entry.storage.id}") { fixture.owner.dashboard().value?.id == entry.storage.id }
    }

    private fun awaitSelectedOllama(entry: CatalogEntry) {
        val label = fixture.context.getString(R.string.account_picker_current, "Ollama Cloud (${entry.name})")
        awaitUi("render selected Ollama Usage for ${entry.storage.id}") {
            fixture.owner.dashboard().value?.id == entry.storage.id &&
                compose.onAllNodes(hasTestTag("account-picker") and hasContentDescription(label)).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodesWithTag("ollama-usage").fetchSemanticsNodes().size == 1
        }
    }

    private data class Reply(val status: Int, val body: String = "")

    private companion object {
        const val FIRST = "synthetic-alpha-key-not-for-network"
        const val REPLACEMENT = "synthetic-replacement-key-not-for-network"
        const val SECOND = "synthetic-beta-key-not-for-network"
        const val LEGACY = """{"included":{"session":{"remaining_percent":62.5,"resets_at":"2027-01-15T10:10:00Z"}},"purchased":{"balance_usd":0}}"""
        const val MONTHLY = """{"included":{"balance_usd":7.25,"allowance_usd":20,"period":{"from":"2027-01-01T00:00:00Z"}}}"""
        const val MONTHLY_WITH_PURCHASED = """{"included":{"balance_usd":7.25,"allowance_usd":20},"purchased":{"balance_usd":11.5}}"""
        const val PERIOD_ONLY = """{"included":{"period":{"from":"2027-01-01T00:00:00Z"}}}"""
    }
}
