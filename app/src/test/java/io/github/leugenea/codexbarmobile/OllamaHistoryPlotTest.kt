package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryDocument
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

    @Test fun weeklyAndPurchasedLinesKeepTheirFullRangeAndIndependentBreaks() {
        val data = project(
            legacy(0, window("20"), window("60", 300), "1"),
            legacy(10, window("0"), window("59", 300), "2"),
            legacy(20, window(null), window("58", 300), "3"),
            legacy(30, window("34"), window("57", 300)),
            legacy(40, window("85", 150), window("56", 400), "4"),
            legacy(50, window("82", 150), window("55", 400), "5"),
            legacy(60, window("80", null), window("54", 300), "6"),
            monthly(70, "3", "10", purchased = "7"),
            legacy(80, window("75", 150), window("53", 300), "8"),
            legacy(75, window("74", 150), window("52", 300), "9"),
        )
        val weekly = data.chart(OllamaMetric.WEEKLY)
        val purchased = data.chart(OllamaMetric.PURCHASED)
        assertEquals(t, weekly.time.first)
        assertEquals(t.plusSeconds(80), weekly.time.last)
        assertEquals(weekly.time, purchased.time)
        assertEquals(4, weekly.drawing.measured.size)
        assertEquals(0.40, weekly.drawing.measured.first().start.y, 1e-12)
        assertEquals(4, purchased.drawing.measured.size)
    }

    @Test fun sessionUsesLatestUsableResetAndMasksOtherSessionsAndOutOfBoundsRows() {
        val reset = 21_600L
        val observations = listOf(
            legacy(-21_600, window("40", -18_000)),
            legacy(3_599, window("5", reset)), // Matching reset, before the window.
            legacy(3_600, window("75", reset)),
            legacy(4_000, window("70", reset)),
            legacy(5_400, window("10", 22_500)), // Overlapping session with a larger reset.
            legacy(5_500, window("65", reset)),
            legacy(5_600, window(null, reset)),
            legacy(5_700, window("55", reset)),
            legacy(5_800, window("20", null)),
            legacy(reset, window("50", reset)),
            legacy(reset + 1, window("49", reset)), // Matching reset, after the window.
            legacy(25_000, window("30", 50_000)), // Newer observation, unusable reset.
            legacy(26_000, window("35", null)), // A newer unkeyed point cannot displace the known window.
            legacy(1_000, window("25", 1_500)), // Later insertion is not a newer observation.
        )
        val data = project(*observations.toTypedArray())
        val chart = data.chart(OllamaMetric.SESSION)
        assertEquals(t.plusSeconds(3_600), chart.time.first)
        assertEquals(t.plusSeconds(reset), chart.time.last)
        assertEquals(5, chart.drawing.observations.size)
        assertEquals(0.0, chart.drawing.observations.first().x, 0.0)
        assertEquals(1.0, chart.drawing.observations.last().x, 0.0)
        assertEquals(0.25, chart.drawing.measured.single().start.y, 1e-12)
        assertEquals(0.30, chart.drawing.measured.single().end.y, 1e-12)
        assertEquals(3, chart.drawing.isolated.size)
        assertEquals(observations, data.observations)
    }

    @Test fun latestUsableResetCanBeReportedWithoutAnAmount() {
        val data = project(legacy(0, window("40", 100)), legacy(20, window(null, 200)))
        assertTrue(data.charts.isEmpty())
        assertEquals(2, data.observations.size)
    }

    @Test fun absentUsableResetShowsOnlyNewestMeasuredUnassignableSessionPoint() {
        val data = project(
            legacy(20, window("80", null)),
            legacy(40, window("75", null)),
            legacy(80, window("25", 79)),
            legacy(90, window(null, null)),
            legacy(30, window("50", null)),
        )
        val chart = data.chart(OllamaMetric.SESSION)
        assertEquals(t.plusSeconds(80), chart.time.first)
        assertEquals(chart.time.first, chart.time.last)
        assertEquals(chart.drawing.observations, chart.drawing.isolated)
        assertEquals(0.5, chart.drawing.isolated.single().x, 0.0)
        assertEquals(0.75, chart.drawing.isolated.single().y, 0.0)
        assertTrue(chart.drawing.measured.isEmpty())
        assertEquals(5, data.observations.size)
    }

    @Test fun savedUsageChoosesByMeasurementTimeThenInsertionOrder() {
        val assigned = legacy(10, window("40", 20))
        val stale = legacy(30, window("25", 20))
        val tied = legacy(10, window("25", 9))
        val resetOnly = legacy(20, window(null, 20))
        fun coldPlot(vararg rows: OllamaObservation) = requireNotNull(
            savedOllamaQuotaPlot(OllamaMetric.SESSION, rows.toList(), preferLatestMeasurement = true))

        val chart = coldPlot(stale, assigned)
        assertEquals(stale.observedAt, chart.time.first)
        assertEquals(chart.time.first, chart.time.last)
        assertEquals(0.75, chart.drawing.isolated.single().y, 0.0)
        assertTrue(chart.drawing.measured.isEmpty())
        assertTrue(chart.drawing.nominal.isEmpty())
        assertNull(chart.drawing.trend)
        assertEquals(chart, coldPlot(assigned, stale))
        val history = project(assigned, stale).chart(OllamaMetric.SESSION)
        assertEquals(t.plusSeconds(20), history.time.last)
        assertEquals(history, coldPlot(legacy(0, window("25", -1)), assigned))
        assertEquals(history, coldPlot(tied, assigned))
        assertEquals(tied.observedAt, coldPlot(assigned, tied).time.last)
        assertEquals(tied.observedAt, coldPlot(assigned, tied, resetOnly).time.last)
    }

    @Test fun resetOnlyWindowKeepsUnassignablePointWithoutRevivingEarlierWindow() {
        val earlierWindow = legacy(0, null, window("40", 100))
        val unassignable = legacy(20, null, window("25", 19))
        val resetOnly = legacy(30, null, window(null, 200))
        val chart = requireNotNull(savedOllamaQuotaPlot(OllamaMetric.WEEKLY, listOf(earlierWindow, unassignable, resetOnly),
            preferLatestMeasurement = true))
        assertEquals(t.plusSeconds(20), chart.time.first)
        assertEquals(chart.time.first, chart.time.last)
        assertEquals(0.75, chart.drawing.isolated.single().y, 0.0)
        assertTrue(chart.drawing.measured.isEmpty())
        assertTrue(chart.drawing.nominal.isEmpty())
        assertNull(chart.drawing.trend)
        assertNull(savedOllamaQuotaPlot(OllamaMetric.WEEKLY, listOf(earlierWindow, resetOnly), preferLatestMeasurement = true))
    }

    @Test fun importedRemainingEndpointsAndUnknownsBecomeUsedGeometryWithoutChangingSavedFacts() {
        val saved = listOf(
            legacy(0, window("0.00"), window("100")),
            legacy(10, window(null), window(null)),
            legacy(20, window("100.0"), window("0")),
            legacy(30, window("1E-2147483647"), window("0E-2147483647")),
        )
        val encoded = OllamaHistoryDocument.encode(saved)
        val decoded = OllamaHistoryDocument.decode(encoded)
        val data = project(*decoded.toTypedArray())
        for ((metric, endpoints) in listOf(
            OllamaMetric.SESSION to listOf(1.0, 0.0, 1.0),
            OllamaMetric.WEEKLY to listOf(0.0, 1.0, 1.0),
        )) {
            val chart = data.chart(metric)
            assertEquals(BigDecimal.valueOf(100), chart.upper)
            assertEquals(BigDecimal.ZERO, chart.lower)
            assertEquals(endpoints, chart.drawing.observations.map { it.y })
            assertEquals(endpoints.first(), chart.drawing.isolated.single().y, 0.0)
            assertEquals(1, chart.drawing.measured.size)
        }
        assertEquals(decoded, data.observations)
        assertEquals(encoded, OllamaHistoryDocument.encode(data.observations))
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
        for (chart in data.charts) {
            assertEquals(t, chart.time.first)
            assertEquals(t.plusSeconds(210), chart.time.last)
        }
        assertEquals(BigDecimal("12.50"), (data.observations.first().balance as OllamaBalance.Monthly).includedBalanceUsd)
    }

    @Test fun repeatedTimesAndResetEndpointStayAsIsolatedMeasurements() {
        val plot = project(legacy(0, window("5", 1)), legacy(0, window("13", 1)), legacy(1, window("11", 1)))
            .chart(OllamaMetric.SESSION)
        assertEquals(3, plot.drawing.isolated.size)
        assertEquals(plot.drawing.isolated[0].x, plot.drawing.isolated[1].x, 0.0)
        assertEquals(1.0, plot.drawing.isolated.last().x, 0.0)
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
