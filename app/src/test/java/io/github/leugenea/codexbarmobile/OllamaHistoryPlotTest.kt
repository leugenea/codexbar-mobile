package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryDocument
import io.github.leugenea.codexbarmobile.ollama.OllamaObservation
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class OllamaHistoryPlotTest {
    private val t = Instant.parse("2027-01-01T00:00:00Z")
    private val reset = t.plusSeconds(18_000)

    @Test fun currentChartDoesNotJoinRepeatedOrBackwardObservationTimes() {
        val metric = OllamaMetric.SESSION
        val window = requireNotNull(ollamaQuotaWindow(metric, reset))
        val rows = listOf(legacy(0, "75"), legacy(0, "50"), legacy(900, "25"), legacy(450, "100"), legacy(1_800, "90"))
        val drawing = requireNotNull(quotaChartDrawing(currentOllamaQuotaHistory(metric, window, rows.last(), rows, showPace = true)))
        val points = drawing.observations
        assertEquals(listOf(0.0, 0.0, 0.05, 0.025, 0.1), points.map { it.x })
        assertEquals(listOf(0.25, 0.5, 0.75, 0.0, 0.1), points.map { it.y })
        assertEquals(listOf(points[0]), drawing.isolated)
        assertEquals(listOf(HistoryChartLine(points[1], points[2]), HistoryChartLine(points[3], points[4])), drawing.measured)
    }

    @Test fun importedEndpointsAndExtremeDecimalsReachBothCurrentChartsWithoutFillingAGap() {
        val rows = listOf(
            legacy(0, "0.00", "100"),
            legacy(10, null, null),
            legacy(20, "100.0", "0"),
            legacy(30, "1E-2147483647", "0E-2147483647"),
            legacy(40, "50", "50"),
        )
        val encoded = OllamaHistoryDocument.encode(rows)
        val decoded = OllamaHistoryDocument.decode(encoded)
        for ((metric, endpoints) in listOf(
            OllamaMetric.SESSION to listOf(1.0, 0.0, 1.0, 0.5),
            OllamaMetric.WEEKLY to listOf(0.0, 1.0, 1.0, 0.5),
        )) {
            val window = requireNotNull(ollamaQuotaWindow(metric, reset))
            val facts = currentOllamaQuotaHistory(metric, window, decoded.last(), decoded, showPace = true)
            val drawing = requireNotNull(quotaChartDrawing(facts))
            assertEquals(endpoints, drawing.observations.map { it.y })
            val secondsFromStart = if (metric == OllamaMetric.SESSION) 0L else 586_800L
            val span = if (metric == OllamaMetric.SESSION) 18_000.0 else 604_800.0
            assertEquals(listOf(0L, 20L, 30L, 40L).map { (secondsFromStart + it) / span }, drawing.observations.map { it.x })
            assertTrue(drawing.isolated.isEmpty())
            assertEquals(drawing.observations.zipWithNext(::HistoryChartLine), drawing.measured)
            assertEquals(metric == OllamaMetric.WEEKLY, facts.trendPoints.orEmpty().contains(drawing.observations[2]))
        }
        assertEquals(encoded, OllamaHistoryDocument.encode(decoded))
    }

    private fun legacy(at: Long, session: String?, weekly: String? = null) = OllamaObservation(t.plusSeconds(at), OllamaBalance.Legacy(
        OllamaBalance.Window(session?.toBigDecimal(), reset), OllamaBalance.Window(weekly?.toBigDecimal(), reset), null))
}
