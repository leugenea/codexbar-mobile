package io.github.leugenea.codexbarmobile

import android.app.LocaleManager
import android.os.LocaleList
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.github.leugenea.codexbarmobile.account.AccountCatalog
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceResult
import io.github.leugenea.codexbarmobile.ollama.OllamaConnectResult
import io.github.leugenea.codexbarmobile.ollama.toOllamaKey
import io.github.leugenea.codexbarmobile.transport.ReadOperation
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigDecimal

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 33)
class UsageMessagesTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val fixture = AccountSelectionFixture()
    private val settings = HistoryAcceptanceSettings()
    private val transport get() = fixture.aTransport
    @Volatile private var reply = CompletableDeferred<OllamaBalanceResult>()

    @After fun cleanup() { try { fixture.cleanup() } finally { settings.restore() } }

    @Test fun englishUsageTransitionsOnBothProviders() = exercise("en-US", Copy(
        "Loading quotas…", "Unable to update usage", "Usage may be out of date", "Showing last known values",
        "Temporary provider or network failure", "Could not read quota data from Ollama.", "%s% used", "%s% left", "Updated ",
    ))

    @Test fun russianUsageTransitionsOnBothProviders() = exercise("ru-RU", Copy(
        "Загрузка квот…", "Не удалось обновить данные", "Данные об использовании могли устареть", "Показаны последние известные значения",
        "Временная ошибка сервиса или сети", "Не удалось получить данные о квотах от Ollama.", "Использовано %s\u00a0%", "Осталось %s\u00a0%", "Данные на ",
    ))

    private fun exercise(language: String, copy: Copy) {
        fixture.prepare(entries = 1)
        fixture.ollamaRead = { balance(38) }
        val firstOwner = fixture.start()
        fixture.receipt("save synthetic Ollama account without any history") {
            assertEquals(OllamaConnectResult.Added, firstOwner.connectOllama("Synthetic Ollama",
                requireNotNull("synthetic-usage-key-not-for-network".toOllamaKey())))
            firstOwner.shutdown()
        }
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") })
        fixture.ollamaRead = { reply.await() }
        fixture.start()
        fixture.installActivity()
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val locales = target.getSystemService(LocaleManager::class.java)
        val previous = locales.applicationLocales
        settings.apply(dark = true, font = 2f)
        try {
            locales.applicationLocales = LocaleList.forLanguageTags(language)
            // Keep the synthetic owner foreground lease across incidental Activity stop/start.
            val observer = fixture.observer()
            try {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    try {
                        settings.observe(compose, scenario, landscape = true, dark = true, font = 2f)
                        scenario.onActivity { assertEquals(language, it.resources.configuration.locales[0].toLanguageTag()) }
                        exerciseOllama(copy, language.substringBefore('-'))
                        exerciseCodex(copy, language.substringBefore('-'))
                    } finally {
                        reply.complete(OllamaBalanceResult.HttpFailure(503))
                        transport.releaseHeld()
                    }
                }
            } finally { fixture.stop(observer) }
        } finally { locales.applicationLocales = previous }
    }

    private fun exerciseOllama(copy: Copy, language: String) {
        val view = ReadView("ollama", "ollama-current-SESSION", "ollama-current-WEEKLY", weeklyUsed = 63, copy = copy)
        val failure = OllamaBalanceResult.HttpFailure(503)
        view.loading()
        reply.complete(failure)
        view.failure(copy.ollamaReason)
        view.noObservation()

        reply = CompletableDeferred(balance(38))
        refresh()
        val original = view.current(38)
        view.captureWideQuota("usage-quota-$language-ollama-five-hour-landscape-dark-2x", "ollama-current-SESSION-title")
        reply = CompletableDeferred()
        refresh()
        view.hold(38, original)
        reply.complete(failure)
        view.failure(copy.ollamaReason, retained = true)
        view.retains(38, original)

        transport.advance(UsageRefresh.STALE_MILLIS)
        view.failure(copy.ollamaReason, retained = true, stale = true)
        view.retains(38, original)
    }

    private fun exerciseCodex(copy: Copy, language: String) {
        val view = ReadView("dashboard", "live-five-hour", "live-weekly", weeklyUsed = 88, copy = copy)
        transport.usageStatus = 503
        transport.heldPath = ReadOperation.USAGE.path
        compose.onNodeWithTag("account-picker").performScrollTo().performClick()
        compose.onNodeWithTag("account-row-${fixture.a.storage.id}").performClick()
        view.loading { transport.liveHeldCall(ReadOperation.USAGE.path) != null }
        compose.onNodeWithTag("ollama-read-status").assertDoesNotExist()
        compose.onNodeWithTag("ollama-observed-at").assertDoesNotExist()
        compose.onNodeWithTag("ollama-current-SESSION-percent").assertDoesNotExist()
        compose.onAllNodesWithText(copy.ollamaReason).assertCountEquals(0)

        transport.releaseHeld()
        view.failure(copy.codexReason)
        view.noObservation()
        val failed = fixture.runtime(fixture.a).state.value.refresh
        assertFalse("First Codex 503 flight must have settled: $failed", failed.refreshing)
        val retryAt = requireNotNull(failed.usage.attempt?.notBeforeMillis) { "Missing Codex 503 retry floor: $failed" }
        val remaining = retryAt - transport.clock.now().monotonicMillis
        assertTrue("Frozen fake clock must precede the Codex retry floor: $remaining ms", remaining > 0)
        val path = ReadOperation.USAGE.path
        val readsBeforeRecovery = transport.counts().getValue(path)
        transport.usageStatus = 200
        // The fake retry pause does not advance the clock; open the exact admission boundary.
        transport.advance(remaining)
        refresh()
        val original = view.current(12)
        assertEquals("Codex recovery must admit exactly one usage GET", readsBeforeRecovery + 1, transport.counts().getValue(path))
        view.captureWideQuota("usage-quota-$language-codex-five-hour-landscape-dark-2x", "history-chart-five-hour-title")

        transport.usageStatus = 503
        transport.heldPath = ReadOperation.USAGE.path
        refresh()
        view.hold(12, original) { transport.liveHeldCall(ReadOperation.USAGE.path) != null }
        transport.releaseHeld()
        view.failure(copy.codexReason, retained = true)
        view.retains(12, original)

        transport.advance(UsageRefresh.STALE_MILLIS)
        view.failure(copy.codexReason, retained = true, stale = true)
        view.retains(12, original)
        transport.usageStatus = 200
        transport.usageBody = NavigationTransport.USAGE.replace("12.375", "27")
        refresh()
        val recovered = view.current(27)
        assertNotEquals(original, recovered)

        val quotaValues = hasTestTag("live-five-hour-percent") or hasTestTag("live-five-hour-left") or hasTestTag("live-five-hour-reset-relative") or
            hasTestTag("live-weekly-percent") or hasTestTag("live-weekly-left") or hasTestTag("live-weekly-reset-relative")
        transport.usageBody = "{}"
        // Distinguish observation minutes without waking the monotonic poll/retry scheduler.
        transport.advance(0, wallDeltaMillis = UsageRefresh.POLL_MILLIS)
        refresh()
        val empty = view.currentWithoutValues(quotaValues)
        assertNotEquals(recovered, empty)

        transport.usageStatus = 503
        transport.heldPath = path
        transport.advance(0, wallDeltaMillis = UsageRefresh.POLL_MILLIS)
        refresh()
        compose.waitUntil("Codex: failed refresh after empty success reaches transport", 10_000) {
            transport.liveHeldCall(path) != null
        }
        transport.releaseHeld()
        view.failure(copy.codexReason)
        assertEquals(empty, view.timestamp())
        compose.onAllNodes(quotaValues, useUnmergedTree = true).assertCountEquals(0)
    }

    private fun refresh() {
        val action = compose.onNodeWithTag("dashboard-refresh").fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnIdle { assertTrue(action.action()) }
    }

    private fun balance(used: Int) = OllamaBalanceResult.Available(OllamaBalance.Legacy(
        OllamaBalance.Window(BigDecimal(100 - used), transport.clock.now().wall.plusSeconds(3600)),
        OllamaBalance.Window(BigDecimal("37.5"), transport.clock.now().wall.plusSeconds(86_400)), BigDecimal.ZERO,
    ))

    private inner class ReadView(private val tag: String, private val session: String, private val weekly: String,
        private val weeklyUsed: Int, private val copy: Copy) {
        private val region = "$tag-read-status"
        private val observedAt = "$tag-observed-at"
        private val refreshing = hasTestTag("dashboard-refresh-indicator")
        private fun text(label: String) = hasAnyAncestor(hasTestTag(region)) and hasText(label)
        private fun count(matcher: SemanticsMatcher) = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size
        private fun assertPolite() = compose.onNodeWithTag(region, useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        private fun await(step: String, predicate: () -> Boolean) = compose.waitUntil("$tag: $step", 10_000, predicate)

        fun loading(held: () -> Boolean = { true }) {
            await("first quota read in flight") { held() && count(text(copy.loading)) == 1 && count(refreshing) == 1 }
            assertPolite()
            noObservation()
        }

        fun noObservation() {
            compose.onNodeWithTag(observedAt).assertDoesNotExist()
            for (window in listOf(session, weekly)) {
                compose.onNodeWithTag("$window-percent").assertDoesNotExist()
                compose.onNodeWithTag("$window-left").assertDoesNotExist()
            }
            assertEquals(0, count(text(copy.lastKnown)))
            assertEquals(0, count(text(copy.stale)))
        }

        fun current(percent: Int): String {
            val value = hasTestTag("$session-percent") and hasText(copy.percent.replace("%s", percent.toString()))
            await("value $percent rendered after recovery") { count(value) == 1 && count(refreshing) == 0 }
            assertPolite()
            assertNoWarning()
            val timestamp = timestamp()
            assertTrue(timestamp.startsWith(copy.updated))
            retains(percent, timestamp)
            return timestamp
        }

        fun currentWithoutValues(values: SemanticsMatcher): String {
            await("empty success rendered with an observation time") {
                count(values) == 0 && count(hasTestTag(observedAt)) == 1 && count(refreshing) == 0
            }
            assertPolite()
            assertNoWarning()
            return timestamp().also { assertTrue(it.startsWith(copy.updated)) }
        }

        fun hold(percent: Int, original: String, held: () -> Boolean = { true }) {
            await("refresh is held while data remains visible") { held() && count(refreshing) == 1 }
            assertPolite()
            assertNoWarning()
            retains(percent, original)
        }

        fun failure(reason: String, retained: Boolean = false, stale: Boolean = false) {
            await("failure with retained=$retained stale=$stale") {
                count(text(copy.failure)) == 1 && count(text(reason)) == 1 && count(refreshing) == 0 &&
                    (!stale || count(text(copy.stale)) == 1)
            }
            assertPolite()
            assertEquals(0, count(text(copy.loading)))
            assertEquals(if (retained) 1 else 0, count(text(copy.lastKnown)))
            assertEquals(if (stale) 1 else 0, count(text(copy.stale)))
        }

        fun retains(percent: Int, original: String) {
            for ((window, used) in listOf(session to percent, weekly to weeklyUsed)) {
                compose.onNodeWithTag("$window-percent").assertTextEquals(copy.percent.replace("%s", used.toString()))
                compose.onNodeWithTag("$window-left").assertTextEquals(copy.left.replace("%s", (100 - used).toString()))
            }
            assertEquals(original, timestamp())
            compose.onNodeWithTag("$tag-from-local-history").assertDoesNotExist()
        }

        fun captureWideQuota(name: String, firstTitle: String) {
            val native = HistoryAcceptanceCapture(compose)
            native.label(observedAt)
            for (window in listOf(session, weekly)) {
                val usedLayout = native.label("$window-percent")
                val leftLayout = native.label("$window-left")
                val used = compose.onNodeWithTag("$window-percent").fetchSemanticsNode()
                val left = compose.onNodeWithTag("$window-left").fetchSemanticsNode()
                assertEquals(2f, usedLayout.layoutInput.density.fontScale, 0f)
                assertEquals(2f, leftLayout.layoutInput.density.fontScale, 0f)
                assertEquals("Side-by-side quota baselines in landscape", used.positionInRoot.y + usedLayout.firstBaseline,
                    left.positionInRoot.y + leftLayout.firstBaseline, 1f)
                assertTrue("Remaining is opposite used in landscape", used.positionInRoot.x + used.size.width < left.positionInRoot.x)
            }
            native.label(firstTitle)
            assertPlatformScreenshot(compose, name, "$session-left")
        }

        fun timestamp() = compose.onNodeWithTag(observedAt).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        private fun assertNoWarning() = listOf(copy.loading, copy.failure, copy.lastKnown, copy.stale, copy.codexReason, copy.ollamaReason)
            .forEach { assertEquals(it, 0, count(text(it))) }
    }

    private data class Copy(val loading: String, val failure: String, val stale: String, val lastKnown: String,
        val codexReason: String, val ollamaReason: String, val percent: String, val left: String, val updated: String)
}
