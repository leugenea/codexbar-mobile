package io.github.leugenea.codexbarmobile

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.google.common.util.concurrent.ListenableFuture
import io.github.leugenea.codexbarmobile.account.*
import io.github.leugenea.codexbarmobile.ollama.*
import io.github.leugenea.codexbarmobile.transport.RetryAfter
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Actual WorkManager builder/worker ingress with synthetic transport and native Keystore/SQLite. */
@RunWith(AndroidJUnit4::class)
class PeriodicOllamaRefreshTest {
    private val f = AccountSelectionFixture()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val manager get() = WorkManager.getInstance(app)
    private val periodic get() = PeriodicOllamaRefresh(manager)
    private val requests = CopyOnWriteArrayList<String>()
    @Volatile private var reply: OllamaBalanceResult = available
    @Volatile private var hold: Held? = null

    @Before fun prepare() {
        f.prepare(entries = 0)
        f.enrollOllama = periodic::enroll
        f.cancelOllamaEnrollment = periodic::cancel
        f.ollamaRead = { token ->
            val bytes = token.copyBytes()
            val key = try { bytes.toString(Charsets.US_ASCII) } finally { bytes.fill(0) }
            requests += key
            val held = hold
            if (held == null) reply else {
                held.entered.complete(Unit)
                try { held.release.await() } catch (cancelled: CancellationException) {
                    held.cancelled.complete(Unit)
                    held.drainGate?.let { withContext(NonCancellable) { it.await() } }
                    throw cancelled
                }
            }
        }
        f.start()
        f.installActivity()
    }

    @After fun cleanup() {
        hold?.release?.complete(available)
        try { f.cleanup() } finally {
            f.receipt("clear synthetic Ollama work") {
                manager.cancelAllWorkByTag(PeriodicOllamaRefresh.TAG).await()
            }
        }
    }

    @Test fun upgradeEnrollsSavedAccountsAndColdWorkerSettlesOnlyNonselectedHistory() {
        // Pre-feature v6 rows and keys: no admission through the new Add or WorkManager path.
        val first = seed("Synthetic first", FIRST)
        val peer = seed("Synthetic peer", SECOND)
        assertEquals(peer.id, f.catalog.snapshot().selected)
        assertTrue(unique(first).isEmpty())
        reply = OllamaBalanceResult.Unavailable
        val observer = f.observer()
        f.stop(observer)
        val work = active(first)
        val peerWork = active(peer)
        assertEquals(PeriodicOllamaRefreshWorker::class.java.name, work.workerClassName)
        assertEquals(900_000L, work.periodicityInfo!!.repeatIntervalMillis)
        assertEquals(900_000L, work.initialDelayMillis)
        assertEquals(NetworkType.CONNECTED, work.constraints.requiredNetworkType)
        assertTrue(work.constraints.requiresBatteryNotLow())
        assertFalse(work.constraints.requiresCharging())
        assertFalse(work.constraints.requiresDeviceIdle())
        val request = PeriodicOllamaRefresh.request(first.id)
        assertEquals("periodic-ollama-refresh:${first.id}", PeriodicOllamaRefresh.name(first.id))
        assertEquals(setOf("periodic-ollama-refresh", PeriodicOllamaRefreshWorker::class.java.name), request.tags)
        assertEquals(request.tags, work.tags)
        assertEquals(mapOf("credential-lifetime" to first.id.toString()),
            TestListenableWorkerBuilder.from(app, request).build().inputData.keyValueMap)
        assertEquals("Only the selected account starts during upgrade enrollment", listOf(SECOND), requests.toList())
        requests.clear()
        reply = available
        val constructed = CopyOnWriteArrayList<UUID>()
        f.decorateCredential = { slot, store -> store.also { constructed += slot } }
        reopen()
        f.aTransport.advance(900_000)
        run(first, work.id)
        assertEquals(listOf(FIRST), requests.toList())
        assertTrue(constructed.isEmpty())
        assertEquals(peer.id, f.catalog.snapshot().selected)
        assertEquals(work.id, active(first).id)
        assertEquals(peerWork.id, active(peer).id)
        assertEquals(OllamaHistoryWrite.STORED, f.owner.ollamaUsage.value[first]?.read?.success?.historyWrite)
        reopen()
        assertTrue(f.owner.ollamaUsage.value.isEmpty())
        val observation = history(first).single()
        assertEquals(f.aTransport.clock.now().wall, observation.observedAt)
        assertEquals(BigDecimal("62.5"), (observation.balance as OllamaBalance.Legacy).session!!.remainingPercent)
        assertTrue(history(peer).isEmpty())
        assertEquals(listOf(FIRST), requests.toList())
    }

