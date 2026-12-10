package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.leugenea.codexbarmobile.account.CatalogEntry
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceResult
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryWrite
import io.github.leugenea.codexbarmobile.ollama.OllamaObservation
import io.github.leugenea.codexbarmobile.ollama.OllamaReadProblem
import io.github.leugenea.codexbarmobile.ollama.OllamaUsage
import io.github.leugenea.codexbarmobile.transport.TransportTime
import io.github.leugenea.codexbarmobile.usage.Field
import io.github.leugenea.codexbarmobile.usage.Knowledge
import java.math.BigDecimal
import java.text.NumberFormat
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun ollamaFailure(result: OllamaBalanceResult, saved: Boolean): Int = when (result) {
    OllamaBalanceResult.Unauthorized -> if (saved) R.string.ollama_saved_unauthorized else R.string.ollama_invalid_key
    is OllamaBalanceResult.RateLimited -> R.string.ollama_rate_limited
    OllamaBalanceResult.Unavailable -> R.string.ollama_balance_unavailable
    else -> R.string.ollama_read_failed
}

@Composable
internal fun OllamaUsageScreen(entry: CatalogEntry, state: OllamaUsage?, retiring: Boolean,
    now: TransportTime?, history: OllamaHistoryView?, openHistory: (() -> Unit)?) {
    val time = phoneTimeConfiguration()
    val read = state?.read
    val live = read?.success
    val saved = (history as? OllamaHistoryView.Ready)?.observations.orEmpty()
    val canShow = !retiring && state?.unauthorized != true && state?.storageFailure != true
    // Choose a whole row in the store's insertion order. Do not recover individual missing fields.
    val local = if (canShow && live == null) saved.lastOrNull() else null
    val liveSample = remember(live) { live?.let { observed -> observed.balance?.let { OllamaObservation(observed.observedAt.wall, it) } } }
    val shown = if (canShow) liveSample ?: local else null
    val stale = canShow && liveSample != null && now?.let { read?.isStaleAt(it.monotonicMillis) } == true
    val failure = (read?.attempt as? OllamaReadProblem.Provider)?.let { ollamaFailure(it.result, saved = true) }
    val status = when {
        retiring -> R.string.ollama_removal_pending
        state == null -> R.string.ollama_refresh_prompt
        state.refreshing -> R.string.ollama_refreshing
        state.storageFailure -> R.string.ollama_key_unavailable
        failure != null -> failure
        live != null && live.balance == null -> R.string.ollama_balance_unavailable
        stale -> DashboardPresentation.status(UsageScreenStatus.STALE)
        else -> null
    }
    Column(Modifier.testTag("ollama-usage"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(accountLabel(entry), style = MaterialTheme.typography.titleMedium)
        UsageStatus("ollama", status, shown?.observedAt, time, R.string.ollama_history_observed_at) {
            if (local != null) Text(stringResource(R.string.ollama_from_local_history), Modifier.testTag("ollama-from-local-history"))
            if ((stale || (canShow && liveSample != null && failure != null)) && status != R.string.dashboard_stale) {
                Text(stringResource(R.string.dashboard_stale), Modifier.testTag("ollama-stale"))
            }
            if (state?.refreshing == true && failure != null) {
                Text(stringResource(failure), color = MaterialTheme.colorScheme.error)
            }
        }
        if (!retiring) BackgroundRefreshTip()
        if (openHistory != null) TextButton(onClick = openHistory, modifier = Modifier.testTag("ollama-open-history")) {
            Text(stringResource(R.string.ollama_history_title))
        }
        if (!retiring) {
            if (shown != null && shown.balance is OllamaBalance.Legacy) {
                OllamaPercentageCards(shown, if (local == null) live?.observedAt else null, now, saved, time)
            }
            if (shown != null) OllamaMoneyCards(shown.balance, time)
            if (shown === liveSample && read?.attempt == null && live?.historyWrite == OllamaHistoryWrite.UNAVAILABLE) {
                Text(stringResource(R.string.ollama_history_write_failed), Modifier.testTag("ollama-history-write-failed"))
            } else if (history == OllamaHistoryView.Unavailable) {
                Text(stringResource(R.string.ollama_history_unavailable), Modifier.testTag("ollama-history-unavailable"))
            }
        }
    }
}

/** Display-only ticks, scoped to the visible route. No read is requested or scheduled here. */
@Composable
internal fun ollamaQuotaClock(owner: AccountRuntimeOwner, state: OllamaUsage?): TransportTime? {
    if (state == null || state.unauthorized || state.storageFailure) return null
    val read = state.read
    val live = read.success ?: return null
    val balance = live.balance ?: return null
    val staleAt = requireNotNull(read.staleAtMillis)
    val lastReset = (balance as? OllamaBalance.Legacy)?.let { listOfNotNull(it.session?.resetsAt, it.weekly?.resetsAt).maxOrNull() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return key(owner, live, lifecycle) {
        var current by remember { mutableStateOf<TransportTime?>(null) }
        LaunchedEffect(Unit) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    do {
                        val now = owner.ollamaDisplayTime()
                        current = now
                        if (lastReset != null && now.wall < lastReset) delay(UsageRefresh.TICK_MILLIS)
                        else if (now.monotonicMillis < staleAt) delay(staleAt - now.monotonicMillis)
                        else break
                    } while (true)
                    // Retain the final stale/expired evaluation until STOP.
                    awaitCancellation()
                } finally { current = null }
            }
        }
        current
    }
}

