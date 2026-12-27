package io.github.leugenea.codexbarmobile

import android.app.LocaleManager
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.annotation.RequiresApi
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class RussianLocalizationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val fixture = HistoryNavigationFixture()
    private val russian = Locale.forLanguageTag("ru-RU")
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun prepare() = fixture.prepare()
    @After fun cleanup() = fixture.cleanup()

    @Test fun resourcesKeepEnglishFallbackAndSelectRussianPluralForms() {
        fun resources(locale: Locale) = target.createConfigurationContext(Configuration(target.resources.configuration).apply {
            setLocales(LocaleList(locale))
        }).resources
        val english = resources(Locale.US)
        val fallback = resources(Locale.JAPAN)
        val localized = resources(russian)
        assertEquals("Usage", english.getString(R.string.dashboard_title))
        assertEquals("Usage", fallback.getString(R.string.dashboard_title))
        assertEquals("Использование", localized.getString(R.string.dashboard_title))
        assertEquals("Пятичасовой период", localized.getString(R.string.live_five_hour))
        assertEquals("Недельный период", localized.getString(R.string.live_weekly))
        assertEquals("Codex (A+B / Test)", localized.getString(R.string.account_codex_label, "A+B / Test"))
        val directions = listOf(
            R.string.dashboard_over_pace to "Выше равномерного темпа",
            R.string.dashboard_below_pace to "Ниже равномерного темпа",
            R.string.dashboard_on_pace to "Расход соответствует равномерному темпу",
        )
        for ((resource, label) in directions) {
            val direction = localized.getString(resource)
            assertEquals("$label · ориентир 76,5\u00a0%", localized.getString(R.string.dashboard_pace_target, direction, "76,5"))
            assertEquals("$label. Ориентир в процентах: 76,5.", localized.getString(R.string.dashboard_pace_target_spoken, direction, "76,5"))
        }
        assertEquals("Данные о накопленных сбросах расходятся", localized.getString(R.string.dashboard_inventory_discrepant))
        assertEquals("очистка локальных данных на этом устройстве",
            localized.getString(connectionPhaseLabel(ConnectionPhase.SIGNING_OUT)))
        assertEquals("аккаунт удалён с этого устройства", localized.getString(connectionPhaseLabel(ConnectionPhase.SIGNED_OUT)))
        for (phase in ConnectionPhase.entries) {
            val resource = connectionPhaseLabel(phase)
            assertEquals(phase.name, english.getString(resource))
            assertNotEquals(phase.name, localized.getString(resource))
        }
        for (problem in ConnectionProblem.entries) {
            val resource = connectionProblemLabel(problem)
            assertEquals(problem.name, english.getString(resource))
            assertNotEquals(problem.name, localized.getString(resource))
        }
        val quantities = listOf(1, 2, 5, 11, 21)
        val cases = listOf(
            R.plurals.time_days to listOf("1 день", "2 дня", "5 дней", "11 дней", "21 день"),
            R.plurals.time_hours to listOf("1 час", "2 часа", "5 часов", "11 часов", "21 час"),
            R.plurals.time_minutes to listOf("1 минута", "2 минуты", "5 минут", "11 минут", "21 минута"),
            R.plurals.banked_count to listOf("1 доступный накопленный сброс", "2 доступных накопленных сброса",
                "5 доступных накопленных сбросов", "11 доступных накопленных сбросов", "21 доступный накопленный сброс"),
            R.plurals.banked_rows to listOf("1 строка", "2 строки", "5 строк", "11 строк", "21 строка"),
        )
        for ((key, expected) in cases) {
            assertEquals(expected, quantities.map { localized.getQuantityString(key, it, it) })
        }
    }

    @SdkSuppress(minSdkVersion = 33)
    @Test fun productionScreensRenderRussianCopyFormattingAndAccessibility() {
        if (Build.VERSION.SDK_INT >= 33) withRussianActivity { scenario ->
            val owner = fixture.owner
            val capture = HistoryAcceptanceCapture(compose)
            fixture.transport.usageBody = NavigationTransport.USAGE.replace("\"rate_limit\":{",
                "\"rate_limit\":{\"allowed\":false,\"limit_reached\":true,")
            awaitConnectionScreen(compose, owner)
            scenario.onActivity { assertEquals(russian, it.resources.configuration.locales[0]) }
            compose.onNodeWithTag("route-title").assertTextEquals("Использование")
            compose.onNodeWithTag("open-diagnostics").assertContentDescriptionEquals("Открыть меню")
            openRussianRoute(DashboardRoute.ACCOUNT_SETTINGS, "Настройки аккаунта", "account-settings")
            capture.layout(compose.onNodeWithTag("account-settings-state").performScrollTo()
                .assertTextEquals("Нет сохранённых данных для входа. Добавьте аккаунт, чтобы получать статистику."))
            compose.onNodeWithTag("history-export").performScrollTo().assertTextEquals("Экспортировать историю")
            compose.onNodeWithTag("history-import").performScrollTo().assertTextEquals("Импортировать историю")
            compose.onNodeWithTag("connect").performScrollTo().assertTextEquals("Добавить аккаунт").performClick()
            returnDashboard(compose, owner)
            compose.waitUntil(10_000) {
                !owner.state.value.refresh.refreshing && recordedHistory(owner).storage?.entries?.size == 1 &&
                    compose.onAllNodesWithTag("history-chart-five-hour-pace").fetchSemanticsNodes().size == 1
            }
            capture.layout(compose.onNodeWithTag("live-five-hour-percent").performScrollTo()
                .assertTextEquals("Использовано 12\u00a0%"))
            compose.onNodeWithTag("live-five-hour-reset-relative").performScrollTo()
                .assertTextEquals("До сброса: 1\u00a0ч").assertContentDescriptionEquals("До сброса: 1 час")
            compose.onNodeWithTag("dashboard-observed-at").performScrollTo()
                .assert(hasText("Данные на ", substring = true) and hasText("янв", substring = true))
            compose.onNodeWithTag("connection-screen").performScrollToNode(hasTestTag("route-header"))
            capture.capture("localized-ru-dashboard", scenario, fixture, listOf("open-diagnostics"))

            openRussianRoute(DashboardRoute.LOCAL_HISTORY_DETAILS, "Подробности локальной истории", "connection-history")
            capture.layout(compose.onNodeWithTag("history-navigation-title").performScrollTo()
                .assertTextEquals("Локальная история использования"))
            compose.waitUntil(8_000) {
                compose.onAllNodesWithTag("history-details-toggle").fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithTag("history-details-toggle").performScrollTo()
                .assertTextEquals("Показать точные данные · Записей на странице: 1").performClick()
            compose.onNodeWithText("Разрешено сервисом: нет", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Лимит исчерпан по данным сервиса: да", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            capture.layout(compose.onNodeWithText("Измеренный расход (точное значение в %): 12,375",
                useUnmergedTree = true).performScrollTo())
            capture.capture("localized-ru-history", scenario, fixture, emptyList())
            openRussianRoute(DashboardRoute.CONNECTION_DETAILS, "Подробности подключения", "connection-details")
            capture.layout(compose.onNodeWithTag("gate-state").performScrollTo()
                .assertTextEquals("Состояние: запрос завершён · проблема: —"))
        }
    }

    private fun openRussianRoute(route: DashboardRoute, label: String, root: String) {
        returnDashboard(compose, fixture.owner)
        compose.onNodeWithTag("connection-screen").performScrollToNode(hasTestTag("route-header"))
        if (route == DashboardRoute.ACCOUNT_SETTINGS) {
            compose.onNodeWithTag("open-account-settings").performScrollTo().assertTextEquals(label).performClick()
        } else {
            compose.onNodeWithTag("open-diagnostics").performClick()
            compose.onNodeWithTag("diagnostics-${route.name}").assertTextEquals(label).performClick()
        }
        compose.waitUntil(8_000) { compose.onAllNodesWithTag(root).fetchSemanticsNodes().size == 1 }
        compose.waitForIdle()
        settleConnectionCommands(compose, fixture.owner, "$route localized route")
    }

    @RequiresApi(33)
    private fun withRussianActivity(block: (ActivityScenario<MainActivity>) -> Unit) {
        // Test-only selection through the platform API, not through the Settings screen.
        val locales = target.getSystemService(LocaleManager::class.java)
        val original = locales.applicationLocales
        try {
            locales.applicationLocales = LocaleList(russian)
            ActivityScenario.launch(MainActivity::class.java).use(block)
        } finally {
            locales.applicationLocales = original
        }
    }
}
