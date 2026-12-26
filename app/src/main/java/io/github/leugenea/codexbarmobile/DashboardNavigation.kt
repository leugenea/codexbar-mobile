package io.github.leugenea.codexbarmobile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.account.AccountType
import io.github.leugenea.codexbarmobile.account.AccountStorage
import io.github.leugenea.codexbarmobile.account.CatalogEntry
import io.github.leugenea.codexbarmobile.account.CatalogSnapshot
import io.github.leugenea.codexbarmobile.auth.AuthState
import io.github.leugenea.codexbarmobile.history.*
import io.github.leugenea.codexbarmobile.usage.WindowKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.UUID

internal enum class DashboardRoute(val title: Int) {
    DASHBOARD(R.string.dashboard_title),
    LOCAL_HISTORY_DETAILS(R.string.drawer_history),
    CONNECTION_DETAILS(R.string.drawer_connection),
    ACCOUNT_SETTINGS(R.string.account_settings_title),
}

/** Build-type policy, independent of version channels; also fences stale/internal selections. */
internal fun allowedDashboardRoute(requested: DashboardRoute, diagnosticsEnabled: Boolean): DashboardRoute =
    when (requested) {
        DashboardRoute.LOCAL_HISTORY_DETAILS, DashboardRoute.CONNECTION_DETAILS -> if (diagnosticsEnabled) requested else DashboardRoute.DASHBOARD
        DashboardRoute.DASHBOARD, DashboardRoute.ACCOUNT_SETTINGS -> requested
    }

private class SettingsDestination(val address: AccountStorage)
private sealed interface AccountModal {
    class Sheet(val gearFocus: UUID? = null, val addFocus: Boolean = false) : AccountModal
    class Add(val fromSheet: Boolean) : AccountModal
}

