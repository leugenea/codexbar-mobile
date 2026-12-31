package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.history.*
import io.github.leugenea.codexbarmobile.history.SyntheticHistory.partition
import io.github.leugenea.codexbarmobile.ollama.*
import io.github.leugenea.codexbarmobile.transport.ReadError
import io.github.leugenea.codexbarmobile.transport.ReadOperation
import io.github.leugenea.codexbarmobile.transport.TransportTime
import io.github.leugenea.codexbarmobile.usage.Field
import io.github.leugenea.codexbarmobile.usage.Knowledge
import io.github.leugenea.codexbarmobile.usage.M0FixtureAdapters
import io.github.leugenea.codexbarmobile.usage.UsageResponseParser
import io.github.leugenea.codexbarmobile.usage.WindowKind
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/** Pure boundaries used by the two Usage adapters. The companion native suite drives the actual routes. */
@RunWith(Parameterized::class)
class UsageParityTest(private val stage: String, private val count: Int) {
    private val rows = matrix.take(count)
    private val now = rows.last().at
    private val codex = rows.map { M0FixtureAdapters.observation(UsageResponseParser.parse(M0FixtureAdapters.body(it.codex), it.at, it.at)) }
    private val ollama = rows.map {
        val parsed = OllamaBalanceParser.parse(M0FixtureAdapters.body(it.ollama)) as OllamaBalanceResult.Available
        OllamaObservation(it.at, parsed.balance)
    }
    private val latest = codex.last()
    private val endpoint = EndpointObservation(ReadOperation.USAGE, status = 200, observedAt = now, usage = latest)
    private val refresh = UsageRefreshState(RefreshedEndpoint(endpoint, endpoint, millis(now)), evaluatedAt = now)
    private val windows = currentHistoryPeriods(partition, refresh)

    @Test fun session() = assertWindow(WindowKind.FIVE_HOUR, OllamaMetric.SESSION, 0,
        if (stage == "rollover") listOf(0.1) else listOf(0.1, 0.2, 0.4, 0.5),
        if (stage == "rollover") listOf(0.08) else listOf(0.15, 0.28, 0.80, 0.87),
        if (stage == "rollover") "2027-01-16T10:00:00Z" else "2027-01-16T05:00:00Z",
        if (stage == "rollover") RemainingTime(0, 4, 30) else RemainingTime(0, 2, 30),
        if (stage == "rollover") PresentedPace(R.string.dashboard_below_pace, "10") else PresentedPace(R.string.dashboard_over_pace, "50"))

    @Test fun weekly() = assertWindow(WindowKind.WEEKLY, OllamaMetric.WEEKLY, 1,
        listOf(295200, 297000, 298800, 300600, 302400, 313200).take(count).map { it / 604800.0 },
        listOf(0.10, 0.13, 0.16, 0.19, 0.25, 0.31).take(count), "2027-01-19T14:30:00Z",
        if (stage == "rollover") RemainingTime(3, 9, 0) else RemainingTime(3, 12, 0),
        PresentedPace(R.string.dashboard_below_pace, if (stage == "rollover") "51.8" else "50"))

    @Test fun sharedWindowOrderAndAcceptedObservationTime() {
        val presented = UsagePresentation.present(ConnectionState(ConnectionPhase.OBSERVED, refresh = refresh), ZoneOffset.UTC, Locale.US)
        // Codex input intentionally reports the weekly period in primary, not five-hour order.
        assertEquals(listOf(R.string.live_five_hour, R.string.live_weekly), presented.windows.map { it.labelResource })
        assertEquals(now, presented.observation?.observedAt)
        assertEquals(now, ollama.last().observedAt)
        assertEquals(UsageScreenStatus.CURRENT, presented.status)
    }

