package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.history.*
import io.github.leugenea.codexbarmobile.usage.WindowKind
import io.github.leugenea.codexbarmobile.usage.UsageObservation
import java.math.BigDecimal
import java.time.Instant
import java.util.Locale

@Composable
internal fun DashboardScreen(state: ConnectionState, openAccountSettings: () -> Unit, accounts: Boolean,
    source: HistoryGraphSnapshot, current: HistoryPresentationRequest.Current, authority: HistoryDisplayContext?, observer: HistoryUiObserver?, selection: DashboardSelection) {
    val time = phoneTimeConfiguration()
    val usage = UsagePresentation.present(state, time.zone, time.locale)
    val five = currentHistoryForDisplay(source, current, WindowKind.FIVE_HOUR, authority)
    val weekly = currentHistoryForDisplay(source, current, WindowKind.WEEKLY, authority)
    SideEffect {
        observer?.dashboardProjected(selection, usage)
        observer?.projectedCurrent(source, five, weekly, state.refresh.evaluatedAt)
    }
    Column(Modifier.fillMaxWidth().testTag("dashboard"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        DashboardStatus(state, usage, time)
        // The confirmed selection excludes the empty dashboard and uncommitted Add candidates.
        if (selection.id != null) BackgroundRefreshTip()
        if (DashboardPresentation.loginVisible(state.phase)) AccountSettingsLink(openAccountSettings, accounts)
        DashboardWindow(usage.windows[0], five, time, usage.observation)
        DashboardWindow(usage.windows[1], weekly, time, usage.observation)
        BankedResetCard(BankedResetPresentation.present(state, time.zone, time.locale), time)
    }
}

@Composable
private fun DashboardStatus(state: ConnectionState, model: PresentedUsage, time: PhoneTimeConfiguration) {
    UsageStatus("dashboard", DashboardPresentation.status(model.status), model.observation?.observedAt, time) {
        model.errorResource?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        DashboardPresentation.problem(state.problem)?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
    }
}

/** Shared observation/status block. Timestamp copy must reflect the provenance supplied by the caller. */
@Composable
internal fun UsageStatus(tag: String, status: Int?, observedAt: Instant?, time: PhoneTimeConfiguration,
    timestampResource: Int = R.string.dashboard_updated, details: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        status?.let { Text(stringResource(it), Modifier.testTag("$tag-status")) }
        observedAt?.let { Text(stringResource(timestampResource, chartTimeLabel(it, time.zone, time.locale, truncateToHour = false)),
            Modifier.testTag("$tag-observed-at"), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant) }
        details()
    }
}

@Composable
private fun DashboardWindow(window: PresentedUsageWindow, display: HistoryGraphSnapshot, time: PhoneTimeConfiguration,
    observation: UsageObservation?) {
    val plot = remember { HistoryPlotCache() }.project(display)
    val series = if (window.tag == "live-five-hour") plot.fiveHour else plot.weekly
    val hasChart = remember(series) { DashboardPresentation.hasChart(series) }
    val chartTag = if (series.kind == WindowKind.FIVE_HOUR) "history-chart-five-hour" else "history-chart-weekly"
    val pace = if (hasChart) compactHistoryPaceLabel(DashboardPresentation.paceComparison(display, observation, series.kind), time) else null
    PercentageQuotaCard(window.labelResource, window.percent, time.locale, window.reset, pace, "dashboard-${series.kind.name}", window.tag, chartTag) {
        if (hasChart) {
            DashboardPresentation.windowWarning(window.status, window.malformed)?.let {
                Text(stringResource(it), Modifier.testTag("dashboard-window-warning-${series.kind.name}"), color = MaterialTheme.colorScheme.error)
            }
            CompactHistoryChart(series, display, time, chartTag)
        } else Text(stringResource(DashboardPresentation.noInformation(display, window.status, window.malformed)), Modifier.testTag("dashboard-no-info-${series.kind.name}"))
    }
}

@Composable
internal fun PercentageQuotaCard(title: Int, percent: BigDecimal?, locale: Locale, reset: PresentedTime?, pace: String?,
    cardTag: String, valueTag: String, chartTag: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth().testTag(cardTag)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            FlowRow(Modifier.fillMaxWidth().testTag("$chartTag-heading"),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(title), style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.align(Alignment.CenterVertically).testTag("$chartTag-title").semantics { heading() })
                if (pace != null) Text(pace, Modifier.align(Alignment.CenterVertically).testTag("$chartTag-pace"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            percent?.let { Text(stringResource(R.string.live_percent, quotaHeadlinePercent(it, locale)), style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.testTag("$valueTag-percent")) }
            DashboardReset(reset, valueTag)
            content()
        }
    }
}

@Composable
private fun DashboardReset(time: PresentedTime?, tag: String) {
    val known = time ?: return
    if (known.absolute == null) return
    if (known.state != TimeState.UNKNOWN_CLOCK && known.snapshot != TimeSnapshot.CLOCK_BEFORE_OBSERVATION) {
        val label = known.remaining?.let { stringResource(R.string.dashboard_next_reset, compactRemainingTimeLabel(it)) } ?: relativeLabel(known)
        val spoken = known.remaining?.let { stringResource(R.string.dashboard_next_reset, remainingTimeLabel(it)) } ?: label
        Text(label, Modifier.testTag("$tag-reset-relative").semantics { contentDescription = spoken })
    }
}

@Composable
internal fun compactRemainingTimeLabel(remaining: RemainingTime): String {
    val units = listOf(R.string.dashboard_days_short to remaining.days,
        R.string.dashboard_hours_short to remaining.hours.toLong(), R.string.dashboard_minutes_short to remaining.minutes.toLong())
        .filter { it.second > 0 }.map { (resource, value) -> stringResource(resource, value) }
    return if (units.isEmpty()) stringResource(R.string.dashboard_less_than_minute) else units.joinToString(" ")
}
