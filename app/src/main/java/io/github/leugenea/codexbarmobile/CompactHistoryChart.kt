package io.github.leugenea.codexbarmobile

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.history.*
import java.math.BigDecimal

/** Same measured/reference geometry and paint; compact equivalent, no admission/detail dump. */
@Composable
internal fun CompactHistoryChart(drawing: HistoryChartDrawing, domain: PlotTimeDomain?, time: PhoneTimeConfiguration,
    tag: String, @StringRes legendResource: Int, truncateToHour: Boolean, notes: @Composable () -> Unit) {
    val legend = stringResource(legendResource)
    Column(Modifier.fillMaxWidth().testTag(tag), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HistoryPercentPlot(drawing, tag, Modifier.testTag("$tag-plot").semantics { contentDescription = legend })
        domain?.let { HistoryAxisTimes(it.first, it.last, time.zone, time.locale, tag, showPrefixes = false, truncateToHour = truncateToHour) }
        notes()
    }
}

@Composable
internal fun compactHistoryPaceLabel(comparison: UsedComparison?, time: PhoneTimeConfiguration): String =
    when (comparison) {
        null -> stringResource(R.string.history_baseline_unavailable)
        is UsedComparison.Available -> compactPaceLabel(comparison.deltaPercentagePoints, time)
        is UsedComparison.Unavailable -> {
            val reason = when (val unavailable = comparison.reason) {
                is DistributionUnavailable.Ineligible -> unavailable.eligibility
                is DistributionUnavailable.InvalidFact -> unavailable
            }
            stringResource(R.string.history_fact, stringResource(R.string.history_baseline_unavailable),
                stringResource(historyStateResource(reason)))
        }
    }

@Composable
internal fun compactPaceLabel(delta: BigDecimal, time: PhoneTimeConfiguration): String {
    val pace = DashboardPresentation.pace(delta, time.locale)
    return stringResource(pace.resource, pace.amount.orEmpty())
}
