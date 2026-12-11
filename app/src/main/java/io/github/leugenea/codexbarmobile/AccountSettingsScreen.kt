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
import io.github.leugenea.codexbarmobile.account.AccountDisplayName
import io.github.leugenea.codexbarmobile.account.CatalogEntry
import io.github.leugenea.codexbarmobile.auth.AuthState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Observes the displayed application callback, independently of the clickable node's lifetime. */
internal val DisplayedAccountAction = SemanticsPropertyKey<() -> Unit>("DisplayedAccountAction")
internal fun Modifier.observeAccountAction(action: () -> Unit) = semantics { this[DisplayedAccountAction] = action }

/** Account commands stay on the existing process owner; this route owns only presentation. */
@Composable
internal fun AccountSettingsScreen(state: ConnectionState, controller: ConnectionController, openBrowser: () -> Unit,
    exporter: HistoryExporter, importer: HistoryImporter, access: HistoryTransferAccess.Codex, historyAvailable: Boolean) {
    val name by controller.accountName.collectAsState()
    val displayed = name
    val edit = displayed?.edit
    AccountSettingsLayout(exporter, importer, access, historyAvailable, name = {
        if (displayed != null) AccountNameHeader(displayed.name, edit, displayed.storageFailed,
            rename = { input -> if (edit != null) controller.renameAccount(edit, input) })
    }) {
        Text(stringResource(R.string.gate_identity))
        ConnectionStatusText(state, Modifier.testTag("account-settings-state"))
        AccountSignIn(state, controller, access.local, openBrowser)
        AccountRemovalAction(state.phase, controller)
    }
}

@Composable
internal fun OllamaAccountSettings(entry: CatalogEntry, owner: AccountRuntimeOwner, operations: CoroutineScope, exporter: HistoryExporter,
    importer: HistoryImporter, historyAvailable: Boolean, removed: () -> Unit) {
    val address = entry.storage
    var confirming by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    var removeFailed by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var renameFailed by remember { mutableStateOf(false) }
    val access = HistoryTransferAccess.Ollama(owner, address, entry.name)
    val available = !removing && historyAvailable && access.isCurrent()
    AccountSettingsLayout(exporter, importer, access, historyAvailable = true, showHistory = available, name = {
        val edit = address.takeIf { available && !renaming }
        AccountNameHeader(entry.name?.let(AccountDisplayName::from), edit, renameFailed, allowClear = false, rename = { input ->
            if (!renaming && !removing && owner.isOllamaSettingsCurrent(address)) {
                renaming = true
                operations.launch {
                    try { renameFailed = !owner.renameOllama(address, input) }
                    finally { renaming = false }
                }
            }
        })
    }) {
        Text(stringResource(R.string.account_type_ollama))
        OutlinedButton(onClick = { confirming = true }, enabled = !removing, modifier = Modifier.testTag("remove-account")) {
            Text(stringResource(R.string.account_remove))
        }
        if (removeFailed) Text(stringResource(R.string.ollama_remove_failed), color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("ollama-remove-failed"))
    }
    if (confirming) AccountRemovalDialog({ confirming = false }, R.string.ollama_remove_scope) {
        if (confirming) {
            confirming = false
            removing = true
            removeFailed = false
            operations.launch {
                try { if (owner.removeHistoryFree(address)) removed() else removeFailed = true }
                finally { removing = false }
            }
        }
    }
}

@Composable
private fun AccountSettingsLayout(exporter: HistoryExporter, importer: HistoryImporter, access: HistoryTransferAccess,
    historyAvailable: Boolean, showHistory: Boolean = true, name: @Composable () -> Unit, manage: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("account-settings"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        name()
        manage()
        if (showHistory) AccountHistoryTools(exporter, importer, access, historyAvailable)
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
