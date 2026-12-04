package io.github.leugenea.codexbarmobile

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.edit

internal const val BACKGROUND_REFRESH_TIP_PREFS = "dashboard_tips"
internal const val BACKGROUND_REFRESH_TIP_DISMISSED = "background_refresh_dismissed"

@set:VisibleForTesting(otherwise = VisibleForTesting.NONE)
internal var appDetailsLauncher: (Context, Intent) -> Unit = { context, intent -> context.startActivity(intent) }

@Composable
internal fun BackgroundRefreshTip() {
    val context = LocalContext.current
    val preferences = remember(context) {
        context.applicationContext.getSharedPreferences(BACKGROUND_REFRESH_TIP_PREFS, Context.MODE_PRIVATE)
    }
    // Every dashboard composition reads the same installation-wide preference.
    var dismissed by remember(preferences) { mutableStateOf(preferences.getBoolean(BACKGROUND_REFRESH_TIP_DISMISSED, false)) }
    if (dismissed) return

    var showDirections by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().testTag("background-refresh-tip")) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(stringResource(R.string.background_refresh_tip), Modifier.testTag("background-refresh-tip-copy"),
                style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { showDirections = !openAppDetails(context) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("background-refresh-open-settings")) {
                    Text(stringResource(R.string.background_refresh_open_settings))
                }
                TextButton(onClick = {
                    preferences.edit { putBoolean(BACKGROUND_REFRESH_TIP_DISMISSED, true) }
                    dismissed = true
                }, modifier = Modifier.heightIn(min = 48.dp).testTag("background-refresh-dismiss")) {
                    Text(stringResource(R.string.background_refresh_got_it))
                }
            }
            if (showDirections) Text(stringResource(R.string.background_refresh_manual_directions, stringResource(R.string.app_name)),
                Modifier.testTag("background-refresh-directions").semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private fun openAppDetails(context: Context): Boolean = try {
    appDetailsLauncher(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null)))
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}