package io.github.leugenea.codexbarmobile

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale

private val maxPercent = BigDecimal(100)
private val halfPercent = BigDecimal("0.5")

internal fun BigDecimal.isInPercentRange(): Boolean = this >= BigDecimal.ZERO && this <= maxPercent

internal data class QuotaHeadline(val used: String, val left: String)

/** Display only: round used once and keep the shown pair complementary. Never use it as quota state. */
internal fun quotaHeadline(value: BigDecimal?, locale: Locale): QuotaHeadline? {
    if (value == null) return null
    // Avoid expanding a valid tiny decimal with an arbitrarily large scale.
    val whole = if (value < halfPercent) 0 else value.setScale(0, RoundingMode.HALF_UP).toInt()
    val format = NumberFormat.getIntegerInstance(locale)
    return QuotaHeadline(format.format(whole), format.format(100 - whole))
}
