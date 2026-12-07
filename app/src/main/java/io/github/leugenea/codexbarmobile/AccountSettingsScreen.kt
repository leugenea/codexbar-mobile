package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.auth.AuthState

/** Observes the displayed application callback, independently of the clickable node's lifetime. */
internal val DisplayedAccountAction = SemanticsPropertyKey<() -> Unit>("DisplayedAccountAction")
internal fun Modifier.observeAccountAction(action: () -> Unit) = semantics { this[DisplayedAccountAction] = action }

/** Account commands stay on the existing process owner; this route owns only presentation. */
@Composable
internal fun AccountSettingsScreen(state: ConnectionState, controller: ConnectionController, openBrowser: () -> Unit,
    exporter: HistoryExporter, importer: HistoryImporter, access: HistoryTransferAccess.Codex, historyAvailable: Boolean) {
    val name by controller.accountName.collectAsState()
    Column(Modifier.fillMaxWidth().testTag("account-settings"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        AccountNameHeader(name, controller::renameAccount)
        Text(stringResource(R.string.gate_identity))
        ConnectionStatusText(state, Modifier.testTag("account-settings-state"))
        AccountSignIn(state, controller, access.local, openBrowser)
        AccountRemovalAction(state.phase, controller)
        AccountHistoryTools(exporter, importer, access, historyAvailable)
    }
}

@Composable
internal fun AccountHistoryTools(exporter: HistoryExporter, importer: HistoryImporter, access: HistoryTransferAccess,
    historyAvailable: Boolean) {
    Column(Modifier.fillMaxWidth().testTag("account-history-tools"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.account_history_tools), style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.testTag("account-history-tools-title").semantics { heading() })
        HistoryExportAction(exporter, access)
        HistoryImportAction(importer, access, historyAvailable)
    }
}

@Composable
private fun AccountSignIn(state: ConnectionState, controller: ConnectionController, saved: Boolean, openBrowser: () -> Unit) {
    val awaiting = state.auth as? AuthState.AwaitingUser
    if (awaiting != null) {
        Text(awaiting.verificationUrl, Modifier.testTag("verification-url"))
        DeviceLoginCode(awaiting, controller)
        Button(onClick = openBrowser,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("open-browser").observeAccountAction(openBrowser)) {
            Text(stringResource(R.string.gate_browser))
        }
    }
    if (state.phase !in setOf(ConnectionPhase.RESTORED, ConnectionPhase.READING, ConnectionPhase.OBSERVED)) {
        val connect: () -> Unit = { controller.connect(state.operation) }
        Button(onClick = connect, enabled = !state.busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("connect").observeAccountAction(connect)) {
            Text(stringResource(if (saved || state.phase == ConnectionPhase.REAUTH_REQUIRED) R.string.gate_reauth else R.string.account_add))
        }
    }
    if (state.phase == ConnectionPhase.AUTHENTICATING) {
        val cancel: () -> Unit = { controller.cancel(state.operation) }
        OutlinedButton(onClick = cancel,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("cancel-connect").observeAccountAction(cancel)) {
            Text(stringResource(R.string.gate_cancel))
        }
    }
}

@Composable
internal fun AccountSettingsLink(open: () -> Unit, accounts: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(if (accounts) R.string.accounts_required else R.string.account_settings_required),
            Modifier.testTag("account-settings-required"))
        Button(onClick = open, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("open-account-settings")) {
            Text(stringResource(if (accounts) R.string.accounts_title else R.string.account_settings_title))
        }
    }
}
