package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaObservation
import io.github.leugenea.codexbarmobile.transport.TransportTime
import java.math.BigDecimal
import java.time.Instant
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class OllamaQuotaPaceTest {
    private val t = Instant.parse("2027-01-15T08:00:00Z")
    private val observed = TransportTime(t, 5_000L)

    @Test fun sessionAndWeeklyCompareTheActualUsedAmountAtObservationTime() {
        val halfSession = window("25", 9_000)
        val halfWeek = window("75", 302_400)
        val balance = OllamaBalance.Legacy(halfSession, halfWeek, null)
        val now = TransportTime(t.plusSeconds(600), 605_000L)
        val session = requireNotNull(paceFor(OllamaMetric.SESSION, balance, observed, now))
        val weekly = requireNotNull(paceFor(OllamaMetric.WEEKLY, balance, observed, now))
        assertEquals(t.minusSeconds(9_000), session.time.first)
        assertEquals(t.minusSeconds(302_400), weekly.time.first)
        assertEquals(BigDecimal("75"), session.usedPercent)
        assertEquals(BigDecimal("25"), weekly.usedPercent)
        for (pace in listOf(session, weekly)) {
            assertEquals(0, pace.targetPercent.compareTo(BigDecimal("50")))
            assertEquals(t, pace.observedAt)
        }
        assertEquals(PresentedPace(R.string.dashboard_over_pace, "50"), DashboardPresentation.pace(session.delta, session.targetPercent, Locale.US))
        assertEquals(PresentedPace(R.string.dashboard_below_pace, "50"),
            DashboardPresentation.pace(weekly.delta, weekly.targetPercent, Locale.forLanguageTag("ru")))
    }

    @Test fun validZeroAtStartButNoReferenceForMissingConflictingOrExpiredFacts() {
        val start = window("100", 18_000)
        val onPace = requireNotNull(pace(start))
        assertEquals(BigDecimal.ZERO, onPace.usedPercent)
        assertEquals(BigDecimal.ZERO, onPace.delta)
        assertEquals(BigDecimal.ZERO, onPace.targetPercent)
        val elapsed = window("50", 9_000)
        for (window in listOf(null, window(null, 9_000), window("101", 9_000), window("-1", 9_000),
            window("75", null), window("75", 18_001), window("75", 0), window("75", -1), window("1E-2147483647", 9_000),
            OllamaBalance.Window(BigDecimal.ONE, Instant.MIN))) {
            assertNull(pace(window))
        }
        assertNull(pace(elapsed, observed.copy(wall = t.minusNanos(1))))
        assertNull(pace(elapsed, observed.copy(monotonicMillis = observed.monotonicMillis - 1)))
        assertNull(pace(elapsed, observed.copy(monotonicMillis = observed.monotonicMillis + UsageRefresh.STALE_MILLIS)))
        assertNull(pace(elapsed, observed.copy(wall = t.plusSeconds(9_000))))
        assertNull(paceFor(OllamaMetric.SESSION, OllamaBalance.Legacy(elapsed, null, null), null, observed))
        assertNull(paceFor(OllamaMetric.WEEKLY, OllamaBalance.Monthly(BigDecimal.ONE, BigDecimal.TEN, t, t.plusSeconds(9_000), null),
            observed, observed))
        assertNull(paceFor(OllamaMetric.WEEKLY, OllamaBalance.Legacy(elapsed, null, BigDecimal.ONE), observed, observed))
        assertEquals(BigDecimal("100"), pace(window("0E-2147483647", 9_000))?.usedPercent)
        assertEquals(0, BigDecimal("100").compareTo(ollamaUsedPercent(BigDecimal("1E-2147483647"))))
    }

    @Test fun paceUsesAnExclusiveElapsedBoundaryWithoutClippingItToTheMaximumCounter() {
        val age = UsageRefresh.STALE_MILLIS
        val balance = OllamaBalance.Legacy(window("50", 9_000), null, null)
        val max = observed.copy(monotonicMillis = Long.MAX_VALUE)
        val exact = max.copy(monotonicMillis = max.monotonicMillis - age)
        val younger = exact.copy(monotonicMillis = exact.monotonicMillis + 1)
        assertNull(paceFor(OllamaMetric.SESSION, balance, exact, max))
        assertNotNull(paceFor(OllamaMetric.SESSION, balance, younger, max))
        assertNotNull(paceFor(OllamaMetric.SESSION, balance, max, max))
        assertNull(paceFor(OllamaMetric.SESSION, balance, max, younger))
    }

    @Test fun currentChartConnectsOnlyShownMeasurementsFromItsResetWindow() {
        val metric = OllamaMetric.WEEKLY
        fun point(at: Long, remaining: String?, reset: Long) =
            OllamaObservation(t.plusSeconds(at), OllamaBalance.Legacy(null, window(remaining, reset), null))
        val latest = point(0, "75", 302_400)
        val saved = listOf(point(-110, "99", 302_400), point(-100, "10", 302_000), point(-90, "95", 302_400),
            point(-80, null, 302_400), point(-70, "85", 302_400), point(-60, "80", 302_400), latest)
        val pace = requireNotNull(paceFor(metric, latest.balance, observed, observed))
        val chart = requireNotNull(quotaChartDrawing(currentOllamaQuotaHistory(metric, pace.time, latest, saved, showPace = true)))
        assertArrayEquals(doubleArrayOf(0.01, 0.05, 0.15, 0.20, 0.25), chart.observations.map { it.y }.toDoubleArray(), 1e-12)
        assertEquals(chart.observations.zipWithNext(::HistoryChartLine), chart.measured)
        assertTrue(chart.isolated.isEmpty())
        val line = chart.nominal.single()
        assertEquals(listOf(0.0, 0.0, 1.0, 1.0), listOf(line.start.x, line.start.y, line.end.x, line.end.y))
        assertEquals(historyTrend(chart.observations), chart.trend)
        assertNotNull(chart.trend)

        val differentReset = requireNotNull(quotaChartDrawing(currentOllamaQuotaHistory(metric, pace.time, latest, listOf(saved[1]), showPace = true)))
        assertEquals(1, differentReset.observations.size)
        assertEquals(1, differentReset.isolated.size)
        assertTrue(differentReset.measured.isEmpty())
        assertEquals(line, differentReset.nominal.single())
        assertNull(differentReset.trend)
    }

    @Test fun currentFitAndSolidStrokeUseOnlyEligibleMeasurements() {
        val metric = OllamaMetric.SESSION
        fun point(at: Long, remaining: String?, reset: Long?) =
            OllamaObservation(t.plusSeconds(at), OllamaBalance.Legacy(window(remaining, reset), null, null))
        val current = point(0, "25", 9_000)
        val pace = requireNotNull(paceFor(metric, current.balance, observed, observed))
        val earlier = point(-4_500, "35", 9_000)
        val unknown = point(-3_600, null, 9_000)
        val invalid = listOf(point(-9_001, "0", 9_000), point(1, "100", 9_000), point(-600, "0", 8_000), point(-300, "10", null))
        val chart = requireNotNull(quotaChartDrawing(currentOllamaQuotaHistory(metric, pace.time, current, listOf(earlier, unknown) + invalid, showPace = true)))
        assertEquals(listOf(0.25, 0.5), chart.observations.map { it.x })
        assertEquals(listOf(HistoryChartLine(chart.observations.first(), chart.observations.last())), chart.measured)
        assertTrue(chart.isolated.isEmpty())
        val trend = requireNotNull(chart.trend)
        assertEquals(0.55, trend.start.y, 1e-12)
        assertEquals(0.95, trend.end.y, 1e-12)

        val sameTime = requireNotNull(quotaChartDrawing(currentOllamaQuotaHistory(metric, pace.time, current, listOf(point(0, "22", 9_000)), showPace = true)))
        assertEquals(2, sameTime.observations.size)
        assertNull(sameTime.trend)

        val unkeyed = currentOllamaQuotaHistory(metric, null, point(0, "25", null), listOf(earlier), showPace = false)
        val measuredOnly = requireNotNull(quotaChartDrawing(unkeyed))
        assertEquals(t, unkeyed.time?.first)
        assertEquals(t, unkeyed.time?.last)
        assertEquals(0.75, measuredOnly.isolated.single().y, 0.0)
        assertTrue(measuredOnly.nominal.isEmpty())
        assertNull(measuredOnly.trend)
    }

    @Test fun bothMeasuredWindowsKeepExactPointsAndEdgesAtStalenessButExpireAtTheirOwnReset() {
        val sessionReset = 9_000L
        val weeklyReset = 302_400L
        fun sample(at: Long, session: String?, weekly: String?) = OllamaObservation(t.plusSeconds(at),
            OllamaBalance.Legacy(window(session, sessionReset), window(weekly, weeklyReset), null))
        val live = sample(0, "25", "75")
        val saved = listOf(sample(-7_200, "90", "95"), sample(-3_600, "70", "90"), sample(-120, null, null), live)
        for (metric in OllamaMetric.entries) {
            val quota = requireNotNull(metric.window(live.balance))
            val reset = requireNotNull(quota.resetsAt)
            val remaining = requireNotNull(quota.remainingPercent)
            val age = UsageRefresh.STALE_MILLIS
            val boundary = observed.copy(wall = t.plusMillis(age), monotonicMillis = observed.monotonicMillis + age)
            fun chart(now: TransportTime): QuotaChartFacts {
                val time = currentOllamaQuotaWindow(metric, quota, observed, now)
                val pace = ollamaQuotaPace(time, remaining, observed, now)
                return currentOllamaQuotaHistory(metric, time, live, saved, showPace = pace != null)
            }
            val fresh = chart(boundary.copy(wall = boundary.wall.minusMillis(1), monotonicMillis = boundary.monotonicMillis - 1))
            val stale = chart(boundary)
            val domain = requireNotNull(stale.time)
            assertEquals(reset, domain.last)
            val points = stale.runs.single()
            assertEquals(3, points.size)
            assertEquals(fresh.runs, stale.runs)
            val span = if (metric == OllamaMetric.SESSION) 18_000.0 else 604_800.0
            assertEquals(0.5 - 7_200 / span, points.first().x, 1e-12)
            assertEquals(0.5, points.last().x, 0.0)
            assertEquals(ollamaUsedPercent(remaining).toDouble() / 100, points.last().y, 0.0)
            val freshDrawing = requireNotNull(quotaChartDrawing(fresh))
            assertNotNull(freshDrawing.trend)
            assertEquals(1, freshDrawing.nominal.size)
            val staleDrawing = requireNotNull(quotaChartDrawing(stale))
            assertEquals(points.zipWithNext(::HistoryChartLine), staleDrawing.measured)
            assertEquals(freshDrawing.measured, staleDrawing.measured)
            assertNull(staleDrawing.trend)
            assertTrue(staleDrawing.nominal.isEmpty())
            assertEquals(stale.runs, chart(boundary.copy(wall = reset.minusNanos(1))).runs)
            val resetChart = chart(boundary.copy(wall = reset))
            assertEquals(t, resetChart.time?.first)
            assertEquals(t, resetChart.time?.last)
            val resetDrawing = requireNotNull(quotaChartDrawing(resetChart))
            assertEquals(points.last().y, resetDrawing.isolated.single().y, 0.0)
            assertTrue(resetDrawing.measured.isEmpty())
        }
    }

    @Test fun missingBoundsRollbackAndColdRowsCannotAdoptAStoredMeasuredWindow() {
        for (metric in OllamaMetric.entries) {
            val quota = window("50", 9_000)
            assertNull(currentOllamaQuotaWindow(metric, quota, null, observed))
            assertNull(currentOllamaQuotaWindow(metric, quota, observed, null))
            assertNull(currentOllamaQuotaWindow(metric, window("50", null), observed, observed))
            assertNull(currentOllamaQuotaWindow(metric, quota, observed, observed.copy(wall = t.minusNanos(1))))
            assertNull(currentOllamaQuotaWindow(metric, quota, observed, observed.copy(monotonicMillis = observed.monotonicMillis - 1)))
            val unknown = window(null, 9_000)
            val noWindow = currentOllamaQuotaWindow(metric, unknown, observed, observed)
            assertNull(noWindow)
            val live = OllamaObservation(t, OllamaBalance.Legacy(unknown, unknown, null))
            val saved = listOf(OllamaObservation(t.minusSeconds(60), OllamaBalance.Legacy(quota, quota, null)))
            assertNull(quotaChartDrawing(currentOllamaQuotaHistory(metric, noWindow, live, saved, showPace = false)))
        }
    }

    private fun paceFor(metric: OllamaMetric, balance: OllamaBalance, observed: TransportTime?, now: TransportTime): QuotaPaceFacts.Observed? {
        val window = metric.window(balance)
        return ollamaQuotaPace(currentOllamaQuotaWindow(metric, window, observed, now), window?.remainingPercent, observed, now)
    }

    private fun pace(window: OllamaBalance.Window?, now: TransportTime = observed) =
        paceFor(OllamaMetric.SESSION, OllamaBalance.Legacy(window, null, null), observed, now)

    private fun window(remaining: String?, reset: Long?) = OllamaBalance.Window(remaining?.toBigDecimal(), reset?.let(t::plusSeconds))
}
