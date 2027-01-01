package io.github.leugenea.codexbarmobile

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.history.PlotTimeDomain
import io.github.leugenea.codexbarmobile.usage.WindowKind
import java.math.BigDecimal
import java.text.NumberFormat
import java.time.Instant
import java.util.Locale

internal class UsagePageContent(val tag: String, val time: PhoneTimeConfiguration, val status: UsageStatusContent,
    val tiles: List<UsageTile>, val refresh: UsageRefreshControl)

internal class UsageRefreshControl(val eligible: Boolean, val refreshing: Boolean, val refresh: () -> Unit)

/** Adapters supply authorized facts and provider copy; the shared status owns emphasis and retention copy. */
internal class UsageStatusContent(val tag: String, status: UsageScreenStatus, val observedAt: Instant?, stale: Boolean,
    hasRetainedValues: Boolean, @StringRes reason: Int? = null, @StringRes accountProblem: Int? = null,
    @StringRes headlineResource: Int? = DashboardPresentation.status(status),
    @param:StringRes val timestamp: Int = R.string.dashboard_updated, provenance: UsageMessage? = null) {
    private val readFailed = status == UsageScreenStatus.ERROR && reason != null
    val headline = headlineResource?.let { UsageMessage(it, "$tag-status", error = readFailed) }
    val details = buildList {
        listOfNotNull(reason, accountProblem).distinct().filter { it != headlineResource }.forEach { add(UsageMessage(it, error = true)) }
        if (readFailed && hasRetainedValues) add(UsageMessage(R.string.dashboard_last_known, "$tag-last-known"))
        if (readFailed && stale) add(UsageMessage(R.string.dashboard_stale, "$tag-stale"))
        provenance?.let { add(it) }
    }
}

internal class UsageMessage(@param:StringRes val resource: Int, val tag: String? = null, val error: Boolean = false)

internal sealed interface UsageTile {
    // History, separate endpoint data, and unavailable placeholders are not retained usage values.
    val hasQuotaValue: Boolean get() = false

    data object BackgroundTip : UsageTile
    class SettingsLink(val open: () -> Unit, val prompt: Boolean) : UsageTile
    class Percentage(val kind: WindowKind, @param:StringRes val title: Int, val percent: BigDecimal?, reset: PresentedTime?, val pace: QuotaPaceLabel?,
        val cardTag: String, val valueTag: String, val chartTag: String, val chart: UsageChart?, val notice: UsageMessage?) : UsageTile {
        private val quotaReset = reset?.takeIf {
            it.absolute != null && it.state != TimeState.UNKNOWN_CLOCK && it.snapshot != TimeSnapshot.CLOCK_BEFORE_OBSERVATION
        }
        // A stale snapshot can still retain quota facts, but cannot make a rolled-back clock credible.
        val visibleReset = quotaReset?.takeUnless { it.clockBeforeObservation }
        override val hasQuotaValue get() = percent != null || quotaReset != null
    }
    class BankedResets(val model: PresentedBankedResetSection) : UsageTile
    class MonthlyAllowance(val balanceUsd: BigDecimal?, val allowanceUsd: BigDecimal?, val fromLabel: String?,
        val untilLabel: String?) : UsageTile {
        override val hasQuotaValue get() = balanceUsd != null || allowanceUsd != null || fromLabel != null || untilLabel != null
    }
    class PurchasedCredits(val balanceUsd: BigDecimal?) : UsageTile {
        override val hasQuotaValue get() = balanceUsd != null
    }
    class Note(val message: UsageMessage) : UsageTile
}

internal class UsageChart(val drawing: HistoryChartDrawing, val domain: PlotTimeDomain?,
    val notes: List<UsageMessage> = emptyList())

@Composable
internal fun UsagePage(header: @Composable () -> Unit, usage: UsagePageContent?, accountEntry: @Composable () -> Unit) {
    DashboardRefresh(usage?.refresh) {
        DetailPage(DashboardRoute.DASHBOARD, header) {
            accountEntry()
            if (usage != null) Column(Modifier.testTag(usage.tag), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                UsageStatus(usage.status, usage.time)
                usage.tiles.forEachIndexed { index, tile ->
                    key((tile as? UsageTile.Percentage)?.kind ?: index) { UsageTileContent(tile, usage.time) }
                }
            }
        }
    }
}

@Composable
private fun UsageTileContent(tile: UsageTile, time: PhoneTimeConfiguration) {
    when (tile) {
        UsageTile.BackgroundTip -> BackgroundRefreshTip()
        is UsageTile.SettingsLink -> AccountSettingsLink(tile.open, tile.prompt)
        is UsageTile.Percentage -> PercentageQuotaCard(tile, time)
        is UsageTile.BankedResets -> BankedResetCard(tile.model, time)
        is UsageTile.MonthlyAllowance -> MonthlyAllowanceCard(tile, time)
        is UsageTile.PurchasedCredits -> PurchasedCreditsCard(tile, time)
        is UsageTile.Note -> UsageMessageText(tile.message)
    }
}

