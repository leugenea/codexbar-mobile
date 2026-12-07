package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.account.CatalogEntry
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceResult
import io.github.leugenea.codexbarmobile.ollama.OllamaUsage
import java.math.BigDecimal
import java.text.NumberFormat
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal fun ollamaFailure(result: OllamaBalanceResult, saved: Boolean): Int = when (result) {
    OllamaBalanceResult.Unauthorized -> if (saved) R.string.ollama_saved_unauthorized else R.string.ollama_invalid_key
    is OllamaBalanceResult.RateLimited -> R.string.ollama_rate_limited
    OllamaBalanceResult.Unavailable -> R.string.ollama_balance_unavailable
    else -> R.string.ollama_read_failed
}

@Composable
internal fun OllamaUsageScreen(entry: CatalogEntry, state: OllamaUsage?, retiring: Boolean, refresh: () -> Unit) {
    val read = (state as? OllamaUsage.Read)?.result
    val status = when {
        retiring -> R.string.ollama_removal_pending
        state == null -> R.string.ollama_refresh_prompt
        state == OllamaUsage.Refreshing -> R.string.ollama_refreshing
        state == OllamaUsage.StorageFailure -> R.string.ollama_key_unavailable
        read != null && read !is OllamaBalanceResult.Available -> ollamaFailure(read, saved = true)
        else -> null
    }
    Column(Modifier.testTag("ollama-usage"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(accountLabel(entry), style = MaterialTheme.typography.titleMedium)
        OutlinedButton(onClick = refresh, enabled = !retiring && state != OllamaUsage.Refreshing &&
            read != OllamaBalanceResult.Unauthorized, modifier = Modifier.testTag("ollama-refresh")) {
            Text(stringResource(R.string.dashboard_refresh_action))
        }
        if (status != null) Text(stringResource(status), Modifier.testTag("ollama-status").semantics { liveRegion = LiveRegionMode.Polite })
        if (!retiring && read is OllamaBalanceResult.Available) OllamaBalanceContent(read.balance)
    }
}

@Composable
internal fun OllamaBalanceContent(balance: OllamaBalance) {
    val time = phoneTimeConfiguration()
    val unknown = stringResource(R.string.ollama_value_unavailable)
    fun number(value: BigDecimal) = ollamaNumber(value, time.locale)
    fun timestamp(value: Instant?) = TimePresentation.timestamp(value, time.zone, time.locale) ?: unknown
    val usd = stringResource(R.string.ollama_currency)
    fun amount(value: BigDecimal?) = if (value == null) unknown else "${number(value)} $usd"
    when (balance) {
        is OllamaBalance.Legacy -> {
            listOf(R.string.ollama_session to balance.session, R.string.ollama_weekly to balance.weekly).forEach { (title, window) ->
                OllamaQuotaCard(title) {
                    val remaining = window?.remainingPercent?.let { stringResource(R.string.ollama_percent, number(it)) } ?: unknown
                    OllamaField(R.string.ollama_remaining, remaining)
                    OllamaField(R.string.ollama_resets, timestamp(window?.resetsAt))
                }
            }
        }
        is OllamaBalance.Monthly -> OllamaQuotaCard(R.string.ollama_monthly) {
            OllamaField(R.string.ollama_balance, amount(balance.includedBalanceUsd))
            OllamaField(R.string.ollama_included_allowance, amount(balance.includedAllowanceUsd))
            OllamaField(R.string.ollama_period_from, timestamp(balance.periodFromInclusive))
            OllamaField(R.string.ollama_period_until, timestamp(balance.periodUntilExclusive))
        }
    }
    OllamaQuotaCard(R.string.ollama_purchased) {
        OllamaField(R.string.ollama_balance, amount(balance.purchasedBalanceUsd))
    }
}

internal fun ollamaNumber(value: BigDecimal, locale: Locale): String = if (value.scale() !in -18..18) value.toString() else
    NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = value.scale().coerceAtLeast(0) }.format(value)

@Composable
private fun OllamaQuotaCard(title: Int, fields: @Composable ColumnScope.() -> Unit) {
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
