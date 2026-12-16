package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.history.HistoryPlotCoordinates
import io.github.leugenea.codexbarmobile.history.HistoryPlotDomain
import io.github.leugenea.codexbarmobile.history.PlotPosition
import io.github.leugenea.codexbarmobile.history.PlotRenderDetail
import io.github.leugenea.codexbarmobile.history.PlotTimeDomain
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryRead
import io.github.leugenea.codexbarmobile.ollama.OllamaObservation
import java.math.BigDecimal
import java.time.Instant
import kotlin.math.pow

internal sealed interface OllamaHistoryView {
    data object Empty : OllamaHistoryView
    data object Unavailable : OllamaHistoryView
    data class Ready(val observations: List<OllamaObservation>, val charts: List<OllamaHistoryPlot>) : OllamaHistoryView
}

internal enum class OllamaMetric {
    SESSION, WEEKLY, INCLUDED_BALANCE, INCLUDED_ALLOWANCE, PURCHASED;

    val percent: Boolean get() = this == SESSION || this == WEEKLY

    fun value(balance: OllamaBalance): BigDecimal? = when (this) {
        SESSION, WEEKLY -> window(balance)?.remainingPercent
        INCLUDED_BALANCE -> (balance as? OllamaBalance.Monthly)?.includedBalanceUsd
        INCLUDED_ALLOWANCE -> (balance as? OllamaBalance.Monthly)?.includedAllowanceUsd
        PURCHASED -> balance.purchasedBalanceUsd
    }

    fun window(balance: OllamaBalance): OllamaBalance.Window? = (balance as? OllamaBalance.Legacy)?.let {
        when (this) {
            SESSION -> it.session
            WEEKLY -> it.weekly
            else -> null
        }
    }

    fun connects(first: OllamaObservation, last: OllamaObservation): Boolean {
        if (first.observedAt >= last.observedAt || first.balance::class != last.balance::class) return false
        return when (this) {
            SESSION, WEEKLY -> window(first.balance)?.resetsAt?.let { reset ->
                reset == window(last.balance)?.resetsAt && last.observedAt < reset
            } == true
            INCLUDED_BALANCE, INCLUDED_ALLOWANCE -> {
                val start = first.balance as OllamaBalance.Monthly
                val end = last.balance as OllamaBalance.Monthly
                val from = start.periodFromInclusive
                val until = start.periodUntilExclusive
                from != null && until != null && from == end.periodFromInclusive && until == end.periodUntilExclusive &&
                    first.observedAt >= from && last.observedAt < until
            }
            // Purchased credits have no reported reset and are not tied to included quota.
            PURCHASED -> true
        }
    }
}

internal data class OllamaHistoryPlot(
    val metric: OllamaMetric,
    val time: PlotTimeDomain,
    val upper: BigDecimal,
    val lower: BigDecimal,
    val drawing: HistoryChartDrawing,
)

internal fun projectOllamaHistory(read: OllamaHistoryRead): OllamaHistoryView = when (read) {
    OllamaHistoryRead.NotAddressable, OllamaHistoryRead.Unavailable -> OllamaHistoryView.Unavailable
    is OllamaHistoryRead.Ready -> {
        val observations = read.observations
        val time = HistoryPlotCoordinates.timeDomain(observations.map { it.observedAt })
        if (time == null) OllamaHistoryView.Empty
        else OllamaHistoryView.Ready(observations, OllamaMetric.entries.mapNotNull { metric ->
            if (metric == OllamaMetric.SESSION) savedOllamaQuotaPlot(metric, observations) else plot(metric, observations, time)
        })
    }
}

