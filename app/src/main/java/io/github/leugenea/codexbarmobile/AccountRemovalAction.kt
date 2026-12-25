package io.github.leugenea.codexbarmobile

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource

/** The dialog is ephemeral and its callback never reacquires successor permission. */
@Composable
internal fun AccountRemovalAction(phase: ConnectionPhase, controller: ConnectionController, importer: HistoryImporter? = null) {
    val removal by controller.accountRemovalPermissions.collectAsState()
    val displayedRemoval = removal
    val enabled = phase !in setOf(ConnectionPhase.RESTORING, ConnectionPhase.SIGNING_OUT, ConnectionPhase.SIGNED_OUT) &&
        (phase !in setOf(ConnectionPhase.REAUTH_REQUIRED, ConnectionPhase.IDLE) || controller.hasSavedAccount)
    val canShowDialog = importer?.settingsDialogsBlocked != true
    var confirming by remember(controller, removal, enabled, canShowDialog) { mutableStateOf(false) }
    OutlinedButton(onClick = { if (importer?.canOpenSettingsDialog?.invoke() != false) confirming = true },
        enabled = enabled && canShowDialog,
        modifier = Modifier.testTag("remove-account")) {
        Text(stringResource(R.string.account_remove))
    }
    if (confirming && enabled && canShowDialog) AccountRemovalDialog({ confirming = false }) {
        if (confirming) {
            controller.signOut(displayedRemoval)
            confirming = false
        }
    }
}

@Composable
internal fun AccountRemovalDialog(dismiss: () -> Unit, scope: Int = R.string.account_remove_scope, confirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        modifier = Modifier.testTag("remove-account-dialog"),
        title = { Text(stringResource(R.string.account_remove_title)) },
        text = { Text(stringResource(scope)) },
        confirmButton = {
            TextButton(onClick = confirm, modifier = Modifier.testTag("remove-account-confirm").observeAccountAction(confirm)) {
                Text(stringResource(R.string.account_remove_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("remove-account-cancel")) {
                Text(stringResource(R.string.account_remove_cancel))
            }
        },
    )
}