/** Only the in-flight Add retains its exact handle and origin across recreation. */
@Composable
internal fun ConnectionScreen(selection: DashboardSelection, owner: AccountRuntimeOwner?, catalog: CatalogSnapshot?, selectionEpoch: Any,
    add: AddAccountPresentation, observer: HistoryUiObserver?, exporter: HistoryExporter, importer: HistoryImporter,
    openBrowser: (ConnectionController, ConnectionState) -> Unit, openAddBrowser: (CodexAddition, AuthState.AwaitingUser) -> Unit) {
    var selectedRoute by remember { mutableStateOf(DashboardRoute.DASHBOARD) }
    var requestedSettings by remember { mutableStateOf<SettingsDestination?>(null) }
    var modal by remember { mutableStateOf<AccountModal?>(if (add.observing) AccountModal.Add(add.fromSheet) else null) }
    var selecting by remember { mutableStateOf(false) }
    val accountScroll = remember { LazyListState() }
    val entries = catalog?.entries.orEmpty()
    val pickerFocus = remember { FocusRequester() }
    val addFocus = remember { FocusRequester() }
    var restoreFocus by remember { mutableStateOf(false) }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val showDiagnostics = BuildConfig.DEBUG && selection.controller != null
    val route = allowedDashboardRoute(selectedRoute, showDiagnostics)
    val scope = rememberCoroutineScope()
    val snackbars = remember { SnackbarHostState() }
    val selectFailed = stringResource(R.string.account_picker_failed)
    val back: () -> Unit = {
        val target = requestedSettings?.address
        selectedRoute = DashboardRoute.DASHBOARD
        requestedSettings = null
        if (target != null && entries.isNotEmpty()) modal = AccountModal.Sheet(target.id)
        else if (target != null) restoreFocus = true
    }
    fun closeAdd(origin: AccountModal.Add, success: Boolean) {
        if (modal !== origin) return
        modal = if (origin.fromSheet && (!success || !add.ollama)) AccountModal.Sheet(addFocus = true) else null
        restoreFocus = modal == null
    }
    fun openAdd(fromSheet: Boolean) {
        if (owner == null || add.busy) return
        add.open(owner, fromSheet)
        modal = AccountModal.Add(fromSheet)
    }
    LaunchedEffect(add.added, modal) {
        val origin = modal as? AccountModal.Add
        if (origin != null && add.added) closeAdd(origin, success = true)
    }
    LaunchedEffect(restoreFocus, windowFocused, modal, route, selecting, add.busy, catalog) {
        if (restoreFocus && windowFocused && modal == null && route == DashboardRoute.DASHBOARD && catalog != null) {
            if (entries.isNotEmpty() && !selecting) { pickerFocus.requestFocus(); restoreFocus = false }
            if (entries.isEmpty() && !add.busy) { addFocus.requestFocus(); restoreFocus = false }
        }
    }
    BackHandler(route != DashboardRoute.DASHBOARD && modal == null) { back() }
    Box(Modifier.fillMaxSize()) {
        val header: @Composable () -> Unit = {
            RouteHeader(route, back, showDiagnostics && modal == null && !importer.confirming, { selectedRoute = it }) {
                if (owner == null) Box(Modifier.size(48.dp).testTag("chatgpt-brand")
                    .clearAndSetSemantics { hideFromAccessibility() }, contentAlignment = Alignment.Center) { CodexMark() }
                else if (entries.isNotEmpty()) {
                    AccountPicker(entries.firstOrNull { it.storage.id == selection.id }, selecting,
                        Modifier.weight(1.7f).focusRequester(pickerFocus)) {
                        if (modal == null && !importer.confirming) modal = AccountModal.Sheet()
                    }
                }
            }
        }
        val openLegacySettings = if (owner == null) ({ selectedRoute = DashboardRoute.ACCOUNT_SETTINGS }) else null
        val accountEntry: @Composable () -> Unit = {
            if (owner != null) when {
                catalog == null -> Text(stringResource(R.string.accounts_unavailable), Modifier.testTag("accounts-unavailable"))
                entries.isEmpty() -> {
                    Text(stringResource(R.string.accounts_empty), Modifier.testTag("accounts-empty"))
                    AddAccountButton(add.busy, { if (modal == null && !importer.confirming) openAdd(false) }, Modifier.focusRequester(addFocus))
                }
            }
        }
        SelectedUsageRoute(selection, owner, catalog, selectionEpoch, route, header, openLegacySettings, accountEntry,
            observer, exporter, importer, openBrowser, scope)
        val displayed = modal
        if (owner != null && !importer.confirming) when (displayed) {
            is AccountModal.Sheet -> if (entries.isNotEmpty()) {
                val dismiss = { if (modal === displayed) { modal = null; restoreFocus = true } }
                fun current(entry: CatalogEntry) = modal === displayed &&
                    owner.catalogMetadata.value?.snapshots?.value?.entries?.any { it.storage == entry.storage } == true
                AccountsSheet(entries, selection.id, displayed.gearFocus, displayed.addFocus, selecting || add.busy, accountScroll, dismiss,
                    select = { entry ->
                        if (current(entry) && !selecting && selection.isCurrent()) {
                            dismiss()
                            val id = entry.storage.id
                            if (id != selection.id) {
                                selecting = true
                                scope.launch {
                                    try { if (!owner.select(id)) snackbars.showSnackbar(selectFailed) }
                                    finally { selecting = false }
                                }
                            }
                        }
                    }, settings = { entry ->
                        if (current(entry)) {
                            modal = null
                            requestedSettings = SettingsDestination(entry.storage)
                            selectedRoute = DashboardRoute.ACCOUNT_SETTINGS
                        }
                    }, add = { if (modal === displayed) openAdd(true) })
            } else LaunchedEffect(displayed) { if (modal === displayed) { modal = null; restoreFocus = true } }
            is AccountModal.Add -> AddAccountDialog(add, owner, openAddBrowser) { closeAdd(displayed, success = false) }
            null -> Unit
        }
        val destination = requestedSettings
        if (route == DashboardRoute.ACCOUNT_SETTINGS && owner != null) key(owner, destination) {
            val id = destination?.address?.id
            val entry = catalog?.entries?.firstOrNull { it.storage == destination?.address }
            val settingsOperations = rememberCoroutineScope()
            var target by remember { mutableStateOf<AccountSettingsHandle?>(null) }
            var resolving by remember { mutableStateOf(true) }
            if (entry?.type != AccountType.OLLAMA_CLOUD) {
                LaunchedEffect(id) {
                    target = id?.let { owner.settings(it) }
                    resolving = false
                }
            }
            val bound = target
            DetailPage(route, header) {
                if (entry?.type == AccountType.OLLAMA_CLOUD) key(entry.storage) {
                    Box(Modifier.testTag("settings-address-${entry.storage.id}")) {
                        OllamaAccountSettings(entry, owner, settingsOperations, exporter, importer,
                            catalog.physicalDeletions.none { it.entry == entry.storage.id }, back) {
                            selectedRoute == DashboardRoute.ACCOUNT_SETTINGS && requestedSettings === destination
                        }
                    }
                } else if (resolving && entry != null) {
                    Text(stringResource(R.string.account_settings_resolving), Modifier.testTag("account-settings-resolving"))
                } else if (bound == null || entry == null || !bound.isCurrent()) {
                    Text(stringResource(R.string.account_unavailable), Modifier.testTag("account-unavailable"))
                } else {
                    val controller = bound.controller
                    val state = controller.state.collectAsState().value
                    val access = HistoryTransferAccess.Codex(controller, state, true, bound.isCurrent)
                    val historyReady = entry.partition != null && access.generation != null
                    Box(Modifier.testTag("settings-address-${bound.id}")) {
                        AccountSettingsScreen(state, controller, { openBrowser(controller, state) }, exporter, importer, access, historyReady, entry)
                    }
                }
            }
        }
        SnackbarHost(snackbars, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun SelectedUsageRoute(selection: DashboardSelection, owner: AccountRuntimeOwner?, catalog: CatalogSnapshot?, selectionEpoch: Any,
    route: DashboardRoute, header: @Composable () -> Unit, openLegacySettings: (() -> Unit)?, accountEntry: @Composable () -> Unit,
    observer: HistoryUiObserver?, exporter: HistoryExporter, importer: HistoryImporter, openBrowser: (ConnectionController, ConnectionState) -> Unit, scope: CoroutineScope) {
    val controller = selection.controller
    val ollama = catalog?.entries?.firstOrNull { it.storage.id == selection.id && it.type == AccountType.OLLAMA_CLOUD }
    // The rendered selection carries the authority epoch captured by both refresh callbacks.
    // Ollama observation also tracks the catalog epoch and exact credential address.
    val ollamaEpoch = selectionEpoch.takeIf { ollama != null }
    key(selection, ollama?.storage, ollamaEpoch) {
        val usage = when {
            controller != null -> codexRouteUsage(controller, selection, owner, route, header, openLegacySettings, observer, exporter, importer, openBrowser)
            route == DashboardRoute.DASHBOARD && owner != null && ollama != null ->
                selectedOllamaUsage(owner, catalog, ollama, selection, selectionEpoch, scope)
            else -> null
        }
        if (route == DashboardRoute.DASHBOARD && (controller != null || owner != null)) UsagePage(header, usage, accountEntry)
    }
}

@Composable
private fun codexRouteUsage(controller: ConnectionController, selection: DashboardSelection, owner: AccountRuntimeOwner?,
    route: DashboardRoute, header: @Composable () -> Unit, openLegacySettings: (() -> Unit)?, observer: HistoryUiObserver?,
    exporter: HistoryExporter, importer: HistoryImporter, openBrowser: (ConnectionController, ConnectionState) -> Unit): UsagePageContent? {
    // Keep one collector and its navigation state across the Codex routes.
    val state = controller.state.collectAsState().value
    val source = collectedHistory(controller, observer)
    val authority = selection.historyContext()
    val periods = authority?.periods ?: CurrentHistoryPeriods()
    var kind by remember(controller, source.generation) { mutableStateOf(WindowKind.FIVE_HOUR) }
    var after by remember(controller, source.generation, route) { mutableStateOf<ObservationId?>(null) }
    val navigation = HistoryNavigation(kind, after)
    val current = HistoryPresentationRequest.Current(periods.fiveHour.window, periods.weekly.window)
    ObserveHistoryRequest(controller, authority, routeRequest(route, current, navigation), source.request)
    val readUsage = { refreshSession: Boolean ->
        if (owner == null) controller.readUsage(selection::isCurrent, refreshSession = refreshSession)
        else owner.refreshCodex(selection, refreshSession)
    }
    when (route) {
        DashboardRoute.DASHBOARD -> return codexUsage(state, openLegacySettings, source, current, authority, observer, selection) {
            readUsage(false)
        }
        DashboardRoute.ACCOUNT_SETTINGS -> if (owner == null) {
            val access = HistoryTransferAccess.Codex(controller, state, false, selection::isCurrent)
            DetailPage(route, header) {
                AccountSettingsScreen(state, controller, { openBrowser(controller, state) }, exporter, importer, access,
                    authority?.generation != null && source.partition != null)
            }
        }
        DashboardRoute.LOCAL_HISTORY_DETAILS -> DetailPage(route, header) {
            val display = historyForDisplay(source, navigation.query, authority)
            SideEffect { observer?.projected(source, display, state.refresh.evaluatedAt) }
            StoredHistoryContent(navigation, display, state.refresh.evaluatedAt, { kind = it.kind }, { after = it })
        }
        DashboardRoute.CONNECTION_DETAILS -> DetailPage(route, header) {
            Column(Modifier.testTag("connection-details")) {
                ConnectionContent(state, controller, openLegacySettings, readUsage)
            }
        }
    }
    return null
}

@Composable
private fun selectedOllamaUsage(owner: AccountRuntimeOwner, catalog: CatalogSnapshot?, entry: CatalogEntry, selection: DashboardSelection,
    selectionEpoch: Any, scope: CoroutineScope): UsagePageContent {
    val states by owner.ollamaUsage.collectAsState()
    val retiring = catalog?.physicalDeletions?.any { it.entry == entry.storage.id } == true
    val canDisplay = !retiring && catalog?.selected == selection.id && owner.canDisplayOllamaHistory(selection, entry.storage, selectionEpoch)
    val state = states[entry.storage].takeIf { canDisplay }
    val history = if (canDisplay) rememberOllamaHistory(owner, selection, entry.storage, selectionEpoch, state) else null
    val now = if (canDisplay) ollamaQuotaClock(owner, state) else null
    val refresh = UsageRefreshControl(canDisplay && state?.unauthorized != true, state?.refreshing == true) {
        scope.launch { owner.refreshOllama(selection) }
    }
    return ollamaUsage(state, retiring, now, history, refresh)
}

@Composable
internal fun DetailPage(route: DashboardRoute, header: @Composable () -> Unit, body: @Composable () -> Unit) {
    val scroll = key(route) { rememberScrollState() }
    Column(Modifier.fillMaxSize().testTag("connection-screen").verticalScroll(scroll).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(if (route == DashboardRoute.DASHBOARD) 4.dp else 20.dp)) {
        header()
        body()
    }
}

private fun routeRequest(route: DashboardRoute, current: HistoryPresentationRequest.Current, navigation: HistoryNavigation): HistoryPresentationRequest =
    when (route) {
        DashboardRoute.DASHBOARD -> current
        DashboardRoute.LOCAL_HISTORY_DETAILS -> HistoryPresentationRequest.Page(navigation.query)
        DashboardRoute.CONNECTION_DETAILS, DashboardRoute.ACCOUNT_SETTINGS -> HistoryPresentationRequest.Idle
    }

@Composable
private fun RouteHeader(route: DashboardRoute, back: () -> Unit, diagnostics: Boolean, navigate: (DashboardRoute) -> Unit,
    accountPicker: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().testTag("route-header"), horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (route != DashboardRoute.DASHBOARD) {
            IconButton(onClick = back, modifier = Modifier.size(48.dp).testTag("details-back")) {
                Icon(painterResource(R.drawable.ic_up), stringResource(R.string.dashboard_up))
            }
        }
        Text(stringResource(route.title), style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.weight(1f).testTag("route-title").semantics { heading() })
        if (route == DashboardRoute.DASHBOARD) {
            accountPicker()
            if (diagnostics) DiagnosticsMenu(navigate)
        }
    }
}

@Composable
private fun DiagnosticsMenu(navigate: (DashboardRoute) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.size(48.dp).testTag("open-diagnostics")) {
            Icon(painterResource(R.drawable.ic_more), stringResource(R.string.dashboard_menu))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.testTag("diagnostics-menu")) {
            for (route in listOf(DashboardRoute.LOCAL_HISTORY_DETAILS, DashboardRoute.CONNECTION_DETAILS)) {
                DropdownMenuItem(text = { Text(stringResource(route.title)) }, onClick = { expanded = false; navigate(route) },
                    modifier = Modifier.testTag("diagnostics-${route.name}"))
            }
        }
    }
}