    @Test fun retryAfterFencesOnlyThatBackgroundLifetimeAndUnauthorizedSurvivesReopen() {
        val first = add("Synthetic first", FIRST)
        val peer = add("Synthetic peer", SECOND)
        val work = active(first)
        val peerWork = active(peer)
        requests.clear()
        reply = OllamaBalanceResult.RateLimited(RetryAfter.NotBefore(3_600_000))
        run(first, work.id)
        reply = available
        f.aTransport.advance(900_000)
        run(first, work.id)
        run(peer, peerWork.id)
        assertEquals(listOf(FIRST, SECOND), requests.toList())
        assertTrue(history(first).isEmpty())
        assertEquals(1, history(peer).size)
        f.receipt("select rate-limited key with no observer") { assertTrue(f.owner.select(first.id)) }
        f.stop(f.observer())
        assertEquals("Automatic START obeys the existing Retry-After", listOf(FIRST, SECOND), requests.toList())
        // Manual reads don't impersonate another background period or obey its gate.
        f.receipt("manual remains available under Retry-After") {
            assertTrue(f.owner.select(first.id))
            f.owner.refreshOllama(requireNotNull(f.owner.dashboard().value))
        }
        assertEquals(1, history(first).size)
        run(first, work.id)
        assertEquals(listOf(FIRST, SECOND, FIRST), requests.toList())
        f.aTransport.advance(2_700_000)
        reply = OllamaBalanceResult.Unauthorized
        run(first, work.id)
        assertTrue(f.catalog.entry(first.id)!!.ollamaBackgroundPaused)
        assertNotNull(keySlot(first).read())
        assertEquals(1, history(first).size)
        reopen()
        reply = available
        f.stop(f.observer())
        run(first, work.id)
        assertEquals(listOf(FIRST, SECOND, FIRST, FIRST), requests.toList())
        assertEquals(first.id, f.catalog.snapshot().selected)
        assertEquals(work.id, active(first).id)
        assertTrue(f.receipt("remove only the paused lifetime") { f.owner.removeHistoryFree(first) })
        awaitCancelled(work.id)
        assertNull(keySlot(first).read())
        val successor = add("Synthetic first", FIRST)
        assertNotEquals(first, successor)
        run(successor, active(successor).id)
        assertEquals(1, history(successor).size)
        run(first, work.id) // delayed old ingress cannot sample its successor
        assertEquals(1, history(successor).size)
        assertEquals(listOf(FIRST, SECOND, FIRST, FIRST, FIRST, FIRST), requests.toList())
        assertEquals(peerWork.id, active(peer).id)
    }

    @Test fun foregroundReturnUsesTheExactMonotonicFreshnessBoundary() {
        val first = add("Synthetic first", FIRST)
        val work = active(first)
        val original = f.owner.ollamaUsage.value[first]?.read?.success
        f.stop(f.observer())
        f.aTransport.advance(UsageRefresh.STALE_MILLIS - 1L)
        f.stop(f.observer())
        assertSame("Fresh START preserves the live observation", original, f.owner.ollamaUsage.value[first]?.read?.success)
        assertEquals("Fresh START does not issue another GET", listOf(FIRST), requests.toList())
        assertTrue("Add verification never samples", history(first).isEmpty())

        f.aTransport.advance(1L)
        val stale = f.observer()
        val overlap = f.observer()
        try {
            assertEquals("Exactly one read at the staleness boundary", listOf(FIRST, FIRST), requests.toList())
            assertEquals(first.id, f.catalog.snapshot().selected)
            assertEquals(f.aTransport.clock.now().wall, history(first).single().observedAt)
            assertEquals(work.id, active(first).id)
        } finally { f.stop(overlap); f.stop(stale) }
    }

