package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import io.github.leugenea.codexbarmobile.account.AccountDisplayName

/** Name and edit draft are never saved in a Bundle; storage owns the committed local label. */
@Composable
internal fun AccountNameHeader(name: AccountDisplayName?, edit: Any?, storageFailed: Boolean, importer: HistoryImporter, rename: (String) -> Unit,
    allowClear: Boolean = true) {
    var editing by remember(edit, importer.settingsDialogsBlocked) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().testTag("account-name-section")) {
        Text(name?.text ?: stringResource(if (storageFailed) R.string.account_name_unavailable else R.string.account_name_fallback),
            Modifier.fillMaxWidth().testTag("account-name").semantics { heading() },
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(stringResource(R.string.account_name_local_only))
        if (storageFailed) Text(stringResource(R.string.account_name_storage_failed),
            Modifier.testTag("account-name-error").semantics { liveRegion = LiveRegionMode.Polite })
        OutlinedButton(onClick = { if (importer.canOpenSettingsDialog()) editing = true },
            enabled = edit != null && !importer.settingsDialogsBlocked,
            modifier = Modifier.testTag("account-name-edit")) { Text(stringResource(R.string.account_name_edit)) }
    }
    if (editing && edit != null && !importer.settingsDialogsBlocked) AccountNameDialog(name, allowClear, { editing = false }) { input ->
        editing = false
        rename(input)
    }
}

@Composable
private fun AccountNameDialog(name: AccountDisplayName?, allowClear: Boolean, dismiss: () -> Unit, save: (String) -> Unit) {
    var draft by remember { mutableStateOf(name?.text.orEmpty()) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.account_name_edit)) },
        text = {
            OutlinedTextField(value = draft, onValueChange = { draft = AccountDisplayName.draft(it) },
                label = { Text(stringResource(R.string.account_name_label)) },
                supportingText = { Text(stringResource(if (allowClear) R.string.account_name_limit else R.string.account_name_required_limit)) },
                singleLine = true, modifier = Modifier.fillMaxWidth().testTag("account-name-input"))
        },
        confirmButton = {
            val submit: () -> Unit = { save(draft) }
            TextButton(onClick = submit, enabled = allowClear || AccountDisplayName.from(draft) != null,
                modifier = Modifier.testTag("account-name-save").observeAccountAction(submit)) {
                Text(stringResource(R.string.account_name_save))
            }
        },
        dismissButton = {
            Column {
                if (allowClear) TextButton(onClick = { save("") }, modifier = Modifier.testTag("account-name-clear")) {
                    Text(stringResource(R.string.account_name_clear))
                }
                TextButton(onClick = dismiss, modifier = Modifier.testTag("account-name-cancel")) {
                    Text(stringResource(R.string.account_name_cancel))
                }
            }
        },
    )
}
