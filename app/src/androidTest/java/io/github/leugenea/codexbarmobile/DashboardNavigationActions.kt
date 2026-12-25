package io.github.leugenea.codexbarmobile

import android.view.KeyEvent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import io.github.leugenea.codexbarmobile.history.*
import java.util.UUID
import io.github.leugenea.codexbarmobile.usage.WindowKind

internal fun assertAccountPickerAbsent(compose: ComposeTestRule) {
    val pickerItem = SemanticsMatcher("account sheet item") { node ->
        val tag = node.config.getOrNull(SemanticsProperties.TestTag).orEmpty()
        tag.startsWith("account-row-") || tag.startsWith("account-gear-")
    }
    val picker = hasTestTag("account-picker") or hasTestTag("account-picker-icon") or hasTestTag("accounts-sheet") or pickerItem
    compose.onAllNodes(picker, useUnmergedTree = true).assertCountEquals(0)
}

/** Idempotent navigation through actual attached routes and their public controls. */
internal fun openDetailRoute(compose: ComposeTestRule, owner: ConnectionController, route: DashboardRoute) {
    val root = when (route) {
        DashboardRoute.LOCAL_HISTORY_DETAILS -> "connection-history"
        DashboardRoute.ACCOUNT_SETTINGS -> "account-settings"
        else -> "connection-details"
    }
    if (!compose.hasRoute(root)) {
        returnDashboard(compose, owner)
        if (route == DashboardRoute.ACCOUNT_SETTINGS) {
            compose.onNodeWithTag("open-account-settings").performScrollTo().assertTextEquals("Account settings").performClick()
        } else {
            compose.scrollToHeader()
            compose.onNodeWithTag("open-diagnostics").performClick()
            val label = if (route == DashboardRoute.LOCAL_HISTORY_DETAILS) "Full local history details" else "Full live connection details"
            compose.onNodeWithTag("diagnostics-${route.name}").assertTextEquals(label).performClick()
        }
        try { compose.waitUntil("Open $route", 8_000) { compose.hasRoute(root) } }
        catch (error: ComposeTimeoutException) { throw AssertionError("Route $route: last=${owner.state.value}, request=${owner.historySnapshots.value.request}", error) }
        compose.waitForIdle()
    }
    settleConnectionCommands(compose, owner, "$route effect owner receipt")
}

internal fun openAccounts(compose: ComposeTestRule) {
    if (compose.hasRoute("accounts-sheet")) return
    if (compose.hasRoute("details-back")) navigateUp(compose)
    if (!compose.hasRoute("accounts-sheet")) {
        compose.scrollToHeader()
        compose.onNodeWithTag("account-picker").performClick()
    }
    compose.awaitRoute("accounts-sheet", true, "Open Accounts sheet")
}

internal fun openAddAccount(compose: ComposeTestRule) {
    if (compose.hasRoute("account-picker")) openAccounts(compose)
    val add = compose.onNodeWithTag("accounts-add")
    if (!compose.hasRoute("accounts-sheet")) add.performScrollTo()
    add.assertIsEnabled().performClick()
    compose.awaitRoute("add-account-dialog", true, "Open Add account")
    compose.onNodeWithTag("accounts-sheet").assertDoesNotExist()
}

internal fun openAddressedSettings(compose: ComposeTestRule, id: UUID) {
    val tag = "settings-address-$id"
    if (compose.hasRoute(tag)) return
    openAccounts(compose)
    compose.onNodeWithTag("accounts-list").performScrollToNode(hasTestTag("account-gear-$id"))
    compose.onNodeWithTag("account-gear-$id").performClick()
    compose.awaitRoute(tag, true, "Open exact addressed settings")
    compose.onNodeWithTag("accounts-sheet").assertDoesNotExist()
}

internal fun navigateUp(compose: ComposeTestRule) {
    compose.scrollToHeader()
    compose.onNodeWithTag("details-back").performClick()
}