internal fun savedOllamaQuotaPlot(metric: OllamaMetric, observations: List<OllamaObservation>): OllamaHistoryPlot? {
    fun OllamaObservation.usableWindow() = ollamaQuotaWindow(metric, metric.window(balance)?.resetsAt)
        ?.takeIf { observedAt in it.first..it.last }

    // Order by observation time, breaking ties in favor of later insertions, regardless of reset time.
    val rows = observations.asSequence().withIndex()
    val recency = compareBy<IndexedValue<OllamaObservation>>({ it.value.observedAt }, { it.index })
    val time = rows.filter { it.value.usableWindow() != null }.maxWithOrNull(recency)?.value?.usableWindow()
    val point = rows.filter { metric.value(it.value.balance) != null && it.value.usableWindow() == null }
        .maxWithOrNull(recency)
    if (time != null) {
        fun inWindow(row: OllamaObservation) = metric.window(row.balance)?.resetsAt == time.last &&
            row.observedAt in time.first..time.last
        // Mask rather than remove other rows: they must still break line continuity.
        plot(metric, observations, time, includes = ::inWindow)?.let { return it }
    }
    // Never scan back to a different window when the selected reset has no measurements.
    return point?.let { singleOllamaQuotaPlot(metric, it.value) }
}

internal fun singleOllamaQuotaPlot(metric: OllamaMetric, observation: OllamaObservation): OllamaHistoryPlot? =
    plot(metric, listOf(observation), PlotTimeDomain(observation.observedAt, observation.observedAt))

/** Use adjacent same-reset measurements only, without turning a gap or another reset into a point. */
internal fun currentOllamaQuotaHistory(metric: OllamaMetric, window: PlotTimeDomain?, current: OllamaObservation,
    saved: List<OllamaObservation>): QuotaChartFacts {
    val time = window ?: PlotTimeDomain(current.observedAt, current.observedAt)
    val observations = if (window == null) listOf(current) else withCurrent(metric, current, saved, window.last)
    // Keep masked rows in place: a missing measurement or another reset breaks the run.
    val values = observations.map { row ->
        metric.value(row.balance)?.takeIf {
            window == null || (metric.window(row.balance)?.resetsAt == window.last && row.observedAt in window.first..current.observedAt)
        }
    }
    val points = plottedPoints(metric, observations, values, time, BigDecimal.valueOf(100), negative = false)
    val runs = ollamaRuns(metric, observations, points)
    val trendPoints = if (window == null) emptyList() else points.filterIndexed { index, _ ->
        values[index]?.let(::ollamaPacePercent) != null
    }.filterNotNull()
    val reference = if (window == null) emptyList() else listOf(ollamaNominalLine(window))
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

private fun plot(metric: OllamaMetric, observations: List<OllamaObservation>, time: PlotTimeDomain,
    includes: (OllamaObservation) -> Boolean = { true }): OllamaHistoryPlot? {
    val values = observations.map { if (includes(it)) metric.value(it.balance) else null }
    val known = values.filterNotNull()
    if (known.isEmpty()) return null
    val negative = !metric.percent && known.any { it.signum() < 0 }
    val extent = if (metric.percent) BigDecimal.valueOf(100) else
        known.maxOf { it.abs() }.takeUnless { it.signum() == 0 } ?: BigDecimal.ONE
    val points = plottedPoints(metric, observations, values, time, extent, negative)
    val runs = ollamaRuns(metric, observations, points)
    return OllamaHistoryPlot(metric, time, extent, if (negative) extent.negate() else BigDecimal.ZERO,
        historyChartDrawing(runs, emptyList(), trendPoints = emptyList()))
}

private fun plottedPoints(metric: OllamaMetric, observations: List<OllamaObservation>, values: List<BigDecimal?>,
    time: PlotTimeDomain, extent: BigDecimal, negative: Boolean): List<PlotPosition.Available?> =
    values.mapIndexed { index, value ->
        value?.let {
            val amount = if (metric.percent) ollamaUsedPercent(it) else it
            val ratio = amount.ratioTo(extent)
            PlotPosition.Available(HistoryPlotCoordinates.timeFraction(time, observations[index].observedAt),
                if (negative) (ratio + 1) / 2 else ratio, PlotRenderDetail.APPROXIMATE)
        }
    }

private fun ollamaRuns(metric: OllamaMetric, observations: List<OllamaObservation>,
    points: List<PlotPosition.Available?>): List<List<PlotPosition.Available>> = buildList<MutableList<PlotPosition.Available>> {
    points.forEachIndexed { index, point ->
        if (point != null) {
            if (points.getOrNull(index - 1) == null || !metric.connects(observations[index - 1], observations[index])) {
                add(mutableListOf())
            }
            last().add(point)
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
