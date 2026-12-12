package io.github.leugenea.codexbarmobile

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale

private val maxPercent = BigDecimal(100)
private val halfPercent = BigDecimal("0.5")

internal fun BigDecimal.isInPercentRange(): Boolean = this >= BigDecimal.ZERO && this <= maxPercent

/** UI only; source values are already validated in 0..100. */
internal fun quotaHeadlinePercent(value: BigDecimal, locale: Locale): String {
    // Avoid expanding a valid tiny decimal with an arbitrarily large scale.
    val whole = if (value < halfPercent) 0 else value.setScale(0, RoundingMode.HALF_UP).toInt()
    return NumberFormat.getIntegerInstance(locale).format(whole)
}
