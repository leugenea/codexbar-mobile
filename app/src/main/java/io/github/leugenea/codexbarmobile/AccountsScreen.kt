package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.account.CatalogEntry
import io.github.leugenea.codexbarmobile.account.CatalogSnapshot
import io.github.leugenea.codexbarmobile.account.AccountType
import java.util.UUID

@Composable
internal fun AccountsScreen(catalog: CatalogSnapshot?, busy: Boolean, scroll: LazyListState, onOpen: (UUID) -> Unit, add: () -> Unit,
    header: @Composable () -> Unit) {
    val entries = catalog?.entries.orEmpty()
    Column(Modifier.fillMaxSize().padding(16.dp).testTag("accounts-screen"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        header()
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("accounts-list"), state = scroll) {
            when {
                catalog == null -> item { Text(stringResource(R.string.accounts_unavailable), Modifier.padding(vertical = 12.dp)) }
                entries.isEmpty() -> item { Text(stringResource(R.string.accounts_empty), Modifier.padding(vertical = 12.dp)) }
                else -> items(entries, key = { it.storage.id }) { entry ->
                    val id = entry.storage.id
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("account-row-$id")
                        .clickable(role = Role.Button, onClick = { onOpen(id) }).padding(horizontal = 12.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        AccountMark(entry.type, Modifier.testTag("account-row-icon"))
                        Text(accountRowLabel(entry), Modifier.weight(1f).testTag("account-row-label"), style = MaterialTheme.typography.bodyLarge)
                    }
                    HorizontalDivider()
                }
            }
        }
        HorizontalDivider()
        Button(onClick = add, enabled = catalog != null && !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("accounts-add")) {
            Text("+", Modifier.padding(end = 8.dp).clearAndSetSemantics { hideFromAccessibility() })
            Text(stringResource(if (busy) R.string.account_add_busy else R.string.account_add))
        }
    }
}

@Composable
internal fun AccountDropdown(catalog: CatalogSnapshot?, selectedId: UUID?, busy: Boolean, select: (UUID) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val entries = catalog?.entries.orEmpty()
    val current = entries.firstOrNull { it.storage.id == selectedId }
    val description = if (current == null) stringResource(R.string.account_picker)
        else stringResource(R.string.account_picker_current, accountLabel(current))
    Box {
        IconButton(onClick = { expanded = true }, enabled = entries.isNotEmpty() && !busy,
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("account-picker")
                .semantics { contentDescription = description }) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                AccountMark(current?.type ?: AccountType.CODEX, Modifier.size(20.dp).testTag("account-picker-icon"))
                Text("▾", Modifier.clearAndSetSemantics { hideFromAccessibility() })
            }
        }
        DropdownMenu(expanded = expanded && entries.isNotEmpty(), onDismissRequest = { expanded = false },
            modifier = Modifier.widthIn(max = 300.dp).testTag("account-picker-menu")) {
            entries.forEach { entry ->
                val id = entry.storage.id
                val active = id == selectedId
                DropdownMenuItem(text = { Text(accountLabel(entry)) }, leadingIcon = { AccountMark(entry.type) },
                    trailingIcon = { if (active) Text("✓", Modifier.clearAndSetSemantics { hideFromAccessibility() }) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("account-pick-$id").semantics { selected = active },
                    onClick = {
                        expanded = false
                        if (!active && !busy) select(id)
                    })
            }
        }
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
    Icon(painterResource(drawable), contentDescription = null, modifier = modifier.size(24.dp),
        tint = if (isSystemInDarkTheme()) Color.White else Color.Black)
}

@Composable
private fun accountRowLabel(entry: CatalogEntry): String = if (entry.type == AccountType.CODEX) accountLabel(entry)
    else stringResource(R.string.ollama_account_row_label, accountDisplayName(entry))

@Composable
internal fun accountLabel(entry: CatalogEntry): String =
    stringResource(if (entry.type == AccountType.CODEX) R.string.account_codex_label else R.string.ollama_account_label, accountDisplayName(entry))

@Composable
private fun accountDisplayName(entry: CatalogEntry): String = if (!entry.nameAvailable) stringResource(R.string.account_name_unavailable)
    else entry.name ?: stringResource(R.string.account_name_fallback)
