package io.github.leugenea.codexbarmobile

import android.app.LocaleManager
import android.os.Build
import android.os.LocaleList
import android.view.KeyEvent
import androidx.annotation.RequiresApi
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.github.leugenea.codexbarmobile.account.CatalogEntry
import io.github.leugenea.codexbarmobile.ollama.OllamaBalance
import io.github.leugenea.codexbarmobile.ollama.OllamaBalanceResult
import io.github.leugenea.codexbarmobile.ollama.OllamaConnectResult
import io.github.leugenea.codexbarmobile.ollama.toOllamaKey
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class AccountSettingsPresentationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val fixture = AccountSelectionFixture()
    private val capture = HistoryAcceptanceCapture(compose)
    private val device = HistoryAcceptanceSettings()

    @After fun cleanup() = fixture.cleanup()

    @Test @SdkSuppress(minSdkVersion = 33)
    fun bothProviderSettingsReadInOrderWithoutSelectingOrRequestingTheAddressedAccount() {
        if (Build.VERSION.SDK_INT >= 33) exerciseLocalizedSettings()
    }

    @RequiresApi(33)
    private fun exerciseLocalizedSettings() {
        fixture.prepare(entries = 1)
        val ollamaReads = AtomicInteger()
        fixture.ollamaRead = {
            ollamaReads.incrementAndGet()
            OllamaBalanceResult.Available(OllamaBalance.Legacy(null, null, BigDecimal.ONE))
        }
        val owner = fixture.start()
        val ollamaName = "Synthetic Ollama research and deployment account"
        val ollama = fixture.receipt("prepare both settings accounts with synthetic credentials") {
            assertEquals(OllamaConnectResult.Added, owner.connectOllama(ollamaName,
                requireNotNull("synthetic-settings-ollama-key".toOllamaKey())))
            fixture.catalog.snapshot().entries.single { it.name == ollamaName }
        }
        fixture.select(fixture.a)
        val codex = fixture.runtime(fixture.a)
        fixture.phase(codex, ConnectionPhase.OBSERVED)
        fixture.installActivity()
        val locales = fixture.context.getSystemService(LocaleManager::class.java)
        val original = locales.applicationLocales
        try {
            var previous: Frame? = null
            for (frame in listOf(Frame("en-US", false, false, false), Frame("en-US", true, false, false),
                Frame("ru-RU", true, true, false), Frame("ru-RU", false, true, true))) {
                locales.applicationLocales = LocaleList.forLanguageTags(frame.locale)
                applyFrame(frame, previous)
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    device.observe(compose, scenario, frame.landscape, frame.dark, frame.font)
                    awaitConnectionScreen(compose, codex)
                    settleConnectionCommands(compose, codex, "$frame active Codex settled")
                    val codexCounts = fixture.aTransport.counts()
                    val ollamaCount = ollamaReads.get()
                    assertSettings(fixture.a, "Codex", requireNotNull(fixture.a.name), frame)
                    assertSettings(ollama, "Ollama Cloud", ollamaName, frame)
                    val address = "settings-address-${ollama.storage.id}"
                    enterKeyboardMode(address, frame)
                    pressFocusedBack(compose, address)
                    compose.awaitRoute("accounts-sheet", true, "$frame Back returns to Accounts")
                    compose.onNodeWithTag(address).assertDoesNotExist()
                    awaitGearFocus(ollama, frame)
                    compose.onNodeWithTag("account-row-${fixture.a.storage.id}").assertIsSelected()
                    settleConnectionCommands(compose, codex, "$frame settings left the active account unchanged")
                    assertEquals(fixture.a.storage.id, fixture.catalog.snapshot().selected)
                    assertEquals(codexCounts, fixture.aTransport.counts())
                    assertEquals(ollamaCount, ollamaReads.get())
                }
                previous = frame
            }
        } finally {
            try { device.restore() }
            finally { locales.applicationLocales = original }
        }
    }

    private fun applyFrame(frame: Frame, previous: Frame?) {
        val wasNarrow = previous?.narrow == true
        if (frame.narrow && !wasNarrow) device.narrowPhone()
        if (!frame.narrow && wasNarrow) device.restoreSize()
        // Keep the verified 2× setting installed across the remaining 2× frames.
        if (previous == null || frame.font != previous.font) device.apply(frame.dark, frame.font)
        else if (frame.dark != previous.dark) device.setNight(frame.dark)
    }

    private fun enterKeyboardMode(address: String, frame: Frame) {
        val view = awaitFocusedWindowWithoutIme(compose, address)
        // Back returns to the sheet in either input mode; keyboard focus requires keyboard mode.
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
        var inTouchMode = true
        try {
            compose.waitUntil("$frame Tab enters keyboard mode in addressed settings", 8_000) {
                inTouchMode = compose.runOnUiThread { view.isInTouchMode }
                !inTouchMode
            }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError("$frame settings input mode: last inTouchMode=$inTouchMode", error)
        }
    }

    private fun awaitGearFocus(entry: CatalogEntry, frame: Frame) {
        val gear = hasTestTag("account-gear-${entry.storage.id}") and hasAnyAncestor(hasTestTag("accounts-sheet"))
        val focused = SemanticsMatcher.expectValue(SemanticsProperties.Focused, true)
        try {
            compose.waitUntil("$frame Back restores addressed gear focus", 8_000) {
                compose.onAllNodes(gear and focused).fetchSemanticsNodes().size == 1
            }
        } catch (error: ComposeTimeoutException) {
            val last = compose.onAllNodes(gear).fetchSemanticsNodes().map { it.config }
            throw AssertionError("$frame Back did not restore addressed gear focus: last=$last", error)
        }
    }

    private fun assertSettings(entry: CatalogEntry, provider: String, localName: String, frame: Frame) {
        openAddressedSettings(compose, entry.storage.id)
        val descendant = hasAnyAncestor(hasTestTag("settings-address-${entry.storage.id}"))
        fun node(tag: String) = compose.onNode(hasTestTag(tag) and descendant)
        compose.scrollToHeader()
        val providerNode = node("settings-provider").assertTextEquals(provider)
        val providerLayout = capture.layout(providerNode)
        val sameRoot = providerNode.fetchSemanticsNode().root
        val root = compose.onNode(isRoot() and SemanticsMatcher("addressed settings root") { it.root === sameRoot }).fetchSemanticsNode()
        val density = providerLayout.layoutInput.density
        assertEquals("$frame actual text scale", frame.font, density.fontScale, 0f)
        if (frame.narrow) assertEquals("$frame actual Compose root width", 320f, root.size.width / density.density, 3f)
        node("settings-provider-icon").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
        assertPlatformScreenshot(compose, "account-settings-${entry.type.name.lowercase()}-$frame-top", "settings-provider", providerNode)
        val tags = listOf("settings-provider", "account-name", "account-name-edit", "account-connection-title",
            "account-settings-state", "account-history-tools-title", "history-export", "history-import", "remove-account")
        val positions = tags.map { node(it).fetchSemanticsNode().positionInRoot.y }
        assertTrue("$frame $provider reading order $positions", positions.zipWithNext().all { (before, after) -> before < after })
        capture.layout(node("account-name").performScrollTo().assertTextEquals(localName))
        capture.layout(node("account-settings-state").performScrollTo()
            .assertTextEquals(if (frame.locale == "ru-RU") "Статистика получена" else "Usage received"))
        val actions = if (frame.locale == "ru-RU") listOf("Изменить локальное имя", "Экспортировать историю", "Импортировать историю", "Удалить аккаунт с устройства")
            else listOf("Edit local display name", "Export history", "Import history", "Remove account from this device")
        for ((tag, label) in listOf("account-name-edit", "history-export", "history-import", "remove-account").zip(actions)) {
            val action = node(tag).performScrollTo().assertIsDisplayed().assertIsEnabled().assertHasClickAction().assertTextEquals(label)
            assertTrue("$frame $provider $tag minimum target", action.fetchSemanticsNode().size.height >= 48 * density.density - 0.5f)
            capture.layout(action)
        }
        val settings = "account-settings-${entry.type.name.lowercase()}-$frame"
        assertPlatformScreenshot(compose, "$settings-history", "remove-account", node("remove-account"))
    }

    private data class Frame(val locale: String, val narrow: Boolean, val dark: Boolean, val landscape: Boolean) {
        val font = if (narrow || landscape) 2f else 1f
        override fun toString() = "${locale.take(2)}-${if (landscape) "landscape" else if (narrow) "narrow" else "portrait"}-${if (dark) "dark" else "light"}"
    }
}
