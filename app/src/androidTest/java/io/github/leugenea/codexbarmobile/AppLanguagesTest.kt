package io.github.leugenea.codexbarmobile

import android.app.LocaleConfig
import android.app.LocaleManager
import android.os.Build
import android.os.LocaleList
import androidx.annotation.RequiresApi
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.github.leugenea.codexbarmobile.account.AccountCatalog
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigDecimal

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 33)
class AppLanguagesTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val fixture = AccountSelectionFixture()

    @After fun cleanup() = fixture.cleanup()

    @Test fun platformLanguageSelectionAndResetKeepSavedAccountsAndHistory() {
        check(Build.VERSION.SDK_INT >= 33)
        exercisePlatformLocales()
    }

    @RequiresApi(33)
    private fun exercisePlatformLocales() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val config = LocaleConfig(target)
        assertEquals(LocaleConfig.STATUS_SUCCESS, config.status)
        assertEquals(setOf("en", "ru"), config.supportedLocales?.toLanguageTags()?.split(',')?.toSet())
        val manager = target.getSystemService(LocaleManager::class.java)
        val original = manager.applicationLocales
        val system = manager.systemLocales
        assertEquals("Hosted emulator device language", "en", system[0]?.language)

        fixture.prepare()
        val initialCatalog = fixture.catalog.snapshot()
        val owner = fixture.start()
        fixture.installActivity()
        val selected = fixture.runtime(fixture.a)
        try {
            manager.applicationLocales = LocaleList.getEmptyLocaleList()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun observe(tags: String, language: String, title: String, picker: String) {
                    // Set/get the OS preference, then wait for the real Activity and its rendered copy.
                    val appLocales = LocaleList.forLanguageTags(tags)
                    manager.applicationLocales = appLocales
                    assertEquals(appLocales, manager.applicationLocales)
                    compose.waitUntil(8_000) {
                        var effective = false
                        scenario.onActivity { activity ->
                            val actual = activity.resources.configuration.locales
                            effective = if (tags.isEmpty()) actual == system else actual[0]?.language == language
                        }
                        effective && compose.onAllNodes(hasTestTag("route-title") and hasText(title))
                            .fetchSemanticsNodes().size == 1 &&
                            compose.onAllNodes(hasTestTag("account-picker") and hasContentDescription(picker))
                                .fetchSemanticsNodes().size == 1
                    }
                    assertEquals(fixture.a.storage.id, owner.dashboard().value?.id)
                }

                fixture.phase(selected, ConnectionPhase.RESTORED)
                val englishPicker = "Switch dashboard account · selected: Codex (Synthetic A)"
                val russianPicker = "Переключить аккаунт на экране использования · выбран: Codex (Synthetic A)"
                observe("", "en", "Usage", englishPicker)
                observe("ru", "ru", "Использование", russianPicker)
                observe("en", "en", "Usage", englishPicker)
                observe("ru", "ru", "Использование", russianPicker)
                observe("", "en", "Usage", englishPicker)

                openAccounts(compose)
                compose.onNodeWithTag("account-row-${fixture.a.storage.id}").assertTextEquals("Codex (Synthetic A)")
                compose.onNodeWithTag("account-row-${fixture.b.storage.id}").assertTextEquals("Codex (Synthetic B)")
            }
        } finally {
            manager.applicationLocales = original
        }

        NativeConnection.resetForTests() // Release the live SQLite adapters before reopening the original files.
        assertEquals(initialCatalog, AccountCatalog.open(fixture.directory, { error("existing catalog") }).snapshot())
        for ((entry, label, percent) in listOf(Triple(fixture.a, "A", "12.375"), Triple(fixture.b, "B", "62.5"))) {
            val saved = fixture.protectedReadback(entry)
            assertArrayEquals("Saved access bytes for $label", "synthetic-$label-access".toByteArray(), saved.accessToken.copyBytes())
            assertArrayEquals("Saved refresh bytes for $label", "synthetic-$label-refresh".toByteArray(), requireNotNull(saved.refreshToken).copyBytes())
            val page = fixture.diskPage(entry)
            assertEquals(entry.partition, page.query.partition)
            assertEquals(3L, page.lastAdmitted?.ordinal)
            assertEquals(listOf(1L, 2L, 3L), page.entries.map { it.id.ordinal })
            assertEquals(List(3) { BigDecimal(percent) }, page.entries.map { row ->
                row.windows.mapNotNull { it.point }.single().usedPercent
            })
        }
        assertEquals(0L, fixture.aTransport.requests.get())
        assertEquals(0L, fixture.bTransport.requests.get())
    }
}