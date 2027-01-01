package io.github.leugenea.codexbarmobile

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*

/** Hosted phone settings, restored even on failure; never replaces the production composition. */
internal class HistoryAcceptanceSettings(private val traceFontScale: Boolean = false) {
    private var originalNight: String? = null
    private var originalFont: String? = null
    private var originalSize: String? = null
    private var fontApplyExit: String? = null

    fun narrowPhone() {
        val sizes = shell("wm size")
        check(originalSize == null) { "Narrow size already installed" }
        originalSize = Regex("""Override size: (\d+x\d+)""").find(sizes)?.groupValues?.get(1) ?: "reset"
        val effective = Regex("""(?:Physical|Override) size: (\d+)x(\d+)""").findAll(sizes).last()
        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        val width = kotlin.math.round(320 * density).toInt()
        shell("wm size ${width}x${effective.groupValues[2]}")
    }

    fun apply(dark: Boolean, font: Float) {
        if (originalNight == null) {
            originalNight = Regex("Night mode: (auto|no|yes)").find(shell("cmd uimode night"))?.groupValues?.get(1)
            originalFont = shell("settings get system font_scale")
        }
        requireNotNull(originalNight) { "Cannot restore hosted night mode" }
        require(originalFont == "null" || originalFont!!.toFloatOrNull() != null)
        shell("cmd uimode night ${if (dark) "yes" else "no"}")
        val command = "settings put system font_scale $font"
        if (traceFontScale && font == 2f && Build.VERSION.SDK_INT >= 31) {
            fontApplyExit = fontCommandExit(command)
        } else shell(command)
    }

    fun restore() {
        val night = originalNight
        val font = originalFont
        val applyExit = fontApplyExit
        originalNight = null
        originalFont = null
        fontApplyExit = null
        var restoreExit: String? = null
        try { if (night != null) shell("cmd uimode night $night") }
        finally {
            try {
                if (font != null) restoreExit = restoreFont(font, applyExit != null)
            } finally {
                val size = originalSize
                originalSize = null
                if (size != null) shell("wm size $size")
            }
        }
        if (applyExit != null) {
            fontReceipt("restore baseline=${fontScaleField(font)} applyExit=$applyExit restoreExit=$restoreExit")
        }
    }

    private fun restoreFont(font: String, trace: Boolean): String? {
        val command = if (font == "null") "settings delete system font_scale" else "settings put system font_scale $font"
        if (trace && Build.VERSION.SDK_INT >= 31) return fontCommandExit(command)
        shell(command)
        return null
    }

    fun observe(compose: ComposeTestRule, scenario: ActivityScenario<MainActivity>, landscape: Boolean,
        dark: Boolean, font: Float) {
        val expected = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        scenario.onActivity { it.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        var last = "not observed"
        var outcome = "failed"
        try {
            compose.waitUntil("real Activity orientation=$expected dark=$dark fontScale=$font", 8_000) {
                var ready = false
                scenario.onActivity {
                    val config = it.resources.configuration
                    val night = config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                    last = "orientation=${config.orientation}, dark=$night, fontScale=${config.fontScale}"
                    ready = config.orientation == expected && night == dark && config.fontScale == font
                }
                ready
            }
            outcome = "ready"
        } catch (error: ComposeTimeoutException) {
            throw AssertionError("Production Activity effective configuration: $last", error)
        } finally {
            fontApplyExit?.let {
                fontReceipt("observe=$outcome expectedOrientation=$expected expectedDark=$dark expectedScale=$font " +
                    "baseline=${fontScaleField(originalFont)} applyExit=$it activity=[$last]")
            }
        }
        compose.waitForIdle()
    }

    private fun shell(command: String): String {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText().trim() }
    }

    @RequiresApi(31)
    private fun fontCommandExit(command: String): String =
        shellScript("$command </dev/null >/dev/null 2>&1\nprintf '%s\\n' \$?\n").toIntOrNull()?.toString() ?: "unavailable"

    private fun fontReceipt(event: String) {
        if (Build.VERSION.SDK_INT < 31) return
        // Android 16: SettingsService GET returns the stored value (null if absent); ATMS's
        // mGlobalConfiguration line starts with Configuration.toString()'s fontScale field.
        // Filter on-device: only the user ID and these two fields cross the shell pipe.
        val fields = runCatching { shellScript("""
            user=${'$'}(timeout 2 cmd activity get-current-user 2>/dev/null)
            case "${'$'}user" in ''|*[!0-9]*) user=;; esac
            printf '%s\n' "${'$'}user"
            if [ -n "${'$'}user" ]; then
                stored=${'$'}(timeout 2 settings --user "${'$'}user" get system font_scale 2>/dev/null)
            fi
            printf '%s\n' "${'$'}stored"
            dumpsys -t 2 activity processes 2>/dev/null | sed -n 's/^ *mGlobalConfiguration: {\([^ ]*\) .*/\1/p'
        """.trimIndent() + "\n").lines() }.getOrNull().orEmpty()
        val user = fields.getOrNull(0)?.toIntOrNull()?.toString() ?: "unavailable"
        val stored = fontScaleField(fields.getOrNull(1))
        val global = fontScaleField(fields.getOrNull(2))
        Log.i("SettingsFontDiagnostic", "$event user=$user stored=$stored global=$global")
    }

    private fun fontScaleField(raw: String?): String = when {
        raw == "null" -> "absent"
        raw?.toFloatOrNull()?.isFinite() == true -> raw
        else -> "unavailable"
    }

    @RequiresApi(31)
    private fun shellScript(script: String): String {
        val (output, input) = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommandRw("sh -s")
        return ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { reader ->
            ParcelFileDescriptor.AutoCloseOutputStream(input).bufferedWriter().use { it.write(script) }
            reader.readText().trimEnd()
        }
    }
}
