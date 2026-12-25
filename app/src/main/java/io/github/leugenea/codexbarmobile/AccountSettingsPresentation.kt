package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.auth.AuthState
import io.github.leugenea.codexbarmobile.ollama.OllamaReadProblem
import io.github.leugenea.codexbarmobile.ollama.OllamaUsage

@Composable
internal fun SettingsHeading(label: Int, tag: String) {
    Text(stringResource(label), Modifier.testTag(tag).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
internal fun SettingsAction(label: Int, tag: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .testTag(tag).observeAccountAction(onClick), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)) {
        Text(stringResource(label), Modifier.fillMaxWidth())
    }
}

@Composable
internal fun SettingsConnectionStatus(label: Int) {
    Text(stringResource(label), Modifier.testTag("account-settings-state").semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyLarge)
}

@Composable
internal fun SettingsTransferStatus(label: Int, tag: String) {
    Text(stringResource(label), Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

internal fun codexSettingsStatus(state: ConnectionState): Int {
    if (state.phase == ConnectionPhase.REAUTH_REQUIRED) return R.string.account_connection_reauth
    return when (state.problem) {
        ConnectionProblem.STORAGE -> R.string.account_connection_storage
        ConnectionProblem.AUTH -> R.string.dashboard_auth_error
        ConnectionProblem.READ -> R.string.account_connection_read_failed
        ConnectionProblem.BROWSER -> R.string.account_connection_browser_failed
        null -> codexSettingsPhase(state)
    }
}

private fun codexSettingsPhase(state: ConnectionState): Int = when (state.phase) {
    ConnectionPhase.RESTORING -> R.string.account_connection_restoring
    ConnectionPhase.IDLE -> R.string.account_connection_idle
    ConnectionPhase.AUTHENTICATING -> if (state.auth is AuthState.AwaitingUser) R.string.account_connection_browser
        else R.string.account_connection_signing_in
    ConnectionPhase.READING -> R.string.account_connection_reading
    ConnectionPhase.OBSERVED -> if (state.observations?.usage?.usage != null) R.string.account_connection_received
        else R.string.account_connection_no_usage
    ConnectionPhase.RESTORED -> R.string.account_connection_codex_saved
    ConnectionPhase.CANCELLED -> R.string.account_connection_cancelled
    ConnectionPhase.SIGNING_OUT -> R.string.account_connection_removing
    ConnectionPhase.SIGNED_OUT -> R.string.account_connection_removed
    ConnectionPhase.REAUTH_REQUIRED -> R.string.account_connection_reauth
    ConnectionPhase.FAILED -> R.string.account_connection_failed
}

internal fun ollamaSettingsStatus(state: OllamaUsage?): Int = when {
    state == null -> R.string.account_connection_ollama_saved
    state.storageFailure -> R.string.ollama_key_unavailable
    state.unauthorized -> R.string.account_connection_key_rejected
    state.refreshing -> R.string.account_connection_reading
    else -> ollamaReadStatus(state)
}

private fun ollamaReadStatus(state: OllamaUsage): Int {
    val failure = (state.read.attempt as? OllamaReadProblem.Provider)?.result
    if (failure != null) return ollamaFailure(failure, saved = true)
    val received = state.read.success ?: return R.string.account_connection_ollama_saved
    return if (received.balance == null) R.string.ollama_balance_unavailable else R.string.account_connection_received
}
