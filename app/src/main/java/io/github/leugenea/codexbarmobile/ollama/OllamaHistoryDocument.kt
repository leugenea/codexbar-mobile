package io.github.leugenea.codexbarmobile.ollama

import io.github.leugenea.codexbarmobile.history.HistoryImportTooLarge
import io.github.leugenea.codexbarmobile.history.UnsupportedHistoryVersion
import io.github.leugenea.codexbarmobile.history.strictLong
import io.github.leugenea.codexbarmobile.isInPercentRange
import io.github.leugenea.codexbarmobile.transport.JsonSyntax
import kotlinx.serialization.json.*
import java.math.BigDecimal
import java.time.Instant

/** Public Ollama history v1. Neither a catalog address nor a provider response is part of it. */
internal object OllamaHistoryDocument {
    const val FILE_NAME = "ollama-cloud-history-v1.json"
    const val MAX_INPUT_BYTES = 2 * 1024 * 1024
    private const val PROVIDER = "ollama-cloud"
    private const val VERSION = 1
    private val header = setOf("provider", "formatVersion", "observations")
    private val common = setOf("observedAt", "shape", "purchasedBalanceUsd")
    private val legacy = common + setOf("sessionRemainingPercent", "sessionResetsAt", "weeklyRemainingPercent", "weeklyResetsAt")
    private val monthly = common + setOf("includedBalanceUsd", "includedAllowanceUsd", "periodFromInclusive", "periodUntilExclusive")

    fun encode(observations: List<OllamaObservation>): String = buildJsonObject {
        require(observations.size <= OllamaHistoryStore.MAX_OBSERVATIONS)
        put("provider", PROVIDER)
        put("formatVersion", VERSION)
        put("observations", JsonArray(observations.map(::write)))
    }.toString()

    fun decode(text: String): List<OllamaObservation> {
        if (text.length > MAX_INPUT_BYTES || text.toByteArray(Charsets.UTF_8).size > MAX_INPUT_BYTES) throw HistoryImportTooLarge()
        JsonSyntax(text, requireFiniteDouble = false).validate()
        val root = Json.parseToJsonElement(text).jsonObject
        require(root.string("provider") == PROVIDER)
        if (root.getValue("formatVersion").strictLong() != VERSION.toLong()) throw UnsupportedHistoryVersion()
        require(root.keys == header)
        val observations = root.getValue("observations").jsonArray
        require(observations.size <= OllamaHistoryStore.MAX_OBSERVATIONS)
        return observations.map { read(it.jsonObject) }
    }

    private fun write(observation: OllamaObservation) = buildJsonObject {
        val balance = observation.balance
        put("observedAt", observation.observedAt.toString())
        put("purchasedBalanceUsd", balance.purchasedBalanceUsd?.encodeDecimal())
        when (balance) {
            is OllamaBalance.Legacy -> {
                put("shape", "legacy")
                put("sessionRemainingPercent", balance.session?.remainingPercent?.encodeDecimal())
                put("sessionResetsAt", balance.session?.resetsAt?.toString())
                put("weeklyRemainingPercent", balance.weekly?.remainingPercent?.encodeDecimal())
                put("weeklyResetsAt", balance.weekly?.resetsAt?.toString())
            }
            is OllamaBalance.Monthly -> {
                put("shape", "monthly")
                put("includedBalanceUsd", balance.includedBalanceUsd?.encodeDecimal())
                put("includedAllowanceUsd", balance.includedAllowanceUsd?.encodeDecimal())
                put("periodFromInclusive", balance.periodFromInclusive?.toString())
                put("periodUntilExclusive", balance.periodUntilExclusive?.toString())
            }
        }
    }

    private fun read(row: JsonObject): OllamaObservation {
        val observedAt = requireNotNull(row.instant("observedAt"))
        val purchased = row.decimal("purchasedBalanceUsd")
        val balance = when (row.string("shape")) {
            "legacy" -> {
                require(row.keys == legacy)
                val session = row.window("sessionRemainingPercent", "sessionResetsAt")
                val weekly = row.window("weeklyRemainingPercent", "weeklyResetsAt")
                require(session != null || weekly != null || purchased != null)
                OllamaBalance.Legacy(session, weekly, purchased)
            }
            "monthly" -> {
                require(row.keys == monthly)
                val included = row.decimal("includedBalanceUsd")
                val allowance = row.decimal("includedAllowanceUsd")
                val from = row.instant("periodFromInclusive")
                val until = row.instant("periodUntilExclusive")
                require(included != null || allowance != null || from != null || until != null || purchased != null)
                OllamaBalance.Monthly(included, allowance, from, until, purchased)
            }
            else -> throw IllegalArgumentException()
        }
        return OllamaObservation(observedAt, balance)
    }

    private fun JsonObject.window(percent: String, reset: String): OllamaBalance.Window? {
        val remaining = decimal(percent)?.also { require(it.isInPercentRange()) }
        val at = instant(reset)
        return if (remaining == null && at == null) null else OllamaBalance.Window(remaining, at)
    }

    private fun JsonObject.string(key: String): String? = getValue(key).takeUnless { it == JsonNull }?.jsonPrimitive?.let {
        require(it.isString)
        it.content
    }

    private fun JsonObject.instant(key: String): Instant? = string(key)?.let {
        require(it.length <= 37)
        Instant.parse(it).also { at -> require(at.toString() == it) }
    }

    private fun JsonObject.decimal(key: String): BigDecimal? = string(key)?.let {
        require(it.length <= 141)
        decodeDecimal(it).also { value -> require(value.precision() <= 128 && value.encodeDecimal() == it) }
    }
}
