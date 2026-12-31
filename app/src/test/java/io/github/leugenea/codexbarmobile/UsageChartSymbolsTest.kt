package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.UsageChartSymbol.*
import io.github.leugenea.codexbarmobile.history.PlotPosition
import io.github.leugenea.codexbarmobile.history.PlotRenderDetail
import org.junit.Assert.*
import org.junit.Test

class UsageChartSymbolsTest {
    private val first = point(0.0, 0.0)
    private val last = point(1.0, 1.0)
    private val guide = HistoryChartLine(first, last)

    @Test fun noMeasurementsNeverPromotesAnAnalyticalEndpointToAMarker() {
        val empty = HistoryChartDrawing(emptyList(), emptyList(), emptyList())
        assertTrue(UsageChartSymbols(empty).entries.isEmpty())
        val analyticOnly = UsageChartSymbols(empty.copy(nominal = listOf(guide), trend = guide))
        assertNull(analyticOnly.latest)
        assertEquals(listOf(EVEN, TREND), analyticOnly.entries)
        assertNull(quotaChartDrawing(QuotaChartFacts(null, emptyList(), listOf(guide))))
    }

    @Test fun singletonUsesDotNotAConnectedLineAtBothExtrema() {
        for (edge in listOf(first, last)) {
            val drawing = historyChartDrawing(listOf(listOf(edge)), emptyList())
            val symbols = UsageChartSymbols(drawing)
            assertSame(edge, symbols.latest)
            assertEquals(listOf(LATEST), symbols.entries)
            assertEquals(listOf(LATEST, EVEN), UsageChartSymbols(drawing.copy(nominal = listOf(guide))).entries)
        }
    }

    @Test fun latestIsTheActualRightmostMeasurementWithLastInputAsTheTieBreaker() {
        val priorAtSameTime = point(0.7, 0.08)
        val exact = point(0.7, 0.74)
        val earlier = point(0.2, 0.02)
        val drawing = historyChartDrawing(listOf(listOf(first, priorAtSameTime), listOf(exact), listOf(earlier)), listOf(guide))
        val symbols = UsageChartSymbols(drawing.copy(trend = guide))
        assertSame(exact, symbols.latest)
        val measured = listOf(MEASURED, ISOLATED, LATEST)
        assertEquals(measured + listOf(EVEN, TREND), symbols.entries)
        assertEquals(measured + EVEN, UsageChartSymbols(drawing.copy(trend = null)).entries)
        assertEquals(measured + TREND, UsageChartSymbols(drawing.copy(nominal = emptyList(), trend = guide)).entries)
        assertEquals(measured, UsageChartSymbols(drawing.copy(nominal = emptyList(), trend = null)).entries)
    }

    @Test fun disconnectedMeasurementsKeepAnIsolatedTickInTheKeyWithoutInventingALine() {
        val drawing = historyChartDrawing(listOf(listOf(last), listOf(first)), emptyList(), emptyList())
        assertEquals(listOf(ISOLATED, LATEST), UsageChartSymbols(drawing).entries)
    }

    private fun point(x: Double, y: Double) = PlotPosition.Available(x, y, PlotRenderDetail.APPROXIMATE)
}