internal fun returnDashboard(compose: ComposeTestRule, owner: ConnectionController) {
    if (compose.hasRoute("details-back")) navigateUp(compose)
    if (compose.hasRoute("accounts-sheet")) dismissAccounts(compose)
    try { compose.waitUntil("Return to Usage", 8_000) { compose.hasRoute("dashboard") } }
    catch (error: ComposeTimeoutException) { throw AssertionError("Dashboard return: last=${owner.state.value}", error) }
    compose.waitForIdle()
    settleConnectionCommands(compose, owner, "dashboard effect owner receipt")
}

internal fun ComposeTestRule.hasRoute(tag: String) = onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1

internal fun ComposeTestRule.scrollToHeader() = onNodeWithTag("connection-screen").performScrollToNode(hasTestTag("route-header"))

internal fun ComposeTestRule.awaitRoute(tag: String, present: Boolean, step: String) {
    var count = -1
    try { waitUntil(step, 8_000) { count = onAllNodesWithTag(tag).fetchSemanticsNodes().size; count == if (present) 1 else 0 } }
    catch (error: ComposeTimeoutException) { throw AssertionError("$step: last $tag count=$count", error) }
}

internal fun dismissAccounts(compose: ComposeTestRule) {
    pressFocusedBack(compose, "accounts-sheet")
    compose.awaitRoute("accounts-sheet", false, "Back dismisses Accounts sheet")
}

@OptIn(ExperimentalTestApi::class)
internal fun awaitFocusedWindowWithoutIme(compose: ComposeTestRule, tag: String): android.view.View {
    val view = (compose.onNodeWithTag(tag).fetchSemanticsNode().root as ViewRootForTest).view
    var attached = false
    var focused = false
    var imeVisible: Boolean? = null
    try {
        compose.waitUntil("$tag window ready for input with IME hidden", 8_000) {
            compose.runOnUiThread {
                attached = view.isAttachedToWindow
                focused = view.hasWindowFocus()
                imeVisible = ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime())
            }
            attached && focused && imeVisible == false
        }
    } catch (error: ComposeTimeoutException) {
        throw AssertionError("$tag input: attached=$attached, focused=$focused, imeVisible=$imeVisible", error)
    }
    return view
}

internal fun pressFocusedBack(compose: ComposeTestRule, tag: String) {
    awaitFocusedWindowWithoutIme(compose, tag)
    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
}

internal fun toggleHistoryDetails(compose: ComposeTestRule, owner: ConnectionController) {
    if (compose.onAllNodesWithTag("connection-history").fetchSemanticsNodes().isEmpty())
        openDetailRoute(compose, owner, DashboardRoute.LOCAL_HISTORY_DETAILS)
    else returnDashboard(compose, owner)
}

/** Observed recorder data outside composition; the actual slot still fences the pair projection. */
internal fun recordedHistory(owner: ConnectionController, kind: WindowKind = WindowKind.FIVE_HOUR): HistoryGraphSnapshot =
    recordedHistory(owner.historySnapshots.value, kind)

internal fun recordedHistory(source: HistoryGraphSnapshot, kind: WindowKind = WindowKind.FIVE_HOUR): HistoryGraphSnapshot {
    val request = source.request as? HistoryPresentationRequest.Current ?: return source
    return currentHistoryForDisplay(source, request, kind, source.displayPermission?.current())
}

internal fun assertCurrentDrawing(source: HistoryGraphSnapshot, markers: Int, edges: Int, references: Int) {
    val plot = HistoryPlotInputs.project(source)
    val series = if (source.query.kind == WindowKind.WEEKLY) plot.weekly else plot.fiveHour
    val drawing = historyChartDrawing(series)
    org.junit.Assert.assertEquals(markers, drawing.observations.size)
    org.junit.Assert.assertEquals(edges, drawing.measured.size)
    org.junit.Assert.assertEquals(references, drawing.nominal.size)
}
