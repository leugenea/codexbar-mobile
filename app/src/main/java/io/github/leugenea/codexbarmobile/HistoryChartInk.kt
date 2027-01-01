package io.github.leugenea.codexbarmobile

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp

internal class ChartStroke(val color: Color, private val width: Float, private val gap: Float = 0f,
    private val dash: Float = 0f, private val cap: StrokeCap = StrokeCap.Butt) {
    fun draw(scope: DrawScope, start: Offset, end: Offset) = with(scope) {
        val effect = if (gap == 0f) null else PathEffect.dashPathEffect(floatArrayOf(dash.dp.toPx(), gap.dp.toPx()))
        drawLine(color, start, end, width.dp.toPx(), cap = cap, pathEffect = effect)
    }

    fun drawTick(scope: DrawScope, center: Offset) = with(scope) {
        val halfTick = Offset(1.dp.toPx(), 0f)
        draw(this, center - halfTick, center + halfTick)
    }
}

internal class HistoryChartInk(val measured: ChartStroke, val even: ChartStroke, val trend: ChartStroke, val grid: Color)

/** Usage opts into the hierarchy; the History and connection detail plots keep their existing paint. */
@Composable
internal fun historyChartInk(usage: Boolean): HistoryChartInk {
    val colors = MaterialTheme.colorScheme
    val guide = colors.onSurfaceVariant
    val measured = ChartStroke(colors.primary, if (usage) 3f else 2f, cap = StrokeCap.Round)
    val even = ChartStroke(guide, 2f, gap = 6f, dash = if (usage) 10f else 8f)
    val trend = if (usage) ChartStroke(guide, 1.5f, gap = 4f, dash = 2f) else
        ChartStroke(colors.primary.copy(alpha = 0.45f), 2f, gap = 4f, dash = 4f)
    return HistoryChartInk(measured, even, trend, colors.outlineVariant)
}

internal fun DrawScope.drawLatestUsageMeasurement(ink: HistoryChartInk, center: Offset) {
    drawCircle(ink.measured.color, radius = 4.5.dp.toPx(), center = center)
}