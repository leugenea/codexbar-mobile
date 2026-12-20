package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.history.HistoryPlotCoordinates
import io.github.leugenea.codexbarmobile.history.HistoryPlotDomain
import io.github.leugenea.codexbarmobile.history.PlotPosition
import io.github.leugenea.codexbarmobile.history.PlotRenderDetail
import io.github.leugenea.codexbarmobile.history.PlotTimeDomain
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaObservation
import java.math.BigDecimal
import java.time.Instant
import kotlin.math.pow

internal enum class OllamaMetric {
    SESSION, WEEKLY;

    fun value(balance: OllamaBalance): BigDecimal? = window(balance)?.remainingPercent

    fun window(balance: OllamaBalance): OllamaBalance.Window? = (balance as? OllamaBalance.Legacy)?.let {
        when (this) {
            SESSION -> it.session
            WEEKLY -> it.weekly
        }
    }

    fun connects(first: OllamaObservation, last: OllamaObservation): Boolean =
        first.observedAt < last.observedAt && window(first.balance)?.resetsAt?.let { reset ->
            reset == window(last.balance)?.resetsAt && last.observedAt < reset
        } == true
}

/** Connect the shown same-reset measurements without turning missing readings into points. */
internal fun currentOllamaQuotaHistory(metric: OllamaMetric, window: PlotTimeDomain?, current: OllamaObservation,
    saved: List<OllamaObservation>, showPace: Boolean): QuotaChartFacts {
    val time = window ?: PlotTimeDomain(current.observedAt, current.observedAt)
    val observations = if (window == null) listOf(current) else withCurrent(metric, current, saved, window.last)
    // Keep values aligned with the source rows for projection and trend eligibility.
    val values = observations.map { row ->
        metric.value(row.balance)?.takeIf {
            window == null || (metric.window(row.balance)?.resetsAt == window.last && row.observedAt in window.first..current.observedAt)
        }
    }
    val points = plottedPoints(observations, values, time)
    val runs = ollamaRuns(metric, observations, points)
    val analyticalWindow = window?.takeIf { showPace }
    val trendPoints = if (analyticalWindow == null) emptyList() else points.filterIndexed { index, _ ->
        values[index]?.let(::ollamaPacePercent) != null
    }.filterNotNull()
    val reference = analyticalWindow?.let { listOf(ollamaNominalLine(it)) }.orEmpty()
    return QuotaChartFacts(time, runs, reference, trendPoints, truncateToHour = false,
        measuredOnly = R.string.ollama_chart_measured_only, measuredWithReference = R.string.ollama_chart_measured_with_reference)
}

private fun withCurrent(metric: OllamaMetric, current: OllamaObservation, saved: List<OllamaObservation>,
    resetAt: Instant): List<OllamaObservation> {
    val last = saved.lastOrNull()
    return if (last != null && last.observedAt == current.observedAt &&
        metric.window(last.balance)?.resetsAt == resetAt && metric.value(last.balance) == metric.value(current.balance)) saved
        else saved + current
}

private fun ollamaNominalLine(time: PlotTimeDomain): HistoryChartLine {
    val domain = HistoryPlotDomain(time, HistoryPlotCoordinates.percent)
    val start = HistoryPlotCoordinates.position(domain, time.first, BigDecimal.ZERO) as PlotPosition.Available
    val reset = HistoryPlotCoordinates.position(domain, time.last, BigDecimal.valueOf(100)) as PlotPosition.Available
    return HistoryChartLine(start, reset)
}

private fun plottedPoints(observations: List<OllamaObservation>, values: List<BigDecimal?>,
    time: PlotTimeDomain): List<PlotPosition.Available?> {
    val extent = BigDecimal.valueOf(100)
    return values.mapIndexed { index, value ->
        value?.let {
            PlotPosition.Available(HistoryPlotCoordinates.timeFraction(time, observations[index].observedAt),
                ollamaUsedPercent(it).ratioTo(extent), PlotRenderDetail.APPROXIMATE)
        }
    }
}

private fun ollamaRuns(metric: OllamaMetric, observations: List<OllamaObservation>,
    points: List<PlotPosition.Available?>): List<List<PlotPosition.Available>> = buildList<MutableList<PlotPosition.Available>> {
    var previous: OllamaObservation? = null
    points.forEachIndexed { index, point ->
        if (point == null) previous = null
        if (point != null) {
            val observation = observations[index]
            if (previous?.let { metric.connects(it, observation) } != true) {
                add(mutableListOf())
            }
            last().add(point)
            previous = observation
        }
    }
}

/** Normalize mantissas before converting geometry, including decimals with extreme exponents. */
private fun BigDecimal.ratioTo(extent: BigDecimal): Double {
    if (signum() == 0) return 0.0
    val exponent = (precision().toLong() - scale()) - (extent.precision().toLong() - extent.scale())
    val mantissa = BigDecimal(unscaledValue(), precision() - 1).toDouble()
    val ceiling = BigDecimal(extent.unscaledValue(), extent.precision() - 1).toDouble()
    return (mantissa / ceiling) * 10.0.pow(exponent.toDouble())
}
