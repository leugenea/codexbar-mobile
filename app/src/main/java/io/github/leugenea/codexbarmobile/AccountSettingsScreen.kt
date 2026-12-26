package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.account.AccountDisplayName
import io.github.leugenea.codexbarmobile.account.AccountType
import io.github.leugenea.codexbarmobile.account.CatalogEntry
import io.github.leugenea.codexbarmobile.auth.AuthState
import io.github.leugenea.codexbarmobile.ollama.OllamaRecoveryAttempt
import io.github.leugenea.codexbarmobile.ollama.OllamaRecoveryResult
import io.github.leugenea.codexbarmobile.ollama.isOllamaKey
import io.github.leugenea.codexbarmobile.ollama.toOllamaKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Observes the displayed application callback, independently of the clickable node's lifetime. */
internal val DisplayedAccountAction = SemanticsPropertyKey<() -> Unit>("DisplayedAccountAction")
internal fun Modifier.observeAccountAction(action: () -> Unit) = semantics { this[DisplayedAccountAction] = action }

/** Account commands stay on the existing process owner; this route owns only presentation. */
@Composable
internal fun AccountSettingsScreen(state: ConnectionState, controller: ConnectionController, openBrowser: () -> Unit,
    exporter: HistoryExporter, importer: HistoryImporter, access: HistoryTransferAccess.Codex, historyAvailable: Boolean,
    entry: CatalogEntry? = null) {
    val name by controller.accountName.collectAsState()
    val displayed = name.takeUnless { state.phase == ConnectionPhase.REAUTH_REQUIRED }
    val edit = displayed?.edit
    AccountSettingsLayout(AccountType.CODEX, exporter, importer, access, historyAvailable, name = {
        if (displayed != null) AccountNameHeader(displayed.name, edit, displayed.storageFailed, importer,
            rename = { input -> if (edit != null) controller.renameAccount(edit, input) })
        else if (entry != null) AccountNameHeader(entry.name.takeIf { entry.nameAvailable }?.let(AccountDisplayName::from),
            null, !entry.nameAvailable, importer, rename = {})
    }, connection = {
        SettingsConnectionStatus(codexSettingsStatus(state))
        AccountSignIn(state, controller, access.local, openBrowser)
    }, removal = {
        AccountRemovalAction(state.phase, controller, importer)
    })
}

