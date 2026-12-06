package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryRead
import io.github.leugenea.codexbarmobile.ollama.OllamaObservation
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class OllamaHistoryPlotTest {
    private val t = Instant.parse("2027-01-01T00:00:00Z")

    @Test fun emptyUnavailableAndResetOrPeriodOnlyRemainDistinct() {
        assertSame(OllamaHistoryView.Empty, projectOllamaHistory(OllamaHistoryRead.Ready(emptyList())))
        assertSame(OllamaHistoryView.Unavailable, projectOllamaHistory(OllamaHistoryRead.Unavailable))
        assertSame(OllamaHistoryView.Unavailable, projectOllamaHistory(OllamaHistoryRead.NotAddressable))
        val resetOnly = OllamaObservation(t, OllamaBalance.Legacy(window(null), null, null))
        val periodOnly = OllamaObservation(t, OllamaBalance.Monthly(null, null, t, null, null))
        val shown = project(resetOnly, periodOnly)
        assertEquals(listOf(resetOnly, periodOnly), shown.observations)
        assertTrue(shown.charts.isEmpty())
    }

    @Test fun legacyLinesBreakAtIndependentResetsUnknownValuesShapeAndClockChanges() {
        val data = project(
            legacy(0, window("20"), window("60", 300), "1"),
            legacy(10, window("0"), window("59", 300), "2"),
            legacy(20, window(null), window("58", 300), "3"),
            legacy(30, window("34"), window("57", 300)),
            legacy(40, window("85", 150), window("56", 300), "4"),
            legacy(50, window("82", 150), window("55", 300), "5"),
            legacy(60, window("80", null), window("54", 300), "6"),
            monthly(70, "3", "10", purchased = "7"),
            legacy(80, window("75", 150), window("53", 300), "8"),
            legacy(75, window("74", 150), window("52", 300), "9"),
        )
        val session = data.chart(OllamaMetric.SESSION)
        assertEquals(BigDecimal.valueOf(100), session.upper)
        assertEquals(8, session.drawing.observations.size)
        assertEquals(0.0, session.drawing.observations[1].y, 0.0)
        val edges = session.drawing.measured
        assertEquals(2, edges.size)
        assertEquals(0.20, edges[0].start.y, 1e-12)
        assertEquals(0.0, edges[0].end.y, 0.0)
        assertEquals(0.85, edges[1].start.y, 1e-12)
        assertEquals(0.82, edges[1].end.y, 1e-12)
        assertEquals(4, session.drawing.isolated.size)
        assertEquals(6, data.chart(OllamaMetric.WEEKLY).drawing.measured.size)
        assertEquals(4, data.chart(OllamaMetric.PURCHASED).drawing.measured.size)
    }

    @Test fun monthlyDollarScalesAreIndependentAndOnlyConnectInsideTheSameKnownPeriod() {
        val data = project(
            monthly(0, "12.50", "40", purchased = "0"),
            monthly(10, "6.25", null, purchased = "2"),
            monthly(20, "0", "40", purchased = "3"),
            monthly(100, "10", "40", from = 100, until = 200, purchased = "4"),
            monthly(110, "-2", "40", from = 100, until = 200),
            monthly(120, "8", "40", from = 100, until = null),
            monthly(200, "7", "40", from = 100, until = 200), // exclusive end, outside the reported period
            monthly(210, "6", "40", from = 100, until = 200),
        )
        val balance = data.chart(OllamaMetric.INCLUDED_BALANCE)
        val allowance = data.chart(OllamaMetric.INCLUDED_ALLOWANCE)
        val purchased = data.chart(OllamaMetric.PURCHASED)
        assertEquals(listOf(OllamaMetric.INCLUDED_BALANCE, OllamaMetric.INCLUDED_ALLOWANCE, OllamaMetric.PURCHASED), data.charts.map { it.metric })
        assertEquals(BigDecimal("12.50"), balance.upper)
        assertEquals(BigDecimal("-12.50"), balance.lower)
        assertEquals(0.5, balance.drawing.observations[2].y, 0.0)
        assertEquals(3, balance.drawing.measured.size)
        assertEquals(3, balance.drawing.isolated.size)
        assertEquals(BigDecimal("40"), allowance.upper)
        assertEquals(1, allowance.drawing.measured.size)
        assertEquals(BigDecimal("4"), purchased.upper)
        assertEquals(3, purchased.drawing.measured.size)
        assertEquals(BigDecimal("12.50"), (data.observations.first().balance as OllamaBalance.Monthly).includedBalanceUsd)
    }

    @Test fun repeatedTimesAndExpiredResetStayAsIsolatedMeasurements() {
        val plot = project(legacy(0, window("5", 1)), legacy(0, window("13", 1)), legacy(1, window("11", 1)))
            .chart(OllamaMetric.SESSION)
        assertEquals(listOf(0.0, 0.0, 1.0), plot.drawing.isolated.map { it.x })
        assertTrue(plot.drawing.measured.isEmpty())
    }

    @Test fun extremeDollarExponentsStillProduceFiniteGeometryAndRetainExactFacts() {
        val huge = BigDecimal(BigInteger.ONE, Int.MIN_VALUE)
        val tiny = BigDecimal(BigInteger.ONE, Int.MAX_VALUE)
        fun purchased(at: Instant, value: BigDecimal) = OllamaObservation(at, OllamaBalance.Legacy(null, null, value))
        val data = project(purchased(t, huge), purchased(t.plusSeconds(1), tiny), purchased(t.plusSeconds(2), huge.negate()))
        val plot = data.chart(OllamaMetric.PURCHASED)
        assertEquals(huge, plot.upper)
        assertEquals(listOf(1.0, 0.5, 0.0), plot.drawing.observations.map { it.y })
        assertEquals(tiny, data.observations[1].balance.purchasedBalanceUsd)
        val zero = project(purchased(t, BigDecimal.ZERO)).chart(OllamaMetric.PURCHASED)
        assertEquals(BigDecimal.ONE, zero.upper)
        assertEquals(0.5, zero.drawing.isolated.single().x, 0.0)
    }

    private fun project(vararg items: OllamaObservation) =
        projectOllamaHistory(OllamaHistoryRead.Ready(items.toList())) as OllamaHistoryView.Ready

    private fun OllamaHistoryView.Ready.chart(metric: OllamaMetric) = charts.single { it.metric == metric }

    private fun window(value: String?, reset: Long? = 100) = OllamaBalance.Window(value?.toBigDecimal(), reset?.let(t::plusSeconds))
    private fun legacy(at: Long, session: OllamaBalance.Window?, weekly: OllamaBalance.Window? = null, purchased: String? = null) =
        OllamaObservation(t.plusSeconds(at), OllamaBalance.Legacy(session, weekly, purchased?.toBigDecimal()))

    private fun monthly(at: Long, balance: String?, allowance: String?, from: Long = 0, until: Long? = 100, purchased: String? = null) =
        OllamaObservation(t.plusSeconds(at), OllamaBalance.Monthly(balance?.toBigDecimal(), allowance?.toBigDecimal(),
            t.plusSeconds(from), until?.let(t::plusSeconds), purchased?.toBigDecimal()))
}
