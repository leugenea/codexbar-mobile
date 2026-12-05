package io.github.leugenea.codexbarmobile

import java.math.BigDecimal

private val maxPercent = BigDecimal(100)

internal fun BigDecimal.isInPercentRange(): Boolean = this >= BigDecimal.ZERO && this <= maxPercent