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
        assertEquals(mapOf(PeriodicUsageRefresh.LIFETIME to first.id.toString()),
            TestListenableWorkerBuilder.from(app, request).build().inputData.keyValueMap)
        assertTrue(requests.isEmpty())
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
        assertEquals(OllamaHistoryWrite.STORED, (f.owner.ollamaUsage.value[first.id] as OllamaUsage.Read).historyWrite)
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
        requests.clear()
        val held = Held().also { hold = it }
        val observer = f.observer()
        lateinit var worker: ListenableFuture<ListenableWorker.Result>
        f.receipt("manual and worker share the same exact flight") {
            assertTrue(f.owner.select(first.id))
            coroutineScope {
                val manual = async { f.owner.refreshOllama(requireNotNull(f.owner.dashboard().value)) }
                try {
                    held.entered.await()
                    worker = withContext(Dispatchers.IO) { start(first.id, work.id) }
                    while (f.owner.ollamaReadInterests(first) != (true to 1)) yield()
                    assertTrue(f.owner.select(peer.id))
                    observer.stop()
                    assertEquals(listOf(FIRST), requests.toList())
                    assertFalse(worker.isDone)
                    held.release.complete(available)
                    manual.await()
                } finally { held.release.complete(available) }
            }
        }
        assertEquals(ListenableWorker.Result.success(), worker.get(8, TimeUnit.SECONDS))
        assertEquals(1, history(first).size)
        assertTrue(history(peer).isEmpty())
        assertEquals(listOf(FIRST), requests.toList())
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
        val observer = f.observer()
        val fallback = f.runtime(codex)
        f.phase(fallback, ConnectionPhase.RESTORED)
        assertEquals(first.id, roots.value?.id)
        val work = active(first)
        val peerWork = active(peer)

        val history = OllamaHistoryStore.directory(f.directory, first)
        val obstruction = File(history, "synthetic-obstruction")
        assertTrue(obstruction.mkdirs())
        assertFalse(f.receipt("hold the selected account's physical cleanup") { f.owner.removeHistoryFree(first) })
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
        assertTrue(requests.isEmpty())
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
        assertEquals(OllamaConnectResult.Added, f.receipt("confirm exact Add") { f.owner.confirmOllamaAddition(pending.address) })
        active(pending.address)
        assertTrue(history(pending.address).isEmpty())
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
        assertEquals(OllamaHistoryWrite.UNAVAILABLE, (f.owner.ollamaUsage.value[first.id] as OllamaUsage.Read).historyWrite)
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

    private class Held {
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