@Composable
internal fun OllamaAccountSettings(entry: CatalogEntry, owner: AccountRuntimeOwner, operations: CoroutineScope, exporter: HistoryExporter,
    importer: HistoryImporter, historyAvailable: Boolean, removed: () -> Unit, screenCurrent: () -> Boolean) {
    val address = entry.storage
    var confirming by remember(importer.settingsDialogsBlocked) { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    var removeFailed by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var renameFailed by remember { mutableStateOf(false) }
    val access = HistoryTransferAccess.Ollama(owner, address, entry.name)
    val available = !removing && historyAvailable && access.isCurrent()
    val states by owner.ollamaUsage.collectAsState()
    val state = states[address].takeIf { available }
    AccountSettingsLayout(AccountType.OLLAMA_CLOUD, exporter, importer, access, historyAvailable = true, showHistory = available, name = {
        val edit = address.takeIf { available && !renaming }
        AccountNameHeader(entry.name?.let(AccountDisplayName::from), edit, renameFailed, importer, allowClear = false, rename = { input ->
            if (!renaming && !removing && owner.isOllamaSettingsCurrent(address)) {
                renaming = true
                operations.launch {
                    try { renameFailed = !owner.renameOllama(address, input) }
                    finally { renaming = false }
                }
            }
        })
    }, connection = {
        val status = when {
            removing -> R.string.account_connection_removing
            !historyAvailable -> R.string.ollama_removal_pending
            !available -> R.string.account_unavailable
            else -> ollamaSettingsStatus(state)
        }
        SettingsConnectionStatus(status)
        OllamaRecoveryAction(entry, owner, available && !renaming, state?.unauthorized == true, importer, screenCurrent)
    }, removal = {
        SettingsAction(R.string.account_remove, "remove-account", !removing && !importer.settingsDialogsBlocked) {
            if (importer.canOpenSettingsDialog()) confirming = true
        }
        if (removeFailed) Text(stringResource(R.string.ollama_remove_failed), color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("ollama-remove-failed"))
    })
    if (confirming && !importer.settingsDialogsBlocked) AccountRemovalDialog({ confirming = false }, R.string.ollama_remove_scope) {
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
private fun AccountSettingsLayout(type: AccountType, exporter: HistoryExporter, importer: HistoryImporter, access: HistoryTransferAccess,
    historyAvailable: Boolean, showHistory: Boolean = true, name: @Composable () -> Unit,
    connection: @Composable () -> Unit, removal: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("account-settings"), verticalArrangement = Arrangement.spacedBy(24.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AccountMark(type, Modifier.testTag("settings-provider-icon"))
                Text(stringResource(if (type == AccountType.CODEX) R.string.account_type_codex else R.string.account_type_ollama),
                    modifier = Modifier.testTag("settings-provider"), style = MaterialTheme.typography.titleMedium)
            }
            name()
        }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsHeading(R.string.account_connection, "account-connection-title")
            connection()
            Text(stringResource(R.string.gate_identity), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (showHistory) AccountHistoryTools(exporter, importer, access, historyAvailable)
        // The root picker slots can still be settling for a different account.
        if (exporter.busy) SettingsTransferStatus(R.string.account_export_pending, "history-export-progress")
        if (importer.busy && !importer.confirming) SettingsTransferStatus(R.string.account_import_pending, "history-import-progress")
        Column(Modifier.fillMaxWidth().testTag("account-removal-section")) {
            HorizontalDivider()
            Spacer(Modifier.height(12.dp))
            removal()
        }
    }
}

@Composable
private fun AccountHistoryTools(exporter: HistoryExporter, importer: HistoryImporter, access: HistoryTransferAccess,
    historyAvailable: Boolean) {
    Column(Modifier.fillMaxWidth().testTag("account-history-tools"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsHeading(R.string.account_history_tools, "account-history-tools-title")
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
        AccountRecoveryButton(if (saved || state.phase == ConnectionPhase.REAUTH_REQUIRED) R.string.gate_reauth else R.string.account_add,
            !state.busy, connect)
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
private fun AccountRecoveryButton(label: Int, enabled: Boolean, recover: () -> Unit) {
    Button(onClick = recover, enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("connect").observeAccountAction(recover)) {
        Text(stringResource(label))
    }
}

@Composable
private fun OllamaRecoveryAction(entry: CatalogEntry, owner: AccountRuntimeOwner, enabled: Boolean, recovering: Boolean, importer: HistoryImporter,
    screenCurrent: () -> Boolean) {
    val catalog by owner.catalogMetadata.collectAsState()
    val epoch = catalog?.selectionEpoch?.collectAsState()?.value
    var attempt by remember(epoch, importer.settingsDialogsBlocked) { mutableStateOf<OllamaRecoveryAttempt?>(null) }
    var result by remember(epoch) { mutableStateOf<OllamaRecoveryResult?>(null) }
    val canReplace = enabled && epoch != null && !importer.settingsDialogsBlocked
    val replace: () -> Unit = {
        if (enabled && epoch != null && attempt == null && importer.canOpenSettingsDialog()) {
            attempt = owner.captureOllamaRecovery(entry.storage, epoch, screenCurrent)
            if (attempt != null) result = null
        }
    }
    if (recovering) AccountRecoveryButton(R.string.ollama_replace_key, canReplace, replace)
    else SettingsAction(R.string.ollama_replace_key, "connect", canReplace, replace)
    LaunchedEffect(enabled) { if (!enabled) attempt = null }
    val captured = attempt
    if (captured != null && enabled && !importer.settingsDialogsBlocked) key(captured) {
        OllamaRecoveryDialog(owner, captured) { outcome ->
            if (attempt === captured) { result = outcome; attempt = null }
        }
    }
    result?.let {
        val status = when (it) {
            OllamaRecoveryResult.Replaced -> R.string.ollama_key_replaced
            OllamaRecoveryResult.Obsolete -> R.string.account_unavailable
            OllamaRecoveryResult.KeyKept -> R.string.ollama_key_kept
            OllamaRecoveryResult.OldKeyUnconfirmed -> R.string.ollama_old_key_unconfirmed
            OllamaRecoveryResult.NewKeyUnconfirmed -> R.string.ollama_new_key_unconfirmed
            OllamaRecoveryResult.BackgroundUnconfirmed -> R.string.ollama_resume_unconfirmed
            is OllamaRecoveryResult.Rejected -> ollamaFailure(it.result, saved = false)
        }
        Text(stringResource(status), Modifier.testTag("ollama-recovery-result"),
            color = if (it == OllamaRecoveryResult.Replaced) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun OllamaRecoveryDialog(owner: AccountRuntimeOwner, attempt: OllamaRecoveryAttempt, close: (OllamaRecoveryResult?) -> Unit) {
    var draft by remember { mutableStateOf("") }
    var verifying by remember { mutableStateOf(false) }
    val operations = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    // Dispose on Back, recreation, address/selection change, or retirement. Drafts are never saved.
    DisposableEffect(attempt) { onDispose { attempt.close() } }
    val dismiss = {
        // If commit already won, keep this presentation until the owner reports the actual outcome.
        if (attempt.revokeBeforeCommit()) {
            draft = ""
            close(null)
        }
    }
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.ollama_replace_key), Modifier.testTag("ollama-recovery-dialog")) },
        text = {
            if (verifying) Text(stringResource(R.string.ollama_key_verifying))
            else OllamaKeyField(draft) { draft = it }
        },
        confirmButton = {
            if (!verifying) TextButton(onClick = {
                val key = draft.toOllamaKey()
                if (!verifying && key != null) {
                    draft = ""
                    verifying = true
                    keyboard?.hide()
                    operations.launch { close(owner.replaceOllamaKey(attempt, key)) }
                }
            }, enabled = draft.isOllamaKey(), modifier = Modifier.testTag("ollama-recovery-submit")) {
                Text(stringResource(R.string.ollama_replace_key))
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("ollama-recovery-cancel")) {
                Text(stringResource(R.string.account_name_cancel))
            }
        })
}

@Composable
internal fun AccountSettingsLink(open: () -> Unit, prompt: Boolean = true) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (prompt) Text(stringResource(R.string.account_settings_required),
            Modifier.testTag("account-settings-required"))
        Button(onClick = open, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("open-account-settings")) {
            Text(stringResource(R.string.account_settings_title))
        }
    }
}
