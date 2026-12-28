package io.github.leugenea.codexbarmobile

import io.github.leugenea.codexbarmobile.transport.ReadError
import io.github.leugenea.codexbarmobile.transport.ReadOperation
import io.github.leugenea.codexbarmobile.usage.*
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/** Literal UI projections over synthetic A1/B2 observations; B1 owns all reset arithmetic. */
class UsagePresentationTest {
    @Test fun everyConnectionPhaseHasAnExplicitStatusAndNeverLeaksRetiredFacts() {
        val expected = mapOf(
            ConnectionPhase.RESTORING to UsageScreenStatus.CONNECTING,
            ConnectionPhase.IDLE to UsageScreenStatus.DISCONNECTED,
            ConnectionPhase.AUTHENTICATING to UsageScreenStatus.CONNECTING,
            ConnectionPhase.READING to UsageScreenStatus.CURRENT,
            ConnectionPhase.OBSERVED to UsageScreenStatus.CURRENT,
            ConnectionPhase.RESTORED to UsageScreenStatus.CURRENT,
            ConnectionPhase.CANCELLED to UsageScreenStatus.DISCONNECTED,
            ConnectionPhase.SIGNING_OUT to UsageScreenStatus.CONNECTING,
            ConnectionPhase.SIGNED_OUT to UsageScreenStatus.DISCONNECTED,
            ConnectionPhase.REAUTH_REQUIRED to UsageScreenStatus.REAUTHORIZE,
            ConnectionPhase.FAILED to UsageScreenStatus.ERROR,
        )
        val retained = refresh(observation())
        expected.forEach { (phase, status) ->
            val model = present(ConnectionState(phase, refresh = retained))
            assertEquals(phase.name, status, model.status)
            val connected = phase in setOf(ConnectionPhase.READING, ConnectionPhase.OBSERVED, ConnectionPhase.RESTORED)
            assertEquals(connected, model.windows.first().percent != null)
            assertSame(if (connected) retained.usage.success?.usage else null, model.observation)
            assertEquals(if (connected) NOW else null, model.observation?.observedAt)
            val eligible = connected && phase != ConnectionPhase.READING
            assertEquals(eligible, UsagePresentation.refreshEligible(ConnectionState(phase, refresh = retained)))
            val inFlight = ConnectionState(phase, refresh = retained.copy(refreshing = true))
            assertEquals(connected, UsagePresentation.refreshing(inFlight))
            assertEquals(eligible, UsagePresentation.refreshEligible(inFlight))
        }
    }

    @Test fun initialLoadingDormantAndUnavailableDoNotInventZeroUsage() {
        val dormant = present(ConnectionState(ConnectionPhase.RESTORED))
        assertEquals(UsageScreenStatus.UNAVAILABLE, dormant.status)
        assertNull(dormant.observation)
        val loading = present(ConnectionState(ConnectionPhase.READING, refresh = UsageRefreshState(refreshing = true)))
        assertEquals(UsageScreenStatus.LOADING, loading.status)
        assertTrue(loading.refreshing)
        loading.windows.forEach { assertNull(it.percent); assertNull(it.progress); assertNull(it.reset) }
        val unavailable = model(UsageNormalizer.normalize(UsageInput(), NOW, NOW))
        assertEquals(UsageScreenStatus.CURRENT, unavailable.status)
        assertEquals(UsageWindowStatus.UNAVAILABLE, unavailable.windows.first().status)
        assertEquals(R.string.live_flag_unknown, unavailable.allowedResource)
    }

    @Test fun fractionalPrecisionAndLocaleAreRetainedWithoutIntegerRounding() {
        val usage = observation(percent = BigDecimal("12.345678901234567890"))
        val english = model(usage).windows.first()
        assertEquals(BigDecimal("12.345678901234567890"), english.percent)
        assertEquals("12.345678901234567890", UsagePresentation.decimal(requireNotNull(english.percent), Locale.US))
        assertEquals(0.12345679f, english.progress!!, 0.00000001f)
        assertEquals(UsageWindowStatus.AVAILABLE, english.status)
        val german = UsagePresentation.present(ConnectionState(ConnectionPhase.OBSERVED, refresh = refresh(usage)), ZoneOffset.UTC, Locale.GERMANY)
        assertEquals("12,345678901234567890", UsagePresentation.decimal(requireNotNull(german.windows.first().percent), Locale.GERMANY))
        assertEquals(NOW, german.observation!!.observedAt)
    }

