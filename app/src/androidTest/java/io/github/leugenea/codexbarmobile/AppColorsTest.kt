package io.github.leugenea.codexbarmobile

import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppColorsTest {
    @Test fun android11UsesExistingLightAndDarkPalettesWithoutReadingPlatformColors() {
        val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun getResources(): Resources = error("The static fallback must not request platform colors")
        }
        for (dark in listOf(false, true)) {
            val expected = if (dark) darkColorScheme() else lightColorScheme()
            val actual = appColorScheme(context, dark, Build.VERSION_CODES.R)
            assertEquals("Primary (dark=$dark)", expected.primary, actual.primary)
            assertEquals("Background (dark=$dark)", expected.background, actual.background)
            assertEquals("Content (dark=$dark)", expected.onBackground, actual.onBackground)
            assertEquals("Error (dark=$dark)", expected.error, actual.error)
        }
    }
}

/** Independent paint oracle: read the platform palette using the real Activity and effective night mode. */
internal fun ActivityScenario<MainActivity>.expectedRootColorScheme(): ColorScheme {
    lateinit var expected: ColorScheme
    onActivity { activity ->
        val dark = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        expected = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                if (dark) dynamicDarkColorScheme(activity) else dynamicLightColorScheme(activity)
            dark -> darkColorScheme()
            else -> lightColorScheme()
        }
    }
    return expected
}
