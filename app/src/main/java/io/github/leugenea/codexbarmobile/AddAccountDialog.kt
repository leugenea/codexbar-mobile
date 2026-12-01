package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.leugenea.codexbarmobile.account.AccountDisplayName
import io.github.leugenea.codexbarmobile.account.AccountType
import io.github.leugenea.codexbarmobile.auth.AuthState
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Retain only the exact live handle across configuration, not the draft, code or any saved state. */
internal class AddAccountPresentation : ViewModel() {
    var handle by mutableStateOf<CodexAddition?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var failure by mutableStateOf<Int?>(null)
        private set
    var added by mutableStateOf(false)
        private set
    private var submission: Job? = null
    val observing get() = submission?.isActive == true
    fun isActive(candidate: CodexAddition) = handle === candidate && observing

    fun open(owner: AccountRuntimeOwner) {
        if (busy) return
        failure = null
        added = false
        owner.additionAwaitingDurability()?.let { candidate -> track { candidate } }
    }

    fun begin(owner: AccountRuntimeOwner, name: String) = track { owner.beginAddition(name, AccountType.CODEX) }

    private fun track(acquire: suspend () -> CodexAddition?) {
        if (busy) return
        busy = true
        failure = null
        submission = viewModelScope.launch {
            var captured: CodexAddition? = null
            var settled = false
            try {
                // The reservation itself belongs to the owner. Never lose its returned handle on cancellation.
                withContext(NonCancellable) { captured = acquire() }
                val candidate = captured
                handle = candidate
                val outcome = candidate?.result()
                settled = true
                when (outcome) {
                    is AdditionResult.Added -> added = true
                    AdditionResult.Rejected.CANCELLED -> Unit
                    AdditionResult.Rejected.AUTH, AdditionResult.Rejected.BROWSER -> failure = R.string.account_add_auth_failed
                    else -> failure = R.string.account_add_failed
                }
            } finally {
                withContext(NonCancellable) {
                    // Before commit, drain the exact cancellation. After commit, detach only;
                    // the process still owns the handle and reopening Add can recover it.
                    val candidate = captured
                    if (!settled && candidate != null && candidate.cancel()) candidate.result()
                    handle = null
                    busy = false
                }
            }
        }
    }

    fun cancel() { submission?.cancel() }

    fun confirmDurability(candidate: CodexAddition) {
        if (handle === candidate) viewModelScope.launch { candidate.retryDurability() }
    }
}

@Composable
internal fun AddAccountDialog(presentation: AddAccountPresentation, owner: AccountRuntimeOwner,
    openBrowser: (CodexAddition, AuthState.AwaitingUser) -> Unit, close: () -> Unit) {
    var draft by remember { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current
    val handle = presentation.handle
    val auth = handle?.auth?.collectAsState()?.value
    val durabilityPending = handle?.durabilityPending?.collectAsState()?.value == true
    val dismiss = { presentation.cancel(); close() }
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.account_add), Modifier.testTag("add-account-dialog")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    auth is AuthState.AwaitingUser && handle != null -> {
                        Text(stringResource(R.string.gate_lifecycle))
                        Text(auth.verificationUrl, Modifier.testTag("add-verification-url"))
                        DeviceLoginCode(auth, handle, { presentation.isActive(handle) && handle.auth.value === auth }) {
                            handle.copyCode(auth, it)
                        }
                    }
                    durabilityPending -> Text(stringResource(R.string.account_add_pending), color = MaterialTheme.colorScheme.error)
                    presentation.busy -> Text(stringResource(R.string.account_add_busy))
                    else -> {
                        Text(stringResource(R.string.account_add_prompt))
                        OutlinedTextField(value = draft, onValueChange = { draft = AccountDisplayName.draft(it) },
                            label = { Text(stringResource(R.string.account_name_label)) },
                            supportingText = { Text(stringResource(R.string.account_add_name_limit)) },
                            singleLine = true, modifier = Modifier.fillMaxWidth().testTag("add-account-name"))
                        presentation.failure?.let { Text(stringResource(it), Modifier.testTag("add-account-error"), color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        },
        confirmButton = {
            when {
                auth is AuthState.AwaitingUser && handle != null -> TextButton(onClick = { openBrowser(handle, auth) },
                    modifier = Modifier.testTag("add-open-browser")) { Text(stringResource(R.string.gate_browser)) }
                durabilityPending && handle != null -> TextButton(onClick = { presentation.confirmDurability(handle) },
                    modifier = Modifier.testTag("add-account-retry")) {
                    Text(stringResource(R.string.account_add_retry))
                }
                !presentation.busy -> TextButton(onClick = { keyboard?.hide(); presentation.begin(owner, draft) },
                    enabled = AccountDisplayName.from(draft) != null, modifier = Modifier.testTag("add-account-submit")) {
                    Text(stringResource(R.string.account_add_continue))
                }
            }
        }, dismissButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("add-account-cancel")) {
                Text(stringResource(if (durabilityPending) R.string.account_add_close else R.string.account_name_cancel))
            }
        })
}
