package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.account.CatalogEntry
import io.github.leugenea.codexbarmobile.account.AccountType
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccountsSheet(entries: List<CatalogEntry>, selectedId: UUID?, previouslyOpened: UUID?, restoreAddFocus: Boolean,
    busy: Boolean, scroll: LazyListState,
    dismiss: () -> Unit, select: (CatalogEntry) -> Unit, settings: (CatalogEntry) -> Unit, add: () -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp).testTag("accounts-sheet"),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.accounts_title), style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.testTag("accounts-title").semantics { heading() })
            val gearFocus = previouslyOpened?.let { prior -> entries.firstOrNull { it.storage.id == prior }?.storage?.id }
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().testTag("accounts-list"), state = scroll) {
                items(entries, key = { it.storage.id }) { entry ->
                    val active = entry.storage.id == selectedId
                    AccountSheetRow(entry, active, entry.storage.id == gearFocus,
                        active && previouslyOpened != null && gearFocus == null, !busy, { select(entry) }, { settings(entry) })
                    HorizontalDivider()
                }
            }
            AddAccountButton(busy, add, restoreFocusWhenWindowReady(restoreAddFocus && !busy))
        }
    }
}

@Composable
private fun AccountSheetRow(entry: CatalogEntry, active: Boolean, restoreGearFocus: Boolean, restoreRowFocus: Boolean,
    canSelect: Boolean, select: () -> Unit, settings: () -> Unit) {
    val rowFocus = restoreFocusWhenWindowReady(restoreRowFocus)
    val gearFocus = restoreFocusWhenWindowReady(restoreGearFocus)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 48.dp).then(rowFocus).testTag("account-row-${entry.storage.id}")
            .clickable(enabled = active || canSelect, role = Role.Button, onClick = select)
            .observeAccountAction(select).semantics { selected = active }.padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            AccountMark(entry.type, Modifier.testTag("account-row-icon"))
            AccountLabel(entry, Modifier.weight(1f), compact = false)
            if (active) Text("✓", Modifier.clearAndSetSemantics { hideFromAccessibility() })
        }
        val settingsLabel = stringResource(R.string.account_settings_for, accountLabel(entry))
        IconButton(onClick = settings, modifier = Modifier.size(48.dp).then(gearFocus).testTag("account-gear-${entry.storage.id}")
            .observeAccountAction(settings)) {
            Icon(painterResource(R.drawable.ic_account_settings), contentDescription = settingsLabel)
        }
    }
}

/** Restore keyboard focus in the sheet's own window, not in the Usage window beneath it. */
@Composable
private fun restoreFocusWhenWindowReady(restore: Boolean): Modifier {
    if (!restore) return Modifier
    val focus = remember { FocusRequester() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused) { if (windowFocused) focus.requestFocus() }
    return Modifier.focusRequester(focus)
}

@Composable
internal fun AddAccountButton(busy: Boolean, add: () -> Unit, modifier: Modifier = Modifier) {
    Button(onClick = add, enabled = !busy, modifier = modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("accounts-add")) {
        Text(stringResource(if (busy) R.string.account_add_busy else R.string.account_add))
    }
}

@Composable
internal fun AccountPicker(entry: CatalogEntry?, busy: Boolean, modifier: Modifier, open: () -> Unit) {
    val description = if (entry == null) stringResource(R.string.accounts_title)
        else stringResource(R.string.account_picker_current, accountLabel(entry))
    TextButton(onClick = open, enabled = !busy, modifier = modifier.heightIn(min = 48.dp).testTag("account-picker")
        .semantics { contentDescription = description }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
        Row(Modifier.clearAndSetSemantics { hideFromAccessibility() },
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (entry == null) Text(stringResource(R.string.accounts_title), Modifier.weight(1f))
            else {
                AccountMark(entry.type, Modifier.testTag("account-picker-icon"))
                AccountLabel(entry, Modifier.weight(1f), compact = true)
            }
            Text("▾")
        }
    }
}

@Composable
private fun AccountLabel(entry: CatalogEntry, modifier: Modifier, compact: Boolean) {
    Column(modifier) {
        Text(stringResource(if (entry.type == AccountType.CODEX) R.string.account_type_codex else R.string.account_type_ollama),
            style = MaterialTheme.typography.labelLarge)
        Text(accountDisplayName(entry), Modifier.testTag(if (compact) "account-picker-label" else "account-row-label"),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (compact) 2 else Int.MAX_VALUE, overflow = if (compact) TextOverflow.Ellipsis else TextOverflow.Clip)
    }
}

@Composable
internal fun CodexMark(modifier: Modifier = Modifier) {
    // Existing reviewed OpenAI provider mark; do not imply a verified provider-account identity.
    AccountMark(AccountType.CODEX, modifier)
}

@Composable
private fun AccountMark(type: AccountType, modifier: Modifier = Modifier) {
    val drawable = if (type == AccountType.CODEX) R.drawable.ic_chatgpt else R.drawable.ic_cloud_outline
    Icon(painterResource(drawable), contentDescription = null, modifier = modifier.size(24.dp))
}

@Composable
private fun accountLabel(entry: CatalogEntry): String =
    stringResource(if (entry.type == AccountType.CODEX) R.string.account_codex_label else R.string.ollama_account_label, accountDisplayName(entry))

@Composable
private fun accountDisplayName(entry: CatalogEntry): String = if (!entry.nameAvailable) stringResource(R.string.account_name_unavailable)
    else entry.name ?: stringResource(R.string.account_name_fallback)