    @Test fun extremeFractionExponentsStayExactWithoutPlainStringExpansionOrScaleOverflow() {
        listOf("1E-100000000", "1E-2147483647", "0E-2147483647").forEach { text ->
            val window = model(observation(percent = BigDecimal(text))).windows.first()
            assertEquals(BigDecimal(text), window.percent)
            assertEquals(text, UsagePresentation.decimal(requireNotNull(window.percent), Locale.US))
            assertEquals(0f, window.progress!!, 0f)
            assertEquals(UsageWindowStatus.AVAILABLE, window.status)
        }
    }

    @Test fun quotaPairRoundsUsedHalfUpOnceWithoutChangingSourceProgressOrExhaustion() {
        val cases = listOf(
            Triple("0", "0", "100"), Triple("0.49999999999999999999", "0", "100"), Triple("0.5000", "1", "99"),
            Triple("12.49999999999999999999", "12", "88"), Triple("12.5000", "13", "87"), Triple("12.50000000000000000001", "13", "87"),
            Triple("99.49", "99", "1"), Triple("99.5", "100", "0"), Triple("100.00", "100", "0"),
            Triple("1E-100000000", "0", "100"), Triple("1E-2147483647", "0", "100"), Triple("0E-2147483647", "0", "100"),
            Triple("0E+2147483647", "0", "100"), Triple("1E+2", "100", "0"),
        )
        for ((reported, used, left) in cases) {
            val exact = BigDecimal(reported)
            assertEquals(reported, QuotaHeadline(used, left), quotaHeadline(exact, Locale.US))
        }
        val window = model(observation(percent = BigDecimal("99.50000"))).windows.first()
        assertEquals(BigDecimal("99.50000"), window.percent)
        assertEquals(0.995f, window.progress!!, 0f)
        assertEquals(UsageWindowStatus.AVAILABLE, window.status)
        assertEquals(QuotaHeadline("١٣", "٨٧"), quotaHeadline(BigDecimal("12.5"), Locale.forLanguageTag("ar-EG-u-nu-arab")))
        assertNull(quotaHeadline(null, Locale.US))
    }

    @Test fun weeklyOnlyPrimaryIsLabelledWeeklyAndFiveHourStaysUnavailable() {
        val usage = observation(seconds = 604800)
        val windows = model(usage).windows
        assertEquals(listOf(WindowKind.FIVE_HOUR, WindowKind.WEEKLY), windows.map { it.kind })
        assertEquals(R.string.live_five_hour, windows[0].labelResource)
        assertEquals("live-five-hour", windows[0].tag)
        assertEquals(UsageWindowStatus.UNAVAILABLE, windows[0].status)
        assertNull(windows[0].percent)
        assertEquals(R.string.live_weekly, windows[1].labelResource)
        assertEquals("live-weekly", windows[1].tag)
        assertEquals(BigDecimal("12.5"), windows[1].percent)
        assertEquals(0.125f, windows[1].progress!!, 0f)
    }

    @Test fun missingResetKeepsUsageButNeverInventsADate() {
        val window = model(observation(reset = Input.Missing)).windows.first()
        assertEquals(BigDecimal("12.5"), window.percent)
        assertEquals(TimeState.UNKNOWN_TARGET, window.reset!!.state)
        assertNull(window.reset.absolute)
        assertNull(window.reset.remaining)
    }

    @Test fun knownResetUsesB1AbsoluteRelativeSubHourAndAwaitingRefreshWithoutZeroing() {
        val usage = observation(reset = Input.Value(TARGET.epochSecond))
        val time = model(usage).windows.first().reset!!
        assertEquals(AbsoluteTime("Oct 9, 2026", "14:00", null), time.absolute)
        assertEquals(RemainingTime(1, 14, 59), time.remaining)
        val near = present(ConnectionState(ConnectionPhase.OBSERVED, refresh = refresh(usage).copy(evaluatedAt = TARGET.minusSeconds(1))))
        assertEquals(TimeState.FUTURE, near.windows.first().reset!!.state)
        val passed = present(ConnectionState(ConnectionPhase.OBSERVED, refresh = refresh(usage).copy(evaluatedAt = TARGET)))
        assertEquals(TimeState.AWAITING_REFRESH, passed.windows.first().reset!!.state)
        assertEquals(TimeSnapshot.STALE, passed.windows.first().reset!!.snapshot)
        assertEquals(BigDecimal("12.5"), passed.windows.first().percent)
    }

