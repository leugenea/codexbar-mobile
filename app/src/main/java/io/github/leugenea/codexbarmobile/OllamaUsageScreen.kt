package io.github.leugenea.codexbarmobile

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceResult
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryRead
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
internal fun ollamaUsage(state: OllamaUsage?, retiring: Boolean, now: TransportTime?, history: OllamaHistoryRead?,
    refresh: UsageRefreshControl): UsagePageContent {
    val time = phoneTimeConfiguration()
    val read = state?.read
    val live = read?.success
    val saved = (history as? OllamaHistoryRead.Ready)?.observations.orEmpty()
    val canShow = !retiring && state?.unauthorized != true && state?.storageFailure != true
    // A completed no-balance read also suppresses cold fallback and first-load copy.
    // Cold fallback is the last whole row in insertion order, not a per-field merge.
    val local = saved.lastOrNull().takeIf { canShow && live == null }
    val liveSample = remember(live) { live?.let { observed -> observed.balance?.let { OllamaObservation(observed.observedAt.wall, it) } } }
    val failure = (read?.attempt as? OllamaReadProblem.Provider)?.result
    val display = presentUsageRead(liveSample.takeIf { canShow }, refreshing = state?.refreshing == true && live == null,
        stale = now?.let { read?.isStaleAt(it.monotonicMillis) } == true, failed = failure != null, local = local)
    val shown = display.observation
    val status = ollamaStatus(state, retiring, display, local != null, failure)
    val writeFailed = shown === liveSample && read?.attempt == null && live?.historyWrite == OllamaHistoryWrite.UNAVAILABLE
    val observed = live?.observedAt.takeIf { shown === liveSample }
    val tiles = if (retiring) emptyList() else ollamaTiles(shown, observed, now, saved, time, writeFailed, history)
    return UsagePageContent("ollama-usage", time, status, tiles, refresh)
}

private fun ollamaStatus(state: OllamaUsage?, retiring: Boolean, display: PresentedUsageRead<OllamaObservation>,
    local: Boolean, failure: OllamaBalanceResult?): UsageStatusContent {
    val label = ollamaStatusLabel(state, retiring, display.status, failure)
    val timestamp = if (local) R.string.ollama_history_observed_at else R.string.dashboard_updated
    val details = buildList {
        if (local) add(UsageMessage(R.string.ollama_from_local_history, "ollama-from-local-history"))
        // A failed read labels a retained live balance as last-known, even before its age threshold.
        if (display.status == UsageScreenStatus.ERROR && !local && display.observation != null) {
            add(UsageMessage(R.string.dashboard_stale, "ollama-stale"))
        }
    }
    return UsageStatusContent("ollama", label, display.observation?.observedAt, timestamp, details)
}

private fun ollamaStatusLabel(state: OllamaUsage?, retiring: Boolean, status: UsageScreenStatus, failure: OllamaBalanceResult?): Int? = when {
    retiring -> R.string.ollama_removal_pending
    state == null -> R.string.ollama_refresh_prompt
    state.storageFailure -> R.string.ollama_key_unavailable
    status == UsageScreenStatus.ERROR -> failure?.let { ollamaFailure(it, saved = true) }
    status == UsageScreenStatus.UNAVAILABLE -> state.read.success?.let { R.string.ollama_balance_unavailable }
    status == UsageScreenStatus.LOADING -> status.labelResource
    else -> DashboardPresentation.status(status)
}

@Composable
private fun ollamaTiles(shown: OllamaObservation?, observed: TransportTime?, now: TransportTime?, saved: List<OllamaObservation>,
    time: PhoneTimeConfiguration, writeFailed: Boolean, history: OllamaHistoryRead?): List<UsageTile> = buildList {
    add(UsageTile.BackgroundTip)
    val balance = shown?.balance
    when (balance) {
        is OllamaBalance.Legacy -> {
            add(percentageQuotaTile(ollamaQuotaFacts(OllamaMetric.SESSION, shown, observed, now, saved, time), time))
            add(percentageQuotaTile(ollamaQuotaFacts(OllamaMetric.WEEKLY, shown, observed, now, saved, time), time))
        }
        is OllamaBalance.Monthly -> add(UsageTile.MonthlyAllowance(balance.includedBalanceUsd, balance.includedAllowanceUsd,
            balance.periodFromInclusive, balance.periodUntilExclusive))
        else -> Unit
    }
    if (balance != null) add(UsageTile.PurchasedCredits(balance.purchasedBalanceUsd))
    if (writeFailed) add(UsageTile.Note(UsageMessage(R.string.ollama_history_write_failed, "ollama-history-write-failed")))
    else if (history != null && history !is OllamaHistoryRead.Ready) {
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
private fun ollamaQuotaFacts(metric: OllamaMetric, sample: OllamaObservation, observed: TransportTime?,
    now: TransportTime?, saved: List<OllamaObservation>, time: PhoneTimeConfiguration): PercentageQuotaFacts {
    val window = metric.window(sample.balance)
    val measured = currentOllamaQuotaWindow(metric, window, observed, now)
    val pace = ollamaQuotaPace(measured, window?.remainingPercent, observed, now)
    val showPace = pace != null
    val history = remember(metric, sample, measured, saved, showPace) {
        currentOllamaQuotaHistory(metric, measured, sample, saved, showPace)
    }
    // The status banner owns monotonic staleness. Reset presentation must still flag wall-clock rollback.
    val reset = if (observed == null) null else window?.resetsAt?.let {
        TimePresentation.present(Field(Knowledge.KNOWN, it), TimeKind.PERIODIC_RESET, observed.wall,
            now?.takeIf { it.monotonicMillis >= observed.monotonicMillis }?.wall, time.zone, time.locale)
    }
    val used = pace?.usedPercent ?: window?.remainingPercent?.let(::ollamaUsedPercent)
    val tag = "ollama-current-${metric.name}"
    val title = if (metric == OllamaMetric.SESSION) R.string.live_five_hour else R.string.live_weekly
    return PercentageQuotaFacts(title, used, reset, "$tag-card", tag, tag, history, pace, chartNotice = null,
        noChartNotice = UsageMessage(R.string.dashboard_no_history, "$tag-no-info"))
}
