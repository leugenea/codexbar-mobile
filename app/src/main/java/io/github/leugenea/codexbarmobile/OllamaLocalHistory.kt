package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.account.AccountStorage
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryWrite
import io.github.leugenea.codexbarmobile.ollama.OllamaObservation
import io.github.leugenea.codexbarmobile.ollama.OllamaUsage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun rememberOllamaHistory(owner: AccountRuntimeOwner, selection: DashboardSelection, address: AccountStorage,
    selectionEpoch: Any, usage: OllamaUsage?): OllamaHistoryView? {
    val replacement = owner.ollamaHistoryReplacements.collectAsState().value[address]
    var history by remember(owner, selection, address, selectionEpoch, replacement) { mutableStateOf<OllamaHistoryView?>(null) }
    LaunchedEffect(owner, selection, address, selectionEpoch, usage, replacement) {
        if (usage == OllamaUsage.Refreshing && history != null) return@LaunchedEffect
        if (!owner.canDisplayOllamaHistory(selection, address, selectionEpoch)) return@LaunchedEffect
        val read = owner.readOllamaHistory(address)
        val projected = withContext(Dispatchers.Default) { projectOllamaHistory(read) }
        if (owner.canDisplayOllamaHistory(selection, address, selectionEpoch)) history = projected
    }
    return history
}

@Composable
internal fun OllamaLocalHistory(history: OllamaHistoryView?, usage: OllamaUsage?, showSessionInLiveCard: Boolean) {
    Column(Modifier.fillMaxWidth().padding(top = 12.dp).testTag("ollama-history"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HistoryHeading(R.string.ollama_history_title, "ollama-history-title")
        when (val shown = history) {
            null -> Text(stringResource(R.string.ollama_history_loading), Modifier.testTag("ollama-history-loading"))
            OllamaHistoryView.Empty -> Text(stringResource(R.string.ollama_history_empty), Modifier.testTag("ollama-history-empty"))
            OllamaHistoryView.Unavailable -> Text(stringResource(R.string.ollama_history_unavailable), Modifier.testTag("ollama-history-unavailable"))
            is OllamaHistoryView.Ready -> {
                Text(stringResource(R.string.ollama_history_observed_only))
                OllamaHistoryDetails(shown.observations)
                if (shown.charts.isEmpty()) Text(stringResource(R.string.ollama_history_no_amounts), Modifier.testTag("ollama-history-no-amounts"))
                shown.charts.forEach { if (it.metric != OllamaMetric.SESSION || !showSessionInLiveCard) OllamaHistoryChart(it) }
            }
        }
        if ((usage as? OllamaUsage.Read)?.historyWrite == OllamaHistoryWrite.UNAVAILABLE) {
            Text(stringResource(R.string.ollama_history_write_failed), Modifier.testTag("ollama-history-write-failed"))
        }
    }
}

@Composable
private fun OllamaHistoryChart(chart: OllamaHistoryPlot) {
    val tag = "ollama-history-${chart.metric.name}"
    val title = when (chart.metric) {
        OllamaMetric.SESSION -> R.string.ollama_history_session
        OllamaMetric.WEEKLY -> R.string.ollama_history_weekly
        OllamaMetric.INCLUDED_BALANCE -> R.string.ollama_history_monthly_balance
        OllamaMetric.INCLUDED_ALLOWANCE -> R.string.ollama_history_monthly_allowance
        OllamaMetric.PURCHASED -> R.string.ollama_history_purchased
    }
    val time = phoneTimeConfiguration()
    OutlinedCard(Modifier.fillMaxWidth().testTag(tag)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HistoryHeading(title, "$tag-title")
            if (chart.metric.percent) {
                HistoryPercentPlot(chart.drawing, tag)
            } else {
                Text(stringResource(R.string.ollama_history_usd_scale, ollamaNumber(chart.lower, time.locale),
                    ollamaNumber(chart.upper, time.locale)))
                HistoryMeasuredPlot(chart.drawing, tag, emptyList())
            }
            HistoryAxisTimes(chart.time.first, chart.time.last, time.zone, time.locale, tag, truncateToHour = false)
        }
    }
}

@Composable
private fun OllamaHistoryDetails(observations: List<OllamaObservation>) {
    var expanded by remember { mutableStateOf(false) }
    var olderBy by remember { mutableIntStateOf(0) }
    val offset = olderBy.coerceAtMost(observations.lastIndex)
    val observation = observations[observations.lastIndex - offset]
    OutlinedButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("ollama-history-details-toggle")) {
        Text(stringResource(if (expanded) R.string.ollama_history_hide_details else R.string.ollama_history_show_details))
    }
    if (!expanded) return
    val time = phoneTimeConfiguration()
    Column(Modifier.fillMaxWidth().testTag("ollama-history-detail"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.ollama_history_position, offset + 1, observations.size),
            Modifier.testTag("ollama-history-position").semantics { liveRegion = LiveRegionMode.Polite })
        if (observations.size > 1) {
            OutlinedButton(onClick = { olderBy = offset + 1 }, enabled = offset < observations.lastIndex,
                modifier = Modifier.testTag("ollama-history-older")) { Text(stringResource(R.string.ollama_history_older)) }
            OutlinedButton(onClick = { olderBy = offset - 1 }, enabled = offset > 0,
                modifier = Modifier.testTag("ollama-history-newer")) { Text(stringResource(R.string.ollama_history_newer)) }
        }
        val timestamp = TimePresentation.timestamp(observation.observedAt, time.zone, time.locale)
            ?: stringResource(R.string.ollama_value_unavailable)
        Text(stringResource(R.string.ollama_history_observed_at, timestamp))
        OllamaBalanceContent(observation.balance)
    }
}
