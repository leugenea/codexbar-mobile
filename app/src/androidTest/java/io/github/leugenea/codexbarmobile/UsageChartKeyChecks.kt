package io.github.leugenea.codexbarmobile

import android.view.KeyEvent
import androidx.annotation.StringRes
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.github.leugenea.codexbarmobile.UsageChartSymbol.*
import io.github.leugenea.codexbarmobile.account.AccountType
import io.github.leugenea.codexbarmobile.account.CatalogEntry
import org.junit.Assert.*

internal val fullUsageChartKey = listOf(MEASURED, LATEST, EVEN, TREND)

internal class UsageChartKeyChecks(private val compose: ComposeTestRule, private val fixture: AccountSelectionFixture) {
    fun open(scenario: ActivityScenario<MainActivity>, window: String, @StringRes title: Int, density: Float,
        expected: List<UsageChartSymbol>) {
        val key = "$window-key"
        val label = text(scenario, R.string.usage_chart_key_title, text(scenario, title))
        val opener = compose.onNodeWithTag(key).assertContentDescriptionEquals(label).assertHasClickAction().performScrollTo().assertIsDisplayed()
        val bounds = opener.fetchSemanticsNode().boundsInRoot
        assertTrue("$key has a 48dp target: $bounds at $density", bounds.width >= 48f * density - 0.5f && bounds.height >= 48f * density - 0.5f)
        for (symbol in UsageChartSymbol.entries) compose.onAllNodesWithText(text(scenario, symbol.label)).assertCountEquals(0)
        opener.performTouchInput { click() }
        await("$window localized key is open", hasTestTag("$key-title") and hasText(label))
        val rows = compose.onAllNodes(hasAnyAncestor(hasTestTag("$key-content")) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text))
        assertEquals(expected.map { text(scenario, it.label) }, rows.fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].single().text })
        for (symbol in expected) verifyRow("$key-${symbol.name}")
        compose.onNodeWithTag("$key-${expected.first().name}").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("$key-close").assertTextEquals(text(scenario, R.string.usage_chart_key_close)).assertIsDisplayed()
    }

    private fun verifyRow(tag: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertFalse("$tag must wrap without overflow", layout.hasVisualOverflow)
        assertEquals("$tag retains the full copy", layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1))
    }

    fun close(window: String, back: Boolean) {
        val key = "$window-key"
        val dialog = "$key-dialog"
        val view = awaitFocusedWindowWithoutIme(compose, dialog)
        val input = InstrumentationRegistry.getInstrumentation()
        // Opening by touch enters touch mode. Back does not leave it, and performClick
        // on Android injects another tap. Material buttons need keyboard mode for input focus.
        input.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
        await("$dialog ready in keyboard mode", hasTestTag(dialog)) {
            compose.runOnUiThread {
                val receipt = "attached=${view.isAttachedToWindow} windowFocused=${view.hasWindowFocus()} touchMode=${view.isInTouchMode}"
                (view.isAttachedToWindow && view.hasWindowFocus() && !view.isInTouchMode) to receipt
            }
        }
        val focus = SemanticsMatcher.expectValue(SemanticsProperties.Focused, true)
        if (!back) {
            val close = "$key-close"
            compose.onNodeWithTag(close).performSemanticsAction(SemanticsActions.RequestFocus) {
                assertTrue("$close accepts keyboard focus", it())
            }
            await("$close is the keyboard target", hasTestTag(close) and focus)
        }
        val action = if (back) "Back" else "Close"
        input.sendKeyDownUpSync(if (back) KeyEvent.KEYCODE_BACK else KeyEvent.KEYCODE_ENTER)
        await("$window $action dismisses the key and returns keyboard focus to its opener", hasTestTag(key) and focus, absent = dialog)
    }

    fun closeFromTouch(window: String, back: Boolean) {
        val key = "$window-key"
        val view = awaitFocusedWindowWithoutIme(compose, "$key-dialog")
        assertTrue("$key was opened in touch mode", compose.runOnUiThread { view.isInTouchMode })
        if (back) InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        else compose.onNodeWithTag("$key-close").performTouchInput { click() }
        await("$window touch-mode dismissal returns to the chart", hasTestTag(key) and hasClickAction(), absent = "$key-dialog")
    }

    fun awaitWindow(scenario: ActivityScenario<MainActivity>, entry: CatalogEntry, window: String, symbols: List<UsageChartSymbol>,
        absent: String = "accounts-sheet") {
        awaitAccount(scenario, entry, hasTestTag("$window-plot") and hasContentDescription(copyFor(scenario, symbols)), absent)
    }

    fun awaitAccount(scenario: ActivityScenario<MainActivity>, entry: CatalogEntry, content: SemanticsMatcher, absent: String = "accounts-sheet") {
        val provider = if (entry.type == AccountType.CODEX) R.string.account_codex_label else R.string.ollama_account_label
        val selection = text(scenario, R.string.account_picker_current, text(scenario, provider, requireNotNull(entry.name)))
        await("${entry.name}: ${content.description}", content, absent) {
            val persisted = fixture.catalog.snapshot().selected == entry.storage.id
            val authorized = fixture.owner.dashboard().value?.id == entry.storage.id
            val picker = compose.onAllNodes(hasTestTag("account-picker") and hasContentDescription(selection)).fetchSemanticsNodes().size
            (persisted && authorized && picker == 1) to "catalog=$persisted owner=$authorized picker=$picker"
        }
    }

    private fun await(step: String, matcher: SemanticsMatcher, absent: String? = null,
        context: () -> Pair<Boolean, String> = { true to "" }) {
        var last = "not observed"
        try {
            compose.waitUntil(step, 10_000) {
                val (ready, receipt) = context()
                val matches = compose.onAllNodes(matcher).fetchSemanticsNodes().size
                val blocked = absent?.let { compose.onAllNodesWithTag(it).fetchSemanticsNodes().size } ?: 0
                last = "$receipt; ${matcher.description} count=$matches; $absent count=$blocked"
                ready && matches == 1 && blocked == 0
            }
        } catch (error: ComposeTimeoutException) { throw AssertionError("$step: last observed $last", error) }
    }

    fun copyFor(scenario: ActivityScenario<MainActivity>, symbols: List<UsageChartSymbol>) =
        symbols.joinToString("\n") { text(scenario, it.label) }

    private fun text(scenario: ActivityScenario<MainActivity>, @StringRes resource: Int, vararg args: Any): String {
        var copy = ""
        scenario.onActivity { copy = it.getString(resource, *args) }
        return copy
    }
}
