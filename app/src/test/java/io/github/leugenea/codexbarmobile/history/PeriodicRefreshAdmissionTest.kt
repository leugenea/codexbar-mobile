package io.github.leugenea.codexbarmobile.history

import io.github.leugenea.codexbarmobile.*
import io.github.leugenea.codexbarmobile.auth.SyntheticAuth
import io.github.leugenea.codexbarmobile.transport.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/** Real owner lane and flights; virtual time is NOT OS scheduling evidence. */
@OptIn(ExperimentalCoroutinesApi::class)
class PeriodicRefreshAdmissionTest {
    @Test fun dormantRestoreAndForegroundObservationNeverEnrollUntilExplicitActivation() = runTest {
        val enrolled = mutableListOf<BackgroundRefreshTarget>()
        val f = RecordingFixture(this, enrollment = { enrolled += it })
        try {
            f.settle(); f.visible(true)
            assertTrue(enrolled.isEmpty()); assertTrue(f.gets.isEmpty())
            val expected = f.target()
            f.owner.requestSelectedUsage(enroll = true, authority = RefreshAuthority(f.owner) { true })
            f.settle(); f.read()
            assertEquals(listOf(expected, expected), enrolled)
            f.owner.cancel(); f.settle()
            assertEquals(listOf(expected, expected), enrolled)
        } finally { f.finish() }
    }

    @Test fun successfulInteractiveLoginEnrollsOnlyItsNewActiveLifetime() = runTest {
        val enrolled = mutableListOf<BackgroundRefreshTarget>()
        val f = RecordingFixture(this, enrollment = { enrolled += it })
        try {
            f.settle(); f.owner.signOut(); f.settle()
            f.visible(true); f.owner.connect(); f.settle()
            assertEquals(ConnectionPhase.AUTHENTICATING, f.owner.state.value.phase)
            advanceTimeBy(5_000); runCurrent()
            withTimeout(30_000) { f.owner.state.first { it.phase == ConnectionPhase.OBSERVED && !it.refresh.refreshing } }
            assertEquals(ConnectionPhase.OBSERVED, f.owner.state.value.phase)
            assertEquals(listOf(f.target()), enrolled)
            assertEquals(2, f.gets.size)
        } finally { f.finish() }
    }

    @Test fun deferredCodexSelectionChecksItsExactAuthorityAgainAtDrain() = runTest {
        val attempts = mutableListOf<Boolean>()
        val clock = TransportClock { TransportTime(java.time.Instant.EPOCH, testScheduler.currentTime) }
        val monitor = Any()
        var epoch = Any()
        fun ticket(): RefreshAuthority {
            val expected = epoch
            return RefreshAuthority(monitor) { epoch === expected }
        }
        val scheduler = UsageRefresh(backgroundScope, clock, { _, explicit, _, defer ->
            attempts += explicit
            if (attempts.size == 1) defer(120_000L)
            null
        }, {})
        try {
            val observer = Any()
            scheduler.foreground(observer, true)
            scheduler.foreground(observer, false)
            scheduler.request(selection = true, explicit = true, authority = ticket())
            runCurrent()
            assertEquals("Initial explicit selection admits while stopped", listOf(true), attempts)
            scheduler.request(selection = true, explicit = true, authority = ticket())
            assertEquals("Retry-After holds the second selection", 120_000L, scheduler.deferredUntilMillis)
            synchronized(monitor) { epoch = Any() }
            advanceTimeBy(120_000L); runCurrent()
            assertEquals("A replaced epoch cannot admit at the retry boundary", listOf(true), attempts)
            assertFalse(scheduler.state.refreshing)
            scheduler.request(selection = true, explicit = true, authority = ticket())
            runCurrent()
            assertEquals("The new epoch is eligible at the same clock time", listOf(true, true), attempts)
        } finally { scheduler.close() }
    }

