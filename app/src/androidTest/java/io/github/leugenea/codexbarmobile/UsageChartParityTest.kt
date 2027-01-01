package io.github.leugenea.codexbarmobile

import android.app.LocaleManager
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.github.leugenea.codexbarmobile.UsageChartSymbol.*
import io.github.leugenea.codexbarmobile.account.AccountCatalog
import io.github.leugenea.codexbarmobile.account.AccountType
import io.github.leugenea.codexbarmobile.account.CatalogEntry
import io.github.leugenea.codexbarmobile.history.*
import io.github.leugenea.codexbarmobile.ollama.*
import io.github.leugenea.codexbarmobile.transport.ReadOperation
import io.github.leugenea.codexbarmobile.transport.TransportResult
import io.github.leugenea.codexbarmobile.usage.PayloadResult
import io.github.leugenea.codexbarmobile.usage.UsageResponseParser
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 33)
class UsageChartParityTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val fixture = AccountSelectionFixture()
    private val settings = HistoryAcceptanceSettings()
    private val transport get() = fixture.aTransport
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ollamaReads = AtomicInteger()
    @Volatile private var reply = CompletableDeferred<OllamaBalanceResult>()
    private val failure = OllamaBalanceResult.HttpFailure(503)
    private val path = ReadOperation.USAGE.path
    private val keys = UsageChartKeyChecks(compose, fixture)

    @After fun cleanup() { try { fixture.cleanup() } finally { settings.restore() } }

    @Test fun englishNarrowUsageParity() = exercise("en-US", "Refresh", "Five-hour window", "Weekly window", "%s%% used")
    @Test fun russianNarrowUsageParity() = exercise("ru-RU", "Обновить", "Пятичасовой период", "Недельный период", "Использовано %s\u00a0%%")

    @Test fun codexCountdownSurvivesOnlyCredibleWallTime() = rollback(codexSelected = true)
    @Test fun ollamaCountdownSurvivesOnlyCredibleWallTime() = rollback(codexSelected = false)

    @Test fun darkLandscapeKeysFollowTheExactAccountAndRenderRealEdgeAndOverlappingMeasurements() {
        val start = Instant.parse("2027-01-16T00:00:00Z")
        val initial = edgeRow(start, start, 0)
        val peer = prepare(emptyList(), initial)
        val codex = Quotas("dashboard", "history-chart-five-hour", "history-chart-weekly", "live-five-hour", "live-weekly")
        val ollama = Quotas("ollama", "ollama-current-SESSION", "ollama-current-WEEKLY")
        val locales = instrumentation.targetContext.getSystemService(LocaleManager::class.java)
        val previous = locales.applicationLocales
        val observer = fixture.observer()
        try {
            locales.applicationLocales = LocaleList.forLanguageTags("ru-RU")
            settings.apply(dark = true, font = 2f)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                try { landscapeKeys(scenario, peer, codex, ollama, initial) }
                finally { reply.complete(failure) }
            }
        } finally {
            try { fixture.stop(observer) } finally { locales.applicationLocales = previous }
        }
    }

    private fun landscapeKeys(scenario: ActivityScenario<MainActivity>, peer: CatalogEntry, codex: Quotas, ollama: Quotas, initial: Row) {
        val density = observedConfiguration(scenario, "ru-RU", landscape = true, dark = true)
        val primary = scenario.expectedRootColorScheme().primary.toArgb()
        val loading = copy(scenario, R.string.dashboard_loading_quotas)
        keys.awaitAccount(scenario, peer, hasTestTag("ollama-status") and hasText(loading))
        assertNoKeys(ollama)
        reply.complete(initial.balance())
        singletonKeys(scenario, peer, ollama, density, primary)
        pick(fixture.a)
        singletonKeys(scenario, fixture.a, codex, density, primary)

        val nearZero = edgeRow(initial.at, initial.at.plusSeconds(360), 2)
        advanceEdge(scenario, fixture.a, codex, nearZero)
        pixels(codex.five, density) { marker(position(0.02, 0.02), primary) }
        val high = edgeRow(initial.at, initial.at.plusSeconds(13_320), 74)
        advanceEdge(scenario, fixture.a, codex, high)
        overlap(scenario, fixture.a, codex, density, primary, "codex")

        // A genuine owner selection change while a key window still owns input must retire that window.
        keys.open(scenario, codex.week, R.string.live_weekly, density, fullUsageChartKey)
        keys.enterDialogKeyboardMode(codex.week)
        fixture.select(peer)
        keys.awaitWindow(scenario, peer, ollama.five, fullUsageChartKey, absent = "${codex.week}-key-dialog")
        keys.awaitWindow(scenario, peer, ollama.week, fullUsageChartKey, absent = "${codex.week}-key-dialog")
        keys.assertNoSwitchFocus(scenario, ollama.five, ollama.week)
        overlap(scenario, peer, ollama, density, primary, "ollama")
    }

    private fun singletonKeys(scenario: ActivityScenario<MainActivity>, entry: CatalogEntry, quota: Quotas, density: Float, primary: Int) {
        val expected = listOf(LATEST, EVEN)
        for ((window, y, title) in listOf(Triple(quota.five, 0.0, R.string.live_five_hour), Triple(quota.week, 1.0, R.string.live_weekly))) {
            keys.awaitWindow(scenario, entry, window, expected)
            pixels(window, density) {
                marker(position(0.0, y), primary)
                sample("singleton does not repeat at the opposite edge", position(1.0, y), primary, false)
            }
            keys.open(scenario, window, title, density, expected)
            keys.close(window, back = true)
        }
    }

    private fun assertNoKeys(quota: Quotas) {
        for (window in listOf(quota.five, quota.week)) {
            compose.onNodeWithTag("$window-plot").assertDoesNotExist()
            compose.onNodeWithTag("$window-key").assertDoesNotExist()
        }
    }

    private fun advanceEdge(scenario: ActivityScenario<MainActivity>, entry: CatalogEntry, quota: Quotas, row: Row) {
        precisionRow(row)
        refresh(copy(scenario, R.string.dashboard_refresh_action))
        val updated = copy(scenario, R.string.dashboard_updated, observedLabel(scenario, row.at))
        keys.awaitAccount(scenario, entry, hasTestTag("${quota.status}-observed-at") and hasText(updated))
        keys.awaitWindow(scenario, entry, quota.five, fullUsageChartKey)
    }

    private fun overlap(scenario: ActivityScenario<MainActivity>, entry: CatalogEntry, quota: Quotas, density: Float, primary: Int, provider: String) {
        pixels(quota.five, density) {
            for (p in listOf(0.12, 0.31, 0.54)) sample("solid measurement over two coincident guides", position(p, p), primary, true)
            marker(position(0.74, 0.74), primary)
            sample("guides extend beyond the measurement without extending its paint", position(0.91, 0.91), primary, false)
        }
        val canvas = "${quota.five}-canvas"
        assertPlatformScreenshot(compose, "usage-chart-overlap-ru-$provider-landscape-dark", canvas, node(canvas))
        exerciseKeys(scenario, entry, quota, density, "ru-$provider-landscape-dark", landscape = true)
    }

    private fun edgeRow(start: Instant, at: Instant, used: Int): Row {
        val five = start.plusSeconds(18_000)
        val week = start.plusSeconds(604_800)
        return Row(at, """{"rate_limit":{"primary_window":{"limit_window_seconds":18000,"reset_at":${five.epochSecond},"used_percent":$used},"secondary_window":{"limit_window_seconds":604800,"reset_at":${week.epochSecond},"used_percent":100}}}""",
            """{"included":{"session":{"resets_at":"$five","remaining_percent":${100 - used}},"weekly":{"resets_at":"$week","remaining_percent":0}}}""")
    }

    private fun matrix() = instrumentation.context.assets.open("usage-parity.tsv").bufferedReader().useLines { lines ->
        lines.map { line ->
            val (at, codex, ollama) = line.split('\t')
            Row(Instant.parse(at), codex, ollama)
        }.toList()
    }

    private fun rollback(codexSelected: Boolean) {
        val matrix = matrix()
        val active = matrix.single { it.at == Instant.parse("2027-01-16T10:00:00Z") }
        val recovery = matrix.single { it.at == active.at.plusSeconds(60) }
        prepare(matrix, active)
        reply.complete(active.balance())
        val quota = if (codexSelected) Quotas("dashboard", "history-chart-five-hour", "history-chart-weekly", "live-five-hour", "live-weekly")
            else Quotas("ollama", "ollama-current-SESSION", "ollama-current-WEEKLY")
        val locales = instrumentation.targetContext.getSystemService(LocaleManager::class.java)
        val previous = locales.applicationLocales
        val observer = fixture.observer()
        try {
            locales.applicationLocales = LocaleList.forLanguageTags("en-US")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                if (codexSelected) pick(fixture.a)
                fresh(quota, "Refresh")
                val original = copy(scenario, R.string.dashboard_updated, observedLabel(scenario, active.at))
                val reads = transport.counts() to ollamaReads.get()
                assertRetained(scenario, quota, original, "%s%% used")
                assertCountdown(quota, 37)

                val beforeCutoff = UsageRefresh.STALE_MILLIS - 1
                transport.advance(beforeCutoff, -60_000L)
                awaitNoCountdown(quota, "rollback at 14:59.999")
                node("${quota.status}-status").assertDoesNotExist()
                assertRetained(scenario, quota, original, "%s%% used")

                transport.advance(1, 60_000L)
                val stale = copy(scenario, R.string.dashboard_stale)
                awaitText("merely stale at 15:00", "${quota.status}-status", stale)
                assertCountdown(quota, 37)
                moveWall(active.at.minusSeconds(60))
                awaitNoCountdown(quota, "rollback at 15:00 with stale banner")
                node("${quota.status}-status").assertTextEquals(stale)
                assertRetained(scenario, quota, original, "%s%% used")
                assertEquals("Display ticks must not perform provider reads", reads, transport.counts() to ollamaReads.get())

                failAndRecover(scenario, quota, codexSelected, original, recovery)
            }
        } finally {
            try { fixture.stop(observer) } finally { locales.applicationLocales = previous }
        }
    }

    private fun failAndRecover(scenario: ActivityScenario<MainActivity>, quota: Quotas, codexSelected: Boolean,
        original: String, recovery: Row) {
        val before = codexReads() to ollamaReads.get()
        transport.usageStatus = 503
        reply = CompletableDeferred(failure)
        refresh("Refresh")
        awaitText("failed refresh retained original observation", "${quota.status}-status", copy(scenario, R.string.dashboard_error))
        awaitText("retained error remains stale", "${quota.status}-stale", copy(scenario, R.string.dashboard_stale))
        node("${quota.status}-last-known").assertTextEquals(copy(scenario, R.string.dashboard_last_known))
        val reason = if (codexSelected) R.string.dashboard_read_transient else R.string.ollama_read_failed
        compose.onNode(hasAnyAncestor(hasTestTag("${quota.status}-read-status")) and hasText(copy(scenario, reason)),
            useUnmergedTree = true).assertExists()
        assertRetained(scenario, quota, original, "%s%% used")
        awaitNoCountdown(quota, "rollback during retained failure")
        compose.waitUntil("failed refresh indicator cleared", 10_000) { !exists("dashboard-refresh-indicator") }
        val afterFailure = if (codexSelected) (before.first + 3) to before.second else before.first to (before.second + 1)
        assertEquals("Only manual failure and its provider retry policy read", afterFailure, codexReads() to ollamaReads.get())

        transport.usageStatus = 200
        transport.usageBody = recovery.codex
        reply = CompletableDeferred(recovery.balance())
        if (codexSelected) {
            val retryAt = requireNotNull(fixture.runtime(fixture.a).state.value.refresh.usage.attempt?.notBeforeMillis)
            transport.advance((retryAt - transport.clock.now().monotonicMillis).coerceAtLeast(0), 0)
        }
        moveWall(recovery.at)
        refresh("Refresh")
        val updated = copy(scenario, R.string.dashboard_updated, observedLabel(scenario, recovery.at))
        awaitText("new live observation", "${quota.status}-observed-at", updated)
        fresh(quota, "Refresh")
        node("${quota.status}-last-known").assertDoesNotExist()
        node("${quota.status}-stale").assertDoesNotExist()
        node("${quota.fiveValue}-percent").assertTextEquals("8% used")
        node("${quota.fiveValue}-left").assertTextEquals("92% left")
        node("${quota.weekValue}-percent").assertTextEquals("31% used")
        node("${quota.weekValue}-left").assertTextEquals("69% left")
        assertCountdown(quota, 36)
        val afterRecovery = if (codexSelected) (afterFailure.first + 1) to afterFailure.second
            else afterFailure.first to (afterFailure.second + 1)
        assertEquals("Recovery must perform exactly one selected usage read", afterRecovery, codexReads() to ollamaReads.get())
    }

    private fun assertCountdown(quota: Quotas, minutes: Int) {
        for (window in listOf(quota.fiveValue, quota.weekValue)) {
            val tag = "$window-reset-relative"
            val visible = "Resets in 2h ${minutes}m"
            awaitText("credible relative countdown", tag, visible)
            node(tag).performScrollTo().assertIsDisplayed().assertTextEquals(visible)
                .assertContentDescriptionEquals("Resets in 2 hours $minutes minutes")
        }
    }

    private fun awaitNoCountdown(quota: Quotas, step: String) {
        val tagged = hasTestTag("${quota.fiveValue}-reset-relative") or hasTestTag("${quota.weekValue}-reset-relative")
        val visibleOrSpoken = hasText("Resets in", substring = true) or hasContentDescription("Resets in", substring = true)
        // Catch leakage even if the time node is removed but its description survives on a parent.
        val countdown = tagged or visibleOrSpoken
        compose.waitUntil("${quota.status}: $step suppresses both visible and spoken countdowns", 10_000) {
            compose.onAllNodes(countdown, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() &&
                compose.onAllNodes(countdown).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun exercise(language: String, refreshLabel: String, fiveTitle: String, weekTitle: String, percent: String) {
        val matrix = matrix()
        val active = matrix[4]
        val rollover = matrix[5]
        val peer = prepare(matrix, active)
        settings.narrowPhone()
        settings.apply(dark = false, font = 2f)
        val locales = instrumentation.targetContext.getSystemService(LocaleManager::class.java)
        val previous = locales.applicationLocales
        val previousZone = TimeZone.getDefault()
        val observer = fixture.observer()
        try {
            locales.applicationLocales = LocaleList.forLanguageTags(language)
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                try {
                    val density = observedConfiguration(scenario, language, landscape = false, dark = false)
                    val primary = scenario.expectedRootColorScheme().primary.toArgb()
                    val ollama = Quotas("ollama", "ollama-current-SESSION", "ollama-current-WEEKLY")
                    val codex = Quotas("dashboard", "history-chart-five-hour", "history-chart-weekly", "live-five-hour", "live-weekly")
                    val loading = copy(scenario, R.string.dashboard_loading_quotas)

                    firstLoad(ollama, loading) { ollamaReads.get() == 1 }
                    reply.complete(active.balance())
                    fresh(ollama, refreshLabel)
                    val original = copy(scenario, R.string.dashboard_updated, observedLabel(scenario, active.at))
                    assertEquals(original, timestamp(ollama))
                    fixture.receipt("import original Ollama rows including the unmeasured row") {
                        val encoded = OllamaHistoryDocument.encode(matrix.take(5).map { row ->
                            OllamaObservation(row.at, (row.balance() as OllamaBalanceResult.Available).balance)
                        })
                        assertEquals(HistoryImportOutcome.Imported, fixture.owner.importOllamaHistory(peer.storage, encoded) { true })
                    }
                    // The rendered trend is an observable receipt that the imported rows reached this Canvas.
                    awaitText("Ollama imported plot", "${ollama.five}-plot", keys.copyFor(scenario, fullUsageChartKey), description = true)
                    freshWindows(scenario, ollama, fiveTitle, weekTitle, percent, Locale.forLanguageTag(language).language)
                    bridge(ollama, density, primary)
                    exerciseKeys(scenario, peer, ollama, density, "${Locale.forLanguageTag(language).language}-ollama-portrait-light")
                    node("ollama-purchased-balance").assertTextEquals(copy(scenario, R.string.ollama_field,
                        copy(scenario, R.string.ollama_balance), "7 ${copy(scenario, R.string.ollama_currency)}"))

                    reply = CompletableDeferred()
                    heldFailure(scenario, ollama, refreshLabel, original, percent, { ollamaReads.get().toLong() },
                        release = { reply.complete(failure) })
                    stale(scenario, ollama, original, density, primary)
                    assertEquals("Ollama controls never read the unselected Codex account", 0L, codexReads())

                    // Evaluate the newly selected account at the same wall instant; never rewind the monotonic counter.
                    moveWall(active.at)
                    transport.heldPath = path
                    pick(fixture.a)
                    firstLoad(codex, loading) { transport.liveHeldCall(path) != null }
                    node("ollama-observed-at").assertDoesNotExist()
                    node("${ollama.five}-canvas").assertDoesNotExist()
                    assertEquals(2, ollamaReads.get())
                    transport.releaseHeld()
                    fresh(codex, refreshLabel)
                    assertEquals(original, timestamp(codex))
                    awaitText("Codex admitted matching observation", "${codex.five}-pace", targetLabel(scenario, R.string.dashboard_over_pace, "50"))
                    freshWindows(scenario, codex, fiveTitle, weekTitle, percent, Locale.forLanguageTag(language).language)
                    bridge(codex, density, primary)
                    exerciseKeys(scenario, fixture.a, codex, density, "${Locale.forLanguageTag(language).language}-codex-portrait-light")

                    transport.usageStatus = 503
                    transport.heldPath = path
                    heldFailure(scenario, codex, refreshLabel, original, percent, ::codexReads, release = transport::releaseHeld)
                    stale(scenario, codex, original, density, primary)
                    assertEquals("Codex controls never read the unselected Ollama account", 2, ollamaReads.get())

                    // The next response belongs to a different five-hour key but the same weekly key.
                    transport.usageStatus = 200
                    transport.usageBody = rollover.codex
                    reply = CompletableDeferred(rollover.balance())
                    transport.advance(Duration.between(transport.clock.now().wall, rollover.at).toMillis())
                    refresh(refreshLabel)
                    rolled(scenario, codex, original, density, primary, percent)
                    val successorTime = timestamp(codex)
                    assertEquals(copy(scenario, R.string.dashboard_updated, observedLabel(scenario, rollover.at)), successorTime)
                    pick(peer)
                    rolled(scenario, ollama, original, density, primary, percent)
                    node("dashboard-observed-at").assertDoesNotExist()
                    assertEquals("Both providers display the successor's observation time", successorTime, timestamp(ollama))

                    // The translated windows have identical usage and time-to-reset, but different endpoint precision.
                    val locale = Locale.forLanguageTag(language)
                    val aligned = matrix.single { it.at == Instant.parse("2027-01-20T09:30:00Z") }
                    val minute = matrix.single { it.at == Instant.parse("2027-01-21T10:07:59Z") }
                    val alignedAxes = AxisCopy(locale, "2027-01-20T07:00", "2027-01-13T12:00", "2027-01-20T12:00", "2027-01-20T09:30")
                    val minuteAxes = AxisCopy(locale, "2027-01-21T07:37", "2027-01-14T12:37", "2027-01-21T12:37", "2027-01-21T10:07")
                    precisionRow(aligned)
                    refresh(refreshLabel)
                    precisionAxes(ollama, alignedAxes)
                    pick(fixture.a)
                    precisionAxes(codex, alignedAxes)
                    precisionRow(minute)
                    refresh(refreshLabel)
                    precisionAxes(codex, minuteAxes, capture = true)
                    pick(peer)
                    precisionAxes(ollama, minuteAxes, capture = true)
                } finally {
                    reply.complete(failure)
                    transport.releaseHeld()
                }
            }
        } finally {
            try { fixture.stop(observer) } finally {
                try { locales.applicationLocales = previous } finally { TimeZone.setDefault(previousZone) }
            }
        }
    }

    private fun observedConfiguration(scenario: ActivityScenario<MainActivity>, language: String, landscape: Boolean, dark: Boolean): Float {
        settings.observe(compose, scenario, landscape, dark, font = 2f)
        val expected = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        var density = 0f
        var last = "not observed"
        try {
            compose.waitUntil("Usage Activity $language orientation=$expected dark=$dark fontScale=2.0", 10_000) {
                var matching = false
                scenario.onActivity {
                    val config = it.resources.configuration
                    val actualLanguage = config.locales[0].toLanguageTag()
                    val night = config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                    density = it.resources.displayMetrics.density
                    last = "locale=$actualLanguage orientation=${config.orientation} dark=$night fontScale=${config.fontScale} density=$density"
                    matching = actualLanguage == language && config.orientation == expected && night == dark && config.fontScale == 2f
                }
                val roots = compose.onAllNodes(isRoot()).fetchSemanticsNodes()
                val width = (roots.singleOrNull()?.boundsInRoot?.width ?: 0f) / density
                last += " rootWidthDp=$width"
                matching && (if (landscape) width > 320f else width in 319f..321f)
            }
        } catch (error: ComposeTimeoutException) { throw AssertionError("Usage Activity configuration: last observed $last", error) }
        return density
    }

    private fun precisionRow(row: Row) {
        transport.usageBody = row.codex
        reply = CompletableDeferred(row.balance())
        transport.advance(UsageRefresh.STALE_MILLIS, Duration.between(transport.clock.now().wall, row.at).toMillis())
    }

    private fun precisionAxes(quota: Quotas, copy: AxisCopy, capture: Boolean = false) {
        awaitText("Updated remains independent of the Usage axis", "${quota.status}-observed-at", copy.updated)
        compose.waitUntil("${quota.status}: precision case read settled", 10_000) { !exists("dashboard-refresh-indicator") }
        for ((tag, start) in listOf(quota.five to copy.fiveStart, quota.week to copy.weekStart)) {
            val first = axisLabel("$tag-first", start, "${copy.start}: $start")
            val last = axisLabel("$tag-last", copy.end, "${copy.finish}: ${copy.end}")
            val firstNode = first.fetchSemanticsNode()
            val lastNode = last.fetchSemanticsNode()
            val canvas = node("$tag-canvas").assertIsDisplayed().fetchSemanticsNode()
            assertEquals("$tag endpoints share one row", firstNode.positionInRoot.y, lastNode.positionInRoot.y, 0f)
            assertTrue("$tag start is left of end", firstNode.boundsInRoot.right < lastNode.boundsInRoot.left)
            assertTrue("$tag endpoints are below the plot", canvas.positionInRoot.y + canvas.size.height <= firstNode.positionInRoot.y)
            if (capture) {
                val provider = if (quota.status == "dashboard") "codex" else "ollama"
                val window = if (tag == quota.five) "five-hour" else "weekly"
                assertPlatformScreenshot(compose, "usage-parity-${copy.language}-$provider-$window-minute", "$tag-last", last)
            }
        }
    }

    private fun axisLabel(tag: String, visible: String, spoken: String): SemanticsNodeInteraction {
        awaitText("localized Usage axis endpoint", tag, visible)
        val label = compose.onNodeWithTag(tag).performScrollTo().assertTextEquals(visible)
            .assertContentDescriptionEquals(spoken)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.HideFromAccessibility))
        val layout = HistoryAcceptanceCapture(compose).layout(label)
        assertEquals("$tag native font scale", 2f, layout.layoutInput.density.fontScale, 0f)
        return label
    }

    private class AxisCopy(locale: Locale, five: String, week: String, reset: String, observed: String) {
        val language = locale.language
        private val russian = language == "ru"
        val start = if (russian) "Начало оси времени" else "Time axis start"
        val finish = if (russian) "Конец оси времени" else "Time axis end"
        // Android owns the locale pattern; the expected local date/hour/minute is literal,
        // independent of source instants, zone conversion, truncation and the production formatter.
        private val formatter = DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMdHHmm"), locale)
        val fiveStart = formatter.format(LocalDateTime.parse(five))
        val weekStart = formatter.format(LocalDateTime.parse(week))
        val end = formatter.format(LocalDateTime.parse(reset))
        val updated = "${if (russian) "Данные на" else "Updated"} ${formatter.format(LocalDateTime.parse(observed))}"
    }

    private fun prepare(matrix: List<Row>, active: Row): CatalogEntry {
        fixture.prepare(entries = 1)
        moveWall(active.at)
        transport.usageBody = active.codex
        SQLiteHistoryStore(fixture.a.storage.historyDirectory(fixture.directory)).use { store ->
            val access = (store.restorePartition() as HistoryLifetimeOutcome.Bound).access
            val page = (access.read(HistoryReadQuery(access.partition, 32)) as HistoryReadOutcome.Ready).snapshot
            val last = requireNotNull(page.lastAdmitted).ordinal
            matrix.take(4).forEachIndexed { index, row ->
                val usage = (UsageResponseParser.parse(body(row.codex), row.at, row.at) as PayloadResult.Decoded).observation
                val clock = HistoryClock(ClockEpoch(UUID(0, 98)), Duration.between(matrix.first().at, row.at).toMillis())
                val admission = HistoryAdmission(access.partition, ObservationId(last + index + 1), clock, HistoryEvent.Observed(usage))
                assertTrue("Stored Codex source row ${row.at}", access.append(admission) is HistoryAppendOutcome.Stored)
            }
        }
        fixture.ollamaRead = { active.balance() }
        val first = fixture.start()
        val peer = fixture.receipt("verify synthetic Ollama key without writing an observation") {
            val key = requireNotNull("synthetic-usage-parity-not-for-network".toOllamaKey())
            assertEquals(OllamaConnectResult.Added, first.connectOllama("Synthetic Ollama", key))
            fixture.catalog.snapshot().entries.single { it.type == AccountType.OLLAMA_CLOUD }.also { first.shutdown() }
        }
        fixture.catalog = AccountCatalog.open(fixture.directory, { error("existing catalog") })
        fixture.ollamaRead = { ollamaReads.incrementAndGet(); reply.await() }
        fixture.start()
        fixture.installActivity()
        return peer
    }

    private fun firstLoad(quota: Quotas, loading: String, admitted: () -> Boolean) {
        compose.waitUntil("${quota.status}: first selected read held", 10_000) {
            admitted() && exists("dashboard-refresh-indicator") && exists("${quota.status}-status", loading)
        }
        node("${quota.status}-observed-at").assertDoesNotExist()
        node("${quota.fiveValue}-percent").assertDoesNotExist()
        node("${quota.weekValue}-percent").assertDoesNotExist()
        node("${quota.fiveValue}-left").assertDoesNotExist()
        node("${quota.weekValue}-left").assertDoesNotExist()
        disabledRefresh()
    }

    private fun fresh(quota: Quotas, refreshLabel: String) {
        compose.waitUntil("${quota.status}: accepted fresh observation published", 10_000) {
            exists("${quota.status}-observed-at") && !exists("dashboard-refresh-indicator")
        }
        node("${quota.status}-status").assertDoesNotExist()
        node("${quota.status}-from-local-history").assertDoesNotExist()
        action(refreshLabel)
    }

    private fun freshWindows(scenario: ActivityScenario<MainActivity>, quota: Quotas, fiveTitle: String, weekTitle: String,
        percent: String, language: String) {
        val titles = compose.onAllNodes(hasTestTag("${quota.five}-title") or hasTestTag("${quota.week}-title"))
        assertEquals(listOf(fiveTitle, weekTitle), titles.fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].single().text })
        val extra = if (quota.status == "ollama") "ollama-purchased-credits-title" else "banked-disclosure-title"
        val order = listOf("${quota.five}-title", "${quota.week}-title", extra)
        val ordered = compose.onAllNodes(SemanticsMatcher("quota and trailing extra titles") {
            it.config.getOrNull(SemanticsProperties.TestTag) in order
        }, useUnmergedTree = true)
        assertEquals(order, ordered.fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag] })
        for ((tag, valueTag, used) in listOf(Triple(quota.five, quota.fiveValue, 87), Triple(quota.week, quota.weekValue, 25))) {
            val session = tag == quota.five
            assertQuotaBalance(scenario, valueTag, percent, used)
            val (pace, spoken) = if (language == "ru") {
                val direction = if (session) "Выше равномерного темпа" else "Ниже равномерного темпа"
                "$direction · ориентир 50\u00a0%" to "$direction. Ориентир в процентах: 50."
            } else {
                val direction = if (session) "Above even pace" else "Below even pace"
                "$direction · target 50%" to "$direction. Even-pace target: 50 percent."
            }
            compose.onNodeWithTag("$tag-pace").assertTextEquals(pace).assertContentDescriptionEquals(spoken)
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.HideFromAccessibility))
            val time = if (session) "${copy(scenario, R.string.dashboard_hours_short, 2)} ${copy(scenario, R.string.dashboard_minutes_short, 30)}"
                else "${copy(scenario, R.string.dashboard_days_short, 3)} ${copy(scenario, R.string.dashboard_hours_short, 12)}"
            node("$valueTag-reset-relative").assertTextEquals(copy(scenario, R.string.dashboard_next_reset, time))
            quotaHierarchy(tag, valueTag, stacks = language == "ru")
            if (!session) {
                val provider = if (quota.status == "dashboard") "codex" else "ollama"
                compose.onNodeWithTag("$tag-title").performScrollTo().assertIsDisplayed()
                compose.onNodeWithTag("$tag-pace").assertIsDisplayed()
                assertPlatformScreenshot(compose, "usage-quota-$language-$provider-weekly-portrait-light-320dp-2x", "$valueTag-left")
            }
        }
    }

    private fun quotaHierarchy(tag: String, valueTag: String, stacks: Boolean) {
        val order = listOf("$tag-title", "$valueTag-percent", "$valueTag-left", "$valueTag-reset-relative", "$tag-pace", "$tag-plot")
        val ordered = compose.onAllNodes(SemanticsMatcher("ordered quota reading") { it.config.getOrNull(SemanticsProperties.TestTag) in order })
        assertEquals(order, ordered.fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag] })
        val native = HistoryAcceptanceCapture(compose)
        val layouts = order.dropLast(1).map { label ->
            native.label(label).also { assertEquals("$label font scale", 2f, it.layoutInput.density.fontScale, 0f) }
        }
        val (title, used, left, reset, pace) = order.dropLast(1).map { node(it).fetchSemanticsNode() }
        assertTrue("Title precedes the values", title.positionInRoot.y + title.size.height <= used.positionInRoot.y)
        val usedBottom = used.positionInRoot.y + used.size.height
        val leftBottom = left.positionInRoot.y + left.size.height
        if (stacks || usedBottom <= left.positionInRoot.y) {
            assertTrue("The remaining value stacks after used", usedBottom <= left.positionInRoot.y)
            assertEquals(used.positionInRoot.x, left.positionInRoot.x, 1f)
        } else {
            assertTrue("Used and remaining do not overlap", used.positionInRoot.x + used.size.width <= left.positionInRoot.x)
        }
        val resetGap = reset.positionInRoot.y - maxOf(usedBottom, leftBottom)
        assertTrue("Reset stays adjacent to the values", resetGap in 0f..(5 * layouts[1].layoutInput.density.density))
        assertTrue("Pace is separate and follows reset", reset.positionInRoot.y + reset.size.height <= pace.positionInRoot.y)
    }

    private fun heldFailure(scenario: ActivityScenario<MainActivity>, quota: Quotas, refreshLabel: String, original: String,
        percent: String, reads: () -> Long, release: () -> Unit) {
        val before = reads()
        val request = action(refreshLabel)
        if (quota.status == "ollama") pullDashboardRefresh(compose) else compose.runOnIdle { assertTrue(request()) }
        compose.waitUntil("${quota.status}: exactly one selected refresh entered transport", 10_000) {
            reads() == before + 1 && exists("dashboard-refresh-indicator")
        }
        disabledRefresh()
        pullDashboardRefresh(compose)
        assertEquals("Held gesture must not start another read", before + 1, reads())
        assertRetained(scenario, quota, original, percent)
        node("${quota.status}-status").assertDoesNotExist()
        release()
        awaitText("failed refresh settled", "${quota.status}-status", copy(scenario, R.string.dashboard_error))
        compose.waitUntil("${quota.status}: failed read cleared refresh indicator", 10_000) { !exists("dashboard-refresh-indicator") }
        action(refreshLabel)
        node("${quota.status}-last-known").assertTextEquals(copy(scenario, R.string.dashboard_last_known))
        node("${quota.status}-stale").assertDoesNotExist()
        val reason = if (quota.status == "ollama") R.string.ollama_read_failed else R.string.dashboard_read_transient
        compose.onNode(hasAnyAncestor(hasTestTag("${quota.status}-read-status")) and hasText(copy(scenario, reason)),
            useUnmergedTree = true).assertExists()
        assertRetained(scenario, quota, original, percent)
        // Codex owns two bounded transport retries within this one admitted 503 cycle; Ollama does not.
        val expectedReads = if (quota.status == "dashboard") 3 else 1
        assertEquals("Only the admitted refresh and its provider retries reached transport", before + expectedReads, reads())
    }

    private fun stale(scenario: ActivityScenario<MainActivity>, quota: Quotas, original: String, density: Float, primary: Int) {
        transport.advance(UsageRefresh.STALE_MILLIS)
        awaitText("stale before the original reset", "${quota.status}-stale", copy(scenario, R.string.dashboard_stale))
        assertEquals(original, timestamp(quota))
        node("${quota.week}-canvas").assertExists()
        bridge(quota, density, primary)
        // Codex can match C1's independently admitted headline; Ollama requires a fresh live read for analytical pace.
        for ((window, direction) in listOf(quota.five to R.string.dashboard_over_pace, quota.week to R.string.dashboard_below_pace)) {
            if (quota.status == "dashboard") node("$window-pace").assertTextEquals(targetLabel(scenario, direction, "50"))
            else {
                node("$window-pace").assertDoesNotExist()
                compose.onNodeWithTag("$window-plot").assertContentDescriptionEquals(keys.copyFor(scenario, listOf(MEASURED, LATEST)))
            }
        }
    }

    private fun rolled(scenario: ActivityScenario<MainActivity>, quota: Quotas, original: String, density: Float, primary: Int, percent: String) {
        awaitText("rollover headline", "${quota.fiveValue}-percent", value(percent, 8))
        awaitText("rollover drawing admitted", "${quota.five}-pace", targetLabel(scenario, R.string.dashboard_below_pace, "10"))
        assertQuotaBalance(scenario, quota.fiveValue, percent, 8)
        assertQuotaBalance(scenario, quota.weekValue, percent, 31)
        node("${quota.week}-canvas").assertExists()
        assertNotEquals(original, timestamp(quota))
        pixels(quota.five, density) {
            marker(position(0.1, 0.08), primary)
            sample("old reset's stroke is not carried into the successor", position(0.3, 0.54), primary, false)
        }
    }

    private fun bridge(quota: Quotas, density: Float, primary: Int) {
        pixels(quota.five, density) {
            sample("solid stroke before missing reading", position(0.15, 0.215), primary, true)
            sample("solid bridge over missing reading", position(0.30, 0.54), primary, true)
            sample("solid stroke after missing reading", position(0.45, 0.835), primary, true)
            marker(position(0.5, 0.87), primary)
            sample("no measured paint at projected reset endpoint", position(1.0, 0.87), primary, false)
        }
        pixels(quota.week, density) { marker(position(0.5, 0.25), primary) }
    }

    private fun pixels(tag: String, density: Float, check: HistoryAcceptancePixels.() -> Unit) {
        val canvas = node("$tag-canvas").performScrollTo().assertIsDisplayed()
        val bitmap = canvas.captureToImage().asAndroidBitmap()
        try {
            assertEquals("Entire Canvas is visible", (176 * density + 0.5f).toInt(), bitmap.height)
            HistoryAcceptancePixels(bitmap, Rect(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat()), density).check()
        } finally { bitmap.recycle() }
    }

    private fun exerciseKeys(scenario: ActivityScenario<MainActivity>, entry: CatalogEntry, quota: Quotas, density: Float, capture: String,
        landscape: Boolean = false) {
        for ((window, name) in listOf(quota.five to "five-hour", quota.week to "weekly")) {
            val title = if (window == quota.five) R.string.live_five_hour else R.string.live_weekly
            keys.awaitWindow(scenario, entry, window, fullUsageChartKey)
            keys.open(scenario, window, title, density, fullUsageChartKey)
            keys.capture(window, "usage-chart-key-$capture-$name", density, landscape)
            keys.close(window, back = window == quota.five)
        }
    }

    private fun assertRetained(scenario: ActivityScenario<MainActivity>, quota: Quotas, original: String, percent: String) {
        assertEquals(original, timestamp(quota))
        assertQuotaBalance(scenario, quota.fiveValue, percent, 87)
        assertQuotaBalance(scenario, quota.weekValue, percent, 25)
    }

    private fun assertQuotaBalance(scenario: ActivityScenario<MainActivity>, valueTag: String, percent: String, used: Int) {
        node("$valueTag-percent").assertTextEquals(value(percent, used))
        node("$valueTag-left").assertTextEquals(copy(scenario, R.string.dashboard_quota_left, (100 - used).toString()))
    }

    private fun moveWall(at: Instant) = transport.advance(0L, Duration.between(transport.clock.now().wall, at).toMillis())
    private fun codexReads() = transport.counts()[path] ?: 0L
    private fun pick(entry: CatalogEntry) {
        node("account-picker").performScrollTo().performClick()
        node("account-row-${entry.storage.id}").performClick()
    }

    private fun refresh(label: String) = action(label).let { run -> compose.runOnIdle { assertTrue(run()) } }
    private fun action(label: String): () -> Boolean = node("dashboard-refresh").assertIsEnabled().fetchSemanticsNode()
        .config[SemanticsActions.CustomActions].single().also { assertEquals(label, it.label) }.action
    private fun disabledRefresh() = node("dashboard-refresh").assertIsNotEnabled().assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CustomActions))
    private fun timestamp(quota: Quotas) = node("${quota.status}-observed-at").fetchSemanticsNode().config[SemanticsProperties.Text].single().text
    private fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)
    private fun exists(tag: String, text: String? = null) = compose.onAllNodes(
        if (text == null) hasTestTag(tag) else hasTestTag(tag) and hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size == 1
    private fun awaitText(step: String, tag: String, text: String, description: Boolean = false) = compose.waitUntil("$step: $tag = $text", 10_000) {
        if (description) compose.onAllNodes(hasTestTag(tag) and hasContentDescription(text)).fetchSemanticsNodes().size == 1
        else exists(tag, text)
    }

    private fun copy(scenario: ActivityScenario<MainActivity>, resource: Int, vararg args: Any): String {
        var text = ""
        scenario.onActivity { text = it.getString(resource, *args) }
        return text
    }
    private fun observedLabel(scenario: ActivityScenario<MainActivity>, at: Instant): String {
        var label = ""
        scenario.onActivity { activity ->
            val locale = activity.resources.configuration.locales[0]
            val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMdHHmm")
            label = requireNotNull(TimePresentation.chartTime(at, java.time.ZoneId.systemDefault(), locale, pattern, truncateToHour = false))
        }
        return label
    }
    private fun targetLabel(scenario: ActivityScenario<MainActivity>, direction: Int, target: String): String =
        copy(scenario, R.string.dashboard_pace_target, copy(scenario, direction), target)
    private fun value(format: String, used: Int) = String.format(java.util.Locale.ROOT, format, used)
    private fun position(x: Double, y: Double) = PlotPosition.Available(x, y, PlotRenderDetail.APPROXIMATE)
    private fun body(json: String) = (TransportResult.Response.bounded(200, json.toByteArray()) as TransportResult.Response).body
    private inner class Row(val at: Instant, val codex: String, private val ollama: String) {
        fun balance() = OllamaBalanceParser.parse(body(ollama))
    }
    private class Quotas(val status: String, val five: String, val week: String, val fiveValue: String = five, val weekValue: String = week)
}
