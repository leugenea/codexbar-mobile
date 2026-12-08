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

        val differentReset = currentOllamaPlot(metric, pace, latest, listOf(saved[1]))
        assertEquals(1, differentReset.drawing.observations.size)
        assertEquals(1, differentReset.drawing.isolated.size)
        assertTrue(differentReset.drawing.measured.isEmpty())
        assertEquals(line, differentReset.drawing.nominal.single())

        val history = projectOllamaHistory(OllamaHistoryRead.Ready(saved)) as OllamaHistoryView.Ready
        assertEquals(saved.first().observedAt, history.charts.single().time.first)
        assertEquals(latest.observedAt, history.charts.single().time.last)
        assertTrue(history.charts.single().drawing.nominal.isEmpty())
    }

    private fun pace(window: OllamaBalance.Window?, now: TransportTime = observed) =
        ollamaQuotaPace(OllamaMetric.SESSION, OllamaBalance.Legacy(window, null, null), observed, now)

    private fun window(remaining: String?, reset: Long?) = OllamaBalance.Window(remaining?.toBigDecimal(), reset?.let(t::plusSeconds))
}
