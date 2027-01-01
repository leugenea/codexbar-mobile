package io.github.leugenea.codexbarmobile

import android.content.res.Configuration
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

internal enum class UsageChartSymbol(@param:StringRes val label: Int) {
    MEASURED(R.string.usage_chart_key_measured),
    ISOLATED(R.string.usage_chart_key_isolated),
    LATEST(R.string.usage_chart_key_latest),
    EVEN(R.string.usage_chart_key_even),
    TREND(R.string.usage_chart_key_trend),
}

internal class UsageChartSymbols(drawing: HistoryChartDrawing) {
    // Imported observations need not be in time order. The last plotted input wins a time tie.
    val latest = drawing.observations.asReversed().maxByOrNull { it.x }
    val entries = buildList {
        if (drawing.measured.isNotEmpty()) add(UsageChartSymbol.MEASURED)
        if (drawing.isolated.any { it != latest }) add(UsageChartSymbol.ISOLATED)
        if (latest != null) add(UsageChartSymbol.LATEST)
        if (drawing.nominal.isNotEmpty()) add(UsageChartSymbol.EVEN)
        if (drawing.trend != null) add(UsageChartSymbol.TREND)
    }
}

/** This lifetime is nested in the typed quota window and the rendered account selection. */
@Composable
internal fun UsageChartKey(symbols: UsageChartSymbols, tag: String, title: String, modifier: Modifier) {
    var showKey by remember { mutableStateOf(false) }
    var restoreFocus by remember { mutableStateOf(false) }
    val opener = remember { FocusRequester() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val label = stringResource(R.string.usage_chart_key_title, title)
    LaunchedEffect(restoreFocus, windowFocused) {
        if (restoreFocus && windowFocused) {
            opener.requestFocus()
            restoreFocus = false
        }
    }
    IconButton(onClick = { showKey = true }, modifier = modifier.size(48.dp).focusRequester(opener).testTag("$tag-key")) {
        Icon(painterResource(R.drawable.ic_chart_info), contentDescription = label, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (showKey) UsageChartKeyDialog(symbols, "$tag-key", label) {
        showKey = false
        restoreFocus = true
    }
}

@Composable
private fun UsageChartKeyDialog(symbols: UsageChartSymbols, tag: String, label: String, dismiss: () -> Unit) {
    val ink = historyChartInk(usage = true)
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    // At large font scales the portrait-width dialog can leave less than one wrapped row in view.
    val width = if (landscape) Modifier.widthIn(max = 600.dp).fillMaxWidth() else Modifier
    AlertDialog(onDismissRequest = dismiss, modifier = width.testTag("$tag-dialog"),
        properties = DialogProperties(usePlatformDefaultWidth = !landscape),
        title = { Text(label, Modifier.testTag("$tag-title")) },
        text = {
            Column(Modifier.testTag("$tag-content").verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                symbols.entries.forEach { symbol ->
                    val item = "$tag-${symbol.name}"
                    Row(Modifier.testTag("$item-row"), horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        UsageChartSample(ink, symbol, "$item-swatch")
                        Text(stringResource(symbol.label), Modifier.testTag(item))
                    }
                }
            }
        }, confirmButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("$tag-close")) { Text(stringResource(R.string.usage_chart_key_close)) }
        })
}

@Composable
private fun UsageChartSample(ink: HistoryChartInk, symbol: UsageChartSymbol, tag: String) {
    Canvas(Modifier.size(44.dp, 16.dp).testTag(tag).semantics { hideFromAccessibility() }) {
        val start = Offset(2.dp.toPx(), center.y)
        val end = Offset(size.width - start.x, start.y)
        when (symbol) {
            UsageChartSymbol.MEASURED -> ink.measured.draw(this, start, end)
            UsageChartSymbol.ISOLATED -> ink.measured.drawTick(this, center)
            UsageChartSymbol.LATEST -> drawLatestUsageMeasurement(ink, center)
            UsageChartSymbol.EVEN -> ink.even.draw(this, start, end)
            UsageChartSymbol.TREND -> ink.trend.draw(this, start, end)
        }
    }
}