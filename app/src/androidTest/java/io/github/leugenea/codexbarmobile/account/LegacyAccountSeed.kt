package io.github.leugenea.codexbarmobile.account

import android.content.Context
import io.github.leugenea.codexbarmobile.credentials.*
import io.github.leugenea.codexbarmobile.history.*
import io.github.leugenea.codexbarmobile.usage.*
import org.junit.Assert.assertTrue
import java.io.File
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** Actual legacy-format protected state with eviction, before any catalog exists. Not an earlier APK. */
internal object LegacyAccountSeed {
    const val NAME = "Synthetic legacy"
    const val ACCESS = "synthetic-catalog-access"
    const val REFRESH = "synthetic-catalog-refresh"
    val at: Instant = Instant.ofEpochSecond(1_800_000_000)

    fun write(context: Context, slot: UUID): HistoryPartition {
        val root = context.noBackupFilesDir
        File(root, "connection-session").writeText(slot.toString())
        val store = KeystoreCredentialStore(context, slot)
        val generation = store.openSession()
        assertTrue(store.replace(CredentialEnvelope(generation, SensitiveValue.copyOf(ACCESS.toByteArray()),
            SensitiveValue.copyOf(REFRESH.toByteArray())), CredentialCancellation()) is CredentialResult.Success)
        return SQLiteHistoryStore(File(root, "usage-history"), HistoryStorageLimits(observations = 2)).use { history ->
            val access = (history.createPartition() as HistoryAccessOutcome.Bound).access
            for (id in 1L..3L) assertTrue(access.append(admission(access.partition, id)) is HistoryAppendOutcome.Stored)
            assertTrue(history.writeName(access.partition, AccountDisplayName.from(NAME)))
            access.partition
        }
    }

    fun admission(partition: HistoryPartition, ordinal: Long): HistoryAdmission {
        val window = WindowInput(Input.Value(18000L), Input.Value(BigDecimal("12.37500000000000000001")),
            Input.Value(1_800_003_600L), Input.Missing)
        return HistoryAdmission(partition, ObservationId(ordinal), HistoryClock(ClockEpoch(UUID(0, 19)), ordinal * 1000),
            HistoryEvent.Observed(UsageNormalizer.normalize(UsageInput(Input.Value(window), Input.Missing), at.plusSeconds(ordinal))))
    }

    fun export(root: File, partition: HistoryPartition): String = SQLiteHistoryStore(File(root, "usage-history")).use { history ->
        val access = (history.adopt(partition) as HistoryAccessOutcome.Bound).access
        requireNotNull(access.exportHistory("synthetic", at))
    }
}
