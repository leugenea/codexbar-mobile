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
import io.github.leugenea.codexbarmobile.account.CatalogSnapshot
import io.github.leugenea.codexbarmobile.auth.AuthState
import io.github.leugenea.codexbarmobile.history.*
import io.github.leugenea.codexbarmobile.usage.WindowKind
import kotlinx.coroutines.launch
import java.util.UUID

internal enum class DashboardRoute(val title: Int) {
    DASHBOARD(R.string.dashboard_title),
    LOCAL_HISTORY_DETAILS(R.string.drawer_history),
    CONNECTION_DETAILS(R.string.drawer_connection),
    ACCOUNTS(R.string.accounts_title),
    ACCOUNT_SETTINGS(R.string.account_settings_title),
}

/** Build-type policy, independent of version channels; also fences stale/internal selections. */
internal fun allowedDashboardRoute(requested: DashboardRoute, diagnosticsEnabled: Boolean, ollamaHistoryAvailable: Boolean = false): DashboardRoute =
    when (requested) {
        DashboardRoute.LOCAL_HISTORY_DETAILS -> if (diagnosticsEnabled || ollamaHistoryAvailable) requested else DashboardRoute.DASHBOARD
        DashboardRoute.CONNECTION_DETAILS -> if (diagnosticsEnabled) requested else DashboardRoute.DASHBOARD
        DashboardRoute.DASHBOARD, DashboardRoute.ACCOUNTS, DashboardRoute.ACCOUNT_SETTINGS -> requested
    }

private class SettingsDestination(val id: UUID)