@Composable
private fun OllamaPercentageCards(sample: OllamaObservation, observed: TransportTime?, now: TransportTime?,
    saved: List<OllamaObservation>, time: PhoneTimeConfiguration) {
    val balance = sample.balance as OllamaBalance.Legacy
    for (metric in listOf(OllamaMetric.SESSION, OllamaMetric.WEEKLY)) {
        val window = metric.window(balance)
        val pace = if (observed != null && now != null) ollamaQuotaPace(metric, balance, observed, now) else null
        val chart = remember(metric, sample, pace, saved) {
            if (pace != null) currentOllamaPlot(metric, pace, sample, saved) else singleOllamaQuotaPlot(metric, sample)
        }
        // The status banner owns monotonic staleness. Reset presentation must still flag wall-clock rollback.
        val reset = if (observed == null) null else window?.resetsAt?.let {
            TimePresentation.present(Field(Knowledge.KNOWN, it), TimeKind.PERIODIC_RESET, observed.wall,
                now?.takeIf { it.monotonicMillis >= observed.monotonicMillis }?.wall, time.zone, time.locale)
        }
        val used = window?.remainingPercent?.let { UsagePresentation.decimal(ollamaUsedPercent(it), time.locale) }
        val tag = "ollama-current-${metric.name}"
        val title = if (metric == OllamaMetric.SESSION) R.string.live_five_hour else R.string.live_weekly
        PercentageQuotaCard(title, used, reset,
            pace?.let { compactPaceLabel(it.delta, time) }, "$tag-card", tag, tag) {
            if (chart == null) {
                Text(stringResource(R.string.dashboard_no_history), Modifier.testTag("$tag-no-info"))
            } else {
                val legend = when {
                    chart.drawing.trend != null -> R.string.history_chart_legend
                    chart.drawing.nominal.isNotEmpty() -> R.string.ollama_chart_measured_with_reference
                    else -> R.string.ollama_chart_measured_only
                }
                CompactHistoryChart(chart.drawing, chart.time, time, tag, legend, truncateToHour = false)
            }
        }
    }
}