    @Test fun staleDeferredTicketCannotFallThroughToDuePollWithOldLiveLease() = runTest {
        val attempts = mutableListOf<Pair<Long, Boolean>>()
        val forced = mutableListOf<Boolean>()
        val clock = TransportClock { TransportTime(java.time.Instant.EPOCH, testScheduler.currentTime) }
        val monitor = Any()
        var epoch = Any()
        val lease = Job()
        fun ticket(): RefreshAuthority {
            val expected = epoch
            return RefreshAuthority(monitor) { epoch === expected }
        }
        val retryAt = 2 * UsageRefresh.POLL_MILLIS
        val scheduler = UsageRefresh(backgroundScope, clock, { force, explicit, _, defer ->
            attempts += clock.now().monotonicMillis to explicit
            forced += force
            if (attempts.size == 1) defer(retryAt)
            null
        }, {})
        try {
            val old = ticket()
            scheduler.bindDashboardPoll(old)
            scheduler.foreground(Any(), true, lifetime = lease, authority = old)
            scheduler.request(selection = true, explicit = true, authority = old)
            runCurrent()
            scheduler.request(selection = true, explicit = true, authority = old)
            scheduler.request(refreshSession = true, explicit = true, authority = old)
            assertEquals("Second picker deferred past the ordinary poll floor; attempts=$attempts", retryAt,
                scheduler.deferredUntilMillis)
            advanceTimeBy(retryAt) // Reach the deadline without dispatching its timer.
            synchronized(monitor) { epoch = Any() }
            runCurrent() // Watcher has not withdrawn the old controller's lease.
            assertTrue("Old controller still has its local lease; attempts=$attempts", scheduler.hasForegroundObservers)
            assertEquals("Neither the stale picker nor the due old poll may start", listOf(0L to true), attempts)
            assertFalse("No old flight reserved; attempts=$attempts", scheduler.state.refreshing)

            // A new display epoch is a recurring opportunity, not a replay of the explicit ticket.
            scheduler.bindDashboardPoll(ticket())
            runCurrent()
            assertEquals("Current epoch may poll immediately without replaying the picker",
                listOf(0L to true, retryAt to false), attempts)
            advanceTimeBy(UsageRefresh.POLL_MILLIS)
            // Invalidate an ordinary armed timer, with no pending ticket this time.
            synchronized(monitor) { epoch = Any() }
            runCurrent()
            assertEquals("An ordinary dispatched timer must also revalidate its epoch",
                listOf(0L to true, retryAt to false), attempts)
            scheduler.bindDashboardPoll(ticket())
            runCurrent()
            assertEquals("Current display can poll again at the unchanged floor",
                listOf(0L to true, retryAt to false, retryAt + UsageRefresh.POLL_MILLIS to false), attempts)
            assertEquals("Rejected manual ticket cannot lend its force bit to recurring polls", listOf(false, false, false), forced)
            scheduler.request(refreshSession = true, explicit = true, authority = ticket())
            runCurrent()
            assertEquals("A current manual ticket still forces a session refresh", listOf(false, false, false, true), forced)
        } finally { lease.cancel(); scheduler.close() }
    }

    @Test fun periodicRecentSuccessSkipsBothEndpointsAndExactFifteenMinuteBoundaryRuns() = runTest { fixture {
        val expected = target()
        assertTrue(periodic(expected) is BackgroundRefreshOutcome.Completed)
        assertEquals(2, gets.size)
        advance(899_999)
        assertEquals(BackgroundRefreshOutcome.Rejected(BackgroundRefreshRejection.RECENT_SUCCESS), periodic(expected))
        assertEquals(2, gets.size)
        advance(1)
        assertTrue(periodic(expected) is BackgroundRefreshOutcome.Completed)
        assertEquals(4, gets.size); assertEquals(2, points().size)
    } }

