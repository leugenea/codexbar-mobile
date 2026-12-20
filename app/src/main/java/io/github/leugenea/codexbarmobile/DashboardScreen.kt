package io.github.leugenea.codexbarmobile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import io.github.leugenea.codexbarmobile.history.*
import io.github.leugenea.codexbarmobile.usage.UsageObservation
import io.github.leugenea.codexbarmobile.usage.WindowKind

@Composable
internal fun codexUsage(state: ConnectionState, openAccountSettings: () -> Unit, accounts: Boolean,
    source: HistoryGraphSnapshot, current: HistoryPresentationRequest.Current, authority: HistoryDisplayContext?,
    observer: HistoryUiObserver?, selection: DashboardSelection, refresh: () -> Unit): UsagePageContent {
    val time = phoneTimeConfiguration()
    val usage = UsagePresentation.present(state, time.zone, time.locale)
    val five = currentHistoryForDisplay(source, current, WindowKind.FIVE_HOUR, authority)
    val weekly = currentHistoryForDisplay(source, current, WindowKind.WEEKLY, authority)
    SideEffect {
        observer?.dashboardProjected(selection, usage)
        observer?.projectedCurrent(source, five, weekly, state.refresh.evaluatedAt)
    }
    val fiveHourTile = percentageQuotaTile(codexQuotaFacts(usage.windows[0], five, WindowKind.FIVE_HOUR, usage.observation), time)
    val weeklyTile = percentageQuotaTile(codexQuotaFacts(usage.windows[1], weekly, WindowKind.WEEKLY, usage.observation), time)
    val tiles = buildList {
        // The confirmed selection excludes the empty dashboard and uncommitted Add candidates.
        if (selection.id != null) add(UsageTile.BackgroundTip)
        if (DashboardPresentation.loginVisible(state.phase)) add(UsageTile.AccountsLink(openAccountSettings, accounts))
        add(fiveHourTile)
        add(weeklyTile)
        add(UsageTile.BankedResets(BankedResetPresentation.present(state, time.zone, time.locale)))
    }
    val reason = usage.error?.takeUnless { usage.status == UsageScreenStatus.REAUTHORIZE }
        ?.let { UsagePresentation.errorResource(it, includeRetention = false) }
    val status = UsageStatusContent("dashboard", usage.status, usage.observation?.observedAt, usage.stale,
        hasRetainedValues = fiveHourTile.hasQuotaValue || weeklyTile.hasQuotaValue,
        reason = reason, accountProblem = DashboardPresentation.problem(state.problem))
    return UsagePageContent("dashboard", time, status, tiles, UsageRefreshControl(UsagePresentation.refreshEligible(state), usage.refreshing, refresh))
}

@Composable
private fun codexQuotaFacts(window: PresentedUsageWindow, display: HistoryGraphSnapshot, kind: WindowKind,
    observation: UsageObservation?): PercentageQuotaFacts {
    val plot = remember { HistoryPlotCache() }.project(display)
    val series = if (kind == WindowKind.FIVE_HOUR) plot.fiveHour else plot.weekly
    val chartTag = if (kind == WindowKind.FIVE_HOUR) "history-chart-five-hour" else "history-chart-weekly"
    val history = remember(series) {
        if (DashboardPresentation.hasChart(series)) {
            QuotaChartFacts(series.measuredDomain?.time, continuousChartRuns(series), historyReferenceLines(series))
        } else null
    }
    val chartWarning = DashboardPresentation.windowWarning(window.status, window.malformed)?.let {
        UsageMessage(it, "dashboard-window-warning-${kind.name}", error = true)
    }
    val noChart = UsageMessage(DashboardPresentation.noInformation(display, window.status, window.malformed), "dashboard-no-info-${kind.name}")
    val pace = history?.let { codexPaceFacts(DashboardPresentation.paceComparison(display, observation, kind)) }
    return PercentageQuotaFacts(window.labelResource, window.percent, window.reset, "dashboard-${kind.name}", window.tag,
        chartTag, history, pace, chartWarning, noChart, history?.let { codexChartNotes(series, display, chartTag) }.orEmpty())
}

@Composable
private fun codexChartNotes(series: HistoryPlotSeries, display: HistoryGraphSnapshot, chartTag: String): List<UsageMessage> {
    val unavailableGeometry = remember(series) { series.samples.any { it.measured?.position is PlotPosition.Unavailable } }
    val underflow = remember(series) {
        series.samples.any { (it.measured?.position as? PlotPosition.Available)?.detail == PlotRenderDetail.NONZERO_UNDERFLOW }
    }

    return buildList {
        if (display.problem != null) add(UsageMessage(R.string.dashboard_history_warning, "$chartTag-warning"))
        if (unavailableGeometry) add(UsageMessage(R.string.dashboard_geometry_warning))
        if (underflow) add(UsageMessage(R.string.history_chart_underflow))
    }
}

private fun codexPaceFacts(comparison: UsedComparison?): QuotaPaceFacts = when (comparison) {
    null -> QuotaPaceFacts.Unavailable()
    is UsedComparison.Available -> QuotaPaceFacts.Observed(
        PlotTimeDomain(comparison.reference.nominalStartAt, comparison.reference.window.resetAt),
        comparison.point.usedPercent, comparison.point.observedAt, delta = comparison.deltaPercentagePoints)
    is UsedComparison.Unavailable -> QuotaPaceFacts.Unavailable(historyStateResource(when (val reason = comparison.reason) {
        is DistributionUnavailable.Ineligible -> reason.eligibility
        is DistributionUnavailable.InvalidFact -> reason
    }))
}
