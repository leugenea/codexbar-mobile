package io.github.leugenea.codexbarmobile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import io.github.leugenea.codexbarmobile.history.*
import io.github.leugenea.codexbarmobile.usage.UsageObservation
import io.github.leugenea.codexbarmobile.usage.WindowKind

@Composable
internal fun codexUsage(state: ConnectionState, openLegacySettings: (() -> Unit)?,
    source: HistoryGraphSnapshot, current: HistoryPresentationRequest.Current, authority: HistoryDisplayContext?,
    observer: HistoryUiObserver?, selection: DashboardSelection, refresh: () -> Unit): UsagePageContent {
    val time = phoneTimeConfiguration()
    val usage = UsagePresentation.present(state, time.zone, time.locale)
    val displays = usage.windows.associate { it.kind to currentHistoryForDisplay(source, current, it.kind, authority) }
    SideEffect {
        observer?.dashboardProjected(selection, usage)
        observer?.projectedCurrent(source, displays.getValue(WindowKind.FIVE_HOUR), displays.getValue(WindowKind.WEEKLY),
            state.refresh.evaluatedAt)
    }
    val showLoginPrompt = DashboardPresentation.loginVisible(state.phase)
    val tiles = buildList {
        // The confirmed selection excludes the empty dashboard and uncommitted Add candidates.
        if (selection.id != null) add(UsageTile.BackgroundTip)
        if (openLegacySettings != null && showLoginPrompt) add(UsageTile.SettingsLink(openLegacySettings, prompt = true))
        addAll(percentageQuotaTiles(usage.windows, time) { window ->
            codexQuotaFacts(window, displays.getValue(window.kind), usage.observation)
        })
        add(UsageTile.BankedResets(BankedResetPresentation.present(state, time.zone, time.locale)))
        // The standalone controller's settings stay reachable without pushing Usage below them.
        if (openLegacySettings != null && !showLoginPrompt) add(UsageTile.SettingsLink(openLegacySettings, prompt = false))
    }
    val reason = usage.error?.takeUnless { usage.status == UsageScreenStatus.REAUTHORIZE }
        ?.let { UsagePresentation.errorResource(it, includeRetention = false) }
    val status = UsageStatusContent("dashboard", usage.status, usage.observation?.observedAt, usage.stale,
        hasRetainedValues = tiles.any(UsageTile::hasQuotaValue),
        reason = reason, accountProblem = DashboardPresentation.problem(state.problem))
    return UsagePageContent("dashboard", time, status, tiles, UsageRefreshControl(UsagePresentation.refreshEligible(state), usage.refreshing, refresh))
}

@Composable
private fun codexQuotaFacts(window: PresentedUsageWindow, display: HistoryGraphSnapshot,
    observation: UsageObservation?): PercentageQuotaFacts {
    val kind = window.kind
    val plot = remember(kind) { HistoryPlotCache() }.project(display)
    val (series, chartTag) = when (kind) {
        WindowKind.FIVE_HOUR -> plot.fiveHour to "history-chart-five-hour"
        WindowKind.WEEKLY -> plot.weekly to "history-chart-weekly"
        else -> error("Not a displayed Codex quota: $kind")
    }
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
    return PercentageQuotaFacts(kind, window.labelResource, window.percent, window.reset, "dashboard-${kind.name}", window.tag,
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
        comparison.point.usedPercent, comparison.point.observedAt,
        targetPercent = comparison.baselinePercent, delta = comparison.deltaPercentagePoints)
    is UsedComparison.Unavailable -> QuotaPaceFacts.Unavailable(historyStateResource(when (val reason = comparison.reason) {
        is DistributionUnavailable.Ineligible -> reason.eligibility
        is DistributionUnavailable.InvalidFact -> reason
    }))
}
