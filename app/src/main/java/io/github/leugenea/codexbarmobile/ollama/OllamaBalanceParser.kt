package io.github.leugenea.codexbarmobile.ollama

import io.github.leugenea.codexbarmobile.isInPercentRange
import io.github.leugenea.codexbarmobile.transport.JsonBoundary
import io.github.leugenea.codexbarmobile.transport.JsonResult
import io.github.leugenea.codexbarmobile.transport.ResponseBody
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/** Null means unavailable, never zero. No raw fields or response text cross the boundary. */
internal sealed class OllamaBalance(val purchasedBalanceUsd: BigDecimal?) {
    class Legacy(val session: Window?, val weekly: Window?, purchasedBalanceUsd: BigDecimal?) :
        OllamaBalance(purchasedBalanceUsd)

    class Monthly(
        val includedBalanceUsd: BigDecimal?,
        val includedAllowanceUsd: BigDecimal?,
        val periodFromInclusive: Instant?,
        val periodUntilExclusive: Instant?,
        purchasedBalanceUsd: BigDecimal?,
    ) : OllamaBalance(purchasedBalanceUsd)

    class Window(val remainingPercent: BigDecimal?, val resetsAt: Instant?) {
        override fun toString(): String = "OllamaWindow(redacted)"
    }

    final override fun toString(): String = "OllamaBalance(redacted)"
}

internal object OllamaBalanceParser {
    // Bound exact decimal conversion work without rounding ordinary reported values.
    private const val MAX_DECIMAL_CHARS = 128
    private val legacyKeys = setOf("session", "weekly")
    private val monthlyKeys = setOf("balance_usd", "allowance_usd", "period")
    private val utcTimestamp = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?(?:Z|\\+00:00)")

    fun parse(body: ResponseBody): OllamaBalanceResult {
        val tree = JsonBoundary.parseExactDecimals(body) as? JsonResult.Tree ?: return OllamaBalanceResult.Malformed
        val root = tree.value as? JsonObject ?: return OllamaBalanceResult.Malformed
        val included = root["included"]
        return when (included) {
            null, JsonNull -> OllamaBalanceResult.Unavailable
            is JsonObject -> parseIncluded(included, root.obj("purchased")?.get("balance_usd").decimal())
            else -> OllamaBalanceResult.Malformed
        }
    }

    private fun parseIncluded(included: JsonObject, purchased: BigDecimal?): OllamaBalanceResult {
        // Even a null or malformed competing key makes the shape ambiguous.
        val hasLegacy = included.keys.any(legacyKeys::contains)
        val hasMonthly = included.keys.any(monthlyKeys::contains)
        return when {
            hasLegacy && hasMonthly -> OllamaBalanceResult.Malformed
            hasLegacy -> legacy(included, purchased)
            hasMonthly -> monthly(included, purchased)
            else -> OllamaBalanceResult.Unavailable
        }
    }

    private fun legacy(included: JsonObject, purchased: BigDecimal?): OllamaBalanceResult {
        val session = window(included.obj("session"))
        val weekly = window(included.obj("weekly"))
        if (session == null && weekly == null && purchased == null) return OllamaBalanceResult.Unavailable
        return OllamaBalanceResult.Available(OllamaBalance.Legacy(session, weekly, purchased))
    }

    private fun monthly(included: JsonObject, purchased: BigDecimal?): OllamaBalanceResult {
        val balance = included["balance_usd"].decimal()
        val allowance = included["allowance_usd"].decimal()
        val period = included.obj("period")
        val from = period?.get("from").utc()
        val until = period?.get("until").utc()
        if (balance == null && allowance == null && from == null && until == null && purchased == null) {
            return OllamaBalanceResult.Unavailable
        }
        return OllamaBalanceResult.Available(OllamaBalance.Monthly(balance, allowance, from, until, purchased))
    }

    private fun window(source: JsonObject?): OllamaBalance.Window? {
        val remaining = source?.get("remaining_percent").decimal()?.takeIf { it.isInPercentRange() }
        val reset = source?.get("resets_at").utc()
        if (remaining == null && reset == null) return null
        return OllamaBalance.Window(remaining, reset)
    }

    private fun JsonObject.obj(key: String) = this[key] as? JsonObject

    private fun JsonElement?.decimal(): BigDecimal? =
        (this as? JsonPrimitive)?.takeUnless { it.isString }?.content
            ?.takeIf { it.length <= MAX_DECIMAL_CHARS }?.toBigDecimalOrNull()

    private fun JsonElement?.utc(): Instant? {
        val value = (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (!utcTimestamp.matches(value)) return null
        return try {
            OffsetDateTime.parse(value).toInstant()
        } catch (_: DateTimeParseException) {
            null
        }
    }
}
