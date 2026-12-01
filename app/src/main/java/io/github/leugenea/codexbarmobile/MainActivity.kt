package io.github.leugenea.codexbarmobile

import android.os.Bundle
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import io.github.leugenea.codexbarmobile.auth.AuthState
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier

class MainActivity : ComponentActivity() {
    private lateinit var dashboard: kotlinx.coroutines.flow.StateFlow<DashboardSelection?>
    private val pickerOwner = HistoryPickerOwner()
    private lateinit var transfers: HistoryTransfers
    internal val connection: ConnectionController get() = requireNotNull(dashboard.value).controller

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Activities observe the process owner; destruction never closes its work.
        val dashboardFlow = NativeConnection.dashboard(applicationContext)
        dashboard = dashboardFlow
        transfers = NativeConnection.historyTransfers
        val management = NativeConnection.managementOwner(applicationContext)
        val add = ViewModelProvider(this)[AddAccountPresentation::class.java]
        // The registry and Compose launcher keys restore from saved state, even without NonConfig.
        // This opaque ID only correlates the immediately preceding, detached in-memory owner.
        savedInstanceState?.getString(HISTORY_PICKER_OWNER)?.let { transfers.rebindPickers(it, pickerOwner) }
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                val selection by dashboardFlow.collectAsState()
                val root = requireNotNull(selection)
                // Each registry slot outlives the selected UI and drains its own delayed result.
                val metadata = management?.catalogMetadata?.collectAsState()?.value
                val catalog = metadata?.snapshots?.collectAsState()?.value
                val epoch = metadata?.selectionEpoch?.collectAsState()?.value ?: root
                val exporter = historyExporter(transfers, pickerOwner)
                // The picker retains this predicate: capture the process flow, not this Activity.
                val importer = historyImporter(epoch, {
                    management?.catalogMetadata?.value?.selectionEpoch?.value ?: dashboardFlow.value
                }, transfers, pickerOwner)
                // Launch and recreation attach the same identity-tagged STARTED observer.
                // Fresh restored owners remain dormant; already activated owners may resume reads.
                ObserveUsageLifecycle(lifecycle) { NativeConnection.observeDashboard(applicationContext) }
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background,
                    contentColor = MaterialTheme.colorScheme.onBackground) {
                    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                        ConnectionScreen(root, management, catalog, add, historyUiObserver, exporter, importer,
                            { controller, displayed -> openVerificationBrowser(controller, displayed) },
                            { candidate, awaiting -> openAdditionBrowser(add, candidate, awaiting) })
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(HISTORY_PICKER_OWNER, pickerOwner.savedId)
    }

    override fun onDestroy() {
        transfers.detachPickers(pickerOwner, isFinishing)
        super.onDestroy()
    }

    internal fun openVerificationBrowser() {
        val target = connection
        openVerificationBrowser(target, target.state.value)
    }

    internal fun openVerificationBrowser(target: ConnectionController, displayed: ConnectionState) = lifecycleScope.launch {
        val awaiting = displayed.auth as? AuthState.AwaitingUser ?: return@launch
        val url = target.verificationUrl(awaiting) ?: return@launch
        // Admission suspends off Main. Recheck publication/retirement before this synchronous
        // platform effect against the original displayed permission, not a republished one.
        val state = target.state.value
        if (state.auth !== awaiting || displayed.operation !== target.accountRemoval) return@launch
        if (!launchVerification(url)) target.browserFailed(awaiting)
    }

    private fun openAdditionBrowser(add: AddAccountPresentation, target: CodexAddition,
        awaiting: AuthState.AwaitingUser) = lifecycleScope.launch {
        if (!add.isActive(target)) return@launch
        val url = target.verificationUrl(awaiting) ?: return@launch
        if (!add.isActive(target) || target.auth.value !== awaiting) return@launch
        if (!launchVerification(url)) target.browserFailed(awaiting)
    }

    private fun launchVerification(url: String): Boolean = try {
        val intent = Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        browserLauncher(this, intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    internal companion object {
        private const val HISTORY_PICKER_OWNER = "io.github.leugenea.codexbarmobile.historyPickerOwner"

        @set:androidx.annotation.VisibleForTesting(otherwise = androidx.annotation.VisibleForTesting.NONE)
        internal var historyUiObserver: HistoryUiObserver? = null
        var browserLauncher: (MainActivity, Intent) -> Unit = { activity, intent -> activity.startActivity(intent) }
    }
}

@Composable
private fun ObserveUsageLifecycle(lifecycle: Lifecycle, register: suspend () -> DashboardObserver) {
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val observer = register()
            try { awaitCancellation() } finally { withContext(NonCancellable) { observer.stop() } }
        }
    }
}
