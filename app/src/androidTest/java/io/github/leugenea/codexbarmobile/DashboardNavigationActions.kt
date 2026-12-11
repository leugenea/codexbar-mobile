package io.github.leugenea.codexbarmobile

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import io.github.leugenea.codexbarmobile.history.*
import java.util.UUID
import io.github.leugenea.codexbarmobile.usage.WindowKind

internal fun assertAccountPickerAbsent(compose: ComposeTestRule) {
    val pickerItem = SemanticsMatcher("account picker item") { node ->
        node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("account-pick-") == true
    }
    val picker = hasTestTag("account-picker") or hasTestTag("account-picker-icon") or
        hasTestTag("account-picker-menu") or pickerItem
    compose.onAllNodes(picker, useUnmergedTree = true).assertCountEquals(0)
}

/** Idempotent route commands based on the live UI, never on asynchronous recorder query state. */
internal fun openDetailRoute(compose: ComposeTestRule, owner: ConnectionController, route: DashboardRoute) {
    val root = when (route) {
        DashboardRoute.LOCAL_HISTORY_DETAILS -> "connection-history"
        DashboardRoute.ACCOUNT_SETTINGS -> "account-settings"
        else -> "connection-details"
    }
    if (compose.onAllNodesWithTag(root).fetchSemanticsNodes().isEmpty()) {
        compose.onNodeWithTag("connection-screen").performScrollToNode(hasTestTag("route-header"))
        compose.onNodeWithTag("open-drawer").performClick()
        val label = when (route) {
            DashboardRoute.LOCAL_HISTORY_DETAILS -> "Full local history details"
            DashboardRoute.ACCOUNT_SETTINGS -> "Account settings"
            else -> "Full live connection details"
        }
        compose.onNodeWithTag("drawer-${route.name}").assertTextEquals(label).performClick()
        try { compose.waitUntil(8_000) { compose.onAllNodesWithTag(root).fetchSemanticsNodes().size == 1 } }
        catch (error: ComposeTimeoutException) { throw AssertionError("Drawer route $route: last=${owner.state.value}, request=${owner.historySnapshots.value.request}", error) }
        compose.waitForIdle()
    }
    settleConnectionCommands(compose, owner, "$route effect owner receipt")
}

internal fun openAccounts(compose: ComposeTestRule) {
    if (compose.onAllNodesWithTag("accounts-screen").fetchSemanticsNodes().isNotEmpty()) return
    compose.onNodeWithTag("connection-screen").performScrollToNode(hasTestTag("route-header"))
    compose.onNodeWithTag("open-drawer").performClick()
    compose.onNodeWithTag("drawer-ACCOUNTS").assertTextEquals("Accounts").performClick()
    compose.waitUntil(8_000) { compose.onAllNodesWithTag("accounts-screen").fetchSemanticsNodes().size == 1 }
}

internal fun openAddressedSettings(compose: ComposeTestRule, id: UUID) {
    val tag = "settings-address-$id"
    if (compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()) return
    openAccounts(compose)
    compose.onNodeWithTag("accounts-list").performScrollToNode(hasTestTag("account-row-$id"))
    compose.onNodeWithTag("account-row-$id").performClick()
    compose.waitUntil(8_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
}

internal fun returnDashboard(compose: ComposeTestRule, owner: ConnectionController) {
    if (compose.onAllNodesWithTag("dashboard").fetchSemanticsNodes().isEmpty()) {
        if (compose.onAllNodesWithTag("accounts-screen").fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithTag("connection-screen").performScrollToNode(hasTestTag("details-back"))
            compose.onNodeWithTag("details-back").performClick()
        }
        if (compose.onAllNodesWithTag("accounts-screen").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("details-back").performClick()
        }
        try { compose.waitUntil(8_000) { compose.onAllNodesWithTag("dashboard").fetchSemanticsNodes().size == 1 } }
        catch (error: ComposeTimeoutException) { throw AssertionError("Dashboard return: last=${owner.state.value}", error) }
        compose.waitForIdle()
    }
    settleConnectionCommands(compose, owner, "dashboard effect owner receipt")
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
