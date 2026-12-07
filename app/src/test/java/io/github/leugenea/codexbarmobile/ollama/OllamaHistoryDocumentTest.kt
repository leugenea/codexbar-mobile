package io.github.leugenea.codexbarmobile.ollama

import io.github.leugenea.codexbarmobile.history.HistoryImport
import io.github.leugenea.codexbarmobile.history.HistoryImportTooLarge
import io.github.leugenea.codexbarmobile.history.HistoryPartition
import io.github.leugenea.codexbarmobile.history.UnsupportedHistoryVersion
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.util.UUID

class OllamaHistoryDocumentTest {
    private val at = Instant.parse("2026-03-10T12:31:40.123456789Z")
    private val legacy = OllamaObservation(at, OllamaBalance.Legacy(
        OllamaBalance.Window(BigDecimal("46.5200"), null), OllamaBalance.Window(null, at), BigDecimal("0.000")))
    private val large = BigDecimal(BigInteger("99"), -Int.MAX_VALUE)
    private val monthly = OllamaObservation(at.minusNanos(1), OllamaBalance.Monthly(null, large, null, at, null))

    @Test fun v1RetainsExactDecimalsClocksNullsAndInsertionOrderAcrossBothShapes() {
        val text = OllamaHistoryDocument.encode(listOf(legacy, monthly, legacy))
        val decoded = OllamaHistoryDocument.decode(text)
        assertEquals(listOf(at, at.minusNanos(1), at), decoded.map { it.observedAt })
        val first = decoded.first().balance as OllamaBalance.Legacy
        assertEquals(BigDecimal("46.5200"), first.session?.remainingPercent)
        assertNull(first.session?.resetsAt)
        assertNull(first.weekly?.remainingPercent)
        assertEquals(at, first.weekly?.resetsAt)
        assertEquals(BigDecimal("0.000"), first.purchasedBalanceUsd)
        val second = decoded[1].balance as OllamaBalance.Monthly
        assertNull(second.includedBalanceUsd)
        assertEquals(large, second.includedAllowanceUsd)
        assertNull(second.periodFromInclusive)
        assertEquals(at, second.periodUntilExclusive)
        assertNull(second.purchasedBalanceUsd)
        assertEquals(text, OllamaHistoryDocument.encode(decoded))
        assertEquals("""{"provider":"ollama-cloud","formatVersion":1,"observations":[]}""",
            OllamaHistoryDocument.encode(emptyList()))
        assertTrue(OllamaHistoryDocument.decode(OllamaHistoryDocument.encode(emptyList())).isEmpty())
    }

    @Test fun rejectsWrongProviderUnsupportedVersionMalformedAmbiguousAndOversizedInput() {
        val empty = OllamaHistoryDocument.encode(emptyList())
        val row = OllamaHistoryDocument.encode(listOf(legacy))
        val codex = checkNotNull(javaClass.getResource("/history-export-v1.json")).readText()
        assertThrows(UnsupportedHistoryVersion::class.java) {
            OllamaHistoryDocument.decode(empty.replace("\"formatVersion\":1", "\"formatVersion\":2"))
        }
        assertThrows(HistoryImportTooLarge::class.java) {
            OllamaHistoryDocument.decode(" ".repeat(OllamaHistoryDocument.MAX_INPUT_BYTES + 1))
        }
        val observations = row.substringAfter('[').substringBeforeLast(']')
        val overCount = empty.replace("[]", List(OllamaHistoryStore.MAX_OBSERVATIONS + 1) { observations }.joinToString(",", "[", "]"))
        listOf(codex, empty.replace("ollama-cloud", "codex"), empty.replace("\"provider\":", "\"provider\":\"codex\",\"provider\":"),
            empty.replace("\"formatVersion\":1", "\"formatVersion\":1.0"), empty.dropLast(1), row.replace("legacy", "unknown"),
            row.replace("465200:4", "1000001:4"), row.replace("\"465200:4\"", "46.52"),
            row.replace("\"weeklyResetsAt\"", "\"periodUntilExclusive\""), row.replace(at.toString(), "not an instant"), overCount).forEach { invalid ->
            assertThrows(RuntimeException::class.java) { OllamaHistoryDocument.decode(invalid) }
        }
        val codexPartition = HistoryPartition(UUID.randomUUID())
        assertThrows(RuntimeException::class.java) { HistoryImport.decode(row, codexPartition) }
        assertTrue(HistoryImport.decode(codex, codexPartition).entries.isNotEmpty())
    }
}