    @Test fun failedOrPartialEndpointDoesNotBecomeARecentSuccessfulCycle() = runTest { fixture {
        val expected = target()
        inventory = SyntheticAuth.response("{}", 403)
        assertTrue(periodic(expected) is BackgroundRefreshOutcome.Completed)
        inventory = SyntheticAuth.response("""{"available_count":0,"credits":[]}""")
        assertTrue(periodic(expected) is BackgroundRefreshOutcome.Completed)
        assertEquals(4, gets.size)
        assertEquals(2, points().size)
    } }

    @Test fun periodicManualOverlapInBothOrdersStillJoinsActualFlightOnce() = runTest {
        for (backgroundFirst in listOf(true, false)) fixture {
            val expected = target(); visible(true); heldPath = ReadOperation.USAGE.path
            if (!backgroundFirst) read()
            val pending = test.backgroundScope.async { periodic(expected) }; settle()
            assertEquals(1, owner.backgroundRefreshInterests())
            if (backgroundFirst) read()
            assertEquals(1, gets.size)
            gets.single().reply(usage); settle()
            assertTrue((pending.await() as BackgroundRefreshOutcome.Completed).history is HistoryRecordingOutcome.Stored)
            assertEquals(2, gets.size); assertEquals(1, points().size)
        }
    }

    @Test fun periodicRateLimitAndErrorsRemainBoundedWithoutHiddenPeriodicRetries() = runTest { fixture {
        val expected = target()
        usage = SyntheticAuth.response("{}", 429, RetryAfter.NotBefore(120_000))
        val pending = test.backgroundScope.async { periodic(expected) }; settle(); advance(30_000)
        assertTrue(pending.await() is BackgroundRefreshOutcome.Completed)
        assertEquals(BackgroundRefreshOutcome.Rejected(BackgroundRefreshRejection.DEFERRED, 120_000), periodic(expected))
        val count = gets.size
        advance(900_000)
        assertEquals(count, gets.size)
        usage = SyntheticAuth.response("{}", 403)
        assertTrue(periodic(expected) is BackgroundRefreshOutcome.Completed)
        assertEquals(count + 2, gets.size)
        advance(900_000); assertEquals(count + 2, gets.size)
    } }

    @Test fun staleLifetimeIsRejectedBeforeRecentSuccessAndTerminalAuthRevokesRefreshAuthority() = runTest {
        val f = RecordingFixture(this)
        try {
            f.settle(); f.read()
            val wrong = BackgroundRefreshTarget(HistoryPartition(UUID.randomUUID()))
            assertEquals(BackgroundRefreshOutcome.Rejected(BackgroundRefreshRejection.STALE_LIFETIME), f.periodic(wrong))
            assertEquals(2, f.gets.size)
            f.usage = SyntheticAuth.response("{}", 401)
            val normal = f.fake.respond
            f.fake.respond = { call -> if (call.request.url.encodedPath == "/oauth/token")
                call.reply(SyntheticAuth.response("""{"error":"invalid_grant"}""", 400)) else normal(call) }
            f.advance(900_000)
            val expected = f.target()
            assertTrue(f.periodic(expected) is BackgroundRefreshOutcome.Rejected)
            f.settle()
            assertEquals(ConnectionPhase.REAUTH_REQUIRED, f.owner.state.value.phase)
            val count = f.gets.size
            assertEquals(BackgroundRefreshOutcome.Rejected(BackgroundRefreshRejection.STALE_LIFETIME), f.periodic(expected))
            assertEquals(count, f.gets.size)
        } finally { f.finish() }
    }

    private suspend fun RecordingFixture.target() = requireNotNull(owner.backgroundRefreshTarget())
    private suspend fun RecordingFixture.periodic(target: BackgroundRefreshTarget) =
        owner.refreshInBackground(target, minimumSuccessAgeMillis = 900_000)
    private suspend fun TestScope.fixture(block: suspend RecordingFixture.() -> Unit) {
        val f = RecordingFixture(this)
        try { f.settle(); f.block() } finally { f.finish() }
    }
}
