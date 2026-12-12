package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.transport.*
import io.github.leugenea.codexbarmobile.usage.UsageWindow
import kotlinx.coroutines.*
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** Owned by an exact account runtime. An attempt can fail without replacing an observation. */
internal data class UsageReadState<S, A>(
    val attempt: A? = null,
    val success: S? = null,
    val successfulAtMillis: Long? = null,
    val stale: Boolean = false,
) {
    fun succeeded(success: S, attempt: A?, atMillis: Long) = UsageReadState(attempt, success, atMillis)

    fun failed(attempt: A) = copy(attempt = attempt)

    val staleAtMillis get() = successfulAtMillis?.let { saturatedAdd(it, UsageRefresh.STALE_MILLIS) }

    fun isStaleAt(nowMillis: Long) = staleAtMillis?.let { nowMillis >= it } == true

    fun recentSuccess(now: Long, ageMillis: Long, failed: Boolean): Boolean {
        val at = successfulAtMillis ?: return false
        return !failed && isMonotonicFresh(now, at, ageMillis)
    }
}

internal fun isMonotonicFresh(now: Long, at: Long, ageMillis: Long): Boolean =
    ageMillis > 0 && now >= at && now < saturatedAdd(at, ageMillis)

internal typealias RefreshedEndpoint = UsageReadState<EndpointObservation, EndpointObservation>

private fun RefreshedEndpoint.observation(operation: ReadOperation) = EndpointObservation(operation,
    status = attempt?.status, observedAt = success?.observedAt, error = attempt?.error,
    usage = success?.usage, inventory = success?.inventory, notBeforeMillis = attempt?.notBeforeMillis)

/** In-memory only. B1 remains the sole reset arithmetic/formatting implementation. */
internal data class UsageRefreshState(
    val usage: RefreshedEndpoint = RefreshedEndpoint(),
    val inventory: RefreshedEndpoint = RefreshedEndpoint(),
    val evaluatedAt: Instant? = null,
    val refreshing: Boolean = false,
) {
    val observations: FeasibilityObservations? get() = if (usage.attempt == null && inventory.attempt == null) null
        else FeasibilityObservations(usage.observation(ReadOperation.USAGE), inventory.observation(ReadOperation.RESET_INVENTORY))

    fun reset(window: UsageWindow, zone: ZoneId, locale: Locale): PresentedTime =
        TimePresentation.presentReset(window.reset, usage.success?.observedAt, evaluatedAt, zone, locale, usage.stale)
}

/**
 * Subordinate scheduler on ConnectionController's lane/scope, never a session owner.
 * Authenticated reads and generation admission remain the owner's responsibility.
 * A fresh restored session is dormant until explicit foreground or enrolled background admission.
 */
