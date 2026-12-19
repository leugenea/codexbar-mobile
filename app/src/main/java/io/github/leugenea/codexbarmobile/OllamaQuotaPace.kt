package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.history.EvenDistribution
import io.github.leugenea.codexbarmobile.history.PlotTimeDomain
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.transport.TransportTime
import java.math.BigDecimal
import java.math.MathContext
import java.time.Instant

/** Use exact subtraction when bounded; never expand an unbounded-scale provider decimal. */
internal fun ollamaUsedPercent(remaining: BigDecimal): BigDecimal = BigDecimal.valueOf(100).subtract(
    if (remaining.signum() == 0) BigDecimal.ZERO else remaining,
    if (EvenDistribution.fitsDecimalCapacity(remaining)) MathContext.UNLIMITED else MathContext.DECIMAL128,
)

internal fun ollamaQuotaWindow(metric: OllamaMetric, reset: Instant?): PlotTimeDomain? {
    // Ollama's legacy pricing FAQ explicitly specified five hours and seven days:
    // https://web.archive.org/web/20260801160546id_/https://ollama.com/pricing
    val seconds = when (metric) {
        OllamaMetric.SESSION -> 18_000L
        OllamaMetric.WEEKLY -> 604_800L
    }
    if (reset == null || reset < Instant.MIN.plusSeconds(seconds)) return null
    return PlotTimeDomain(reset.minusSeconds(seconds), reset)
}

/** Only a live measurement and a continuous clock can identify the active measured window. */
internal fun currentOllamaQuotaWindow(metric: OllamaMetric, window: OllamaBalance.Window?, observed: TransportTime?,
    now: TransportTime?): PlotTimeDomain? {
    if (observed == null || now == null || now.wall < observed.wall || now.monotonicMillis < observed.monotonicMillis) return null
    if (window?.remainingPercent?.isInPercentRange() != true) return null
    val time = ollamaQuotaWindow(metric, window.resetsAt) ?: return null
    return time.takeIf { observed.wall >= it.first && now.wall < it.last }
}

/** Pace additionally requires freshness; elapsed quota uses the actual observation instant. */
internal fun ollamaQuotaPace(time: PlotTimeDomain?, remainingPercent: BigDecimal?, observed: TransportTime?,
    now: TransportTime?): QuotaPaceFacts.Observed? {
    if (time == null || observed == null || now == null) return null
    // Both counters are nonnegative. Rebasing preserves elapsed age even at Long.MAX_VALUE.
    if (!isMonotonicFresh(now.monotonicMillis - observed.monotonicMillis, 0, UsageRefresh.STALE_MILLIS)) return null
    val remaining = remainingPercent?.let(::ollamaPacePercent) ?: return null
    return QuotaPaceFacts.Observed(time, ollamaUsedPercent(remaining), observed.wall)
}

internal fun ollamaPacePercent(remaining: BigDecimal): BigDecimal? =
    remaining.takeIf { it.isInPercentRange() && EvenDistribution.fitsDecimalCapacity(it) }
