package io.github.leugenea.codexbarmobile

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import io.github.leugenea.codexbarmobile.auth.AuthState
import io.github.leugenea.codexbarmobile.auth.AuthTransport
import io.github.leugenea.codexbarmobile.credentials.syncDirectory
import io.github.leugenea.codexbarmobile.account.AccountCatalog
import io.github.leugenea.codexbarmobile.account.AccountType
import io.github.leugenea.codexbarmobile.transport.HttpTransportAdapter
import io.github.leugenea.codexbarmobile.transport.SystemTransportClock
import io.github.leugenea.codexbarmobile.transport.TransportClock
import kotlinx.coroutines.delay
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/** One holder for the default application process and its retained entry runtimes. */
internal object NativeConnection {
    private var owner: AccountRuntimeOwner? = null
    private var controller: ConnectionController? = null
    private var injectedDashboard: kotlinx.coroutines.flow.MutableStateFlow<DashboardSelection?>? = null
    internal var historyTransfers = HistoryTransfers()
        private set
    private val productionFactory: (Context) -> ConnectionController = ::create
    @set:VisibleForTesting(otherwise = VisibleForTesting.NONE)
    internal var factory: (Context) -> ConnectionController = productionFactory
    @set:VisibleForTesting(otherwise = VisibleForTesting.NONE)
    internal var rootFactory: ((Context) -> AccountRuntimeOwner)? = null

    @Synchronized fun get(context: Context): ConnectionController {
        controller?.let { return it }
        if (factory === productionFactory) return processOwner(context.applicationContext).legacy()
        return factory(context.applicationContext).also { controller = it }
    }