/** Routes and drafts are transient. Only an in-flight Add reopens its exact handle after recreation. */
@Composable
internal fun ConnectionScreen(selection: DashboardSelection, owner: AccountRuntimeOwner?, catalog: CatalogSnapshot?, selectionEpoch: Any,
    add: AddAccountPresentation, observer: HistoryUiObserver?, exporter: HistoryExporter, importer: HistoryImporter,
    openBrowser: (ConnectionController, ConnectionState) -> Unit, openAddBrowser: (CodexAddition, AuthState.AwaitingUser) -> Unit) {
    var selectedRoute by remember { mutableStateOf(if (add.observing) DashboardRoute.ACCOUNTS else DashboardRoute.DASHBOARD) }
    var ollamaHistoryEpoch by remember { mutableStateOf<Any?>(null) }
    var requestedSettings by remember { mutableStateOf<SettingsDestination?>(null) }
    var showAdd by remember { mutableStateOf(add.observing) }
    var selecting by remember { mutableStateOf(false) }
    val accountScroll = remember { LazyListState() }
    val showDiagnostics = BuildConfig.DEBUG && selection.controller != null
    val ollamaEntry = catalog?.entries?.firstOrNull { it.storage.id == selection.id && it.type == AccountType.OLLAMA_CLOUD }
    val ollamaRetiring = catalog?.physicalDeletions?.any { it.entry == ollamaEntry?.storage?.id } == true
    val canDisplayOllama = owner != null && ollamaEntry != null && !ollamaRetiring && catalog?.selected == selection.id &&
        owner.canDisplayOllamaHistory(selection, ollamaEntry.storage, selectionEpoch)
    val ownsHistoryRoute = canDisplayOllama && ollamaHistoryEpoch === selectionEpoch
    val route = allowedDashboardRoute(selectedRoute, showDiagnostics && ollamaHistoryEpoch == null, ownsHistoryRoute)
    val drawer = remember { DrawerState(DrawerValue.Closed) }
    val scope = rememberCoroutineScope()
    val snackbars = remember { SnackbarHostState() }
    val selectFailed = stringResource(R.string.account_picker_failed)
    val accountsRoute = if (owner == null) DashboardRoute.ACCOUNT_SETTINGS else DashboardRoute.ACCOUNTS
    val back: () -> Unit = {
        ollamaHistoryEpoch = null
        selectedRoute = if (route == DashboardRoute.ACCOUNT_SETTINGS && owner != null) DashboardRoute.ACCOUNTS else DashboardRoute.DASHBOARD
        requestedSettings = null
    }
    LaunchedEffect(add.added) {
        if (add.added) {
            showAdd = false
            if (add.ollama) selectedRoute = DashboardRoute.DASHBOARD
        }
    }
    BackHandler(drawer.isOpen || route != DashboardRoute.DASHBOARD) {
        if (drawer.isOpen) scope.launch { drawer.close() } else back()
    }
    ModalNavigationDrawer(drawerState = drawer, drawerContent = {
        DetailDrawer(route, accountsRoute, showDiagnostics) {
            ollamaHistoryEpoch = null
            requestedSettings = null; selectedRoute = it
            scope.launch { drawer.close() }
        }
    }) {
        Box(Modifier.fillMaxSize()) {
            val header: @Composable () -> Unit = {
                val title = if (route == DashboardRoute.LOCAL_HISTORY_DETAILS && ownsHistoryRoute) R.string.ollama_history_title else route.title
                RouteHeader(route, title, { scope.launch { drawer.open() } }, back, route == DashboardRoute.ACCOUNT_SETTINGS && owner != null) {
                    if (owner == null) Box(Modifier.size(48.dp).testTag("chatgpt-brand")
                        .clearAndSetSemantics { hideFromAccessibility() }, contentAlignment = Alignment.Center) { CodexMark() }
                    else AccountDropdown(catalog, selection.id, selecting) { id ->
                        if (!selecting) {
                            selecting = true
                            scope.launch {
                                try { if (!owner.select(id)) snackbars.showSnackbar(selectFailed) }
                                finally { selecting = false }
                            }
                        }
                    }
                }
            }
            val controller = selection.controller
            if (controller != null) key(selection) {
                // The selected account's state and history must not carry a predecessor frame.
                val state = controller.state.collectAsState().value
                val source = collectedHistory(controller, observer)
                val authority = selection.historyContext()
                val periods = authority?.periods ?: CurrentHistoryPeriods()
                var kind by remember(controller, source.generation) { mutableStateOf(WindowKind.FIVE_HOUR) }
                var after by remember(controller, source.generation, route) { mutableStateOf<ObservationId?>(null) }
                val navigation = HistoryNavigation(kind, after)
                val current = HistoryPresentationRequest.Current(periods.fiveHour.window, periods.weekly.window)
                ObserveHistoryRequest(controller, authority, routeRequest(route, current, navigation), source.request)
                if (route == DashboardRoute.ACCOUNT_SETTINGS && owner == null) {
                    val access = HistoryTransferAccess.Codex(controller, state, false, selection::isCurrent)
                    DetailPage(route, header) {
                        AccountSettingsScreen(state, controller, { openBrowser(controller, state) }, exporter, importer, access,
                            authority?.generation != null && source.partition != null)
                    }
                } else if (route != DashboardRoute.ACCOUNTS && route != DashboardRoute.ACCOUNT_SETTINGS) {
                    val openAccounts = { selectedRoute = accountsRoute }
                    val readUsage = { refreshSession: Boolean ->
                        if (owner == null) controller.readUsage(selection::isCurrent, refreshSession = refreshSession)
                        else owner.refreshCodex(selection, refreshSession)
                    }
                    DashboardRefresh(route == DashboardRoute.DASHBOARD, UsagePresentation.refreshEnabled(state),
                        UsagePresentation.refreshing(state), { readUsage(false) }) {
                        DetailPage(route, header) {
                            when (route) {
                                DashboardRoute.DASHBOARD -> DashboardScreen(state, openAccounts, owner != null, source, current, authority, observer, selection)
                                DashboardRoute.LOCAL_HISTORY_DETAILS -> {
                                    val display = historyForDisplay(source, navigation.query, authority)
                                    SideEffect { observer?.projected(source, display, state.refresh.evaluatedAt) }
                                    StoredHistoryContent(navigation, display, state.refresh.evaluatedAt, { kind = it.kind }, { after = it })
                                }
                                DashboardRoute.CONNECTION_DETAILS -> Column(Modifier.testTag("connection-details")) {
                                    ConnectionContent(state, controller, openAccounts, owner != null, readUsage)
                                }
                                else -> Unit
                            }
                        }
                    }
                }
            }
            if (controller == null && owner != null && (route == DashboardRoute.DASHBOARD || ownsHistoryRoute)) key(selection) {
                if (ollamaEntry == null) DetailPage(route, header) {
                    AccountSettingsLink({ selectedRoute = accountsRoute }, accounts = true)
                } else key(ollamaEntry.storage, selectionEpoch) {
                    val states by owner.ollamaUsage.collectAsState()
                    val state = states[ollamaEntry.storage].takeIf { canDisplayOllama }
                    val history = if (canDisplayOllama) rememberOllamaHistory(owner, selection, ollamaEntry.storage, selectionEpoch, state) else null
                    val refreshing = state?.refreshing == true
                    val refreshEnabled = canDisplayOllama && !refreshing && state?.unauthorized != true
                    val refresh: () -> Unit = { scope.launch { owner.refreshOllama(selection) } }
                    DashboardRefresh(route == DashboardRoute.DASHBOARD, refreshEnabled, refreshing, refresh) {
                        DetailPage(route, header) {
                            if (route == DashboardRoute.LOCAL_HISTORY_DETAILS) OllamaLocalHistory(history)
                            else {
                                val now = if (canDisplayOllama) ollamaQuotaClock(owner, state) else null
                                val openHistory: (() -> Unit)? = if (canDisplayOllama) ({
                                    ollamaHistoryEpoch = selectionEpoch
                                    selectedRoute = DashboardRoute.LOCAL_HISTORY_DETAILS
                                }) else null
                                OllamaUsageScreen(ollamaEntry, state, ollamaRetiring, now, history, openHistory)
                            }
                        }
                    }
                }
            }
            if (route == DashboardRoute.ACCOUNTS && owner != null) {
                AccountsScreen(catalog, add.busy, accountScroll, { id ->
                    requestedSettings = SettingsDestination(id)
                    selectedRoute = DashboardRoute.ACCOUNT_SETTINGS
                }, { add.open(owner); showAdd = true }, header)
                if (showAdd) AddAccountDialog(add, owner, openAddBrowser) { showAdd = false }
            }
            val destination = requestedSettings
            if (route == DashboardRoute.ACCOUNT_SETTINGS && owner != null) key(owner, destination) {
                val id = destination?.id
                val entry = catalog?.entries?.firstOrNull { it.storage.id == id }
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
                            AccountSettingsScreen(state, controller, { openBrowser(controller, state) }, exporter, importer, access, historyReady)
                        }
                    }
                }
            }
            SnackbarHost(snackbars, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun DetailDrawer(route: DashboardRoute, accountsRoute: DashboardRoute, diagnostics: Boolean, select: (DashboardRoute) -> Unit) {
    ModalDrawerSheet(Modifier.testTag("details-drawer")) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Spacer(Modifier.height(24.dp))
            listOf(DashboardRoute.LOCAL_HISTORY_DETAILS, DashboardRoute.CONNECTION_DETAILS)
                .filter { allowedDashboardRoute(it, diagnostics) == it }.forEach { destination ->
                NavigationDrawerItem(label = { Text(stringResource(destination.title)) }, selected = route == destination,
                    onClick = { select(destination) },
                    modifier = Modifier.padding(horizontal = 12.dp).heightIn(min = 48.dp).testTag("drawer-${destination.name}"))
            }
        }
        NavigationDrawerItem(label = { Text(stringResource(accountsRoute.title)) },
            selected = route == DashboardRoute.ACCOUNTS || route == DashboardRoute.ACCOUNT_SETTINGS,
            onClick = { select(accountsRoute) },
            modifier = Modifier.padding(12.dp).heightIn(min = 48.dp).testTag("drawer-${accountsRoute.name}"))
    }
}

@Composable
private fun DetailPage(route: DashboardRoute, header: @Composable () -> Unit, body: @Composable () -> Unit) {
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
        DashboardRoute.CONNECTION_DETAILS, DashboardRoute.ACCOUNTS, DashboardRoute.ACCOUNT_SETTINGS -> HistoryPresentationRequest.Idle
    }

@Composable
private fun RouteHeader(route: DashboardRoute, title: Int, openDrawer: () -> Unit, back: () -> Unit, backToAccounts: Boolean,
    dropdown: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().testTag("route-header"), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val menu = stringResource(R.string.dashboard_menu)
        IconButton(onClick = openDrawer, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("open-drawer").semantics { contentDescription = menu }) {
            Icon(painterResource(R.drawable.ic_menu), contentDescription = null, modifier = Modifier.size(24.dp))
        }
        Text(stringResource(title), style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.weight(1f).testTag("route-title").semantics { heading() })
        if (route == DashboardRoute.DASHBOARD) dropdown()
    }
    if (route != DashboardRoute.DASHBOARD) TextButton(onClick = back,
        modifier = Modifier.heightIn(min = 48.dp).testTag("details-back")) {
        Text(stringResource(if (backToAccounts) R.string.accounts_back else R.string.dashboard_back))
    }
}