internal class UsageRefresh(
    private val scope: CoroutineScope,
    private val clock: TransportClock,
    private val read: suspend (Boolean, Boolean, (EndpointObservation) -> Unit, (Long) -> Unit) -> RefreshReadCompletion?,
    private val changed: (UsageRefreshState) -> Unit,
) {
    var state = UsageRefreshState()
        private set
    private val observers = RefreshLeases()
    private var lifecycleManaged = false
    private var activated = false
    private var epoch = 0L
    private var flight: UsageRefreshFlight? = null
    private var poll: Job? = null
    private var ticks: Job? = null
    private var pending = false
    private var forceSession = false
    private var explicitRead = false
    private var pendingSelection = false
    private var dashboardPoll: RefreshAuthority? = null
    private var dashboardSelection: RefreshAuthority? = null
    private data class DashboardRead(val authority: RefreshAuthority, val explicit: Boolean, val forceSession: Boolean)
    private var dashboardResume: DashboardRead? = null
    private var nextPollMillis = 0L
    private var notBeforeMillis = 0L
    private val visible get() = observers.active
    private val hasPending get() = pending || dashboardSelection != null || dashboardResume != null
    private val hasPendingSelection get() = pendingSelection || dashboardSelection != null
    private val eligible get() = !lifecycleManaged || visible
    internal val foregroundEligible get() = eligible
    internal val hasForegroundObservers get() = visible
    /** Current-flight network waiters, not process-owned recording interests. */
    internal val backgroundInterests get() = flight?.background ?: 0
    internal val deferredUntilMillis get() = notBeforeMillis.takeIf { clock.now().monotonicMillis < it }

    /** Both endpoints must be recent; failures and clock rollback never masquerade as freshness. */
    internal fun recentSuccess(ageMillis: Long): Boolean {
        if (state.refreshing || ageMillis <= 0) return false
        val now = clock.now().monotonicMillis
        return listOf(state.usage, state.inventory).all { endpoint ->
            endpoint.recentSuccess(now, ageMillis, failed = endpoint.attempt?.error != null)
        }
    }

    fun foreground(observer: Any, foreground: Boolean, refreshOnGain: Boolean = true,
        lifetime: Job? = null, authority: RefreshAuthority? = null) {
        lifecycleManaged = true
        if (foreground && observers.acquire(observer, lifetime)) {
            if (authority == null) gainForeground(refreshOnGain, null)
            else authority.admit { gainForeground(refreshOnGain, authority) }
        } else if (!foreground && observers.release(observer) == true) {
            stopForeground()
        }
    }

    private fun gainForeground(refreshOnGain: Boolean, authority: RefreshAuthority?) {
        if (refreshSlot(flight?.job) == RefreshSlot.JOIN) flight?.foreground = true
        if (!activated) return
        reevaluate()
        if (ticks == null) startTicks()
        if (refreshOnGain) request(authority = authority)
    }

    private fun stopForeground() {
        poll?.cancel(); poll = null
        ticks?.cancel(); ticks = null
        flight?.let { it.foreground = false; cancelUnobserved(it) }
    }

    /** Rebind recurring opportunities, never queued dashboard tickets. Keep the existing poll floor. */
    fun bindDashboardPoll(authority: RefreshAuthority) {
        dashboardPoll = authority
        schedule()
    }

    fun deselect() {
        if (pendingSelection) { pendingSelection = false; pending = false }
        dashboardSelection = null
        dashboardResume = null
        if (!visible) stopForeground()
    }

    /** Duplicate triggers during a healthy flight are consumed, not queued as another read. */
    fun request(refreshSession: Boolean = false, explicit: Boolean = false, selection: Boolean = false,
        authority: RefreshAuthority? = null) {
        if (authority == null) admitRequest(refreshSession, explicit, selection, null)
        else authority.admit { admitRequest(refreshSession, explicit, selection, authority) }
    }

    private fun admitRequest(refreshSession: Boolean, explicit: Boolean, selection: Boolean, authority: RefreshAuthority?) {
        activated = true
        if (visible && ticks == null) startTicks()
        if (refreshSlot(flight?.job) == RefreshSlot.JOIN) { flight?.foreground = eligible; return }
        if (authority == null) {
            pending = true
            pendingSelection = pendingSelection || selection
            forceSession = forceSession || refreshSession
            explicitRead = explicitRead || explicit
        } else if (selection) dashboardSelection = authority
        else queueResume(DashboardRead(authority, explicit, refreshSession))
        drain()
    }

    private fun queueResume(read: DashboardRead) {
        val previous = dashboardResume
        dashboardResume = read
        // An automatic wake must not downgrade a still-current deferred manual read.
        previous?.authority?.admit {
            dashboardResume = read.copy(explicit = read.explicit || previous.explicit,
                forceSession = read.forceSession || previous.forceSession)
        }
    }

    private fun drain() {
        if (!hasPending || (!eligible && !hasPendingSelection) || refreshSlot(flight?.job) != RefreshSlot.START) return
        dashboardSelection?.let { authority ->
            if (authority.admit { drainReady(dashboardExplicit = true) }) return
            dashboardSelection = null
        }
        if (eligible) dashboardResume?.let { (authority, explicit) ->
            if (authority.admit { drainReady(dashboardExplicit = explicit) }) return
            dashboardResume = null
        }
        if (pending && (eligible || pendingSelection)) drainReady(dashboardExplicit = false)
    }

    private fun drainReady(dashboardExplicit: Boolean) {
        if (clock.now().monotonicMillis < notBeforeMillis) {
            // A pending explicit/resume read wakes at the boundary, not an older poll floor.
            poll?.cancel(); poll = null
            schedule(); return
        }
        val force = forceSession || (eligible && dashboardResume?.let {
            it.forceSession && it.authority.admit {}
        } == true)
        forceSession = false
        val explicit = (explicitRead || dashboardExplicit).also { explicitRead = false }
        pending = false
        pendingSelection = false
        dashboardSelection = null
        dashboardResume = null
        startFlight(force, explicit, foreground = true)
    }

    /** One bounded trigger; never activates foreground ticks, polling or explicit auth retry. */
    fun retainBackgroundFlight(): UsageRefreshFlight? = flight?.takeIf { refreshSlot(it.job) == RefreshSlot.JOIN }
        ?.also { it.background++ }

    fun background(): UsageRefreshFlight? {
        retainBackgroundFlight()?.let { return it }
        if (refreshSlot(flight?.job) != RefreshSlot.START) return null
        if (deferredUntilMillis != null) return null
        return startFlight(false, false, foreground = visible).also { it.background++ }
    }

    fun releaseBackground(current: UsageRefreshFlight) {
        check(current.background > 0)
        current.background--
        cancelUnobserved(current)
    }

    private fun cancelUnobserved(current: UsageRefreshFlight) {
        if (!current.foreground && current.background == 0) current.job.cancel()
    }

    private fun startFlight(force: Boolean, explicit: Boolean, foreground: Boolean): UsageRefreshFlight {
        val owner = epoch
        val current = UsageRefreshFlight(foreground)
        nextPollMillis = saturatedAdd(clock.now().monotonicMillis, POLL_MILLIS)
        poll?.cancel(); poll = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = read(force, explicit, { observation ->
                currentCoroutineContextCheck(owner)
                accept(observation)
            }, { at ->
                currentCoroutineContextCheck(owner)
                notBeforeMillis = maxOf(notBeforeMillis, at)
            })
            current.result.complete(result)
        }
        current.job = job
        flight = current
        // Completion also runs for cancellation before the coroutine body ever entered.
        job.invokeOnCompletion { current.result.complete(null); scope.launch { finished(current, owner) } }
        update(state.copy(refreshing = true))
        job.start()
        return current
    }

    private fun finished(current: UsageRefreshFlight, owner: Long) {
        if (flight !== current) return
        flight = null
        if (epoch == owner) update(state.copy(refreshing = false))
        drain()
        schedule()
    }

    private fun currentCoroutineContextCheck(owner: Long) {
        if (owner != epoch || flight?.job?.isActive != true) throw CancellationException()
    }

    private fun accept(observation: EndpointObservation) {
        val now = clock.now()
        observation.notBeforeMillis?.let { notBeforeMillis = maxOf(notBeforeMillis, it) }
        val previous = if (observation.operation == ReadOperation.USAGE) state.usage else state.inventory
        val endpoint = if (observation.error == null) previous.succeeded(observation, observation, now.monotonicMillis)
            else previous.failed(observation)
        update(if (observation.operation == ReadOperation.USAGE) state.copy(usage = endpoint, evaluatedAt = now.wall)
            else state.copy(inventory = endpoint, evaluatedAt = now.wall))
    }

    private fun schedule() {
        if (!activated || (!eligible && !hasPendingSelection) || (!visible && !hasPending) || flight != null || poll != null) return
        // A rejected ticket must not spin an already-due poll on an obsolete display.
        if (!hasPending && dashboardPoll?.admit {} == false) return
        val at = maxOf(if (hasPending) 0L else nextPollMillis, notBeforeMillis)
        poll = scope.launch {
            delay((at - clock.now().monotonicMillis).coerceAtLeast(0))
            poll = null
            if (hasPending) {
                drain()
                schedule()
            } else {
                pollDue()
            }
        }
    }

    private fun pollDue() {
        if (!visible) return
        // The timer may have been armed for a ticket rather than the recurring poll floor.
        if (clock.now().monotonicMillis < maxOf(nextPollMillis, notBeforeMillis)) schedule()
        // Recheck at admission after the timer's dispatch, not just when arming it.
        else request(authority = dashboardPoll)
    }

    private fun startTicks() {
        ticks = scope.launch {
            while (true) { delay(TICK_MILLIS); reevaluate() }
        }
    }

    private fun reevaluate() {
        val now = clock.now()
        update(state.copy(usage = state.usage.copy(stale = state.usage.isStaleAt(now.monotonicMillis)),
            inventory = state.inventory.copy(stale = state.inventory.isStaleAt(now.monotonicMillis)), evaluatedAt = now.wall))
    }

    private fun update(next: UsageRefreshState) { state = next; changed(next) }

    /** Synchronous invalidation, before any successor can be adopted on the owner lane. */
    fun reset() {
        epoch++
        activated = false
        pending = false
        forceSession = false
        explicitRead = false
        pendingSelection = false
        dashboardSelection = null
        dashboardResume = null
        notBeforeMillis = 0
        nextPollMillis = 0
        ticks?.cancel(); ticks = null
        poll?.cancel(); poll = null
        flight?.job?.cancel()
        update(UsageRefreshState(evaluatedAt = clock.now().wall))
    }

    fun close() {
        reset()
        ticks?.cancel(); ticks = null
        observers.clear()
    }

    internal companion object {
        const val POLL_MILLIS = 60_000L
        const val STALE_MILLIS = 900_000L
        const val TICK_MILLIS = 1_000L
    }
}
