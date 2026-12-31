package io.github.leugenea.codexbarmobile

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.leugenea.codexbarmobile.history.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.math.BigDecimal
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Actual production Canvas/semantics/layout/pixels; synthetic data and hosted-only execution. */
@RunWith(AndroidJUnit4::class)
class HistoryChartComponentTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val fixture = HistoryNavigationFixture()
    @Before fun prepareOwner() { fixture.prepare() }
    @After fun cleanupOwner() { fixture.cleanup() }
    private var density = 0f
    private var fontScale = 0f
    private var orientation = 0
    private var renderedLocale = ""
    private var measured = Color.Unspecified
    private var nominal = Color.Unspecified
    private val five = "history-chart-five-hour"

    @Test fun singleMeasuredTickAndDashedNominalAreSeparateActualPixels() {
        val plot = HistoryTextFixture.plot()
        launch(plot).use {
            counts("Measured observations: 1 · Measured connections: 0 · Nominal reference lines: 1")
            compose.onNodeWithTag("history-chart-weekly-counts").assertTextEquals(
                "Measured observations: 1 · Measured connections: 0 · Nominal reference lines: 1")
            verifyLabels("$five-title", "$five-legend", "$five-first", "$five-last")
            compose.onNodeWithTag("$five-first").assertTextEquals("Time axis start: Oct 8, 20:00")
            compose.onNodeWithTag("$five-last").assertTextEquals("Time axis end: Oct 9, 01:00")
            withCanvas { bitmap ->
                observationPixels(bitmap, plot.fiveHour)
                // Independent sampled diagonal: a solid reference fails the required gaps.
                val hits = (15..70).map { n -> pixelMatches(bitmap, n / 100.0, n / 100.0, nominal) }
                assertTrue("Dashed reference needs actual painted pixels", hits.count { it } >= 10)
                assertTrue("Dashed reference needs actual unpainted gaps", hits.count { !it } >= 10)
            }
            withCanvas("history-chart-weekly") { bitmap -> observationPixels(bitmap, plot.weekly) }
            verifyLabels("history-chart-weekly-title", "history-chart-weekly-first", "history-chart-weekly-last")
            compose.onNodeWithTag("history-chart-weekly-first").assertTextEquals(
                "Time axis start: Oct 2, 01:00")
            capture("history-chart-reference-portrait-light", plot, dark = false)
            compose.onNodeWithTag("$five-canvas", useUnmergedTree = true).assert(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
            click("history-details-toggle")
            val scope = hasTestTag("history-charts") or hasAnyAncestor(hasTestTag("history-charts"))
            compose.onAllNodes(scope and hasText("Measured used percent (exact %): 12.345678901234567890"),
                useUnmergedTree = true).assertCountEquals(1)
            compose.onAllNodes(scope and hasText("Observed-only delta (percentage points): -67.655006969815432110"),
                useUnmergedTree = true).assertCountEquals(1)
            compose.onAllNodes(scope and SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion),
                useUnmergedTree = true).assertCountEquals(0)
            compose.onAllNodes(scope and SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription),
                useUnmergedTree = true).assertCountEquals(0)
            compose.onAllNodesWithText("Reset: Oct 9, 2026, 01:00").assertCountEquals(2)
        }
    }

    @Test fun connectedMeasurementsDrawStraightEdgesAndPercentAxisInDarkPortrait() {
        val plot = HistoryTextFixture.plot(HistoryChartFixture.page(spread = true))
        launch(plot, dark = true).use { scenario ->
            counts("Measured observations: 4 · Measured connections: 3 · Nominal reference lines: 0")
            verifyLabels("$five-title", "$five-legend", "$five-counts", "$five-first", "$five-last")
            val scope = hasAnyAncestor(hasTestTag(five))
            for (value in listOf("100%", "50%", "0%")) compose.onAllNodes(scope and hasText(value)).assertCountEquals(1)
            withCanvas { bitmap ->
                observationPixels(bitmap, plot.fiveHour)
                edgePixels(bitmap, plot.fiveHour)
                trendPixels(bitmap, plot.fiveHour)
            }
            capture("history-chart-measured-portrait-dark", plot, dark = true)
            val full = HistoryTextFixture.plot(HistoryChartFixture.fullWindowPage())
            render(scenario, full, dark = true)
            withCanvas { clippedWindowTrendPixels(it, full.fiveHour) }
        }
    }

    @Test fun gapsCorrectionsAndResetChangesHaveContinuousPaintInLandscapeDark() {
        val correction = HistoryTextFixture.plot(HistoryChartFixture.page(correction = true))
        val changedReset = HistoryTextFixture.plot(HistoryChartFixture.page(changedReset = true))
        val gapped = HistoryTextFixture.plot(HistoryChartFixture.page(gap = true))
        launch(correction, landscape = true, dark = true).use { scenario ->
            boundaryPixels(correction)
            render(scenario, changedReset, dark = true)
            boundaryPixels(changedReset)
            render(scenario, gapped, dark = true)
            boundaryPixels(gapped)
            capture("history-chart-gap-landscape-dark", gapped, dark = true)
            click("history-details-toggle")
            click("history-next")
            click("history-next")
            compose.onNodeWithText("Gap reason (unknown means no recorded reason): background").performScrollTo().assertIsDisplayed()
        }
    }

    @Test fun emptyStatusOnlyLoadingAndErrorsNeverInventACanvasOrZero() {
        launch(HistoryTextFixture.plot(emptyList())).use { scenario ->
            val sources = listOf(HistoryTextFixture.plot(emptyList()), HistoryTextFixture.plot(listOf(HistoryTextFixture.gap())),
                HistoryPlotInputs.project(HistoryGraphSnapshot(HistoryReadiness.LOADING)),
                HistoryPlotInputs.project(HistoryGraphSnapshot(HistoryReadiness.ERROR, problem = HistoryRecorderProblem.READ_FAILURE)))
            for (plot in sources) {
                render(scenario, plot)
                compose.onNodeWithTag("$five-canvas").assertDoesNotExist()
                compose.onNodeWithTag("$five-no-geometry").assertExists()
                counts("Measured observations: 0 · Measured connections: 0 · Nominal reference lines: 0")
                compose.onNodeWithTag("history-readiness").assertTextEquals(
                    InstrumentationRegistry.getInstrumentation().targetContext.getString(historyStateResource(plot.source.readiness)))
                verifyLabels("$five-content", "$five-no-geometry")
            }
        }
    }

    @Test fun typedUnavailableGeometryAndUnderflowKeepExactFactsInsteadOfClamping() {
        val capacity = HistoryChartFixture.invalidGeometry(BigDecimal("0." + "1".repeat(1025)))
        launch(capacity).use { scenario ->
            counts("Measured observations: 0 · Measured connections: 0 · Nominal reference lines: 0")
            verifyLabels("$five-geometry-DECIMAL_CAPACITY")
            withCanvas { bitmap -> assertFalse(pixelMatches(bitmap, 0.5, 0.0, measured)) }
            capture("history-chart-invalid-portrait-light", capacity, dark = false)
            render(scenario, HistoryChartFixture.invalidGeometry(BigDecimal("101")))
            verifyLabels("$five-geometry-OUTSIDE_VALUE_DOMAIN")
            counts("Measured observations: 0 · Measured connections: 0 · Nominal reference lines: 0")
            click("history-details-toggle")
            compose.onNodeWithText("Measured used percent (exact %): 101").performScrollTo().assertIsDisplayed()
            val tiny = HistoryChartFixture.invalidGeometry(BigDecimal("1E-10000"))
            render(scenario, tiny)
            verifyLabels("$five-underflow")
            withCanvas { observationPixels(it, tiny.fiveHour) }
            click("history-details-toggle")
            compose.onNodeWithText("Measured used percent (exact %): 1E-10000").performScrollTo().assertIsDisplayed()
        }
    }

    @Test fun unknownBaselineLargeFontKeepsSinglePointCompleteLabelsAndReachableDetails() {
        val plot = HistoryTextFixture.plot(listOf(HistoryTextFixture.measured(reset = false)))
        launch(plot, font = 2f).use {
            counts("Measured observations: 1 · Measured connections: 0 · Nominal reference lines: 0")
            verifyLabels("$five-title", "$five-legend", "$five-counts", "$five-no-baseline", "$five-first", "$five-last")
            withCanvas { observationPixels(it, plot.fiveHour) }
            capture("history-chart-unknown-large-font", plot, dark = false)
            click("history-details-toggle")
            compose.onNodeWithText("Measured used percent (exact %): 12.345678901234567890").performScrollTo().assertIsDisplayed()
            compose.onAllNodesWithText("Baseline and delta unavailable: unkeyed reset").onFirst().performScrollTo().also(::assertLayout)
            compose.onNodeWithTag("history-previous").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("history-next").performScrollTo().assertIsDisplayed()
            assertEquals(2f, fontScale)
        }
    }

    @Test fun lineEndpointsAreInsetWithoutPointMarkersInLandscapeLight() {
        val plot = HistoryTextFixture.plot(HistoryChartFixture.page(endpoints = true))
        launch(plot, landscape = true).use { scenario ->
            verifyLabels("$five-title", "$five-legend", "$five-first", "$five-last")
            withCanvas { bitmap ->
                observationPixels(bitmap, plot.fiveHour)
                edgePixels(bitmap, plot.fiveHour)
                val inset = 8 * density
                for (point in plot.fiveHour.segments.flatMap { it.points }) {
                    val position = point.position as PlotPosition.Available
                    val x = (inset + position.x * (bitmap.width - 2 * inset)).roundToInt()
                    val y = (inset + (1 - position.y) * (bitmap.height - 2 * inset)).roundToInt()
                    assertTrue(x - density >= 0 && x + density < bitmap.width)
                    assertTrue(y - density >= 0 && y + density < bitmap.height)
                    // A former 4dp-radius point marker would paint this off-line pixel.
                    assertFalse(colorMatches(bitmap.getPixel(x, y + (3 * density).roundToInt()), measured))
                }
            }
            capture("history-chart-measured-landscape-light", plot, dark = false)
            // The identical plotted facts do get a marker in Usage. Draw it at the
            // upper-right edge without putting it in the trend clip or on earlier points.
            render(scenario, plot, compact = true)
            withCanvas("usage-chart-edge") { bitmap ->
                val pixels = HistoryAcceptancePixels(bitmap, Rect(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat()), density)
                pixels.marker(PlotPosition.Available(1.0, 1.0, PlotRenderDetail.APPROXIMATE), measured.toArgb())
                val below = -3f * density / (bitmap.height - 16 * density)
                assertFalse(pixelMatches(bitmap, 0.0, below.toDouble(), measured))
            }
        }
    }

    private fun launch(plot: HistoryPlotSnapshot, landscape: Boolean = false, dark: Boolean = false,
        font: Float = 1f): ActivityScenario<MainActivity> {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario.onActivity { it.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        val expected = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        try {
            compose.waitUntil(10_000) {
                var actual = 0
                scenario.onActivity { actual = it.resources.configuration.orientation }
                actual == expected
            }
            // Default launch now attaches the real observer before the component replaces content.
            // Isolate that owner so this synthetic component campaign cannot activate a retained session.
            awaitConnectionScreen(compose, fixture.owner)
            assertEquals(0L, fixture.transport.requests.get())
            render(scenario, plot, dark, font)
            settleConnectionCommands(compose, fixture.owner, "component replacement retires launcher observer")
            assertEquals(0L, fixture.transport.requests.get())
        } catch (error: Throwable) { scenario.close(); throw AssertionError("Chart fixture orientation/render readiness", error) }
        return scenario
    }

    private fun render(scenario: ActivityScenario<MainActivity>, plot: HistoryPlotSnapshot, dark: Boolean = false,
        font: Float = 1f, compact: Boolean = false) {
        scenario.onActivity { activity -> activity.setContent {
            val sourceDensity = LocalDensity.current
            val configuration = LocalConfiguration.current
            CompositionLocalProvider(LocalDensity provides Density(sourceDensity.density, font)) {
                val effective = LocalDensity.current
                MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                    val colors = MaterialTheme.colorScheme
                    SideEffect {
                        density = effective.density
                        fontScale = effective.fontScale
                        orientation = configuration.orientation
                        renderedLocale = configuration.locales[0].toLanguageTag()
                        measured = colors.primary
                        nominal = colors.onSurfaceVariant
                    }
                    Surface(Modifier.fillMaxSize().testTag("history-chart-fixture")) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                            val zone = ZoneId.of("UTC")
                            if (compact) CompactHistoryChart(historyChartDrawing(plot.fiveHour), plot.fiveHour.measuredDomain?.time,
                                PhoneTimeConfiguration(zone, Locale.US), "usage-chart-edge", "Five-hour window") {}
                            else HistoryChartComponent(plot, HistoryChartFixture.at, zone, Locale.US)
                        }
                    }
                }
            }
        } }
        compose.waitForIdle()
        compose.onNodeWithTag(if (compact) "usage-chart-edge" else "history-charts").assertExists()
    }

    private fun counts(text: String) = compose.onNodeWithTag("$five-counts").assertTextEquals(text)
    private fun click(tag: String) { compose.onNodeWithTag(tag).performScrollTo().performClick(); compose.waitForIdle() }
    private fun verifyLabels(vararg tags: String) { tags.forEach { assertLayout(compose.onNodeWithTag(it).performScrollTo()) } }

    private fun assertLayout(node: SemanticsNodeInteraction) {
        node.assertIsDisplayed()
        val results = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        assertTrue("Native text layout required", results.isNotEmpty())
        for (layout in results) {
            assertFalse("No height overflow", layout.didOverflowHeight)
            assertTrue(layout.lineCount > 0)
            assertEquals(layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1))
            for (line in 0 until layout.lineCount) {
                assertFalse(layout.isLineEllipsized(line))
                assertTrue(layout.getLineLeft(line) >= 0 && layout.getLineRight(line) <= layout.size.width)
            }
        }
        val bounds = node.fetchSemanticsNode().boundsInRoot
        val root = compose.onNodeWithTag("history-chart-fixture").fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.left >= root.left && bounds.right <= root.right)
    }

    private fun withCanvas(tag: String = five, oracle: (Bitmap) -> Unit) {
        val node = compose.onNodeWithTag("$tag-canvas", useUnmergedTree = true).performScrollTo()
        node.assertIsDisplayed()
        val bounds = node.fetchSemanticsNode().boundsInRoot
        val root = compose.onNodeWithTag("history-chart-fixture").fetchSemanticsNode().boundsInRoot
        assertTrue("Entire Canvas must be root-contained", bounds.left >= root.left && bounds.top >= root.top &&
            bounds.right <= root.right && bounds.bottom <= root.bottom)
        val bitmap = node.captureToImage().asAndroidBitmap()
        try { oracle(bitmap) } finally { bitmap.recycle() }
    }

    private fun observationPixels(bitmap: Bitmap, series: HistoryPlotSeries) {
        val points = series.segments.flatMap { it.points }.map { it.position as PlotPosition.Available }
        assertTrue("Positive observation evidence required", points.isNotEmpty())
        points.forEach { point -> assertTrue("Actual measured line or singleton tick at $point", pixelMatches(bitmap, point.x, point.y, measured)) }
    }

    private fun boundaryPixels(plot: HistoryPlotSnapshot) {
        counts("Measured observations: 4 · Measured connections: 3 · Nominal reference lines: 0")
        withCanvas { bitmap ->
            observationPixels(bitmap, plot.fiveHour)
            edgePixels(bitmap, plot.fiveHour)
            val a = plot.fiveHour.segments[0].points.last().position as PlotPosition.Available
            val b = plot.fiveHour.segments[1].points.first().position as PlotPosition.Available
            assertTrue("Continuous measured bridge across a supplied run boundary",
                pixelMatches(bitmap, (a.x + b.x) / 2, (a.y + b.y) / 2, measured))
        }
    }

    private fun edgePixels(bitmap: Bitmap, series: HistoryPlotSeries) {
        val edges = historyChartDrawing(series).measured
        assertTrue("Positive straight-edge evidence required", edges.isNotEmpty())
        for ((one, two) in edges) {
            for (fraction in listOf(0.25, 0.5, 0.75)) {
                assertTrue("Actual straight measured connection", pixelMatches(bitmap,
                    one.x + (two.x - one.x) * fraction, one.y + (two.y - one.y) * fraction, measured))
            }
        }
    }

    private fun trendPixels(bitmap: Bitmap, series: HistoryPlotSeries) {
        val line = historyChartDrawing(series).trend!!
        val expected = measured.copy(alpha = 0.45f).compositeOver(Color(bitmap.getPixel(0, 0)))
        val hits = (15..70).map { n ->
            val fraction = n / 100.0
            pixelMatches(bitmap, line.start.x + (line.end.x - line.start.x) * fraction,
                line.start.y + (line.end.y - line.start.y) * fraction, expected)
        }
        assertTrue("Translucent trend has actual painted pixels", hits.count { it } >= 10)
        assertTrue("Trend is dashed, not solid", hits.count { !it } >= 10)
        assertNotEquals("Trend is not opaque measured paint", measured.toArgb(), expected.toArgb())
    }

    private fun clippedWindowTrendPixels(bitmap: Bitmap, series: HistoryPlotSeries) {
        val line = historyChartDrawing(series).trend!!
        assertEquals(0.0, line.start.x, 0.0)
        assertEquals(1.0, line.end.x, 0.0)
        assertEquals(-1.0, line.start.y, 1e-12)
        assertEquals(2.0, line.end.y, 1e-12)
        val expected = measured.copy(alpha = 0.45f).compositeOver(Color(bitmap.getPixel(0, 0)))
        // Outside the measured interval, inside the visible clipped trend; nominal is elsewhere.
        val hits = (340..395).map { n ->
            val x = n / 1000.0
            pixelMatches(bitmap, x, line.start.y + (line.end.y - line.start.y) * x, expected)
        }
        assertTrue("Full-window extension has painted translucent dashes", hits.count { it } >= 3)
        assertTrue("Full-window extension still has dash gaps", hits.count { !it } >= 3)
        val inset = 8 * density
        // Sweep the upper inset along the hypothetical unclipped line, not a single
        // pixel that could happen to be a dash gap. This spans more than the 4dp off phase.
        val outside = (8..49).map { n ->
            val yFraction = 1 + n / 1000.0
            val xFraction = (yFraction - line.start.y) / (line.end.y - line.start.y)
            val x = (inset + xFraction * (bitmap.width - 2 * inset)).roundToInt()
            val y = (inset + (1 - yFraction) * (bitmap.height - 2 * inset)).roundToInt()
            colorMatches(bitmap.getPixel(x, y), expected)
        }
        assertFalse("Trend paint is clipped above the percent plot across dash phases", outside.any { it })
    }

    private fun pixelMatches(bitmap: Bitmap, x: Double, y: Double, expected: Color): Boolean {
        // Independently register Canvas-local expected fractions with observed native density/size.
        val inset = 8 * density
        val px = (inset + x * (bitmap.width - 2 * inset)).roundToInt()
        val py = (inset + (1 - y) * (bitmap.height - 2 * inset)).roundToInt()
        return colorMatches(bitmap.getPixel(px, py), expected)
    }

    private fun colorMatches(actual: Int, expected: Color): Boolean {
        val target = expected.toArgb()
        return listOf(0, 8, 16).all { shift -> abs(((actual shr shift) and 255) - ((target shr shift) and 255)) <= 12 }
    }

    private fun capture(name: String, plot: HistoryPlotSnapshot, dark: Boolean) {
        // Pixels sampled above came from the actual Canvas, never from a synthetic bitmap.
        val canvas = compose.onNodeWithTag("$five-canvas", useUnmergedTree = true).performScrollTo().fetchSemanticsNode().boundsInRoot
        val directory = File(requireNotNull(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")), "history-chart")
        assertTrue(directory.isDirectory || directory.mkdirs())
        val bitmap = compose.onNodeWithTag("history-chart-fixture").captureToImage().asAndroidBitmap()
        try {
            File(directory, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val drawing = historyChartDrawing(plot.fiveHour)
            val metadata = JSONObject().put("synthetic", true).put("name", name).put("api", Build.VERSION.SDK_INT)
                .put("width", bitmap.width).put("height", bitmap.height).put("density", density).put("fontScale", fontScale)
                .put("orientation", orientation).put("dark", dark).put("renderedLocale", renderedLocale)
                .put("scope", "native chart component with accessible text; no live provider or production navigation")
                .put("observationCount", drawing.observations.size).put("connectionCount", drawing.measured.size).put("referenceCount", drawing.nominal.size)
                .put("trendCount", if (drawing.trend == null) 0 else 1)
                .put("trendPixelOraclePassed", name == "history-chart-measured-portrait-dark")
                .put("canvasLeft", canvas.left).put("canvasTop", canvas.top).put("canvasRight", canvas.right).put("canvasBottom", canvas.bottom)
                .put("pixelOraclePassed", true)
            File(directory, "$name.json").writeText(metadata.toString(2))
        } finally { bitmap.recycle() }
    }
}
