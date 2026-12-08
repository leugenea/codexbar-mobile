package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.history.HistoryPlotCoordinates
import io.github.leugenea.codexbarmobile.history.PlotPosition
import io.github.leugenea.codexbarmobile.history.PlotRenderDetail
import io.github.leugenea.codexbarmobile.history.PlotTimeDomain
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryRead
import io.github.leugenea.codexbarmobile.ollama.OllamaObservation
import java.math.BigDecimal
import java.math.MathContext
import java.time.Duration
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

    private fun window(balance: OllamaBalance): OllamaBalance.Window? = (balance as? OllamaBalance.Legacy)?.let {
        if (this == SESSION) it.session else it.weekly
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
            if (metric == OllamaMetric.SESSION) sessionPlot(observations) else plot(metric, observations, time)
        })
    }
}

private val sessionDuration = Duration.ofHours(5)
private val OllamaObservation.sessionReset: Instant?
    get() = (balance as? OllamaBalance.Legacy)?.session?.resetsAt

private fun sessionPlot(observations: List<OllamaObservation>): OllamaHistoryPlot? {
    // Use observation time, with insertion order breaking ties, not the largest reset timestamp.
    val newestFirst = observations.asReversed().asSequence()
    val time = newestFirst.mapNotNull { observation ->
        val reset = observation.sessionReset ?: return@mapNotNull null
        if (reset < Instant.MIN.plus(sessionDuration)) return@mapNotNull null
        val start = reset.minus(sessionDuration)
        if (observation.observedAt in start..reset) observation.observedAt to PlotTimeDomain(start, reset) else null
    }.maxByOrNull { it.first }?.second
    val metric = OllamaMetric.SESSION
    if (time != null) {
        // Mask rather than remove other rows: they must still break line continuity.
        return plot(metric, observations, time) { it.sessionReset == time.last && it.observedAt in time.first..time.last }
    }
    // Without a usable reset, one actual unkeyed point is all we can show without mixing sessions.
    val point = newestFirst.filter { it.sessionReset == null && metric.value(it.balance) != null }
        .maxByOrNull { it.observedAt } ?: return null
    return plot(metric, listOf(point), PlotTimeDomain(point.observedAt, point.observedAt))
}

private fun plot(metric: OllamaMetric, observations: List<OllamaObservation>, time: PlotTimeDomain,
    includes: (OllamaObservation) -> Boolean = { true }): OllamaHistoryPlot? {
    val values = observations.map { if (includes(it)) metric.value(it.balance) else null }
    val known = values.filterNotNull()
    if (known.isEmpty()) return null
    val negative = !metric.percent && known.any { it.signum() < 0 }
    val extent = if (metric.percent) BigDecimal.valueOf(100) else
        known.maxOf { it.abs() }.takeUnless { it.signum() == 0 } ?: BigDecimal.ONE
    val points = values.mapIndexed { index, value ->
        value?.let {
            // Bound decimal alignment for extreme-scale remaining values; this is only plot geometry.
            val amount = if (metric.percent) extent.subtract(it, MathContext.DECIMAL128) else it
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
    return OllamaHistoryPlot(metric, time, extent, if (negative) extent.negate() else BigDecimal.ZERO,
        HistoryChartDrawing(points.filterNotNull(), edges.filterNotNull(), emptyList(), isolated.filterNotNull()))
}

/** Normalize mantissas before converting geometry, including decimals with extreme exponents. */
private fun BigDecimal.ratioTo(extent: BigDecimal): Double {
    if (signum() == 0) return 0.0
    val exponent = (precision().toLong() - scale()) - (extent.precision().toLong() - extent.scale())
    val mantissa = BigDecimal(unscaledValue(), precision() - 1).toDouble()
    val ceiling = BigDecimal(extent.unscaledValue(), extent.precision() - 1).toDouble()
    return (mantissa / ceiling) * 10.0.pow(exponent.toDouble())
}
