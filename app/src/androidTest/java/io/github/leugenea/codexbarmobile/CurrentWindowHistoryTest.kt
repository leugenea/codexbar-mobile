package io.github.leugenea.codexbarmobile

import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.leugenea.codexbarmobile.history.*
import io.github.leugenea.codexbarmobile.transport.ReadOperation
import io.github.leugenea.codexbarmobile.usage.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.math.BigDecimal

/** Actual production entry and owner; original synthetic data in isolated SQLite/Keystore. */
@RunWith(AndroidJUnit4::class)
class CurrentWindowHistoryTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val fixture = HistoryNavigationFixture()
    private val settings = HistoryAcceptanceSettings()
    private val capture get() = HistoryAcceptanceCapture(compose)
    private val owner get() = fixture.owner
    private val five = "history-chart-five-hour"

    @Before fun prepare() { fixture.prepare() }
    @After fun cleanup() { try { fixture.cleanup() } finally { settings.restore() } }

    @Test fun currentPeriodBehindArchivedPagesHasExactMeasuredReferencePaintInProductionLight() = gallery(false)
    @Test fun currentPeriodBehindArchivedPagesHasExactMeasuredReferencePaintInProductionDark() = gallery(true)

    @Test fun bothCodexChartsKeepTheirMeasuredSeriesAndHeadlinePaceWhenStaleUntilEachReset() {
        val fiveReset = 1_800_003_600L
        val weekReset = 1_800_007_200L
        fixture.transport.usageBody = NavigationTransport.USAGE.replace(
            "\"used_percent\":87.5,\"reset_at\":$fiveReset", "\"used_percent\":87.5,\"reset_at\":$weekReset")
        login()
        fixture.transport.advance(30_000)
        fixture.transport.usageBody = fixture.transport.usageBody.replace("12.375", "25").replace("87.5", "90")
        owner.readUsage()
        await("two observations admitted") { recordedHistory(owner).storage?.lastAdmitted?.ordinal == 2L && !owner.state.value.refresh.refreshing }
        val observation = requireNotNull(owner.state.value.refresh.usage.success?.observedAt)
        val weekly = "history-chart-weekly"
        ActivityScenario.launch(MainActivity::class.java).use {
            openDashboard(); page(listOf(1L, 2L))
            await("both chart windows loaded") { recordedHistory(owner, WindowKind.WEEKLY).points.size == 2 }
            val requests = fixture.transport.counts()
            val age = UsageRefresh.STALE_MILLIS
            fixture.transport.advance(age - 1)
            await("evaluation one millisecond before stale") { owner.state.value.refresh.evaluatedAt == observation.plusMillis(age - 1) }
            compose.onNodeWithTag("dashboard-status").assertDoesNotExist()
            fixture.transport.advance(1)

            val label = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.dashboard_stale)
            await("stale warning at exact boundary") {
                compose.onAllNodes(hasTestTag("dashboard-status") and hasText(label)).fetchSemanticsNodes().size == 1
            }
            for ((kind, tag) in listOf(WindowKind.FIVE_HOUR to five, WindowKind.WEEKLY to weekly)) {
                val source = recordedHistory(owner, kind)
                assertEquals(observation, source.latestCurrent?.observedAt)
                assertTrue(DashboardPresentation.paceComparison(source, owner.state.value.refresh.usage.success?.usage, kind) is UsedComparison.Available)
                assertCurrentDrawing(source, 2, 1, 1)
                compose.onNodeWithTag("$tag-pace").assertExists()
                compose.onNodeWithTag("$tag-canvas", useUnmergedTree = true).assertExists()
            }
            assertEquals(observation, owner.state.value.refresh.usage.success?.observedAt)
            assertEquals(requests, fixture.transport.counts())
            val first = java.time.Instant.ofEpochSecond(fiveReset)
            val second = java.time.Instant.ofEpochSecond(weekReset)
            for ((reset, tag) in listOf(first to five, second to weekly)) {
                val before = fixture.transport.clock.now().wall
                fixture.transport.advance(0, java.time.Duration.between(before, reset).toMillis())
                await("chart $tag retires at exact reset") {
                    owner.state.value.refresh.evaluatedAt == reset &&
                        compose.onAllNodesWithTag("$tag-canvas", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
                }
                if (tag == five) compose.onNodeWithTag("$weekly-canvas", useUnmergedTree = true).assertExists()
            }
            assertEquals(requests, fixture.transport.counts())
        }
    }

    private fun gallery(dark: Boolean) {
        seedBehindArchives()
        settings.apply(dark, 1f)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settings.observe(compose, scenario, false, dark, 1f)
            val requests = fixture.transport.counts()
            openDashboard()
            page(listOf(301L, 302L, 304L, 305L, 306L))
            assertEquals(307L, recordedHistory(owner).storage!!.lastAdmitted!!.ordinal)
            assertCurrentDrawing(recordedHistory(owner), 5, 4, 2)
            listOf("$five-title", "$five-pace", "$five-first", "$five-last").forEach(capture::label)
            compose.onNodeWithTag("$five-canvas", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            capture.capture(if (dark) "history-current-dark-portrait" else "history-current-light-portrait", scenario, fixture, emptyList(), chart = true)
            openDetailRoute(compose, owner, DashboardRoute.LOCAL_HISTORY_DETAILS)
            await("initial stored page for current exact facts") {
                recordedHistory(owner).query == HistoryNavigation().query && recordedHistory(owner).storage?.entries?.size == 32
            }
            repeat(9) {
                click("history-next-page")
                val after = (it + 1) * 32L
                await("stored cursor $after and completed page") {
                    recordedHistory(owner).query.after?.ordinal == after && recordedHistory(owner).storage != null
                }
            }
            click("history-details-toggle")
            repeat(12) { click("history-next") }
            fact("Admission ordinal: 301")
            fact("Measured used percent (exact %): 12.375")
            fact("Observed-only delta (percentage points): -69.29166666666666666666666666666667")
            click("history-next"); fact("Admission ordinal: 302"); fact("Measured used percent (exact %): 35")
            click("history-next"); click("history-next"); fact("Admission ordinal: 304"); fact("Segment break: background")
            click("history-next"); fact("Admission ordinal: 305"); fact("Measured used percent (exact %): 10"); fact("Baseline and delta unavailable: uncertain correction")
            click("history-next"); fact("Admission ordinal: 306"); fact("Measured used percent (exact %): 30")
            click("history-next"); fact("Admission ordinal: 307")
            compose.onNodeWithTag("history-next").performScrollTo().assertIsNotEnabled()
            returnDashboard(compose, owner)
            await("weekly pair visible") { recordedHistory(owner, WindowKind.WEEKLY).points.size == 1 }
            assertCurrentDrawing(recordedHistory(owner, WindowKind.WEEKLY), 1, 0, 1)
            assertEquals(requests, fixture.transport.counts())
            assertEquals(307L, recordedHistory(owner).storage!!.lastAdmitted!!.ordinal)
        }
    }

    @Test fun expiryChangedResetUnknownAndAmbiguousRetireCurrentChartsWithoutArchivedFallback() {
        login()
        ActivityScenario.launch(MainActivity::class.java).use {
            openDashboard(); page(listOf(1L))
            val original = recordedHistory(owner).query.window!!
            fixture.transport.advance(3_600_000)
            fixture.transport.usageStatus = 403
            fixture.transport.inventoryStatus = 200
            owner.readUsage()
            expired(original)
            compose.onNodeWithTag("$five-canvas", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("dashboard-no-info-FIVE_HOUR").assertExists()
            fixture.transport.usageStatus = 200
            fixture.transport.usageBody = usage(1_800_007_200L)
            owner.readUsage()
            currentReset(1_800_007_200L)
            assertNotEquals(original, recordedHistory(owner).query.window)
            assertTrue(recordedHistory(owner).points.all { it.segment.window == recordedHistory(owner).query.window })
            for ((index, body) in listOf(HistoryAcceptanceAdmissions.UNKNOWN_USAGE,
                """{"rate_limit":{"primary_window":{"limit_window_seconds":18000,"used_percent":1,"reset_at":1800007200},"secondary_window":{"limit_window_seconds":18000,"used_percent":2,"reset_at":1800007200}}}""").withIndex()) {
                fixture.transport.advance(1000)
                fixture.transport.usageBody = body
                owner.readUsage()
                await("unknown or ambiguous current period cannot replay an earlier chart") {
                    !owner.state.value.refresh.refreshing && owner.state.value.refresh.usage.success?.observedAt?.epochSecond == 1_800_003_601L + index &&
                        recordedHistory(owner).query.window == null && recordedHistory(owner).storage == null
                }
                compose.onNodeWithTag("$five-canvas", useUnmergedTree = true).assertDoesNotExist()
            }
        }
    }

    @Test fun dormantRestoreHasTextHistoryButNoCurrentChartAndOpeningAddsNoRequests() {
        login()
        fixture.freshRuntime()
        await("restored owner dormant") { owner.state.value.phase == ConnectionPhase.RESTORED }
        ActivityScenario.launch(MainActivity::class.java).use {
            val requests = fixture.transport.counts()
            openDashboard()
            await("current identity unavailable without live facts") { recordedHistory(owner).query.currentOnly && recordedHistory(owner).storage == null }
            compose.onNodeWithTag("$five-canvas", useUnmergedTree = true).assertDoesNotExist()
            openDetailRoute(compose, owner, DashboardRoute.LOCAL_HISTORY_DETAILS)
            await("archived facts reachable as text") { !recordedHistory(owner).query.currentOnly && recordedHistory(owner).storage?.entries?.size == 1 }
            click("history-details-toggle"); fact("Measured used percent (exact %): 12.375")
            compose.onNodeWithTag("$five-canvas", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(requests, fixture.transport.counts())
            assertEquals(1L, recordedHistory(owner).storage!!.lastAdmitted!!.ordinal)
        }
    }

    @Test fun singleObservationDisplaysFullWindowAxesAndVisibleTickWithoutTrend() {
        login()
        settings.apply(false, 1f)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settings.observe(compose, scenario, false, false, 1f)
            openDashboard(); page(listOf(1L))
            val source = recordedHistory(owner)
            val series = HistoryPlotInputs.project(source).fiveHour
            val window = source.query.window!!
            val drawing = historyChartDrawing(series)
            assertTrue(DashboardPresentation.hasChart(series))
            assertEquals(window.resetAt.minusSeconds(window.durationSeconds), series.measuredDomain!!.time.first)
            assertEquals(window.resetAt, series.measuredDomain.time.last)
            assertEquals(1, drawing.isolated.size)
            assertNull(drawing.trend)
            compose.onNodeWithTag("$five-canvas", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            val node = compose.onNodeWithTag("$five-canvas", useUnmergedTree = true)
            val bitmap = node.captureToImage().asAndroidBitmap()
            try {
                val density = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                    .targetContext.resources.displayMetrics.density
                val point = drawing.isolated.single()
                val pixels = HistoryAcceptancePixels(bitmap, androidx.compose.ui.geometry.Rect(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat()), density)
                pixels.sample("observation", point, scenario.expectedRootColorScheme().primary.toArgb(), true)
            } finally { bitmap.recycle() }
            val pattern = "MMM d, HH:mm"
            val startLabel = requireNotNull(TimePresentation.chartTime(series.measuredDomain.time.first, java.time.ZoneOffset.UTC, java.util.Locale.US, pattern))
            val resetLabel = requireNotNull(TimePresentation.chartTime(window.resetAt, java.time.ZoneOffset.UTC, java.util.Locale.US, pattern))
            compose.onNodeWithTag("$five-first").performScrollTo().assertTextEquals(startLabel)
            compose.onNodeWithTag("$five-last").performScrollTo().assertTextEquals(resetLabel)
        }
    }

    private fun expired(window: WindowIdentity) = await("existing evaluation clock expires the original period after the failed read settles") {
        val source = recordedHistory(owner)
        owner.state.value.refresh.evaluatedAt == window.resetAt && !source.live.refreshing &&
            source.live.usage.error == io.github.leugenea.codexbarmobile.transport.ReadError.FORBIDDEN &&
            source.query.currentOnly && source.query.window == null && source.storage == null
    }

    private fun currentReset(reset: Long) = await("changed reset identity has its own actual retained measurement") {
        val source = recordedHistory(owner)
        source.query.window?.resetAt?.epochSecond == reset && source.storage != null && source.points.size == 1 && !source.live.refreshing
    }

    private fun seedBehindArchives() {
        fixture.transport.usageBody = usage(1_799_999_000L)
        login()
        val access = capability()
        val first = recordedHistory(owner).storage!!.entries.single()
        val old = owner.state.value.refresh.usage.success!!.usage!!
        for (ordinal in 2L..300L) append(access, first, ordinal, ordinal - 1, HistoryEvent.Observed(old.copy(
            observedAt = old.observedAt!!.plusSeconds(ordinal - 1))))
        fixture.transport.advance(300_000)
        fixture.transport.usageBody = NavigationTransport.USAGE
        owner.readUsage()
        await("live current identity and real ordinal 301 recorded") { recordedHistory(owner).storage?.lastAdmitted?.ordinal == 301L && !owner.state.value.refresh.refreshing }
        val current = owner.state.value.refresh.usage.success!!.usage!!
        fun measured(percent: String, seconds: Long, reset: Long = 1_800_003_600L): HistoryEvent = HistoryEvent.Observed(
            UsageNormalizer.normalize(UsageInput(Input.Value(WindowInput(Input.Value(18000L), Input.Value(BigDecimal(percent)), Input.Value(reset)))),
                current.observedAt!!.plusSeconds(seconds - 300)))
        append(access, first, 302, 360, measured("35", 360))
        append(access, first, 303, 390, HistoryEvent.Gap(HistoryGap.BACKGROUND))
        append(access, first, 304, 420, measured("50", 420))
        append(access, first, 305, 900, measured("10", 900))
        append(access, first, 306, 960, measured("30", 960))
        append(access, first, 307, 1020, measured("90", 1020, 1_800_003_601L))
        fixture.transport.advance(720_000)
        await("existing local tick evaluates after the retained synthetic admissions") {
            owner.state.value.refresh.evaluatedAt?.epochSecond == 1_800_001_020L
        }
    }

    private fun append(access: HistoryRuntimeAccess, first: HistoryEntry, ordinal: Long, seconds: Long, event: HistoryEvent) {
        val result = access.append(HistoryAdmission(access.partition, ObservationId(ordinal),
            HistoryClock(first.clock.epoch, requireNotNull(first.clock.monotonicMillis) + seconds * 1000), event))
        assertTrue("synthetic retained admission $ordinal: $result", result is HistoryAppendOutcome.Stored)
    }

    private fun capability(): HistoryRuntimeAccess {
        val ready = owner.session.snapshot() as SessionResult.Ready
        return requireNotNull(owner.historyCapability(ready.envelope.generation))
    }

    private fun login() {
        await("initial owner ready") { owner.state.value.phase == ConnectionPhase.IDLE }
        owner.usageForeground(fixture.observer, true)
        owner.connect()
        await("real synthetic connect usage persisted") { owner.state.value.phase == ConnectionPhase.OBSERVED &&
            !owner.state.value.refresh.refreshing && recordedHistory(owner).storage?.lastAdmitted?.ordinal == 1L }
    }

    private fun openDashboard() { awaitConnectionScreen(compose, owner); returnDashboard(compose, owner) }
    private fun page(ordinals: List<Long>) = await("current bounded selected ordinals $ordinals") {
        recordedHistory(owner).let { source -> source.query.currentOnly && source.query.window != null &&
            source.readiness == HistoryReadiness.READY && source.storage?.entries?.map { it.id.ordinal } == ordinals }
    }
    private fun click(tag: String) { compose.onNodeWithTag(tag).performScrollTo().performClick(); compose.waitForIdle() }
    private fun fact(value: String) { capture.layout(compose.onNode(hasAnyAncestor(hasTestTag("connection-history")) and hasText(value), useUnmergedTree = true).performScrollTo()) }
    private fun usage(reset: Long) = """{"rate_limit":{"primary_window":{"limit_window_seconds":18000,"used_percent":12.375,"reset_at":$reset}}}"""
    private fun await(step: String, predicate: () -> Boolean) {
        try { compose.waitUntil(8_000, predicate) } catch (error: ComposeTimeoutException) {
            throw AssertionError("$step: phase=${owner.state.value.phase}, evaluated=${owner.state.value.refresh.evaluatedAt}, query=${recordedHistory(owner).query}, readiness=${recordedHistory(owner).readiness}, ordinals=${recordedHistory(owner).storage?.entries?.map { it.id.ordinal }}", error)
        }
    }
}