    @Test fun timeProjectionRetainsRepeatedHourOffsetsAndUnknownClock() {
        val usage = observation(reset = Input.Value(Instant.parse("2026-11-01T06:30:00Z").epochSecond))
        val state = ConnectionState(ConnectionPhase.OBSERVED, refresh = refresh(usage))
        val time = UsagePresentation.present(state, ZoneId.of("America/New_York"), Locale.US).windows.first().reset!!
        assertEquals(AbsoluteTime("Nov 1, 2026", "01:00", "-05:00"), time.absolute)
        val unknown = present(ConnectionState(ConnectionPhase.OBSERVED, refresh = refresh(usage).copy(evaluatedAt = null)))
        assertEquals(TimeState.UNKNOWN_CLOCK, unknown.windows.first().reset!!.state)
        assertNotNull(unknown.windows.first().reset!!.absolute)
    }

    @Test fun acceptedWeeklyPairUsesOriginalAbsoluteForCountdownAndKeepsClockAndConflictStatesDistinct() {
        val observed = Instant.parse("2026-10-08T00:00:00.250Z")
        fun usage(relative: Long) = UsageNormalizer.normalize(UsageInput(primary = Input.Value(WindowInput(
            Input.Value(604800), Input.Value(BigDecimal("12.345678901234567890")),
            Input.Value(1791594000), Input.Value(relative)))), observed, observed)
        val source = usage(176400)
        val endpoint = EndpointObservation(ReadOperation.USAGE, observedAt = observed, usage = source)
        val cached = UsageRefreshState(usage = RefreshedEndpoint(endpoint, endpoint, 250), evaluatedAt = observed)
        fun weekly(at: Instant?, stale: Boolean = false) = present(ConnectionState(ConnectionPhase.OBSERVED,
            refresh = cached.copy(evaluatedAt = at, usage = cached.usage.copy(stale = stale)))).windows[1]
        val current = weekly(observed)
        assertEquals(BigDecimal("12.345678901234567890"), current.percent)
        assertEquals(AbsoluteTime("Oct 10, 2026", "01:00", null), current.reset!!.absolute)
        assertEquals(RemainingTime(2, 0, 59), current.reset.remaining)
        assertEquals(TimeState.FUTURE, weekly(Instant.parse("2026-10-10T00:59:59Z")).reset!!.state)
        val passed = weekly(Instant.parse("2026-10-10T01:00:00Z"))
        assertEquals(TimeState.AWAITING_REFRESH, passed.reset!!.state)
        assertEquals(TimeSnapshot.STALE, passed.reset.snapshot)
        assertEquals(current.percent, passed.percent)
        assertEquals(current.reset.absolute, passed.reset.absolute)
        assertEquals(TimeState.UNKNOWN_CLOCK, weekly(null).reset!!.state)
        assertEquals(TimeSnapshot.CLOCK_BEFORE_OBSERVATION, weekly(NOW).reset!!.snapshot)
        assertEquals(TimeSnapshot.STALE, weekly(observed, stale = true).reset!!.snapshot)
        val conflict = model(usage(176460)).windows[1]
        assertEquals(TimeState.DISCREPANT, conflict.reset!!.state)
        assertNull(conflict.reset.absolute)
        assertNull(conflict.reset.remaining)
        assertEquals(current.percent, conflict.percent)
        assertEquals(Instant.parse("2026-10-10T01:00:00.250Z"), source.weekly.candidates.single().reset.relativeDerived.value)
    }

    @Test fun exhaustedAndZeroBarsNeverGrantOrDenyProviderPermission() {
        val exhausted = model(observation(BigDecimal("100.00"), allowed = Input.Value(true), limit = Input.Value(false)))
        assertEquals(BigDecimal("100.00"), exhausted.windows.first().percent)
        assertEquals(1f, exhausted.windows.first().progress!!, 0f)
        assertEquals(UsageWindowStatus.EXHAUSTED, exhausted.windows.first().status)
        assertEquals(R.string.live_allowed, exhausted.allowedResource)
        assertEquals(R.string.live_limit_not_reached, exhausted.limitResource)
        val zero = model(observation(BigDecimal.ZERO, allowed = Input.Value(false), limit = Input.Value(true)))
        assertEquals(BigDecimal("0"), zero.windows.first().percent)
        assertEquals(UsageWindowStatus.AVAILABLE, zero.windows.first().status)
        assertEquals(R.string.live_not_allowed, zero.allowedResource)
        assertEquals(R.string.live_limit_reached, zero.limitResource)
    }