    /** Instrumentation only: install a test factory, then drain the previous owner's durable work. */
    @VisibleForTesting(otherwise = VisibleForTesting.NONE)
    @Synchronized internal fun resetForTests(transfers: HistoryTransfers? = null) {
        check(factory !== productionFactory || rootFactory != null) { "Test factory required" }
        controller?.let { old -> kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(5_000) { old.shutdown() }
        } }
        owner?.let { old -> kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(5_000) { old.shutdown() }
        } }
        owner = null
        controller = null
        injectedDashboard = null
        historyTransfers.close()
        historyTransfers = transfers ?: HistoryTransfers()
    }

    @Synchronized internal fun dashboard(context: Context): kotlinx.coroutines.flow.StateFlow<DashboardSelection?> {
        if (factory === productionFactory) return processOwner(context.applicationContext).dashboard()
        return injectedDashboard ?: kotlinx.coroutines.flow.MutableStateFlow<DashboardSelection?>(null).also { flow ->
            flow.value = DashboardSelection(null, get(context), Any()) { flow.value }
            injectedDashboard = flow
        }
    }

    internal suspend fun observeDashboard(context: Context, lifetime: kotlinx.coroutines.Job? = null): DashboardObserver {
        if (factory === productionFactory) return processOwner(context.applicationContext).registerForeground(lifetime)
        val captured = get(context)
        val token = Any()
        captured.usageForeground(token, true)
        return DashboardObserver { captured.usageForeground(token, false) }
    }

    private fun create(context: Context): ConnectionController = processOwner(context).legacy()

    @Synchronized private fun processOwner(context: Context): AccountRuntimeOwner {
        owner?.let { return it }
        rootFactory?.let { factory -> return factory(context).also { owner = it } }
        val manager = androidx.work.WorkManager.getInstance(context.applicationContext)
        val periodic = PeriodicUsageRefresh(manager)
        val ollama = PeriodicOllamaRefresh(manager)
        return createOwner(context, productionTransport(context), SystemTransportClock, { delay(it) },
            enrollment = periodic::enrollment, cancelEnrollment = periodic::cancel,
            enrollOllama = ollama::enroll, cancelOllamaEnrollment = ollama::cancel).also { owner = it }
    }

    internal suspend fun refreshInBackground(context: Context, target: BackgroundRefreshTarget,
        minimumSuccessAgeMillis: Long): BackgroundRefreshOutcome =
        processOwner(context.applicationContext).refreshInBackground(target, minimumSuccessAgeMillis)

    internal suspend fun refreshOllamaInBackground(context: Context, lifetime: UUID) =
        processOwner(context.applicationContext).refreshOllamaInBackground(lifetime)

    /** The isolated single-controller instrumentation fixtures retain their legacy UI seam. */
    internal fun managementOwner(context: Context): AccountRuntimeOwner? =
        if (factory === productionFactory) processOwner(context.applicationContext) else null

    /** Exact additive ingress on the shared owner. */
    internal suspend fun beginAddition(context: Context, name: String, type: AccountType): CodexAddition? =
        processOwner(context.applicationContext).beginAddition(name, type)

    internal suspend fun recoverAddition(context: Context): Boolean =
        processOwner(context.applicationContext).recoverAddition()

    /** Internal entry ingress, independent of the selected dashboard. */
    @Synchronized internal fun entry(context: Context, id: UUID): ConnectionController? {
        check(factory === productionFactory)
        return processOwner(context.applicationContext).runtime(id)
    }

    @VisibleForTesting(otherwise = VisibleForTesting.NONE)
    internal fun create(context: Context, transport: AuthTransport, clock: TransportClock,
        pause: suspend (Long) -> Unit): ConnectionController = createOwner(context, transport, clock, pause).legacy()

    internal fun createOwner(context: Context, transport: AuthTransport, clock: TransportClock,
        pause: suspend (Long) -> Unit, enrollment: (BackgroundRefreshTarget, Boolean) -> Unit = { _, _ -> },
        openCatalog: () -> AccountCatalog = { catalog(context.applicationContext) },
        cancelEnrollment: (suspend (BackgroundRefreshTarget) -> Unit)? = null,
        enrollOllama: (suspend (UUID) -> Unit)? = null, cancelOllamaEnrollment: (suspend (UUID) -> Unit)? = null): AccountRuntimeOwner =
        AccountRuntimeOwner(context, null, transport, clock, pause, enrollment,
            openCatalog = openCatalog, cancelEnrollment = cancelEnrollment,
            enrollOllama = enrollOllama, cancelOllamaEnrollment = cancelOllamaEnrollment)

    private fun productionTransport(context: Context): AuthTransport {
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.1.0"
        // Explicit GET requests carry a captured bearer; adapter.read is never used by this gate.
        val adapter = HttpTransportAdapter(NativeFeasibilityReader::url, { error("Bearer owner required") }, version)
        return AuthTransport(adapter::execute)
    }

    internal fun session(context: Context): UUID = catalog(context).snapshot().legacySlot

    private fun catalog(context: Context): AccountCatalog {
        val catalog = AccountCatalog.open(context.noBackupFilesDir, legacySession = { legacySession(context) })
        val selector = File(context.noBackupFilesDir, "connection-session")
        if (selector.exists()) require(legacySession(context) == catalog.snapshot().legacySlot)
        return catalog
    }

    private fun legacySession(context: Context): UUID {
        val target = File(context.noBackupFilesDir, "connection-session")
        if (target.exists()) {
            val text = target.inputStream().use { input ->
                val bytes = ByteArray(37)
                val size = input.read(bytes)
                require(size == 36 && input.read() == -1) { "Invalid local session" }
                bytes.copyOf(size).toString(Charsets.US_ASCII)
            }
            val session = UUID.fromString(text)
            require(session.toString() == text) { "Invalid local session" }
            return session
        }
        check(!legacyArtifacts(context.noBackupFilesDir)) { "Missing local session selector" }
        val session = UUID.randomUUID()
        val temporary = File.createTempFile("connection-", ".tmp", context.noBackupFilesDir)
        try {
            FileOutputStream(temporary).use { it.write(session.toString().toByteArray(Charsets.US_ASCII)); it.fd.sync() }
            check(temporary.renameTo(target)) { "Local session write failed" }
            syncDirectory(context.noBackupFilesDir)
        } finally { temporary.delete() }
        return session
    }

    private fun legacyArtifacts(root: File): Boolean {
        if (File(root, "usage-history").list()?.isNotEmpty() == true) return true
        return File(root, "credentials").listFiles()?.any {
            File(it, "value.bin").exists() || File(it, "rotation-pending").exists()
        } == true
    }
}

@Composable
internal fun ConnectionContent(state: ConnectionState, controller: ConnectionController, openLegacySettings: (() -> Unit)?,
    readUsage: (Boolean) -> Unit) {
    LiveUsageScreen(state)
    Text(stringResource(R.string.gate_identity))
    Text(stringResource(R.string.gate_boundary))
    Text(stringResource(R.string.gate_lifecycle))
    ConnectionStatusText(state, Modifier.testTag("gate-state"))
    if (state.auth is AuthState.Connected) Text(stringResource(R.string.gate_exchange_completed))
    if (openLegacySettings != null) AccountSettingsLink(openLegacySettings, DashboardPresentation.loginVisible(state.phase))
    OutlinedButton(onClick = { readUsage(false) }, enabled = !state.busy && controller.session.snapshot() is SessionResult.Ready,
        modifier = Modifier.testTag("read-usage")) { Text(stringResource(R.string.gate_read)) }
    OutlinedButton(onClick = { readUsage(true) },
        enabled = !state.busy && controller.session.snapshot() is SessionResult.Ready,
        modifier = Modifier.testTag("refresh-session")) { Text(stringResource(R.string.gate_refresh)) }
}