@Composable
internal fun OllamaSavedBalanceContent(balance: OllamaBalance) {
    val time = phoneTimeConfiguration()
    val unknown = stringResource(R.string.ollama_value_unavailable)
    if (balance is OllamaBalance.Legacy) {
        listOf(OllamaMetric.SESSION to R.string.ollama_session, OllamaMetric.WEEKLY to R.string.ollama_weekly).forEach { (metric, title) ->
            val window = metric.window(balance)
            OllamaFactsCard(title) {
                val remaining = window?.remainingPercent?.let { stringResource(R.string.ollama_percent, ollamaNumber(it, time.locale)) } ?: unknown
                OllamaField(R.string.ollama_remaining, remaining)
                OllamaField(R.string.ollama_resets, TimePresentation.timestamp(window?.resetsAt, time.zone, time.locale) ?: unknown)
            }
        }
    }
    OllamaMoneyCards(balance, time)
}

@Composable
private fun OllamaMoneyCards(balance: OllamaBalance, time: PhoneTimeConfiguration) {
    val unknown = stringResource(R.string.ollama_value_unavailable)
    fun timestamp(value: Instant?) = TimePresentation.timestamp(value, time.zone, time.locale) ?: unknown
    val usd = stringResource(R.string.ollama_currency)
    fun amount(value: BigDecimal?) = if (value == null) unknown else "${ollamaNumber(value, time.locale)} $usd"
    if (balance is OllamaBalance.Monthly) OllamaFactsCard(R.string.ollama_monthly) {
        OllamaField(R.string.ollama_balance, amount(balance.includedBalanceUsd))
        OllamaField(R.string.ollama_included_allowance, amount(balance.includedAllowanceUsd))
        OllamaField(R.string.ollama_period_from, timestamp(balance.periodFromInclusive))
        OllamaField(R.string.ollama_period_until, timestamp(balance.periodUntilExclusive))
    }
    val purchased = stringResource(R.string.ollama_field, stringResource(R.string.ollama_balance), amount(balance.purchasedBalanceUsd))
    UsageDetailsCard(stringResource(R.string.ollama_purchased), "ollama-purchased-credits") {
        Text(purchased, Modifier.testTag("ollama-purchased-balance"))
    }
}

internal fun ollamaNumber(value: BigDecimal, locale: Locale): String = if (value.scale() !in -18..18) value.toString() else
    NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = value.scale().coerceAtLeast(0) }.format(value)

@Composable
private fun OllamaFactsCard(title: Int, fields: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
            fields()
        }
    }
}

@Composable
private fun OllamaField(label: Int, value: String) {
    Text(stringResource(R.string.ollama_field, stringResource(label), value), style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun OllamaAccountSettings(entry: CatalogEntry, owner: AccountRuntimeOwner, operations: CoroutineScope,
    exporter: HistoryExporter, importer: HistoryImporter, historyAvailable: Boolean, removed: () -> Unit) {
    val address = entry.storage
    var confirming by remember(address) { mutableStateOf(false) }
    var busy by remember(address) { mutableStateOf(false) }
    var failed by remember(address) { mutableStateOf(false) }
    Text(accountLabel(entry), Modifier.testTag("settings-address-${address.id}"), style = MaterialTheme.typography.titleMedium)
    OutlinedButton(onClick = { confirming = true }, enabled = !busy, modifier = Modifier.testTag("remove-account")) {
        Text(stringResource(R.string.account_remove))
    }
    val history = HistoryTransferAccess.Ollama(owner, address, entry.name)
    if (!busy && historyAvailable && history.isCurrent()) AccountHistoryTools(exporter, importer, history, historyAvailable = true)
    if (failed) Text(stringResource(R.string.ollama_remove_failed), color = MaterialTheme.colorScheme.error,
        modifier = Modifier.testTag("ollama-remove-failed"))
    if (confirming) AccountRemovalDialog({ confirming = false }, R.string.ollama_remove_scope) {
        if (confirming) {
            confirming = false
            busy = true
            failed = false
            operations.launch {
                try { if (owner.removeHistoryFree(address)) removed() else failed = true }
                finally { busy = false }
            }
        }
    }
}