    private fun assertWindow(kind: WindowKind, metric: OllamaMetric, index: Int, x: List<Double>, y: List<Double>,
        reset: String, countdown: RemainingTime, expectedPace: PresentedPace) {
        val key = requireNotNull(windows.forKind(kind).window)
        val query = HistoryGraphQuery(kind = kind, window = key, currentOnly = true)
        val page = (CurrentHistoryRead.read(history(), query) { false } as HistoryReadOutcome.Ready).snapshot
        val source = HistoryGraphSnapshot(HistoryReadiness.READY, query = query, storage = page, latestCurrent = page.entries.last())
        val plot = HistoryPlotInputs.project(source)
        val series = if (index == 0) plot.fiveHour else plot.weekly
        val codexTime = requireNotNull(series.measuredDomain).time
        val codexPace = DashboardPresentation.paceComparison(source, latest, kind) as UsedComparison.Available
        val codexHeadline = UsagePresentation.present(ConnectionState(ConnectionPhase.OBSERVED, refresh = refresh), ZoneOffset.UTC, Locale.US)
            .windows[index]
        assertEquals(countdown, codexHeadline.reset?.remaining)

        val legacy = requireNotNull(metric.window(ollama.last().balance))
        val clock = TransportTime(now, millis(now))
        val ollamaTime = requireNotNull(currentOllamaQuotaWindow(metric, legacy, clock, clock))
        val ollamaPace = requireNotNull(ollamaQuotaPace(ollamaTime, legacy.remainingPercent, clock, clock))
        val ollamaDrawing = requireNotNull(quotaChartDrawing(currentOllamaQuotaHistory(metric, ollamaTime, ollama.last(), ollama, true)))
        assertEquals(Instant.parse(reset), codexTime.last)
        assertEquals(codexTime, ollamaTime)
        assertEquals(codexHeadline.percent, ollamaPace.usedPercent)
        assertEquals(y.last() * 100, ollamaPace.usedPercent.toDouble(), 1e-10)
        assertEquals(0, codexPace.baselinePercent.compareTo(ollamaPace.targetPercent))
        assertEquals(0, codexPace.deltaPercentagePoints.compareTo(ollamaPace.delta))
        assertEquals(expectedPace, DashboardPresentation.pace(codexPace.deltaPercentagePoints, codexPace.baselinePercent, Locale.US))
        assertEquals(expectedPace, DashboardPresentation.pace(ollamaPace.delta, ollamaPace.targetPercent, Locale.US))
        assertDrawing("Codex $kind", historyChartDrawing(series), x, y)
        assertDrawing("Ollama $metric", ollamaDrawing, x, y)
        if (stage == "gap" && index == 0) {
            assertEquals(rows[2].at, source.entries[2].source.observedAt)
            assertNull(source.entries[2].windows.single().source.point)
            assertNull(metric.value(ollama[2].balance))
        }
    }

    private fun assertDrawing(label: String, drawing: HistoryChartDrawing, x: List<Double>, y: List<Double>) {
        assertEquals("$label measured point count", x.size, drawing.observations.size)
        drawing.observations.forEachIndexed { index, point ->
            assertEquals("$label x[$index]", x[index], point.x, 1e-12)
            assertEquals("$label y[$index]", y[index], point.y, 1e-12)
        }
        assertEquals("$label measured edge count", x.size - 1, drawing.measured.size)
        assertEquals("$label measured edge endpoints", drawing.observations.zipWithNext(::HistoryChartLine), drawing.measured)
        assertEquals("$label isolated ticks", if (x.size == 1) drawing.observations else emptyList<PlotPosition.Available>(), drawing.isolated)
    }

    private fun history(): HistoryRuntimeAccess {
        var cursor = HistoryCursor(partition)
        val entries = codex.map { usage ->
            SyntheticHistory.append(cursor, usage, millis(requireNotNull(usage.observedAt))).also { cursor = it.cursor }.entry
        }
        return object : HistoryRuntimeAccess {
            override val partition = SyntheticHistory.partition
            override fun read(query: HistoryReadQuery): HistoryReadOutcome {
                check(query.after == null && query.limit >= entries.size)
                return HistoryReadOutcome.Ready(HistoryReadSnapshot(query, entries, entries.last().id, false))
            }
            override fun append(admission: HistoryAdmission): HistoryAppendOutcome = error("Read-only fixture")
            override fun delete(partition: HistoryPartition): HistoryDeleteOutcome = error("Read-only fixture")
            override fun revoke() = Unit
        }
    }

    companion object {
        private fun millis(at: Instant) = Duration.between(matrix.first().at, at).toMillis()

        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun cases() = listOf(arrayOf<Any>("gap", 5), arrayOf<Any>("rollover", 6))
    }
}

class UsageResetRollbackParityTest {
    private val observed = Instant.parse("2027-01-16T10:00:00Z")
    private val original = matrix.single { it.at == observed }
    private val recovery = matrix.single { it.at == observed.plusSeconds(60) }
    private val rollback = observed.minusSeconds(60)

