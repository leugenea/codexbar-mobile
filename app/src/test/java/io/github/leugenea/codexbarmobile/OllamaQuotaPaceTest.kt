package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryRead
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
        val now = TransportTime(t.plusSeconds(10), 15_000L)
        val session = requireNotNull(ollamaQuotaPace(OllamaMetric.SESSION, balance, observed, now))
        val weekly = requireNotNull(ollamaQuotaPace(OllamaMetric.WEEKLY, balance, observed, now))
        assertEquals(t.minusSeconds(9_000), session.time.first)
        assertEquals(t.minusSeconds(302_400), weekly.time.first)
        assertEquals(BigDecimal("75"), session.usedPercent)
        assertEquals(BigDecimal("25"), weekly.usedPercent)
        assertEquals(PresentedPace(R.string.dashboard_over_pace, "25.0"), DashboardPresentation.pace(session.delta, Locale.US))
        assertEquals(PresentedPace(R.string.dashboard_reserve, "25,0"), DashboardPresentation.pace(weekly.delta, Locale.forLanguageTag("ru")))
    }

    @Test fun validZeroAtStartButNoReferenceForMissingConflictingOrExpiredFacts() {
        val start = window("100", 18_000)
        val onPace = requireNotNull(pace(start))
        assertEquals(BigDecimal.ZERO, onPace.usedPercent)
        assertEquals(BigDecimal.ZERO, onPace.delta)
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
        assertNull(ollamaQuotaPace(OllamaMetric.SESSION, OllamaBalance.Legacy(elapsed, null, null), null, observed))
        assertNull(ollamaQuotaPace(OllamaMetric.WEEKLY, OllamaBalance.Monthly(BigDecimal.ONE, BigDecimal.TEN, t, t.plusSeconds(9_000), null),
            observed, observed))
        assertNull(ollamaQuotaPace(OllamaMetric.PURCHASED, OllamaBalance.Legacy(elapsed, null, BigDecimal.ONE), observed, observed))
        assertEquals(BigDecimal("100"), pace(window("0E-2147483647", 9_000))?.usedPercent)
        assertEquals(0, BigDecimal("100").compareTo(ollamaUsedPercent(BigDecimal("1E-2147483647"))))
    }

    @Test fun paceUsesAnExclusiveElapsedBoundaryWithoutClippingItToTheMaximumCounter() {
        val age = UsageRefresh.STALE_MILLIS
        val balance = OllamaBalance.Legacy(window("50", 9_000), null, null)
        val max = observed.copy(monotonicMillis = Long.MAX_VALUE)
        val exact = max.copy(monotonicMillis = max.monotonicMillis - age)
        val younger = exact.copy(monotonicMillis = exact.monotonicMillis + 1)
        assertNull(ollamaQuotaPace(OllamaMetric.SESSION, balance, exact, max))
        assertNotNull(ollamaQuotaPace(OllamaMetric.SESSION, balance, younger, max))
        assertNotNull(ollamaQuotaPace(OllamaMetric.SESSION, balance, max, max))
        assertNull(ollamaQuotaPace(OllamaMetric.SESSION, balance, max, younger))
    }

    @Test fun currentReferenceNeverConnectsDifferentResetOrMissingSamplesOrChangesLongHistory() {
        val metric = OllamaMetric.WEEKLY
        fun point(at: Long, remaining: String?, reset: Long) =
            OllamaObservation(t.plusSeconds(at), OllamaBalance.Legacy(null, window(remaining, reset), null))
        val latest = point(0, "75", 302_400)
        val saved = listOf(point(-110, "99", 302_400), point(-100, "10", 302_000), point(-90, "95", 302_400),
            point(-80, null, 302_400), point(-70, "85", 302_400), point(-60, "80", 302_400), latest)
        val pace = requireNotNull(ollamaQuotaPace(metric, latest.balance, observed, observed))
        val chart = currentOllamaPlot(metric, pace, latest, saved)
        assertEquals(5, chart.drawing.observations.size)
        assertEquals(2, chart.drawing.measured.size)
        assertEquals(2, chart.drawing.isolated.size)
        assertEquals(0.25, chart.drawing.observations.last().y, 0.0)
        val line = chart.drawing.nominal.single()
        assertEquals(listOf(0.0, 0.0, 1.0, 1.0), listOf(line.start.x, line.start.y, line.end.x, line.end.y))
        assertEquals(historyTrend(chart.drawing.observations), chart.drawing.trend)
        assertNotNull(chart.drawing.trend)

        val differentReset = currentOllamaPlot(metric, pace, latest, listOf(saved[1]))
        assertEquals(1, differentReset.drawing.observations.size)
        assertEquals(1, differentReset.drawing.isolated.size)
        assertTrue(differentReset.drawing.measured.isEmpty())
        assertEquals(line, differentReset.drawing.nominal.single())
        assertNull(differentReset.drawing.trend)

        val history = projectOllamaHistory(OllamaHistoryRead.Ready(saved)) as OllamaHistoryView.Ready
        assertEquals(saved.first().observedAt, history.charts.single().time.first)
        assertEquals(latest.observedAt, history.charts.single().time.last)
        assertTrue(history.charts.single().drawing.nominal.isEmpty())
        assertNull(history.charts.single().drawing.trend)

        val savedWindow = requireNotNull(savedOllamaQuotaPlot(metric, saved))
        assertEquals(pace.time, savedWindow.time)
        assertEquals(chart.drawing.observations, savedWindow.drawing.observations)
        assertTrue(savedWindow.drawing.nominal.isEmpty())
        assertNull(savedWindow.drawing.trend)
    }

    @Test fun currentFitUsesOnlyEligibleTimesAndNeverBridgesMeasuredGaps() {
        val metric = OllamaMetric.SESSION
        fun point(at: Long, remaining: String?, reset: Long?) =
            OllamaObservation(t.plusSeconds(at), OllamaBalance.Legacy(window(remaining, reset), null, null))
        val current = point(0, "25", 9_000)
        val pace = requireNotNull(ollamaQuotaPace(metric, current.balance, observed, observed))
        val earlier = point(-4_500, "35", 9_000)
        val unknown = point(-3_600, null, 9_000)
        val invalid = listOf(point(-9_001, "0", 9_000), point(1, "100", 9_000), point(-600, "0", 8_000), point(-300, "10", null))
        val chart = currentOllamaPlot(metric, pace, current, listOf(earlier, unknown) + invalid)
        assertEquals(listOf(0.25, 0.5), chart.drawing.observations.map { it.x })
        assertTrue(chart.drawing.measured.isEmpty())
        assertEquals(chart.drawing.observations, chart.drawing.isolated)
        val trend = requireNotNull(chart.drawing.trend)
        assertEquals(0.55, trend.start.y, 1e-12)
        assertEquals(0.95, trend.end.y, 1e-12)

        val sameTime = currentOllamaPlot(metric, pace, current, listOf(point(0, "22", 9_000)))
        assertEquals(2, sameTime.drawing.observations.size)
        assertNull(sameTime.drawing.trend)

        val unkeyed = requireNotNull(singleOllamaQuotaPlot(metric, point(0, "25", null)))
        assertEquals(t, unkeyed.time.first)
        assertEquals(t, unkeyed.time.last)
        assertEquals(0.75, unkeyed.drawing.isolated.single().y, 0.0)
        assertTrue(unkeyed.drawing.nominal.isEmpty())
        assertNull(unkeyed.drawing.trend)
    }

    private fun pace(window: OllamaBalance.Window?, now: TransportTime = observed) =
        ollamaQuotaPace(OllamaMetric.SESSION, OllamaBalance.Legacy(window, null, null), observed, now)

    private fun window(remaining: String?, reset: Long?) = OllamaBalance.Window(remaining?.toBigDecimal(), reset?.let(t::plusSeconds))
}
