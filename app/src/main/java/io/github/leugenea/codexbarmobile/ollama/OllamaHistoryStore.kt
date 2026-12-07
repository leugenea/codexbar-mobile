package io.github.leugenea.codexbarmobile.ollama

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.github.leugenea.codexbarmobile.account.AccountStorage
import io.github.leugenea.codexbarmobile.account.AccountType
import io.github.leugenea.codexbarmobile.credentials.syncDirectory
import io.github.leugenea.codexbarmobile.history.HistoryStorageLimits
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

internal class OllamaObservation(val observedAt: Instant, val balance: OllamaBalance)

internal enum class OllamaHistoryWrite { STORED, UNAVAILABLE }

internal sealed interface OllamaHistoryRead {
    data class Ready(val observations: List<OllamaObservation>) : OllamaHistoryRead
    data object NotAddressable : OllamaHistoryRead
    data object Unavailable : OllamaHistoryRead
}

/** Only the process owner opens this store, on its mutation lane after exact-address admission. */
internal class OllamaHistoryStore(
    private val root: File,
    private val limits: HistoryStorageLimits = HistoryStorageLimits(observations = MAX_OBSERVATIONS, bytes = 8L * 1024 * 1024),
) {
    fun append(address: AccountStorage, observedAt: Instant, balance: OllamaBalance): OllamaHistoryWrite = try {
        val directory = directory(root, address)
        if (!directory.isDirectory && !directory.mkdir()) throw IOException()
        requireNotNull(access(address, create = true) { db ->
            db.transaction {
                db.pruneAge(observedAt)
                db.insertOrThrow("observations", null, balance.values(observedAt))
                db.execSQL("DELETE FROM observations WHERE id <= (SELECT id FROM observations ORDER BY id DESC LIMIT 1 OFFSET ?)",
                    arrayOf(limits.observations))
            }
        })
        syncDirectory(directory)
        syncDirectory(root)
        OllamaHistoryWrite.STORED
    } catch (_: Exception) {
        OllamaHistoryWrite.UNAVAILABLE
    }

    /** Replace in insertion order; a failed write cannot leave a partial replacement. */
    fun replace(address: AccountStorage, observations: List<OllamaObservation>, now: Instant): OllamaHistoryWrite = try {
        val cutoff = cutoff(now)
        val retained = observations.filterNot { it.observedAt.isBefore(cutoff) }.takeLast(limits.observations)
        val directory = directory(root, address)
        if (!directory.isDirectory && !directory.mkdir()) throw IOException()
        requireNotNull(access(address, create = true) { db ->
            // Make a newly initialized directory durable before mutating its observations.
            syncDirectory(directory)
            syncDirectory(root)
            db.transaction {
                db.delete("observations", null, null)
                retained.forEach { db.insertOrThrow("observations", null, it.balance.values(it.observedAt)) }
            }
        })
        OllamaHistoryWrite.STORED
    } catch (_: Exception) {
        OllamaHistoryWrite.UNAVAILABLE
    }

    /** Local observation order, oldest insertion first. Missing storage is empty, not initialized. */
    fun read(address: AccountStorage, now: Instant): OllamaHistoryRead = try {
        val observations = access(address, create = false) { db ->
            db.transaction {
                db.pruneAge(now)
                db.rawQuery("SELECT $FIELDS FROM observations ORDER BY id ASC LIMIT ?", arrayOf(limits.observations.toString()))
                    .use { rows -> buildList { while (rows.moveToNext()) add(rows.observation()) } }
            }
        }
        OllamaHistoryRead.Ready(observations.orEmpty())
    } catch (_: Exception) {
        OllamaHistoryRead.Unavailable
    }

    private fun <T> access(address: AccountStorage, create: Boolean, block: (SQLiteDatabase) -> T): T? {
        val directory = directory(root, address)
        require(directory.canonicalFile == directory.absoluteFile)
        if (!create && !directory.exists()) return null
        val files = checkBudget(directory)
        val file = File(directory, DATABASE)
        if (!file.exists() && files.isNotEmpty()) throw IOException()
        if (!create && !file.exists()) return null
        val flags = SQLiteDatabase.NO_LOCALIZED_COLLATORS or if (create) SQLiteDatabase.CREATE_IF_NECESSARY else 0
        val result = SQLiteDatabase.openDatabase(file.path, null, flags) { throw IOException() }.use { db ->
            val applicationId = db.pragma("application_id")
            if (db.version == 0 && applicationId == "0") {
                // Recover interruption before the schema transaction committed, not foreign data.
                check(!db.rawQuery("SELECT 1 FROM sqlite_master LIMIT 1", null).use { it.moveToFirst() })
                if (!create) return@use null
                db.execSQL("PRAGMA page_size=4096")
                db.configure()
                db.initialize(address)
            } else {
                check(db.version == 1 && applicationId == APPLICATION_ID.toString())
                db.rawQuery("SELECT entry, slot FROM owner", null).use {
                    check(it.moveToFirst() && it.getString(0) == address.id.toString() &&
                        it.getString(1) == address.credentialSlot.toString() && !it.moveToNext())
                }
                db.configure()
            }
            block(db)
        }
        checkBudget(directory)
        return result
    }

    private fun checkBudget(directory: File): Array<File> {
        val files = requireNotNull(directory.listFiles())
        check(files.all { it.isFile && it.canonicalFile == it.absoluteFile && it.name in ARTIFACTS })
        check(files.sumOf(File::length) <= limits.bytes)
        return files
    }

    private fun SQLiteDatabase.configure() {
        check(pragma("page_size") == "4096")
        check(pragma("journal_mode=DELETE") == "delete")
        execSQL("PRAGMA synchronous=FULL")
        execSQL("PRAGMA temp_store=MEMORY")
        check(pragma("journal_size_limit=0") == "0")
        check(pragma("secure_delete=ON") == "1")
        check(pragma("max_page_count=${limits.databasePages}").toLong() <= limits.databasePages)
    }

    private fun SQLiteDatabase.initialize(address: AccountStorage) = transaction {
        execSQL("CREATE TABLE owner (entry TEXT NOT NULL, slot TEXT NOT NULL)")
        execSQL("INSERT INTO owner VALUES (?, ?)", arrayOf(address.id.toString(), address.credentialSlot.toString()))
        execSQL("""CREATE TABLE observations (
            id INTEGER PRIMARY KEY, observed_seconds INTEGER NOT NULL, observed_nanos INTEGER NOT NULL,
            shape TEXT NOT NULL CHECK (shape IN ('legacy', 'monthly')), purchased TEXT,
            session_percent TEXT, session_reset TEXT, weekly_percent TEXT, weekly_reset TEXT,
            monthly_balance TEXT, monthly_allowance TEXT, monthly_from TEXT, monthly_until TEXT)""")
        execSQL("PRAGMA application_id=$APPLICATION_ID")
        version = 1
    }

    private fun cutoff(now: Instant) = now.minus(Duration.ofDays(limits.retentionDays))

    private fun SQLiteDatabase.pruneAge(now: Instant) {
        val boundary = cutoff(now)
        execSQL("DELETE FROM observations WHERE observed_seconds < ? OR (observed_seconds = ? AND observed_nanos < ?)",
            arrayOf<Any>(boundary.epochSecond, boundary.epochSecond, boundary.nano))
    }

    private fun SQLiteDatabase.pragma(expression: String): String = rawQuery("PRAGMA $expression", null).use {
        check(it.moveToFirst())
        it.getString(0)
    }

    private inline fun <T> SQLiteDatabase.transaction(block: () -> T): T {
        beginTransaction()
        try {
            return block().also { setTransactionSuccessful() }
        } finally {
            endTransaction()
        }
    }

    private fun OllamaBalance.values(observedAt: Instant) = ContentValues().apply {
        put("observed_seconds", observedAt.epochSecond)
        put("observed_nanos", observedAt.nano)
        // TEXT affinity is intentional: no SQLite REAL conversion or BigDecimal rounding.
        put("purchased", purchasedBalanceUsd?.encodeDecimal())
        when (val balance = this@values) {
            is OllamaBalance.Legacy -> {
                put("shape", "legacy")
                put("session_percent", balance.session?.remainingPercent?.encodeDecimal())
                put("session_reset", balance.session?.resetsAt?.toString())
                put("weekly_percent", balance.weekly?.remainingPercent?.encodeDecimal())
                put("weekly_reset", balance.weekly?.resetsAt?.toString())
            }
            is OllamaBalance.Monthly -> {
                put("shape", "monthly")
                put("monthly_balance", balance.includedBalanceUsd?.encodeDecimal())
                put("monthly_allowance", balance.includedAllowanceUsd?.encodeDecimal())
                put("monthly_from", balance.periodFromInclusive?.toString())
                put("monthly_until", balance.periodUntilExclusive?.toString())
            }
        }
    }

    private fun Cursor.observation(): OllamaObservation {
        fun decimal(index: Int) = getString(index)?.let(::decodeDecimal)
        fun instant(index: Int) = getString(index)?.let(Instant::parse)
        fun window(percent: Int, reset: Int): OllamaBalance.Window? {
            val remaining = decimal(percent)
            val at = instant(reset)
            return if (remaining == null && at == null) null else OllamaBalance.Window(remaining, at)
        }
        val purchased = decimal(3)
        val balance = when (getString(2)) {
            "legacy" -> OllamaBalance.Legacy(window(4, 5), window(6, 7), purchased)
            "monthly" -> OllamaBalance.Monthly(decimal(8), decimal(9), instant(10), instant(11), purchased)
            else -> throw IOException()
        }
        return OllamaObservation(Instant.ofEpochSecond(getLong(0), getLong(1)), balance)
    }

    companion object {
        const val MAX_OBSERVATIONS = 2_048
        private const val DATABASE = "history.db"
        private const val APPLICATION_ID = 0x4F4C4C41
        private val ARTIFACTS = setOf(DATABASE, "$DATABASE-journal")
        private const val FIELDS = "observed_seconds, observed_nanos, shape, purchased, session_percent, session_reset, " +
            "weekly_percent, weekly_reset, monthly_balance, monthly_allowance, monthly_from, monthly_until"

        fun directory(root: File, address: AccountStorage): File {
            require(address.type == AccountType.OLLAMA_CLOUD)
            return File(root, "ollama-history-${address.id}")
        }
    }
}

// A decimal's scientific exponent can overflow even when its scale fits in an Int.
internal fun BigDecimal.encodeDecimal(): String = "${unscaledValue()}:${scale()}"
internal fun decodeDecimal(text: String): BigDecimal =
    BigDecimal(text.substringBefore(':').toBigInteger(), text.substringAfter(':').toInt())
