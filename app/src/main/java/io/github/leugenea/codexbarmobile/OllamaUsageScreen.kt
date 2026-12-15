package io.github.leugenea.codexbarmobile

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceResult
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryWrite
import io.github.leugenea.codexbarmobile.ollama.OllamaObservation
import io.github.leugenea.codexbarmobile.ollama.OllamaReadProblem
import io.github.leugenea.codexbarmobile.ollama.OllamaUsage
import io.github.leugenea.codexbarmobile.transport.TransportTime
import io.github.leugenea.codexbarmobile.usage.Field
import io.github.leugenea.codexbarmobile.usage.Knowledge
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

internal fun ollamaFailure(result: OllamaBalanceResult, saved: Boolean): Int = when (result) {
    OllamaBalanceResult.Unauthorized -> if (saved) R.string.ollama_saved_unauthorized else R.string.ollama_invalid_key
    is OllamaBalanceResult.RateLimited -> R.string.ollama_rate_limited
    OllamaBalanceResult.Unavailable -> R.string.ollama_balance_unavailable
    else -> R.string.ollama_read_failed
}

@Composable
internal fun ollamaUsage(state: OllamaUsage?, retiring: Boolean, now: TransportTime?, history: OllamaHistoryView?,
    refresh: UsageRefreshControl): UsagePageContent {
    val time = phoneTimeConfiguration()
    val read = state?.read
    val live = read?.success
    val saved = (history as? OllamaHistoryView.Ready)?.observations.orEmpty()
    val canShow = !retiring && state?.unauthorized != true && state?.storageFailure != true
    // Choose a whole row in the store's insertion order. Do not recover individual missing fields.
    val local = if (live == null) saved.lastOrNull()?.takeIf { canShow } else null
    val liveSample = remember(live) { live?.let { observed -> observed.balance?.let { OllamaObservation(observed.observedAt.wall, it) } } }
    val shown = if (canShow) liveSample ?: local else null
    val status = ollamaStatus(state, retiring, local, shown, now, canShow && liveSample != null)
    val writeFailed = shown === liveSample && read?.attempt == null && live?.historyWrite == OllamaHistoryWrite.UNAVAILABLE
    val tiles = if (retiring) emptyList() else ollamaTiles(shown, live?.observedAt, now, saved, time, writeFailed, history)
    return UsagePageContent("ollama-usage", time, status, tiles, refresh)
}

private fun ollamaStatus(state: OllamaUsage?, retiring: Boolean, local: OllamaObservation?, shown: OllamaObservation?,
    now: TransportTime?, hasLiveSample: Boolean): UsageStatusContent {
    val read = state?.read
    val stale = hasLiveSample && now?.let { read?.isStaleAt(it.monotonicMillis) } == true
    val failure = (read?.attempt as? OllamaReadProblem.Provider)?.let { ollamaFailure(it.result, saved = true) }
    val status = ollamaStatusLabel(state, retiring, shown, stale, failure)
    val timestamp = if (local == null) R.string.dashboard_updated else R.string.ollama_history_observed_at
    val details = buildList {
        if (local != null) add(UsageMessage(R.string.ollama_from_local_history, "ollama-from-local-history"))
        if ((stale || (hasLiveSample && failure != null)) && status != R.string.dashboard_stale) {
            add(UsageMessage(R.string.dashboard_stale, "ollama-stale"))
        }
    }
    return UsageStatusContent("ollama", status, shown?.observedAt, timestamp, details)
}

private fun ollamaStatusLabel(state: OllamaUsage?, retiring: Boolean, shown: OllamaObservation?, stale: Boolean, failure: Int?): Int? {
    val live = state?.read?.success
    return when {
        retiring -> R.string.ollama_removal_pending
        state == null -> R.string.ollama_refresh_prompt
        state.storageFailure -> R.string.ollama_key_unavailable
        failure != null -> failure
        live?.let { it.balance == null } == true -> R.string.ollama_balance_unavailable
        stale -> DashboardPresentation.status(UsageScreenStatus.STALE)
        state.refreshing && live == null && shown == null -> UsageScreenStatus.LOADING.labelResource
        else -> null
    }
}

@Composable
private fun ollamaTiles(shown: OllamaObservation?, observed: TransportTime?, now: TransportTime?, saved: List<OllamaObservation>,
    time: PhoneTimeConfiguration, writeFailed: Boolean, history: OllamaHistoryView?): List<UsageTile> = buildList {
    add(UsageTile.BackgroundTip)
    val balance = shown?.balance
    when (balance) {
        is OllamaBalance.Legacy -> {
            add(ollamaQuota(OllamaMetric.SESSION, shown, balance, observed, now, saved, time))
            add(ollamaQuota(OllamaMetric.WEEKLY, shown, balance, observed, now, saved, time))
        }
        is OllamaBalance.Monthly -> add(UsageTile.MonthlyAllowance(balance.includedBalanceUsd, balance.includedAllowanceUsd,
            balance.periodFromInclusive, balance.periodUntilExclusive))
        else -> Unit
    }
    if (balance != null) add(UsageTile.PurchasedCredits(balance.purchasedBalanceUsd))
    if (writeFailed) add(UsageTile.Note(UsageMessage(R.string.ollama_history_write_failed, "ollama-history-write-failed")))
    else if (history == OllamaHistoryView.Unavailable) {
        add(UsageTile.Note(UsageMessage(R.string.ollama_history_unavailable, "ollama-history-unavailable")))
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
private fun ollamaQuota(metric: OllamaMetric, sample: OllamaObservation, balance: OllamaBalance.Legacy, observed: TransportTime?,
    now: TransportTime?, saved: List<OllamaObservation>, time: PhoneTimeConfiguration): UsageTile.Percentage {
    val window = metric.window(balance)
    val pace = if (observed != null && now != null) ollamaQuotaPace(metric, balance, observed, now) else null
    val plot = remember(metric, sample, pace, saved) {
        if (pace != null) currentOllamaPlot(metric, pace, sample, saved) else singleOllamaQuotaPlot(metric, sample)
    }
    // The status banner owns monotonic staleness. Reset presentation must still flag wall-clock rollback.
    val reset = if (observed == null) null else window?.resetsAt?.let {
        TimePresentation.present(Field(Knowledge.KNOWN, it), TimeKind.PERIODIC_RESET, observed.wall,
            now?.takeIf { it.monotonicMillis >= observed.monotonicMillis }?.wall, time.zone, time.locale)
    }
    val used = window?.remainingPercent?.let(::ollamaUsedPercent)
    val tag = "ollama-current-${metric.name}"
    val title = if (metric == OllamaMetric.SESSION) R.string.live_five_hour else R.string.live_weekly
    val chart = plot?.let {
        val legend = when {
            it.drawing.trend != null -> R.string.history_chart_legend
            it.drawing.nominal.isNotEmpty() -> R.string.ollama_chart_measured_with_reference
            else -> R.string.ollama_chart_measured_only
        }
        UsageChart(it.drawing, it.time, legend, truncateToHour = false)
    }
    val notice = if (chart == null) UsageMessage(R.string.dashboard_no_history, "$tag-no-info") else null
    return UsageTile.Percentage(title, used, reset, pace?.let { compactPaceLabel(it.delta, time) }, "$tag-card", tag, tag, chart, notice)
}
