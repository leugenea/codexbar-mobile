package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.auth.AuthState
import kotlinx.coroutines.launch

/** No saver/selection container: only this explicit action may export the visible user code. */
@Composable
internal fun DeviceLoginCode(awaiting: AuthState.AwaitingUser, controller: ConnectionController) =
    DeviceLoginCode(awaiting, controller, { controller.state.value.auth === awaiting }) { controller.copyDeviceCode(awaiting, it) }

@Composable
internal fun DeviceLoginCode(awaiting: AuthState.AwaitingUser, owner: Any, current: () -> Boolean,
    copy: suspend (DeviceCodeClipboard) -> Boolean) {
    val context = LocalContext.current
    val clipboard = remember(context) { AndroidDeviceCodeClipboard(context) }
    val scope = rememberCoroutineScope()
    var copied by remember(owner, awaiting) { mutableStateOf<Any?>(null) }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(awaiting.userCode.copyBytes().toString(Charsets.UTF_8), Modifier.weight(1f).testTag("device-code"))
        TextButton(onClick = {
            // Main-thread UI check; the owner repeats it atomically with the actual write.
            if (current()) scope.launch {
                // A fresh identity recreates the live region even for repeated successful copies.
                copied = if (copy(clipboard)) Any() else null
            }
        }, modifier = Modifier.testTag("copy-device-code")) {
            Text(stringResource(R.string.device_code_copy))
        }
    }
    if (copied != null) key(copied) {
        Text(stringResource(R.string.device_code_copied),
            Modifier.testTag("device-code-copied").semantics { liveRegion = LiveRegionMode.Polite })
    }
}
