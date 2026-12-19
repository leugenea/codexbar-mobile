package io.github.leugenea.codexbarmobile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.leugenea.codexbarmobile.account.AccountStorage
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryRead
import io.github.leugenea.codexbarmobile.ollama.OllamaUsage

@Composable
internal fun rememberOllamaHistory(owner: AccountRuntimeOwner, selection: DashboardSelection, address: AccountStorage,
    selectionEpoch: Any, usage: OllamaUsage?): OllamaHistoryRead? {
    val replacement = owner.ollamaHistoryReplacements.collectAsState().value[address]
    var history by remember(owner, selection, address, selectionEpoch, replacement) { mutableStateOf<OllamaHistoryRead?>(null) }
    LaunchedEffect(owner, selection, address, selectionEpoch, usage, replacement) {
        if (usage?.refreshing == true && history != null) return@LaunchedEffect
        if (!owner.canDisplayOllamaHistory(selection, address, selectionEpoch)) return@LaunchedEffect
        val read = owner.readOllamaHistory(address)
        if (owner.canDisplayOllamaHistory(selection, address, selectionEpoch)) history = read
    }
    return history
}
