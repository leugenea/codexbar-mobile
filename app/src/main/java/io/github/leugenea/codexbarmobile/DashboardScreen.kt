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
    val fiveHourTile = codexQuota(usage.windows[0], five, WindowKind.FIVE_HOUR, time, usage.observation)
    val weeklyTile = codexQuota(usage.windows[1], weekly, WindowKind.WEEKLY, time, usage.observation)
    val tiles = buildList {
        // The confirmed selection excludes the empty dashboard and uncommitted Add candidates.
        if (selection.id != null) add(UsageTile.BackgroundTip)
        if (DashboardPresentation.loginVisible(state.phase)) add(UsageTile.AccountsLink(openAccountSettings, accounts))
        add(fiveHourTile)
        add(weeklyTile)
        add(UsageTile.BankedResets(BankedResetPresentation.present(state, time.zone, time.locale)))
    }
    val status = UsageStatusContent("dashboard", DashboardPresentation.status(usage.status), usage.observation?.observedAt,
        details = listOfNotNull(usage.errorResource, DashboardPresentation.problem(state.problem)).map { UsageMessage(it, error = true) })
    return UsagePageContent("dashboard", time, status, tiles, UsageRefreshControl(UsagePresentation.refreshEligible(state), usage.refreshing, refresh))
}

@Composable
private fun codexQuota(window: PresentedUsageWindow, display: HistoryGraphSnapshot, kind: WindowKind,
    time: PhoneTimeConfiguration, observation: UsageObservation?): UsageTile.Percentage {
    val plot = remember { HistoryPlotCache() }.project(display)
    val series = if (kind == WindowKind.FIVE_HOUR) plot.fiveHour else plot.weekly
    val chartTag = if (kind == WindowKind.FIVE_HOUR) "history-chart-five-hour" else "history-chart-weekly"
    val chart = if (remember(series) { DashboardPresentation.hasChart(series) }) codexQuotaChart(series, display, chartTag) else null
    val pace = chart?.let { compactHistoryPaceLabel(DashboardPresentation.paceComparison(display, observation, kind), time) }
    val notice = if (chart != null) {
        DashboardPresentation.windowWarning(window.status, window.malformed)?.let {
            UsageMessage(it, "dashboard-window-warning-${kind.name}", error = true)
        }
    } else UsageMessage(DashboardPresentation.noInformation(display, window.status, window.malformed), "dashboard-no-info-${kind.name}")
    return UsageTile.Percentage(window.labelResource, window.percent, window.reset, pace, "dashboard-${kind.name}", window.tag,
        chartTag, chart, notice)
}

@Composable
private fun codexQuotaChart(series: HistoryPlotSeries, display: HistoryGraphSnapshot, chartTag: String): UsageChart {
    val drawing = remember(series) { historyChartDrawing(series) }
    val unavailableGeometry = remember(series) { series.samples.any { it.measured?.position is PlotPosition.Unavailable } }
    val underflow = remember(series) {
        series.samples.any { (it.measured?.position as? PlotPosition.Available)?.detail == PlotRenderDetail.NONZERO_UNDERFLOW }
    }

    val notes = buildList {
        if (display.problem != null) add(UsageMessage(R.string.dashboard_history_warning, "$chartTag-warning"))
        if (unavailableGeometry) add(UsageMessage(R.string.dashboard_geometry_warning))
        if (underflow) add(UsageMessage(R.string.history_chart_underflow))
    }
    return UsageChart(drawing, series.measuredDomain?.time, R.string.history_chart_legend, notes = notes)
}
