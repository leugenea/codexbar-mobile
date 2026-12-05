package io.github.leugenea.codexbarmobile

import android.content.Context
import android.os.Build
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme

// The SDK argument lets hosted tests exercise the legacy path; it cannot bypass the platform guard.
internal fun appColorScheme(context: Context, dark: Boolean, sdkInt: Int = Build.VERSION.SDK_INT): ColorScheme = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && sdkInt >= Build.VERSION_CODES.S ->
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    dark -> darkColorScheme()
    else -> lightColorScheme()
}