    @Test fun staleErrorAndRefreshingAreIndependentAndRetainSuccessfulNumbers() {
        val success = refresh(observation()).usage
        val attempt = EndpointObservation(ReadOperation.USAGE, error = ReadError.FORBIDDEN)
        val state = ConnectionState(ConnectionPhase.OBSERVED, refresh = UsageRefreshState(
            success.copy(attempt = attempt, stale = true), evaluatedAt = NOW, refreshing = true))
        val model = present(state)
        assertEquals(UsageScreenStatus.ERROR, model.status)
        assertEquals(R.string.live_forbidden, model.errorResource)
        assertTrue(model.stale)
        assertTrue(model.refreshing)
        assertTrue(UsagePresentation.refreshEligible(state))
        assertEquals(BigDecimal("12.5"), model.windows.first().percent)
        assertEquals(TimeSnapshot.STALE, model.windows.first().reset!!.snapshot)
        assertEquals("The retained measurement clock is not the failed attempt clock", NOW, model.observation!!.observedAt)
        val stale = present(ConnectionState(ConnectionPhase.OBSERVED, refresh = refresh(observation()).copy(usage = success.copy(stale = true))))
        assertEquals(UsageScreenStatus.STALE, stale.status)
    }

    @Test fun heldRefreshAndTransientFailureKeepTheOriginalFreshObservation() {
        val accepted = observation()
        val refresh = refresh(accepted)
        val loading = present(ConnectionState(ConnectionPhase.READING, refresh = refresh.copy(refreshing = true)))
        assertEquals(UsageScreenStatus.CURRENT, loading.status)
        assertTrue(loading.refreshing)
        assertSame(accepted, loading.observation)

        val attempt = EndpointObservation(ReadOperation.USAGE, observedAt = NOW.plusSeconds(60), error = ReadError.TRANSIENT)
        val failed = present(ConnectionState(ConnectionPhase.OBSERVED, refresh = refresh.copy(usage = refresh.usage.failed(attempt))))
        assertEquals(UsageScreenStatus.ERROR, failed.status)
        assertEquals(R.string.live_transient, failed.errorResource)
        assertFalse(failed.stale)
        assertSame(accepted, failed.observation)
        assertEquals(NOW, failed.observation?.observedAt)
    }

    @Test fun everyReadErrorHasExplicitCopyAndReauthorizationIsDistinct() {
        val expected = mapOf(
            ReadError.REAUTHORIZE to R.string.live_reauthorize, ReadError.FORBIDDEN to R.string.live_forbidden,
            ReadError.RATE_LIMITED to R.string.live_rate_limited, ReadError.TRANSIENT to R.string.live_transient,
            ReadError.INVALID_RESPONSE to R.string.live_invalid_response, ReadError.BODY_TOO_LARGE to R.string.live_invalid_response,
            ReadError.CANCELLED to R.string.live_cancelled, ReadError.DEADLINE_EXCEEDED to R.string.live_deadline,
            ReadError.OPERATION_NOT_ALLOWED to R.string.live_operation_unsupported,
        )
        expected.forEach { (error, resource) ->
            val attempt = EndpointObservation(ReadOperation.USAGE, error = error, notBeforeMillis = 120000)
            val state = ConnectionState(ConnectionPhase.OBSERVED, refresh = UsageRefreshState(usage = RefreshedEndpoint(attempt = attempt)))
            val model = present(state)
            assertEquals(resource, model.errorResource)
            assertEquals(if (error == ReadError.REAUTHORIZE) UsageScreenStatus.REAUTHORIZE else UsageScreenStatus.ERROR, model.status)
            assertTrue(UsagePresentation.refreshEligible(state))
            assertNull(model.windows.first().percent)
        }
    }

    @Test fun inventoryErrorOrStalenessDoesNotRewriteUsageStatusOrItsClock() {
        val refreshed = refresh(observation())
        val inventory = RefreshedEndpoint(attempt = EndpointObservation(ReadOperation.RESET_INVENTORY, error = ReadError.FORBIDDEN), stale = true)
        val model = present(ConnectionState(ConnectionPhase.OBSERVED, refresh = refreshed.copy(inventory = inventory)))
        assertEquals(UsageScreenStatus.CURRENT, model.status)
        assertFalse(model.stale)
        assertNull(model.errorResource)
        assertEquals(RemainingTime(1, 14, 59), model.windows.first().reset!!.remaining)
    }