    @Test fun supersededASelectionCannotReadAfterAbaEvenWhenNewAReadFailed() {
        val first = add("Synthetic first", FIRST)
        val peer = add("Synthetic peer", SECOND)
        val committed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val arm = AtomicBoolean(true)
        f.afterSelectionCommit = { id ->
            if (id == first.id && arm.compareAndSet(true, false)) {
                committed.complete(Unit)
                release.await()
            }
        }
        reopen()
        f.receipt("populate only B live state through worker") { f.owner.refreshOllamaInBackground(peer.id) }
        assertEquals(listOf(FIRST, SECOND, SECOND), requests.toList())
        requests.clear()
        reply = OllamaBalanceResult.HttpFailure(503)
        val observer = f.observer()
        f.receipt("superseded A commit, passive watcher, B and current A") {
            coroutineScope {
                val old = async { f.owner.select(first.id) }
                try {
                    committed.await()
                    while (f.owner.dashboard().value?.id != first.id) yield()
                    assertEquals("Watcher must not activate A", emptyList<String>(), requests.toList())
                    assertTrue(f.owner.select(peer.id))
                    assertTrue(f.owner.select(first.id))
                    assertEquals("Only the checked deliberate A selection reads", listOf(FIRST), requests.toList())
                    assertNotNull("A remains eligible for a real subsequent opportunity", f.owner.ollamaUsage.value[first]?.read?.attempt)
                    release.complete(Unit)
                    assertTrue(old.await())
                    assertEquals("Old A epoch must not issue a second GET", listOf(FIRST), requests.toList())
                    assertEquals(first.id, f.catalog.snapshot().selected)
                    assertEquals(first.id, f.owner.dashboard().value?.id)
                } finally { release.complete(Unit); withContext(NonCancellable) { observer.stop() } }
            }
        }
        assertTrue(history(first).isEmpty())
        assertEquals(1, history(peer).size)
    }

