package io.github.leugenea.codexbarmobile.ollama

import io.github.leugenea.codexbarmobile.transport.TransportResult
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant

class OllamaBalanceParserTest {
    @Test fun legacyKeepsExactPercentagesUtcResetsAndPurchasedZero() {
        val balance = available("""
            {"included":{
              "session":{"remaining_percent":82.750,"resets_at":"2030-01-03T00:00:00.123456789Z"},
              "weekly":{"remaining_percent":0,"resets_at":"2030-02-03T00:00:00Z"}},
              "purchased":{"balance_usd":0}}
        """) as OllamaBalance.Legacy
        val session = requireNotNull(balance.session)
        val weekly = requireNotNull(balance.weekly)
        assertEquals(BigDecimal("82.750"), session.remainingPercent)
        assertEquals(Instant.parse("2030-01-03T00:00:00.123456789Z"), session.resetsAt)
        assertEquals(BigDecimal.ZERO, weekly.remainingPercent)
        assertEquals(Instant.parse("2030-02-03T00:00:00Z"), weekly.resetsAt)
        assertEquals(BigDecimal.ZERO, balance.purchasedBalanceUsd)
        assertEquals("OllamaWindow(redacted)", session.toString())
    }

    @Test fun monthlyKeepsExactIncludedAndPurchasedAmountsSeparate() {
        val balance = available("""
            {"included":{"balance_usd":12.500000000000000001,"allowance_usd":20,
              "period":{"from":"2030-01-03T00:00:00+00:00","until":"2030-02-03T00:00:00Z"}},
              "purchased":{"balance_usd":3.25}}
        """) as OllamaBalance.Monthly
        assertEquals(BigDecimal("12.500000000000000001"), balance.includedBalanceUsd)
        assertEquals(BigDecimal("20"), balance.includedAllowanceUsd)
        assertEquals(Instant.parse("2030-01-03T00:00:00Z"), balance.periodFromInclusive)
        assertEquals(Instant.parse("2030-02-03T00:00:00Z"), balance.periodUntilExclusive)
        assertEquals(BigDecimal("3.25"), balance.purchasedBalanceUsd)
    }

    @Test fun legacyKeepsIndependentFactsButDoesNotCoerceNumbersOrGuessResets() {
        val balance = available("""
            {"included":{
              "session":{"remaining_percent":1e999,"resets_at":"2030-01-03T00:00:00Z"},
              "weekly":{"remaining_percent":100,"resets_at":"2030-02-03T00:00:00+01:00"}},
              "purchased":{"balance_usd":"0"}}
        """) as OllamaBalance.Legacy
        val session = requireNotNull(balance.session)
        val weekly = requireNotNull(balance.weekly)
        assertNull(session.remainingPercent)
        assertEquals(Instant.parse("2030-01-03T00:00:00Z"), session.resetsAt)
        assertEquals(BigDecimal("100"), weekly.remainingPercent)
        assertNull(weekly.resetsAt)
        assertNull(balance.purchasedBalanceUsd)
    }

    @Test fun monthlyRetainsIndependentFactsWithoutInferringMissingPeriodEnd() {
        val balance = available("""
            {"included":{"balance_usd":0,"allowance_usd":true,
              "period":{"from":"2030-01-03T00:00:00Z","until":"2030-02-30T00:00:00Z"}},
              "purchased":{"balance_usd":null}}
        """) as OllamaBalance.Monthly
        assertEquals(BigDecimal.ZERO, balance.includedBalanceUsd)
        assertNull(balance.includedAllowanceUsd)
        assertEquals(Instant.parse("2030-01-03T00:00:00Z"), balance.periodFromInclusive)
        assertNull(balance.periodUntilExclusive)
        assertNull(balance.purchasedBalanceUsd)
    }

    @Test fun recognizedLegacyCanRetainOnlyPurchasedCredits() {
        val balance = available("""
            {"included":{"session":{},"weekly":[1]},"purchased":{"balance_usd":2}}
        """) as OllamaBalance.Legacy
        assertNull(balance.session)
        assertNull(balance.weekly)
        assertEquals(BigDecimal("2"), balance.purchasedBalanceUsd)
    }

    @Test fun rejectsAmbiguityAndMalformedEnvelopes() {
        listOf("", "[]", """{"included":false}""", """{"included": {"session":{},"session":{}}}""",
            """{"included":{"weekly":{"remaining_percent":60},"period":null},"purchased":{"balance_usd":2}}"""
        ).forEach { assertEquals(OllamaBalanceResult.Malformed, parse(it)) }
    }

    @Test fun unknownAndEmptySnapshotsDoNotBecomeZero() {
        listOf("{}", """{"included":null}""", """{"included":{"future":{}},"purchased":{"balance_usd":1}}""",
            """{"included":{"session":{"remaining_percent":-1},"weekly":{"remaining_percent":100.1}}}""",
            """{"included":{"balance_usd":null,"period":{"from":7}}}"""
        ).forEach { assertEquals(OllamaBalanceResult.Unavailable, parse(it)) }
    }

    private fun available(json: String): OllamaBalance = (parse(json) as OllamaBalanceResult.Available).balance

    private fun parse(json: String): OllamaBalanceResult = OllamaBalanceParser.parse(
        (TransportResult.Response.bounded(200, json.toByteArray()) as TransportResult.Response).body,
    )
}