/** Timestamp copy reflects the provenance supplied by the account projection. */
@Composable
private fun UsageStatus(model: UsageStatusContent, time: PhoneTimeConfiguration) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.testTag("${model.tag}-read-status").semantics { liveRegion = LiveRegionMode.Polite }) {
        model.headline?.let { UsageMessageText(it) }
        model.observedAt?.let { Text(stringResource(model.timestamp, chartTimeLabel(it, time.zone, time.locale, truncateToHour = false)),
            Modifier.testTag("${model.tag}-observed-at"), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant) }
        model.details.forEach { UsageMessageText(it) }
    }
}

@Composable
private fun UsageMessageText(message: UsageMessage) {
    Text(stringResource(message.resource), message.tag?.let { Modifier.testTag(it) } ?: Modifier,
        color = if (message.error) MaterialTheme.colorScheme.error else Color.Unspecified)
}

@Composable
private fun PercentageQuotaCard(tile: UsageTile.Percentage, time: PhoneTimeConfiguration) {
    val chartTag = tile.chartTag
    Card(Modifier.fillMaxWidth().testTag(tile.cardTag)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val title = stringResource(tile.title)
            Text(title, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.testTag("$chartTag-title").semantics { heading() })
            val headline = quotaHeadline(tile.percent, time.locale)
            val reset = tile.visibleReset
            if (headline != null || reset != null) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                headline?.let { QuotaValues(it, tile.valueTag) }
                reset?.let { DashboardReset(it, tile.valueTag) }
            }
            tile.pace?.let { pace ->
                Text(pace.visible, Modifier.testTag("$chartTag-pace").semantics {
                    pace.spoken?.let { contentDescription = it }
                }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            tile.notice?.let { UsageMessageText(it) }
            tile.chart?.let { chart ->
                CompactHistoryChart(chart.drawing, chart.domain, time, chartTag, title) {
                    chart.notes.forEach { UsageMessageText(it) }
                }
            }
        }
    }
}

@Composable
private fun QuotaValues(headline: QuotaHeadline, tag: String) {
    val usedLabel = stringResource(R.string.live_percent, headline.used)
    val number = MaterialTheme.typography.headlineMedium.toSpanStyle()
    val used = buildAnnotatedString {
        append(usedLabel)
        val start = usedLabel.indexOf(headline.used)
        addStyle(number, start, start + headline.used.length)
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(used, Modifier.testTag("$tag-percent").padding(end = 12.dp).alignByBaseline(),
            style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.dashboard_quota_left, headline.left), Modifier.testTag("$tag-left").alignByBaseline(),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DashboardReset(time: PresentedTime, tag: String) {
    val label = time.remaining?.let { stringResource(R.string.dashboard_next_reset, compactRemainingTimeLabel(it)) } ?: relativeLabel(time)
    val spoken = time.remaining?.let { stringResource(R.string.dashboard_next_reset, remainingTimeLabel(it)) } ?: label
    Text(label, Modifier.testTag("$tag-reset-relative").semantics { contentDescription = spoken })
}

@Composable
private fun compactRemainingTimeLabel(remaining: RemainingTime): String {
    val units = listOf(R.string.dashboard_days_short to remaining.days,
        R.string.dashboard_hours_short to remaining.hours.toLong(), R.string.dashboard_minutes_short to remaining.minutes.toLong())
        .filter { it.second > 0 }.map { (resource, value) -> stringResource(resource, value) }
    return if (units.isEmpty()) stringResource(R.string.dashboard_less_than_minute) else units.joinToString(" ")
}

@Composable
private fun MonthlyAllowanceCard(tile: UsageTile.MonthlyAllowance, time: PhoneTimeConfiguration) {
    UsageDetailsCard(stringResource(R.string.ollama_monthly), "ollama-monthly-allowance") {
        MoneyField(R.string.ollama_balance, usdAmount(tile.balanceUsd, time.locale))
        MoneyField(R.string.ollama_included_allowance, usdAmount(tile.allowanceUsd, time.locale))
        val unknown = stringResource(R.string.ollama_value_unavailable)
        MoneyField(R.string.ollama_period_from, tile.fromLabel ?: unknown)
        MoneyField(R.string.ollama_period_until, tile.untilLabel ?: unknown)
    }
}

@Composable
private fun PurchasedCreditsCard(tile: UsageTile.PurchasedCredits, time: PhoneTimeConfiguration) {
    UsageDetailsCard(stringResource(R.string.ollama_purchased), "ollama-purchased-credits") {
        MoneyField(R.string.ollama_balance, usdAmount(tile.balanceUsd, time.locale), Modifier.testTag("ollama-purchased-balance"))
    }
}

@Composable
private fun MoneyField(@StringRes label: Int, value: String, modifier: Modifier = Modifier) {
    Text(stringResource(R.string.ollama_field, stringResource(label), value), modifier)
}

@Composable
private fun usdAmount(value: BigDecimal?, locale: Locale): String {
    if (value == null) return stringResource(R.string.ollama_value_unavailable)
    return "${ollamaNumber(value, locale)} ${stringResource(R.string.ollama_currency)}"
}

private fun ollamaNumber(value: BigDecimal, locale: Locale): String = if (value.scale() !in -18..18) value.toString() else
    NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = value.scale().coerceAtLeast(0) }.format(value)