    @Test fun oldManualCannotReadAfterConflatedAbaDuringProtectedKeyLookup() {
        val first = add("Synthetic first", FIRST)
        val peer = add("Synthetic peer", SECOND)
        val gate = f.gate()
        val holdFirstKeyRead = AtomicBoolean(true)
        f.ollamaKeyRead = { slot ->
            slot.read().also { if (holdFirstKeyRead.compareAndSet(true, false)) gate.pause("old A manual key lookup") }
        }
        reopen()
        assertTrue(f.catalog.select(first.id))
        val dashboard = f.owner.dashboard()
        f.await("initial A projection carries its durable epoch") {
            dashboard.value?.let { it.id == first.id && it.epoch === f.catalog.selectionEpoch.value } == true
        }
        val old = requireNotNull(dashboard.value)
        val before = requests.toList()
        assertEquals(listOf(FIRST, SECOND), before)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manual = scope.async { f.owner.refreshOllama(old) }
            gate.await("old A manual passed preflight and reached protected key lookup")
            // Both writes run off the owner lane, which is still held in the synchronous lookup.
            assertTrue(f.catalog.select(peer.id))
            val peerEpoch = f.catalog.selectionEpoch.value
            assertTrue(f.catalog.select(first.id))
            val currentEpoch = f.catalog.selectionEpoch.value
            assertNotSame(old.epoch, peerEpoch)
            assertNotSame(peerEpoch, currentEpoch)
            assertNotSame(old.epoch, currentEpoch)
            assertSame("Watcher cannot replace old A before the lookup releases", old, dashboard.value)
            gate.release()
            f.receipt("old A manual completes without a GET, requests=$requests") { manual.await() }
            assertEquals("Old A cannot send a GET after A returns", before, requests.toList())
            assertTrue("Old A cannot append", history(first).isEmpty())
            f.await("watcher publishes new A even though selected ID returned to A") {
                dashboard.value?.let { it !== old && it.id == first.id && it.epoch === currentEpoch } == true
            }
            f.receipt("new A manual reads at the current epoch") {
                f.owner.refreshOllama(requireNotNull(dashboard.value))
            }
            assertEquals(before + FIRST, requests.toList())
            assertEquals(1, history(first).size)
            assertTrue(history(peer).isEmpty())
        } finally { gate.release(); scope.cancel() }
    }

    @Test fun aStoppedLifecycleCannotEnqueueAfterAProtectedKeyLookup() {
        val first = add("Synthetic first", FIRST)
        val gate = f.gate()
        f.ollamaKeyRead = { slot -> slot.read().also { gate.pause("selected protected key read") } }
        // Avoid the independent first-registration upgrade scan calling the held key reader.
        f.enrollOllama = null
        reopen()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val registration = scope.launch { f.owner.registerForeground(coroutineContext.job) }
            gate.await("admission reached the protected key before STOP")
            registration.cancel()
            gate.release()
            f.receipt("cancelled registration released its token after STOP") { registration.join() }
            assertEquals("No automatic request escaped STOP", listOf(FIRST), requests.toList())
            assertTrue(history(first).isEmpty())
            f.stop(f.observer())
            assertEquals("A subsequent START can read the same account", listOf(FIRST, FIRST), requests.toList())
            assertEquals(1, history(first).size)
        } finally { gate.release(); scope.cancel() }
    }

    @Test fun workerFirstIsRetainedByForegroundAfterItsWaiterAndOneObserverStop() {
        val first = add("Synthetic first", FIRST)
        val held = Held().also { hold = it }
        val worker = start(first.id, active(first).id)
        f.receipt("worker-first GET entered") { held.entered.await() }
        val observer = f.observer()
        val overlap = f.observer()
        try {
            assertTrue("worker waiter was running", worker.cancel(true))
            f.receipt("worker detaches without cancelling joined foreground") { awaitInterests(first, false to 0) }
            f.stop(observer)
            assertFalse("Another STARTED observer retains the original GET", held.cancelled.isCompleted)
            assertEquals("Foreground joined the incumbent worker without a second GET", listOf(FIRST, FIRST), requests.toList())
            held.release.complete(available)
            f.receipt("the remaining observer settles the worker-first flight") { awaitInterests(first, null) }
            assertEquals("A foreground observer, not the cancelled worker, retained the append", 1, history(first).size)
        } finally { held.release.complete(available); f.stop(overlap); f.stop(observer) }
    }

    @Test fun foregroundFirstIsRetainedByWorkerAfterStop() {
        val first = add("Synthetic first", FIRST)
        val work = active(first)
        f.aTransport.advance(UsageRefresh.STALE_MILLIS)
        val held = Held().also { hold = it }
        val observer = f.observer()
        try {
            f.receipt("foreground-first GET entered") { held.entered.await() }
            val worker = start(first.id, work.id)
            f.receipt("worker joins foreground GET") { awaitInterests(first, false to 1) }
            f.stop(observer)
            assertFalse("STOP cannot cancel an interested worker's GET", held.cancelled.isCompleted)
            held.release.complete(available)
            assertEquals(ListenableWorker.Result.success(), awaitWorker("worker completion after foreground STOP", worker))
            assertEquals(listOf(FIRST, FIRST), requests.toList())
            assertEquals(1, history(first).size)
        } finally { held.release.complete(available); f.stop(observer) }

        f.aTransport.advance(UsageRefresh.STALE_MILLIS)
        val abandoned = Held().also { hold = it }
        try {
            f.stop(f.observer())
            f.receipt("without a worker the last STOP cancels and drains the GET") {
                abandoned.cancelled.await()
                awaitInterests(first, null)
            }
            assertEquals("The cancelled automatic GET cannot append", 1, history(first).size)
            assertEquals(listOf(FIRST, FIRST, FIRST), requests.toList())
        } finally { abandoned.release.complete(available) }
    }

    @Test fun freshStartCannotJoinOrReplaceAnOllamaFlightStillDrainingAfterStop() {
        val first = add("Synthetic first", FIRST)
        val epoch = f.catalog.selectionEpoch.value
        f.aTransport.advance(UsageRefresh.STALE_MILLIS)
        val drain = CompletableDeferred<Unit>()
        val held = Held(drain).also { hold = it }
        val original = f.observer()
        try {
            f.receipt("original START entered its GET") { held.entered.await() }
            f.stop(original)
            f.receipt("STOP cancelled the incumbent but its drain is held") { held.cancelled.await() }
            val resumed = f.observer()
            try {
                assertEquals("A fresh START cannot replace the draining GET", listOf(FIRST, FIRST), requests.toList())
                assertSame("No selection occurred across STOP and START", epoch, f.catalog.selectionEpoch.value)
                hold = null
                drain.complete(Unit)
                f.receipt("cancelled flight removed without replay of the START") { awaitInterests(first, null) }
                assertEquals(listOf(FIRST, FIRST), requests.toList())
                assertTrue("Only Add has succeeded, and arrival after cancellation cannot sample", history(first).isEmpty())
            } finally { f.stop(resumed) }
        } finally { drain.complete(Unit); held.release.complete(available); f.stop(original) }
        f.stop(f.observer())
        assertEquals("The next START after drain may admit the stale account", listOf(FIRST, FIRST, FIRST), requests.toList())
        assertEquals(1, history(first).size)
    }

    @Test fun workerCancellationKeepsJoinedManualFlightButCancelsSoleInterestWithoutSampling() {
        val first = add("Synthetic first", FIRST)
        val work = active(first)
        requests.clear()
        val shared = Held().also { hold = it }
        val worker = start(first.id, work.id)
        f.receipt("worker first entered transport") { shared.entered.await() }
        f.receipt("manual shares held worker and survives worker stop") {
            coroutineScope {
                val manual = async { f.owner.refreshOllama(requireNotNull(f.owner.dashboard().value)) }
                try {
                    while (f.owner.ollamaReadInterests(first) != (true to 1)) yield()
                    assertTrue(worker.cancel(true))
                    while (f.owner.ollamaReadInterests(first) != (true to 0)) yield()
                    assertFalse(shared.cancelled.isCompleted)
                    assertEquals(listOf(FIRST), requests.toList())
                    shared.release.complete(available)
                    manual.await()
                } finally { shared.release.complete(available) }
            }
        }
        assertEquals(1, history(first).size)
        val sole = Held().also { hold = it }
        val stopped = start(first.id, work.id)
        f.receipt("sole worker entered transport") { sole.entered.await() }
        assertTrue(stopped.cancel(true))
        f.receipt("sole worker cancels transport and clears exact flight") {
            sole.cancelled.await()
            while (f.owner.ollamaReadInterests(first) != null) yield()
        }
        assertEquals(listOf(FIRST, FIRST), requests.toList())
        assertEquals(1, history(first).size)
        assertEquals(work.id, active(first).id)
    }

    @Test fun workerJoinsManualFlightAndSettlesOnceAfterSelectionAndForegroundChange() {
        val first = add("Synthetic first", FIRST)
        val peer = add("Synthetic peer", SECOND)
        val work = active(first)
        f.aTransport.advance(UsageRefresh.STALE_MILLIS)
        requests.clear()
        val held = Held().also { hold = it }
        lateinit var worker: ListenableFuture<ListenableWorker.Result>
        f.receipt("manual opens the exact flight before START or worker") {
            assertTrue(f.owner.select(first.id))
            coroutineScope {
                val manual = async { f.owner.refreshOllama(requireNotNull(f.owner.dashboard().value)) }
                try {
                    held.entered.await()
                    val observer = f.owner.registerForeground()
                    worker = withContext(Dispatchers.IO) { start(first.id, work.id) }
                    awaitInterests(first, true to 1)
                    observer.stop()
                    assertTrue(f.owner.select(peer.id))
                    assertEquals(listOf(FIRST), requests.toList())
                    assertFalse(worker.isDone)
                    held.release.complete(available)
                    manual.await()
                } finally { held.release.complete(available) }
            }
        }
        assertEquals(ListenableWorker.Result.success(), awaitWorker("shared worker completion after selection and STOP", worker))
        assertEquals(1, history(first).size)
        assertTrue(history(peer).isEmpty())
        assertEquals(listOf(FIRST), requests.toList())
    }

    @Test fun manualJoinsAutomaticFlightAndSurvivesItsLastObserverStop() {
        val first = add("Synthetic first", FIRST)
        f.aTransport.advance(UsageRefresh.STALE_MILLIS)
        val held = Held().also { hold = it }
        val observer = f.observer()
        f.receipt("manual joins the held automatic GET and retains it after STOP") {
            coroutineScope {
                try {
                    held.entered.await()
                    val manual = async { f.owner.refreshOllama(requireNotNull(f.owner.dashboard().value)) }
                    awaitInterests(first, true to 0)
                    observer.stop()
                    assertFalse("manual interest retains transport", held.cancelled.isCompleted)
                    held.release.complete(available)
                    manual.await()
                } finally { held.release.complete(available); withContext(NonCancellable) { observer.stop() } }
            }
        }
        assertEquals(listOf(FIRST, FIRST), requests.toList())
        assertEquals(1, history(first).size)
    }

    private suspend fun awaitInterests(address: AccountStorage, expected: Pair<Boolean, Int>?) {
        var observed: Pair<Boolean, Int>? = null
        try { withTimeout(5_000) {
            do { observed = f.owner.ollamaReadInterests(address); yield() } while (observed != expected)
        } } catch (error: TimeoutCancellationException) {
            throw AssertionError("Ollama flight interests: expected=$expected last=$observed requests=$requests", error)
        }
    }

    private fun awaitWorker(step: String, worker: ListenableFuture<ListenableWorker.Result>): ListenableWorker.Result =
        try { worker.get(8, TimeUnit.SECONDS) } catch (error: java.util.concurrent.TimeoutException) {
            throw AssertionError("$step: done=${worker.isDone} requests=$requests Ollama=${f.owner.ollamaUsage.value}", error)
        }

    @Test fun coldWorkerRecoversOnlyItsInterruptedTypedRemovalAndAcknowledgesCancellation() {
        val first = add("Synthetic first", FIRST)
        val peer = add("Synthetic peer", SECOND)
        val work = active(first)
        val peerWork = active(peer)
        run(first, work.id)
        val unexpected = File(OllamaHistoryStore.directory(f.directory, first), "synthetic-obstruction")
        assertTrue(unexpected.mkdir())
        assertFalse(f.receipt("retain work while physical barrier fails") { f.owner.removeHistoryFree(first) })
        assertEquals(work.id, active(first).id)
        assertTrue(unexpected.delete())
        reopen()
        run(first, work.id)
        awaitCancelled(work.id)
        assertNull(keySlot(first).read())
        assertFalse(OllamaHistoryStore.directory(f.directory, first).exists())
        assertNull(f.catalog.entry(first.id))
        assertEquals(peerWork.id, active(peer).id)
        assertNotNull(keySlot(peer).read())
        assertEquals(peer.id, f.catalog.snapshot().selected)
        assertEquals(listOf(FIRST, SECOND, FIRST), requests.toList())
    }

    @Test fun warmStoppedDashboardPublishesWorkerRemovalFallbackWithoutReadingCodex() {
        val codexTransport = NavigationTransport()
        val codex = f.seedAddressed("Fallback", codexTransport)
        val peer = seed("Synthetic peer", SECOND)
        val first = seed("Synthetic selected", FIRST)
        val roots = f.owner.dashboard()
        val held = Held().also { hold = it }
        val observer = f.observer()
        f.receipt("selected automatic GET entered before retirement") { held.entered.await() }
        val fallback = f.runtime(codex)
        f.phase(fallback, ConnectionPhase.RESTORED)
        assertEquals(first.id, roots.value?.id)
        val work = active(first)
        val peerWork = active(peer)

        val history = OllamaHistoryStore.directory(f.directory, first)
        val obstruction = File(history, "synthetic-obstruction")
        assertTrue(obstruction.mkdirs())
        assertFalse(f.receipt("hold the selected account's physical cleanup") { f.owner.removeHistoryFree(first) })
        f.receipt("physical retirement cancels the automatic GET while still STARTED") {
            held.cancelled.await()
            awaitInterests(first, null)
        }
        val pending = f.catalog.snapshot().physicalDeletions.single()
        assertEquals(first.id, pending.entry)
        assertEquals(AccountType.OLLAMA_CLOUD, pending.type)
        assertEquals(first.id, roots.value?.id)
        assertEquals(work.id, active(first).id)

        f.stop(observer)
        assertTrue(obstruction.delete())
        run(first, work.id)
        awaitCancelled(work.id)
        f.await("warm watcher publishes the confirmed Codex fallback") { roots.value?.controller === fallback }
        f.settle(fallback)
        val state = fallback.state.value
        assertEquals(ConnectionPhase.RESTORED, state.phase)
        assertFalse("The watcher must not admit a peer refresh", state.refresh.refreshing)
        assertEquals(codex.storage.id, f.catalog.snapshot().selected)
        assertNull(f.catalog.entry(first.id))
        assertFalse(history.exists())
        assertNull(keySlot(first).read())
        assertEquals(peerWork.id, active(peer).id)
        assertEquals(0L, codexTransport.requests.get())
        assertEquals("Only the selected Ollama START read, no fallback account read", listOf(FIRST), requests.toList())
    }

    @Test fun confirmedRemovalReplaysItsCancellationAfterOwnerLossWithoutNeedingTheWorker() {
        f.cancelOllamaEnrollment = { throw IOException("synthetic scheduler interruption") }
        reopen()
        val first = add("Synthetic first", FIRST)
        val peer = add("Synthetic peer", SECOND)
        val work = active(first)
        val peerWork = active(peer)
        assertTrue(f.receipt("durable removal with failed scheduler operation") { f.owner.removeHistoryFree(first) })
        val pending = f.catalog.snapshot().deletions.single()
        assertEquals(first.id, pending.entry)
        assertEquals(first.id, pending.cancelPartition?.value)
        assertEquals(AccountType.OLLAMA_CLOUD, pending.type)
        assertEquals(work.id, active(first).id)
        assertNull(keySlot(first).read())
        f.cancelOllamaEnrollment = periodic::cancel
        reopen()
        awaitCancelled(work.id)
        assertEquals(peerWork.id, active(peer).id)
        assertEquals(listOf(FIRST, SECOND), requests.toList())
    }

    @Test fun pendingAddCannotEnrollUntilTheExactCommitIsConfirmed() {
        val fail = AtomicBoolean(true)
        val file = CatalogFile(File(f.directory, "account-catalog"))
        reopen(beforeSync = {
            if (fail.get() && file.read().entries.isNotEmpty()) throw IOException("synthetic admission sync failure")
        })
        val pending = f.receipt("hold publication after the Add replacement") {
            f.owner.connectOllama("Synthetic first", requireNotNull(FIRST.toOllamaKey()))
        } as OllamaConnectResult.Pending
        assertTrue(unique(pending.address).isEmpty())
        assertTrue(f.catalog.snapshots.value.entries.isEmpty())
        fail.set(false)
        val differentSlot = pending.address.copy(credentialSlot = UUID(0, 0))
        assertEquals(OllamaConnectResult.StorageFailure, f.receipt("reject a same-ID Add retry for another slot") {
            f.owner.confirmOllamaAddition(differentSlot)
        })
        assertEquals(pending.address, f.owner.pendingOllamaAddition())
        assertTrue(f.catalog.snapshots.value.entries.isEmpty())
        assertEquals(OllamaConnectResult.Added, f.receipt("confirm exact Add") { f.owner.confirmOllamaAddition(pending.address) })
        active(pending.address)
        assertTrue(history(pending.address).isEmpty())
        assertEquals(listOf(FIRST), requests.toList())
    }

    @Test fun addThatFailsBeforeReplacementRejectsAndClearsItsExactReservation() {
        val attempted = AtomicReference<AccountStorage?>()
        val file = CatalogFile(File(f.directory, "account-catalog"))
        reopen(beforeRename = {
            file.read().candidate?.let { address ->
                if (attempted.compareAndSet(null, address)) throw IOException("synthetic Add replacement failure")
            }
        })
        assertEquals(OllamaConnectResult.StorageFailure, f.receipt("reject the unapplied Ollama Add") {
            f.owner.connectOllama("Synthetic first", requireNotNull(FIRST.toOllamaKey()))
        })
        val address = requireNotNull(attempted.get())
        val confirmed = file.read()
        assertNull(confirmed.candidate)
        assertTrue(confirmed.entries.isEmpty())
        assertNull(f.owner.pendingOllamaAddition())
        assertNull(f.owner.ollamaUsage.value[address])
        assertNull(keySlot(address).read())
        assertTrue(unique(address).isEmpty())
        assertEquals(listOf(FIRST), requests.toList())
    }

    @Test fun failedPauseWriteStaysFencedAndRetriesTheFlagWithoutAnotherGet() {
        val first = add("Synthetic first", FIRST)
        val work = active(first)
        val fail = AtomicBoolean(true)
        reopen { if (fail.get()) throw IOException("synthetic catalog replacement failure") }
        reply = OllamaBalanceResult.Unauthorized
        run(first, work.id)
        assertFalse(f.catalog.entry(first.id)!!.ollamaBackgroundPaused)
        reply = available
        run(first, work.id)
        assertEquals(listOf(FIRST, FIRST), requests.toList())
        fail.set(false)
        run(first, work.id)
        assertTrue(f.catalog.entry(first.id)!!.ollamaBackgroundPaused)
        reopen()
        run(first, work.id)
        assertEquals(listOf(FIRST, FIRST), requests.toList())
        assertTrue(history(first).isEmpty())
    }

    @Test fun malformedWorkAndUnavailableKeyCannotReadAndTransientFailuresNeverSample() {
        val first = add("Synthetic first", FIRST)
        val peer = add("Synthetic peer", SECOND)
        val work = active(first)
        val peerWork = active(peer)
        assertEquals(ListenableWorker.Result.failure(), start("not-a-lifetime", work.id).get(8, TimeUnit.SECONDS))
        keySlot(peer).deleteKey()
        run(peer, peerWork.id)
        reply = OllamaBalanceResult.RateLimited(RetryAfter.Missing)
        run(first, work.id)
        reply = OllamaBalanceResult.HttpFailure(503)
        f.aTransport.advance(900_000)
        run(first, work.id)
        val directory = OllamaHistoryStore.directory(f.directory, first)
        assertFalse(directory.exists())
        directory.writeText("unexpected synthetic path")
        reply = available
        f.aTransport.advance(900_000)
        run(first, work.id)
        assertEquals(OllamaHistoryWrite.UNAVAILABLE, f.owner.ollamaUsage.value[first]?.read?.success?.historyWrite)
        assertTrue(directory.delete())
        f.aTransport.advance(900_000)
        run(first, work.id)
        assertEquals(1, history(first).size)
        assertTrue(history(peer).isEmpty())
        assertEquals(listOf(FIRST, SECOND, FIRST, FIRST, FIRST, FIRST), requests.toList())
    }

    private fun seed(name: String, key: String): AccountStorage {
        val address = requireNotNull(f.catalog.reserveAddition(requireNotNull(AccountDisplayName.from(name)), AccountType.OLLAMA_CLOUD))
        assertTrue(keySlot(address).write(requireNotNull(key.toOllamaKey())))
        assertTrue(f.catalog.admitAddition(CatalogEntry(address, null, name, true)))
        return address
    }

    private fun add(name: String, key: String): AccountStorage = f.receipt("durable Ollama Add") {
        assertEquals(OllamaConnectResult.Added, f.owner.connectOllama(name, requireNotNull(key.toOllamaKey())))
        f.catalog.snapshot().entries.single { it.name == name }.storage
    }

    private fun keySlot(address: AccountStorage) = OllamaKeySlot(f.directory, f.context.packageName, address.credentialSlot)
    private fun history(address: AccountStorage) = f.receipt("addressed SQLite readback") {
        (f.owner.readOllamaHistory(address) as OllamaHistoryRead.Ready).observations
    }

    private fun reopen(beforeSync: () -> Unit = {}, beforeRename: () -> Unit = {}) {
        f.receipt("drain prior owner") { f.owner.shutdown() }
        f.catalog = AccountCatalog.open(f.directory, { error("existing catalog") }, beforeRename = beforeRename, beforeDirectorySync = beforeSync)
        f.start()
        f.installActivity()
    }

    private fun unique(address: AccountStorage) = manager.getWorkInfosForUniqueWork(PeriodicOllamaRefresh.name(address.id))
        .get(5, TimeUnit.SECONDS).filterNot { it.state.isFinished }
    private fun active(address: AccountStorage): WorkInfo {
        var work = emptyList<WorkInfo>()
        f.await("enrollment readback") { unique(address).also { work = it }.isNotEmpty() }
        return work.single()
    }
    private fun awaitCancelled(id: UUID) = f.await("ordered cancellation and catalog ACK") {
        val info = manager.getWorkInfoById(id).get(5, TimeUnit.SECONDS)
        info?.state == WorkInfo.State.CANCELLED && f.catalog.snapshot().deletions.none { it.type == AccountType.OLLAMA_CLOUD }
    }

    private fun run(address: AccountStorage, work: UUID) {
        assertEquals(ListenableWorker.Result.success(), start(address.id, work).get(8, TimeUnit.SECONDS))
    }
    private fun start(lifetime: UUID, work: UUID) = start(lifetime.toString(), work)
    private fun start(data: String, work: UUID): ListenableFuture<ListenableWorker.Result> {
        lateinit var future: ListenableFuture<ListenableWorker.Result>
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val input = workDataOf(PeriodicUsageRefresh.LIFETIME to data)
            val builder = TestListenableWorkerBuilder<PeriodicOllamaRefreshWorker>(f.context, input)
            builder.setId(work)
            future = builder.build().startWork()
        }
        return future
    }

    private class Held(val drainGate: CompletableDeferred<Unit>? = null) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<OllamaBalanceResult>()
        val cancelled = CompletableDeferred<Unit>()
    }

    private companion object {
        const val FIRST = "synthetic-periodic-first"
        const val SECOND = "synthetic-periodic-second"
        val available = OllamaBalanceResult.Available(OllamaBalance.Legacy(OllamaBalance.Window(BigDecimal("62.5"), null), null, null))
    }
}
