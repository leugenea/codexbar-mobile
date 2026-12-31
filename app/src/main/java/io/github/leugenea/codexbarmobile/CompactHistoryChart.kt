package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.history.PlotTimeDomain

/** Usage-only hierarchy and help over the shared plot geometry. */
@Composable
internal fun CompactHistoryChart(drawing: HistoryChartDrawing, domain: PlotTimeDomain?, time: PhoneTimeConfiguration,
    tag: String, title: String, notes: @Composable () -> Unit) {
    val symbols = remember(drawing) { UsageChartSymbols(drawing) }
    val legend = symbols.entries.map { stringResource(it.label) }.joinToString("\n")
    Column(Modifier.fillMaxWidth().testTag(tag), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HistoryPercentPlot(drawing, tag, Modifier.testTag("$tag-plot").semantics { contentDescription = legend }, usage = symbols)
        domain?.let { HistoryAxisTimes(it.first, it.last, time.zone, time.locale, tag, showPrefixes = false, truncateToHour = false) }
        UsageChartKey(symbols, tag, title, Modifier.align(Alignment.End))
        notes()
    }
}