    @Test fun malformedPercentageKeepsKnownResetAndMalformedResetKeepsKnownPercentage() {
        val badPercent = UsageNormalizer.normalize(UsageInput(primary = Input.Value(WindowInput(
            Input.Value(18000), Input.Invalid, Input.Value(TARGET.epochSecond)))), NOW, NOW)
        val percentage = model(badPercent).windows.first()
        assertEquals(UsageWindowStatus.MALFORMED, percentage.status)
        assertTrue(percentage.malformed)
        assertNull(percentage.percent)
        assertEquals(AbsoluteTime("Oct 9, 2026", "14:00", null), percentage.reset!!.absolute)
        val reset = model(observation(reset = Input.Invalid)).windows.first()
        assertTrue(reset.malformed)
        assertEquals(BigDecimal("12.5"), reset.percent)
        assertEquals(TimeState.UNKNOWN_TARGET, reset.reset!!.state)
        assertEquals(Knowledge.MALFORMED, reset.reset.targetKnowledge)
    }

    @Test fun ambiguousWindowsNeverChooseACandidateAndUnsupportedKnowledgeIsExplicit() {
        val window = WindowInput(Input.Value(18000), Input.Value(BigDecimal("7.25")))
        val ambiguous = model(UsageNormalizer.normalize(UsageInput(primary = Input.Value(window), secondary = Input.Value(window)), NOW, NOW)).windows.first()
        assertEquals(UsageWindowStatus.AMBIGUOUS, ambiguous.status)
        assertNull(ambiguous.percent)
        assertNull(ambiguous.reset)
        val source = observation().fiveHour.candidates.single()
        val unsupported = observation().copy(fiveHour = WindowSelection(SelectionState.KNOWN,
            listOf(source.copy(usedPercent = Field(Knowledge.UNSUPPORTED)))))
        assertEquals(UsageWindowStatus.UNSUPPORTED, model(unsupported).windows.first().status)
        val absent = observation().copy(fiveHour = WindowSelection(SelectionState.KNOWN, emptyList()))
        assertEquals(UsageWindowStatus.UNAVAILABLE, model(absent).windows.first().status)
    }

    @Test fun unknownMalformedAndUnsupportedFlagsAreNotGuessed() {
        val usage = observation()
        listOf(Knowledge.UNAVAILABLE to R.string.live_flag_unknown,
            Knowledge.MALFORMED to R.string.live_flag_malformed,
            Knowledge.UNSUPPORTED to R.string.live_flag_unsupported).forEach { (knowledge, resource) ->
            val model = model(usage.copy(allowed = Field(knowledge), limitReached = Field(knowledge)))
            assertEquals(resource, model.allowedResource)
            assertEquals(resource, model.limitResource)
        }
        assertEquals(R.string.live_flag_unknown, model(usage.copy(allowed = Field(Knowledge.KNOWN))).allowedResource)
    }

    private fun observation(percent: BigDecimal = BigDecimal("12.5"), seconds: Long = 18000,
        reset: Input<Any> = Input.Value(TARGET.epochSecond), allowed: Input<Any> = Input.Value(true),
        limit: Input<Any> = Input.Value(false)) = UsageNormalizer.normalize(UsageInput(
            primary = Input.Value(WindowInput(Input.Value(seconds), Input.Value(percent), reset)),
            allowed = allowed, limitReached = limit), NOW, NOW)

    private fun refresh(usage: UsageObservation): UsageRefreshState {
        val endpoint = EndpointObservation(ReadOperation.USAGE, status = 200, observedAt = NOW, usage = usage)
        return UsageRefreshState(usage = RefreshedEndpoint(endpoint, endpoint, 0), evaluatedAt = NOW)
    }
    private fun model(usage: UsageObservation) = present(ConnectionState(ConnectionPhase.OBSERVED, refresh = refresh(usage)))
    private fun present(state: ConnectionState) = UsagePresentation.present(state, ZoneOffset.UTC, Locale.US)

    private companion object {
        val NOW: Instant = Instant.parse("2026-10-08T00:00:00Z")
        val TARGET: Instant = Instant.parse("2026-10-09T14:59:59Z")
    }
}