    @Test fun codexResetVisibilityIsIndependentOfMonotonicStaleness() {
        val endpoint = codexEndpoint(original)
        val read = RefreshedEndpoint().succeeded(endpoint, endpoint, 0)
        val failed = read.failed(EndpointObservation(ReadOperation.USAGE, error = ReadError.TRANSIENT))
        fun project(at: Instant, age: Long, retained: RefreshedEndpoint, status: UsageScreenStatus,
            expected: RemainingTime?, expectedValues: List<Int> = listOf(87, 25)) {
            val stale = age >= UsageRefresh.STALE_MILLIS
            val refresh = UsageRefreshState(retained.copy(stale = retained.isStaleAt(age)), evaluatedAt = at)
            val usage = UsagePresentation.present(ConnectionState(ConnectionPhase.OBSERVED, refresh = refresh), ZoneOffset.UTC, Locale.US)
            assertEquals(status, usage.status)
            assertEquals(stale, usage.stale)
            assertSame(retained.success?.usage, usage.observation)
            assertEquals(retained.success?.observedAt, usage.observation?.observedAt)
            assertEquals(retained.attempt?.error, usage.error)
            assertWindows(usage.windows.map { it.percent to it.reset }, expectedValues, expected)
            if (stale) assertTrue(usage.windows.all { it.reset?.snapshot == TimeSnapshot.STALE })
        }
        val cutoff = UsageRefresh.STALE_MILLIS
        project(rollback, cutoff - 1, read, UsageScreenStatus.CURRENT, null)
        project(observed, cutoff, read, UsageScreenStatus.STALE, RemainingTime(0, 2, 37))
        project(rollback, cutoff, read, UsageScreenStatus.STALE, null)
        project(rollback, cutoff, failed, UsageScreenStatus.ERROR, null)
        val successor = codexEndpoint(recovery)
        project(recovery.at, 0, failed.succeeded(successor, successor, 0), UsageScreenStatus.CURRENT,
            RemainingTime(0, 2, 36), listOf(8, 31))
    }

    @Test fun ollamaResetVisibilityIsIndependentOfMonotonicStaleness() {
        val read = OllamaUsage().observed(ollamaObservation(original)).read
        val failure = OllamaReadProblem.Provider(OllamaBalanceResult.HttpFailure(503))
        fun project(at: Instant, age: Long, retained: UsageReadState<OllamaLiveObservation, OllamaReadProblem>,
            status: UsageScreenStatus, expected: RemainingTime?, expectedValues: List<Int> = listOf(87, 25)) {
            val live = requireNotNull(retained.success)
            val usage = presentUsageRead(live, refreshing = false, stale = retained.isStaleAt(age), failed = retained.attempt != null)
            assertEquals(status, usage.status)
            assertEquals(age >= UsageRefresh.STALE_MILLIS, usage.stale)
            assertSame(live, usage.observation)
            val windows = listOf(OllamaMetric.SESSION, OllamaMetric.WEEKLY).map { metric ->
                val window = requireNotNull(metric.window(requireNotNull(live.balance)))
                val reset = TimePresentation.present(Field(Knowledge.KNOWN, window.resetsAt), TimeKind.PERIODIC_RESET,
                    live.observedAt.wall, at, ZoneOffset.UTC, Locale.US)
                window.remainingPercent?.let(::ollamaUsedPercent) to reset
            }
            assertWindows(windows, expectedValues, expected)
        }
        val cutoff = UsageRefresh.STALE_MILLIS
        project(rollback, cutoff - 1, read, UsageScreenStatus.CURRENT, null)
        project(observed, cutoff, read, UsageScreenStatus.STALE, RemainingTime(0, 2, 37))
        project(rollback, cutoff, read, UsageScreenStatus.STALE, null)
        project(rollback, cutoff, read.failed(failure), UsageScreenStatus.ERROR, null)
        project(recovery.at, 0, read.succeeded(ollamaObservation(recovery), null, 0), UsageScreenStatus.CURRENT,
            RemainingTime(0, 2, 36), listOf(8, 31))
    }

    private fun assertWindows(windows: List<Pair<BigDecimal?, PresentedTime?>>, values: List<Int>, expected: RemainingTime?) {
        assertEquals(values, windows.map { it.first?.intValueExact() })
        for ((percent, reset) in windows) {
            assertEquals("Absolute reset stays unchanged", AbsoluteTime("Jan 16, 2027", "12:00", null), reset?.absolute)
            val tile = UsageTile.Percentage(WindowKind.FIVE_HOUR, R.string.live_five_hour, percent, reset, null, "card", "value", "chart", null, null)
            assertTrue(tile.hasQuotaValue)
            if (expected == null) assertNull("Rollback must hide the live relative reset", tile.visibleReset)
            else assertEquals(expected, tile.visibleReset?.remaining)
        }
    }

