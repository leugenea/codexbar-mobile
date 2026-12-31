package io.github.leugenea.codexbarmobile

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.leugenea.codexbarmobile.usage.WindowKind
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigDecimal
import java.time.ZoneOffset
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class PercentageQuotaTilesTest {
    @get:Rule val compose = createComposeRule()

    @Test fun reorderedFactsKeepTheirIdentityAndAcceptAnExtraWindow() {
        val initial = listOf(Window.FIVE_HOUR, Window.WEEKLY)
        val reordered = listOf(Window.WEEKLY, Window.EXTRA, Window.FIVE_HOUR)
        val windows = mutableStateOf(initial)
        val time = PhoneTimeConfiguration(ZoneOffset.UTC, Locale.US)
        var tiles = emptyList<UsageTile.Percentage>()
        compose.setContent {
            val built = percentageQuotaTiles(windows.value, time) { window ->
                val id = window.name
                PercentageQuotaFacts(window.kind, window.title, window.percent?.let(BigDecimal::valueOf), null,
                    "$id-card", "$id-value", "$id-chart", null, null, null,
                    UsageMessage(R.string.dashboard_no_history, "$id-unavailable"))
            }
            SideEffect { tiles = built }
        }
        compose.runOnIdle {
            assertEquals(listOf("FIVE_HOUR-card", "WEEKLY-card"), tiles.map { it.cardTag })
            windows.value = reordered
        }
        compose.runOnIdle {
            assertEquals(listOf("WEEKLY-card", "EXTRA-card", "FIVE_HOUR-card"), tiles.map { it.cardTag })
            assertEquals(listOf("WEEKLY-value", "EXTRA-value", "FIVE_HOUR-value"), tiles.map { it.valueTag })
            assertEquals(listOf("WEEKLY-chart", "EXTRA-chart", "FIVE_HOUR-chart"), tiles.map { it.chartTag })
            assertEquals(listOf(WindowKind.WEEKLY, WindowKind.UNSUPPORTED, WindowKind.FIVE_HOUR), tiles.map { it.kind })
            assertEquals(listOf(R.string.live_weekly, R.string.live_window_available, R.string.live_five_hour), tiles.map { it.title })
            assertEquals(listOf(null, BigDecimal("63"), BigDecimal("12")), tiles.map { it.percent })
            assertFalse(tiles.first().hasQuotaValue)
            assertEquals("WEEKLY-unavailable", tiles.first().notice?.tag)
        }
    }

    private enum class Window(val kind: WindowKind, val title: Int, val percent: Long?) {
        FIVE_HOUR(WindowKind.FIVE_HOUR, R.string.live_five_hour, 12), WEEKLY(WindowKind.WEEKLY, R.string.live_weekly, null),
        EXTRA(WindowKind.UNSUPPORTED, R.string.live_window_available, 63),
    }
}