package io.github.leugenea.codexbarmobile.ollama

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.leugenea.codexbarmobile.AccountSelectionFixture
import io.github.leugenea.codexbarmobile.account.AccountStorage
import io.github.leugenea.codexbarmobile.account.AccountType
import io.github.leugenea.codexbarmobile.history.HistoryStorageLimits
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class OllamaHistoryStoreTest {
    private val fixture = AccountSelectionFixture()
    private val address = AccountStorage.fresh(AccountType.OLLAMA_CLOUD)
    private val origin = Instant.parse("2027-01-03T02:10:00.123456789Z")
    private val zero = BigDecimal("0.000")
    private val precise = BigDecimal("62.5432109876543212345000")
    private val legacy = OllamaBalance.Legacy(OllamaBalance.Window(precise, origin), OllamaBalance.Window(zero, null), null)
    private val monthly = OllamaBalance.Monthly(null, BigDecimal(BigInteger("99"), -Int.MAX_VALUE),
        null, origin.plusNanos(1), zero)

    @After fun cleanup() = fixture.cleanup()

    @Test fun sqliteReopenPreservesExactTaggedFactsAndRejectsMismatchedOwner() {
        fixture.prepare(entries = 0)
        val store = OllamaHistoryStore(fixture.directory)
        val directory = OllamaHistoryStore.directory(fixture.directory, address)
        assertTrue(read(store, origin).isEmpty())
        assertFalse(directory.exists())
        val resetOnly = OllamaBalance.Legacy(null, OllamaBalance.Window(null, origin), precise)
        val monthlyMissing = OllamaBalance.Monthly(zero, null, origin, null, null)
        listOf(legacy, monthly, resetOnly, monthlyMissing).forEachIndexed { index, balance ->
            assertEquals("append $index", OllamaHistoryWrite.STORED, store.append(address, origin.plusNanos(index.toLong()), balance))
        }
        val reopened = OllamaHistoryStore(fixture.directory)
        val observations = read(reopened, origin)
        assertEquals((0L..3L).map(origin::plusNanos), observations.map { it.observedAt })
        val first = observations[0].balance as OllamaBalance.Legacy
        assertEquals(precise, first.session?.remainingPercent)
        assertEquals(origin, first.session?.resetsAt)
        assertEquals(zero, first.weekly?.remainingPercent)
        assertNull(first.weekly?.resetsAt)
        assertNull(first.purchasedBalanceUsd)
        val second = observations[1].balance as OllamaBalance.Monthly
        assertNull(second.includedBalanceUsd)
        assertEquals(monthly.includedAllowanceUsd, second.includedAllowanceUsd)
        assertNull(second.periodFromInclusive)
        assertEquals(origin.plusNanos(1), second.periodUntilExclusive)
        assertEquals(zero, second.purchasedBalanceUsd)
        val third = observations[2].balance as OllamaBalance.Legacy
        assertNull(third.session)
        assertNull(third.weekly?.remainingPercent)
        assertEquals(origin, third.weekly?.resetsAt)
        assertEquals(precise, third.purchasedBalanceUsd)
        val fourth = observations[3].balance as OllamaBalance.Monthly
        assertEquals(zero, fourth.includedBalanceUsd)
        assertNull(fourth.includedAllowanceUsd)
        assertEquals(origin, fourth.periodFromInclusive)
        assertNull(fourth.periodUntilExclusive)
        assertNull(fourth.purchasedBalanceUsd)

        val other = AccountStorage.fresh(AccountType.OLLAMA_CLOUD)
        val otherDirectory = OllamaHistoryStore.directory(fixture.directory, other)
        assertTrue(otherDirectory.mkdir())
        File(directory, "history.db").copyTo(File(otherDirectory, "history.db"))
        assertSame(OllamaHistoryRead.Unavailable, reopened.read(other, origin))
        assertSame(OllamaHistoryWrite.UNAVAILABLE, reopened.append(other, origin, legacy))
        assertEquals(4, read(reopened, origin).size)
    }

    @Test fun ageBoundaryIsInclusiveAndCountRetainsNewestInsertionsEvenWithClockReversal() {
        fixture.prepare(entries = 0)
        val limits = HistoryStorageLimits(retentionDays = 1, observations = 3)
        val store = OllamaHistoryStore(fixture.directory, limits)
        val dayLater = origin.plus(Duration.ofDays(1))
        for (at in listOf(origin.minusNanos(1), origin, dayLater)) {
            assertEquals(OllamaHistoryWrite.STORED, store.append(address, at, legacy))
        }
        assertEquals(listOf(origin, dayLater), read(store, dayLater).map { it.observedAt })
        for (at in listOf(dayLater.plusNanos(1), dayLater.minusNanos(1), dayLater.minusNanos(2))) {
            assertEquals(OllamaHistoryWrite.STORED, store.append(address, at, monthly))
        }
        val reopened = OllamaHistoryStore(fixture.directory, limits)
        assertEquals(listOf(dayLater.plusNanos(1), dayLater.minusNanos(1), dayLater.minusNanos(2)), read(reopened, dayLater).map { it.observedAt })
        assertTrue(read(reopened, dayLater.plus(Duration.ofDays(1)).plusNanos(2)).isEmpty())
        assertTrue(read(OllamaHistoryStore(fixture.directory, limits), dayLater).isEmpty()) // Physically pruned, not just filtered.
    }

    @Test fun fullDatabaseFailsWithoutPartialAppendOrUnboundedDiskGrowth() {
        fixture.prepare(entries = 0)
        val limits = HistoryStorageLimits(observations = 512, bytes = 262_144)
        val store = OllamaHistoryStore(fixture.directory, limits)
        val exact = BigDecimal("1." + "2".repeat(120))
        val large = OllamaBalance.Monthly(exact, exact, origin, origin, exact)
        val path = OllamaHistoryStore.directory(fixture.directory, address)
        val firstFailure = (0 until limits.observations).firstOrNull { index ->
            val result = store.append(address, origin.plusNanos(index.toLong()), large)
            assertTrue("SQLite artifacts within disk budget after append $index", requireNotNull(path.listFiles()).sumOf(File::length) <= limits.bytes)
            result == OllamaHistoryWrite.UNAVAILABLE
        }
        assertNotNull("Small SQLite page budget must be exhausted before the row count limit", firstFailure)
        val prior = requireNotNull(firstFailure)
        assertTrue("The database stored more than the initial row", prior > 1)
        val rows = read(OllamaHistoryStore(fixture.directory, limits), origin)
        assertEquals((0 until prior).map { origin.plusNanos(it.toLong()) }, rows.map { it.observedAt })
        assertEquals(exact, (rows.last().balance as OllamaBalance.Monthly).includedBalanceUsd)
    }

    @Test fun replacementAppliesRetentionAndFullTransactionPreservesPreviousRows() {
        fixture.prepare(entries = 0)
        val limits = HistoryStorageLimits(retentionDays = 1, observations = 3)
        val store = OllamaHistoryStore(fixture.directory, limits)
        assertEquals(OllamaHistoryWrite.STORED, store.append(address, origin, monthly))
        val now = origin.plus(Duration.ofDays(1))
        val ordered = listOf(origin.plusNanos(1), now, origin, now.minusNanos(1), origin.minusNanos(1))
        assertEquals(OllamaHistoryWrite.STORED, store.replace(address, ordered.map { OllamaObservation(it, legacy) }, now))
        val expected = listOf(now, origin, now.minusNanos(1))
        assertEquals(expected, read(store, now).map { it.observedAt })
        val tight = HistoryStorageLimits(observations = 512, bytes = 262_144)
        val bounded = OllamaHistoryStore(fixture.directory, tight)
        val exact = BigDecimal("1." + "2".repeat(120))
        val large = OllamaBalance.Monthly(exact, exact, now, now, exact)
        assertEquals(OllamaHistoryWrite.UNAVAILABLE,
            bounded.replace(address, List(512) { OllamaObservation(now, large) }, now))
        assertEquals(expected, read(OllamaHistoryStore(fixture.directory, tight), now).map { it.observedAt })
        assertEquals(OllamaHistoryWrite.STORED, store.append(address, now, monthly))
        assertEquals(expected.drop(1) + now, read(store, now).map { it.observedAt })
    }

    private fun read(store: OllamaHistoryStore, at: Instant): List<OllamaObservation> {
        val result = store.read(address, at)
        assertTrue("Expected available local history, got $result", result is OllamaHistoryRead.Ready)
        return (result as OllamaHistoryRead.Ready).observations
    }
}
