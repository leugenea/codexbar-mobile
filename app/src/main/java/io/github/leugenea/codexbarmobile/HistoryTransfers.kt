package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.account.AccountStorage
import io.github.leugenea.codexbarmobile.credentials.SessionGeneration
import io.github.leugenea.codexbarmobile.history.HistoryImportOutcome
import io.github.leugenea.codexbarmobile.history.HistoryPartition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** A lifetime ticket, not a retained foreground capability or permission to target a successor. */
internal class HistoryImportTarget(val generation: SessionGeneration, val partition: HistoryPartition)
internal sealed interface HistoryTransferAccess {
    val isCurrent: () -> Boolean

    class Codex(val controller: ConnectionController, displayed: ConnectionState,
        val local: Boolean, addressCurrent: () -> Boolean) : HistoryTransferAccess {
        val generation = (controller.session.snapshot() as? SessionResult.Ready)?.envelope?.generation
        override val isCurrent = { addressCurrent() && displayed.operation === controller.accountRemoval }
    }

    class Ollama(val owner: AccountRuntimeOwner, val address: AccountStorage, val label: String?) : HistoryTransferAccess {
        override val isCurrent = { owner.canTransferOllamaHistory(address) }
    }
}

internal class HistoryImportPicker(val label: String?, val isCurrent: () -> Boolean,
    val invalidations: Flow<*>, val maxBytes: Long, val apply: suspend (String) -> HistoryImportOutcome)
internal class HistoryImportSelection(val picker: HistoryImportPicker, val text: String)
internal class DetachedHistoryExport(val text: String, val label: String?, val fallbackLabel: Int,
    val isCurrent: () -> Boolean = { true })

/** One process-memory slot per launcher, independent of dashboard and Activity lifetimes. */
internal class HistoryTransfers {
    // Preparation/launch uses the Activity's scope; a returned result no longer needs the Activity.
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val export = HistoryDocumentRequest<DetachedHistoryExport>()
    val importPicker = HistoryDocumentRequest<HistoryImportPicker>()
    val importing = MutableStateFlow(false)
    val confirmation = MutableStateFlow<HistoryImportSelection?>(null)

    fun confirm(displayed: HistoryImportSelection, report: (HistoryImportOutcome) -> Unit) {
        val picker = displayed.picker
        if (!confirmation.compareAndSet(displayed, null) || !picker.isCurrent()) return
        importing.value = true
        scope.launch {
            try {
                report(picker.apply(displayed.text))
            } finally { importing.value = false }
        }
    }

    fun rebindPickers(restoredId: String, successor: HistoryPickerOwner) {
        export.rebind(restoredId, successor)
        importPicker.rebind(restoredId, successor)
    }

    fun detachPickers(owner: HistoryPickerOwner, finishing: Boolean) {
        owner.detach()
        if (finishing) {
            export.retire(owner)
            importPicker.retire(owner)
        }
    }

    fun close() = scope.cancel()
}
