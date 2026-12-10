package io.github.leugenea.codexbarmobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.leugenea.codexbarmobile.usage.Completeness

/** Always-visible, read-only inventory. C1/B1 still own every count, state and expiry. */
@Composable
internal fun BankedResetCard(model: PresentedBankedResetSection, time: PhoneTimeConfiguration) {
    val count = DashboardPresentation.inventoryCount(model.entitlements)
    val title = if (count == null) stringResource(R.string.dashboard_banked_unknown)
        else stringResource(R.string.dashboard_banked_count, count)
    val pattern = android.text.format.DateFormat.getBestDateTimePattern(time.locale, "MMMdHHmm")
    UsageDetailsCard(title, "banked-disclosure") {
        BankedCardStatus(model)
        if (model.entitlements.items.isNotEmpty()) {
            BankedTableHeader()
            model.entitlements.items.forEachIndexed { index, item ->
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                BankedTableRow(item, index, time, pattern)
            }
        }
    }
}

@Composable
internal fun UsageDetailsCard(title: String, tag: String, details: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth().testTag(tag)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.testTag("$tag-title").semantics { heading() })
            details()
        }
    }
}

@Composable
private fun BankedCardStatus(model: PresentedBankedResetSection) {
    Text(stringResource(DashboardPresentation.entitlementState(model.entitlements.state)),
        Modifier.testTag("banked-disclosure-status"))
    if (model.stale) Text(stringResource(R.string.dashboard_banked_stale))
    if (model.entitlements.completeness == Completeness.PARTIAL)
        Text(stringResource(R.string.dashboard_banked_partial))
}

@Composable
private fun BankedTableHeader() {
    Row(Modifier.fillMaxWidth().testTag("banked-disclosure-header").semantics { hideFromAccessibility() },
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.dashboard_banked_expires), Modifier.weight(1f).semantics { hideFromAccessibility() },
            style = MaterialTheme.typography.labelLarge)
        Text(stringResource(R.string.dashboard_banked_remaining), Modifier.weight(1f).semantics { hideFromAccessibility() },
            style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.End)
    }
}

@Composable
private fun BankedTableRow(item: PresentedEntitlementItem, index: Int, time: PhoneTimeConfiguration, pattern: String) {
    val expiry = item.source.value?.expiresAt?.value?.takeIf { item.expiry.absolute != null }
        ?.let { TimePresentation.chartTime(it, time.zone, time.locale, pattern) }
    val status = stringResource(DashboardPresentation.bankedItemState(item.state))
    val remaining = if (item.state == EntitlementState.KNOWN)
        item.expiry.remaining?.let { remainingTimeLabel(it) } ?: status else status
    val description = bankedRowDescription(item, index, expiry, status)
    Row(Modifier.fillMaxWidth().testTag("banked-disclosure-item-$index").semantics(mergeDescendants = true) {
        contentDescription = description
    }, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(expiry ?: stringResource(R.string.dashboard_banked_missing_expiry),
            Modifier.weight(1f).testTag("banked-disclosure-expiry-$index").semantics { hideFromAccessibility() })
        Text(remaining, Modifier.weight(1f).testTag("banked-disclosure-remaining-$index")
            .semantics { hideFromAccessibility() }, textAlign = TextAlign.End)
    }
}

@Composable
private fun bankedRowDescription(item: PresentedEntitlementItem, index: Int, expiry: String?, status: String): String {
    val datedExpired = expiry != null && item.state == EntitlementState.EXPIRED
    val expiryFact = when {
        expiry == null -> stringResource(R.string.dashboard_banked_expiry_unknown)
        datedExpired -> stringResource(R.string.dashboard_banked_expired_on, expiry)
        else -> stringResource(R.string.dashboard_banked_expires_on, expiry)
    }
    val remainingFact = when {
        datedExpired -> null
        item.state == EntitlementState.KNOWN -> relativeLabel(item.expiry)
        else -> stringResource(R.string.dashboard_banked_state, status)
    }
    return stringResource(R.string.dashboard_banked_row, index + 1,
        DashboardPresentation.bankedRowDetails(expiryFact, remainingFact))
}
