package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.autofill.FillableData
import androidx.compose.ui.autofill.createFromText
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDataType
import androidx.compose.ui.semantics.fillableData
import androidx.compose.ui.semantics.inputText
import androidx.compose.ui.semantics.isSensitiveData
import androidx.compose.ui.semantics.onFillData
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.leugenea.codexbarmobile.account.AccountDisplayName
import io.github.leugenea.codexbarmobile.account.AccountType
import io.github.leugenea.codexbarmobile.account.AccountStorage
import io.github.leugenea.codexbarmobile.credentials.SensitiveValue
import io.github.leugenea.codexbarmobile.ollama.OLLAMA_KEY_LIMIT
import io.github.leugenea.codexbarmobile.ollama.OllamaConnectResult
import io.github.leugenea.codexbarmobile.ollama.isOllamaKey
import io.github.leugenea.codexbarmobile.ollama.toOllamaKey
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
    var ollama by mutableStateOf(false)
        private set
    var pendingOllama by mutableStateOf<AccountStorage?>(null)
        private set
    private var submission: Job? = null
    val observing get() = submission?.isActive == true
    fun isActive(candidate: CodexAddition) = handle === candidate && observing

    fun open(owner: AccountRuntimeOwner) {
        if (busy) return
        failure = null
        added = false
        pendingOllama = owner.pendingOllamaAddition()
        type(pendingOllama != null)
        owner.additionAwaitingDurability()?.let { candidate -> track { candidate } }
    }

    fun type(useOllama: Boolean) {
        if (busy) return
        ollama = useOllama
        failure = null
    }

    fun begin(owner: AccountRuntimeOwner, name: String) = track { owner.beginAddition(name, AccountType.CODEX) }

    fun beginOllama(owner: AccountRuntimeOwner, name: String, key: SensitiveValue) = trackOllama { owner.connectOllama(name, key) }

    fun confirmOllama(owner: AccountRuntimeOwner, address: AccountStorage) {
        if (pendingOllama == address) trackOllama { owner.confirmOllamaAddition(address) }
    }

    private fun trackOllama(connect: suspend () -> OllamaConnectResult) {
        if (busy) return
        failure = null
        busy = true
        submission = viewModelScope.launch {
            try {
                val outcome = connect()
                pendingOllama = (outcome as? OllamaConnectResult.Pending)?.address
                when (outcome) {
                    OllamaConnectResult.Added -> added = true
                    OllamaConnectResult.NameConflict -> failure = R.string.ollama_name_conflict
                    OllamaConnectResult.StorageFailure -> failure = R.string.ollama_add_storage_failed
                    is OllamaConnectResult.VerificationFailed -> failure = ollamaFailure(outcome.result, saved = false)
                    is OllamaConnectResult.Pending -> Unit
                }
            } finally { busy = false }
        }
    }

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
    var keyDraft by remember { mutableStateOf("") }
    val ollama = presentation.ollama
    val pendingOllama = presentation.pendingOllama
    val keyboard = LocalSoftwareKeyboardController.current
    val handle = presentation.handle
    val auth = handle?.auth?.collectAsState()?.value
    val durabilityPending = handle?.durabilityPending?.collectAsState()?.value == true || pendingOllama != null
    val dismiss = { keyDraft = ""; presentation.cancel(); close() }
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
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = !ollama, onClick = { keyDraft = ""; presentation.type(false) },
                                label = { Text(stringResource(R.string.account_type_codex)) },
                                modifier = Modifier.weight(1f).testTag("add-type-codex"))
                            FilterChip(selected = ollama, onClick = { presentation.type(true) },
                                label = { Text(stringResource(R.string.account_type_ollama)) },
                                modifier = Modifier.weight(1f).testTag("add-type-ollama"))
                        }
                        Text(stringResource(if (ollama) R.string.ollama_add_prompt else R.string.account_add_prompt))
                        OutlinedTextField(value = draft, onValueChange = { draft = AccountDisplayName.draft(it) },
                            label = { Text(stringResource(R.string.account_name_label)) },
                            supportingText = { Text(stringResource(R.string.account_add_name_limit)) },
                            singleLine = true, modifier = Modifier.fillMaxWidth().testTag("add-account-name"))
                        if (ollama) OutlinedTextField(value = keyDraft, onValueChange = { keyDraft = it.take(OLLAMA_KEY_LIMIT + 1) },
                            label = { Text(stringResource(R.string.ollama_key_label)) }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            modifier = Modifier.fillMaxWidth().testTag("ollama-key").semantics {
                                // The password mask alone does not redact Compose's raw input or Autofill value.
                                inputText = AnnotatedString("")
                                contentDataType = ContentDataType.None
                                FillableData.createFromText("")?.let { fillableData = it }
                                onFillData { false }
                                isSensitiveData = true
                            })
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
                pendingOllama != null && !presentation.busy -> TextButton(onClick = { presentation.confirmOllama(owner, pendingOllama) },
                    modifier = Modifier.testTag("add-account-retry")) { Text(stringResource(R.string.account_add_retry)) }
                !presentation.busy -> TextButton(onClick = {
                    keyboard?.hide()
                    if (ollama) {
                        val key = keyDraft.toOllamaKey()
                        keyDraft = ""
                        if (key != null) presentation.beginOllama(owner, draft, key)
                    } else presentation.begin(owner, draft)
                }, enabled = AccountDisplayName.from(draft) != null && (!ollama || keyDraft.isOllamaKey()),
                    modifier = Modifier.testTag("add-account-submit")) {
                    Text(stringResource(if (ollama) R.string.ollama_connect else R.string.account_add_continue))
                }
            }
        }, dismissButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("add-account-cancel")) {
                Text(stringResource(if (durabilityPending) R.string.account_add_close else R.string.account_name_cancel))
            }
        })
}