    private fun codexEndpoint(row: Row): EndpointObservation {
        val usage = M0FixtureAdapters.observation(UsageResponseParser.parse(M0FixtureAdapters.body(row.codex), row.at, row.at))
        return EndpointObservation(ReadOperation.USAGE, status = 200, observedAt = row.at, usage = usage)
    }

    private fun ollamaObservation(row: Row): OllamaLiveObservation {
        val parsed = OllamaBalanceParser.parse(M0FixtureAdapters.body(row.ollama)) as OllamaBalanceResult.Available
        return OllamaLiveObservation(parsed.balance, TransportTime(row.at, 0))
    }
}

class UsageChartPrecisionParityTest {
    @Test fun equivalentWindowsKeepExactBoundsAndDisplayTheirLocalMinutes() {
        checkAxes("2027-01-20T09:30:00Z", "2027-01-20T12:00:00Z", "2027-01-20T07:00:00Z", "2027-01-13T12:00:00Z",
            english = listOf("Jan 20, 07:00", "Jan 13, 12:00", "Jan 20, 12:00"),
            russian = listOf("20 января, 07:00", "13 января, 12:00", "20 января, 12:00"))
        checkAxes("2027-01-21T10:07:59Z", "2027-01-21T12:37:59Z", "2027-01-21T07:37:59Z", "2027-01-14T12:37:59Z",
            english = listOf("Jan 21, 07:37", "Jan 14, 12:37", "Jan 21, 12:37"),
            russian = listOf("21 января, 07:37", "14 января, 12:37", "21 января, 12:37"))
    }

    private fun checkAxes(observed: String, reset: String, sessionStart: String, weekStart: String,
        english: List<String>, russian: List<String>) {
        val row = matrix.single { it.at == Instant.parse(observed) }
        val usage = M0FixtureAdapters.observation(UsageResponseParser.parse(M0FixtureAdapters.body(row.codex), row.at, row.at))
        val balance = (OllamaBalanceParser.parse(M0FixtureAdapters.body(row.ollama)) as OllamaBalanceResult.Available).balance
        val accepted = EndpointObservation(ReadOperation.USAGE, status = 200, observedAt = row.at, usage = usage)
        val periods = currentHistoryPeriods(partition, UsageRefreshState(RefreshedEndpoint(accepted, accepted, 0), evaluatedAt = row.at))
        val time = TransportTime(row.at, 0)
        val windows = listOf(WindowKind.FIVE_HOUR to OllamaMetric.SESSION, WindowKind.WEEKLY to OllamaMetric.WEEKLY)
        windows.forEachIndexed { index, (kind, metric) ->
            val codex = requireNotNull(historyPlotTimeDomain(periods.forKind(kind).window, listOf(row.at), emptyList(), authoritative = true))
            val ollama = requireNotNull(currentOllamaQuotaWindow(metric, metric.window(balance), time, time))
            val bounds = PlotTimeDomain(Instant.parse(if (index == 0) sessionStart else weekStart), Instant.parse(reset))
            for (domain in listOf(codex, ollama)) {
                assertEquals(bounds, domain)
                assertEquals(if (index == 0) 0.5 else 595800.0 / 604800.0, HistoryPlotCoordinates.timeFraction(domain, row.at), 1e-12)
                val endpoints = listOf(domain.first, domain.last)
                assertEquals(listOf(english[index], english.last()), endpoints.map { minuteLabel(it, Locale.US, "MMM d, HH:mm") })
                assertEquals(listOf(russian[index], russian.last()), endpoints.map { minuteLabel(it, Locale.forLanguageTag("ru-RU"), "d MMMM, HH:mm") })
            }
            if (index == 0 && reset == "2027-01-21T12:37:59Z") {
                val zone = ZoneId.of("Pacific/Marquesas")
                assertEquals("Jan 20, 22:07", minuteLabel(codex.first, Locale.US, "MMM d, HH:mm", zone))
                assertEquals("Jan 21, 03:07", minuteLabel(codex.last, Locale.US, "MMM d, HH:mm", zone))
            }
        }
    }

    private fun minuteLabel(at: Instant, locale: Locale, pattern: String, zone: ZoneId = ZoneOffset.UTC): String? =
        TimePresentation.chartTime(at, zone, locale, pattern, truncateToHour = false)
}

private data class Row(val at: Instant, val codex: String, val ollama: String)

private const val ASSET = "src/androidTest/assets/usage-parity.tsv"
private val matrix = listOf(File(ASSET), File("app/$ASSET")).first { it.isFile }.readLines().map {
    val (at, codex, ollama) = it.split('\t')
    Row(Instant.parse(at), codex, ollama)
}
