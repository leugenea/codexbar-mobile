package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.history.EvenDistribution
import io.github.leugenea.codexbarmobile.history.HistoryPlotCoordinates
import io.github.leugenea.codexbarmobile.history.HistoryPlotDomain
import io.github.leugenea.codexbarmobile.history.PlotPosition
import io.github.leugenea.codexbarmobile.history.PlotRenderDetail
import io.github.leugenea.codexbarmobile.history.PlotTimeDomain
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryRead
import io.github.leugenea.codexbarmobile.ollama.OllamaObservation
import java.math.BigDecimal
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

internal fun savedOllamaQuotaPlot(metric: OllamaMetric, observations: List<OllamaObservation>,
    preferLatestMeasurement: Boolean = false): OllamaHistoryPlot? {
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
        // A reset-only row can select the window, but only plotted measurements compete for recency on Usage.
        val useWindow = !preferLatestMeasurement || point == null || rows.any {
            recency.compare(it, point) > 0 && inWindow(it.value) && metric.value(it.value.balance) != null
        }
        // Mask rather than remove other rows: they must still break line continuity.
        if (useWindow) plot(metric, observations, time, includes = ::inWindow)?.let { return it }
    }
    // Never scan back to a different window when the selected reset has no measurements.
    return point?.let { singleOllamaQuotaPlot(metric, it.value) }
}

internal fun singleOllamaQuotaPlot(metric: OllamaMetric, observation: OllamaObservation): OllamaHistoryPlot? =
    plot(metric, listOf(observation), PlotTimeDomain(observation.observedAt, observation.observedAt))

/** Use adjacent same-reset measurements only, without turning a gap or another reset into a point. */
internal fun currentOllamaPlot(metric: OllamaMetric, pace: OllamaQuotaPace, current: OllamaObservation,
    saved: List<OllamaObservation>): OllamaHistoryPlot {
    val last = saved.lastOrNull()
    val measured = metric.value(current.balance)
    val observations = if (last != null && last.observedAt == current.observedAt &&
        metric.window(last.balance)?.resetsAt == pace.time.last && metric.value(last.balance) == measured) saved
        else saved + current
    val chart = checkNotNull(plot(metric, observations, pace.time, fitTrend = true) {
        metric.window(it.balance)?.resetsAt == pace.time.last && it.observedAt in pace.time.first..current.observedAt
    })
    val domain = HistoryPlotDomain(pace.time, HistoryPlotCoordinates.percent)
    val start = HistoryPlotCoordinates.position(domain, pace.time.first, BigDecimal.ZERO) as PlotPosition.Available
    val reset = HistoryPlotCoordinates.position(domain, pace.time.last, BigDecimal.valueOf(100)) as PlotPosition.Available
    return chart.copy(drawing = chart.drawing.copy(nominal = listOf(HistoryChartLine(start, reset))))
}

private fun plot(metric: OllamaMetric, observations: List<OllamaObservation>, time: PlotTimeDomain,
    fitTrend: Boolean = false, includes: (OllamaObservation) -> Boolean = { true }): OllamaHistoryPlot? {
    val values = observations.map { if (includes(it)) metric.value(it.balance) else null }
    val known = values.filterNotNull()
    if (known.isEmpty()) return null
    val negative = !metric.percent && known.any { it.signum() < 0 }
    val extent = if (metric.percent) BigDecimal.valueOf(100) else
        known.maxOf { it.abs() }.takeUnless { it.signum() == 0 } ?: BigDecimal.ONE
    val points = values.mapIndexed { index, value ->
        value?.let {
            val amount = if (metric.percent) ollamaUsedPercent(it) else it
            val ratio = amount.ratioTo(extent)
            PlotPosition.Available(HistoryPlotCoordinates.timeFraction(time, observations[index].observedAt),
                if (negative) (ratio + 1) / 2 else ratio, PlotRenderDetail.APPROXIMATE)
        }
    }
    val edges = (0 until points.lastIndex).map { index ->
        val first = points[index]
        val last = points[index + 1]
        if (first != null && last != null && metric.connects(observations[index], observations[index + 1])) {
            HistoryChartLine(first, last)
        } else null
    }
    val isolated = points.filterIndexed { index, _ -> edges.getOrNull(index - 1) == null && edges.getOrNull(index) == null }
    val trend = if (fitTrend) historyTrend(points.filterIndexed { index, _ ->
        values[index]?.let { it.isInPercentRange() && EvenDistribution.fitsDecimalCapacity(it) } == true
    }.filterNotNull()) else null
    return OllamaHistoryPlot(metric, time, extent, if (negative) extent.negate() else BigDecimal.ZERO,
        HistoryChartDrawing(points.filterNotNull(), edges.filterNotNull(), emptyList(), isolated.filterNotNull(), trend))
}

/** Normalize mantissas before converting geometry, including decimals with extreme exponents. */
private fun BigDecimal.ratioTo(extent: BigDecimal): Double {
    if (signum() == 0) return 0.0
    val exponent = (precision().toLong() - scale()) - (extent.precision().toLong() - extent.scale())
    val mantissa = BigDecimal(unscaledValue(), precision() - 1).toDouble()
    val ceiling = BigDecimal(extent.unscaledValue(), extent.precision() - 1).toDouble()
    return (mantissa / ceiling) * 10.0.pow(exponent.toDouble())
}
