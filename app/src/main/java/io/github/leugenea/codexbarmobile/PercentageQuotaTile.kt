package io.github.leugenea.codexbarmobile

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import io.github.leugenea.codexbarmobile.history.EvenDistribution
import io.github.leugenea.codexbarmobile.history.PlotPosition
import io.github.leugenea.codexbarmobile.history.PlotTimeDomain
import java.math.BigDecimal
import java.time.Instant

internal class PercentageQuotaFacts(@param:StringRes val title: Int, val usedPercent: BigDecimal?, val reset: PresentedTime?,
    val cardTag: String, val valueTag: String, val chartTag: String, val history: QuotaChartFacts?,
    val pace: QuotaPaceFacts?, val chartNotice: UsageMessage?, val noChartNotice: UsageMessage,
    val chartNotes: List<UsageMessage> = emptyList())

/** A paint run has no measured breaks. Trend and nominal reference are independent of these runs. */
internal class QuotaChartFacts(val time: PlotTimeDomain?, val runs: List<List<PlotPosition.Available>>,
    val reference: List<HistoryChartLine>, val trendPoints: List<PlotPosition.Available>? = null,
    @param:StringRes val measuredOnly: Int = R.string.history_chart_legend,
    @param:StringRes val measuredWithReference: Int = measuredOnly)

internal sealed interface QuotaPaceFacts {
    class Observed(val time: PlotTimeDomain, val usedPercent: BigDecimal, val observedAt: Instant,
        val targetPercent: BigDecimal = EvenDistribution.percentBetween(time.first, time.last, observedAt),
        val delta: BigDecimal = EvenDistribution.delta(usedPercent, targetPercent),
    ) : QuotaPaceFacts
    class Unavailable(@param:StringRes val reason: Int? = null) : QuotaPaceFacts
}

internal data class QuotaPaceLabel(val visible: String, val spoken: String? = null)

@Composable
internal fun <Window> percentageQuotaTiles(windows: List<Window>, time: PhoneTimeConfiguration,
    facts: @Composable (Window) -> PercentageQuotaFacts): List<UsageTile.Percentage> = windows.map { window ->
    val quota = facts(window)
    key(quota.cardTag) { percentageQuotaTile(quota, time) }
}

@Composable
private fun percentageQuotaTile(facts: PercentageQuotaFacts, time: PhoneTimeConfiguration): UsageTile.Percentage {
    val chart = facts.history?.let { history ->
        remember(history) { quotaChartDrawing(history) }?.let { quotaChart(history, it, facts.chartNotes) }
    }
    return UsageTile.Percentage(facts.title, facts.usedPercent, facts.reset,
        chart?.let { quotaPaceLabel(facts.pace, time) }, facts.cardTag, facts.valueTag, facts.chartTag, chart,
        if (chart == null) facts.noChartNotice else facts.chartNotice)
}

internal fun quotaChartDrawing(facts: QuotaChartFacts): HistoryChartDrawing? =
    if (facts.runs.none { it.isNotEmpty() }) null else historyChartDrawing(facts.runs, facts.reference, facts.trendPoints)

private fun quotaChart(facts: QuotaChartFacts, drawing: HistoryChartDrawing, notes: List<UsageMessage>): UsageChart {
    val legend = when {
        drawing.trend != null -> R.string.history_chart_legend
        drawing.nominal.isNotEmpty() -> facts.measuredWithReference
        else -> facts.measuredOnly
    }
    return UsageChart(drawing, facts.time, legend, notes)
}

@Composable
private fun quotaPaceLabel(pace: QuotaPaceFacts?, time: PhoneTimeConfiguration): QuotaPaceLabel? = when (pace) {
    null -> null
    is QuotaPaceFacts.Observed -> {
        val presented = DashboardPresentation.pace(pace.delta, pace.targetPercent, time.locale)
        val direction = stringResource(presented.direction)
        QuotaPaceLabel(stringResource(R.string.dashboard_pace_target, direction, presented.target),
            stringResource(R.string.dashboard_pace_target_spoken, direction, presented.target))
    }
    is QuotaPaceFacts.Unavailable -> {
        val unavailable = stringResource(R.string.dashboard_pace_unavailable)
        QuotaPaceLabel(pace.reason?.let { stringResource(R.string.history_fact, unavailable, stringResource(it)) } ?: unavailable)
    }
}
