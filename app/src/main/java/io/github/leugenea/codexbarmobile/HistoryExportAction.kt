package io.github.leugenea.codexbarmobile

import android.content.Context
import android.content.res.Resources
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import io.github.leugenea.codexbarmobile.credentials.SessionGeneration
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryDocument
import io.github.leugenea.codexbarmobile.ollama.OllamaHistoryRead
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant

internal data class HistoryExporter(val busy: Boolean, val start: (HistoryTransferAccess) -> Unit)

/** Register at the navigation root, even when recreation returns to the dashboard. */
@Composable
internal fun historyExporter(transfers: HistoryTransfers, owner: HistoryPickerOwner): HistoryExporter {
    val context = LocalContext.current.applicationContext
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val request = transfers.export
    val busy by request.busy.collectAsState()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        request.finish(owner, transfers.scope) { captured ->
            if (uri != null && captured.isCurrent()) {
                val successful = writeHistoryDocument(context, uri, captured.text)
                val label = captured.label ?: resources.getString(captured.fallbackLabel)
                exportMessage(context, resources, label, successful)
            }
        }
    }
    return HistoryExporter(busy) start@{ access ->
        if (!access.isCurrent()) return@start
        val name = (access as? HistoryTransferAccess.Codex)?.controller?.accountName?.value
        val label = (access as? HistoryTransferAccess.Ollama)?.label ?: name?.name?.text
        val fallbackLabel = if (name?.storageFailed == true) R.string.account_name_unavailable else R.string.account_name_fallback
        val fileName = if (access is HistoryTransferAccess.Ollama) OllamaHistoryDocument.FILE_NAME else "codexbar-history-v1.json"
        request.start(owner, scope, prepare = {
            when (access) {
                is HistoryTransferAccess.Codex -> prepareHistoryDocument(context, access) { access.isCurrent() && it === access.generation }
                    ?.let { DetachedHistoryExport(it, label, fallbackLabel) }
                is HistoryTransferAccess.Ollama -> {
                    val ready = access.owner.readOllamaHistory(access.address) as? OllamaHistoryRead.Ready
                    val text = ready?.let { withContext(Dispatchers.Default) { OllamaHistoryDocument.encode(it.observations) } }
                    text?.takeIf { access.isCurrent() }?.let { DetachedHistoryExport(it, label, fallbackLabel, access.isCurrent) }
                }
            }
        }, launch = { launcher.launch(fileName) }, failure = {
            exportMessage(context, resources, label ?: resources.getString(fallbackLabel), false)
        })
    }
}

@Composable
internal fun HistoryExportAction(exporter: HistoryExporter, access: HistoryTransferAccess) {
    OutlinedButton(enabled = !exporter.busy, onClick = { exporter.start(access) },
        modifier = Modifier.fillMaxWidth().testTag("history-export")) { Text(stringResource(R.string.history_export)) }
}

private suspend fun prepareHistoryDocument(context: Context, access: HistoryTransferAccess.Codex,
    canPrepare: (SessionGeneration) -> Boolean): String? = withContext(Dispatchers.IO) {
    try {
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
        if (access.local) access.controller.exportLocalHistory(version, Instant.now(), canPrepare)
        else access.controller.exportHistory(version, Instant.now(), canPrepare)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}

internal suspend fun writeHistoryDocument(context: Context, uri: Uri, document: String?): Boolean = withContext(Dispatchers.IO) {
    if (document == null) return@withContext false
    try {
        val stream = context.contentResolver.openOutputStream(uri, "wt") ?: return@withContext false
        stream.bufferedWriter(Charsets.UTF_8).use { it.write(document) }
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}

private fun exportMessage(context: Context, resources: Resources, label: String, successful: Boolean) {
    val message = resources.getString(if (successful) R.string.history_export_account_success else R.string.history_export_account_failure, label)
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}
