package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.credentials.SessionGeneration
import io.github.leugenea.codexbarmobile.history.HistoryImportOutcome
import io.github.leugenea.codexbarmobile.history.HistoryPartition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.time.Instant

/** A lifetime ticket, not a retained foreground capability or permission to target a successor. */
internal class HistoryImportTarget(val generation: SessionGeneration, val partition: HistoryPartition)
internal class HistoryTransferAccess(val controller: ConnectionController, displayed: ConnectionState,
    val local: Boolean, addressCurrent: () -> Boolean) {
    val generation = (controller.session.snapshot() as? SessionResult.Ready)?.envelope?.generation
    val isCurrent = { addressCurrent() && displayed.operation === controller.accountRemoval }
}
internal class HistoryImportPicker(val access: HistoryTransferAccess, val target: HistoryImportTarget,
    val label: String?, val isCurrent: () -> Boolean)
internal class HistoryImportSelection(val picker: HistoryImportPicker, val text: String)
internal class DetachedHistoryExport(val text: String, val label: String?, val fallbackLabel: Int)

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
                report(picker.access.controller.importHistory(picker.target, displayed.text,
                    Instant.now(), picker.access.local, picker.isCurrent))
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
