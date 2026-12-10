package ai.ordinatio.sdk

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val NOW = 1_700_000_000_000L
private val policy = RetryPolicy.DEFAULT

private fun status(code: Int, retryAfterMs: Long? = null): TryFailure = TryFailure.Status(code, retryAfterMs)

private fun next(failure: TryFailure, attempt: Int = 1, elapsed: Long = 0, retryClass: RetryClass = RetryClass.SAFE, hasKey: Boolean = false, p: RetryPolicy = policy, random: Double = 0.5): Next =
    planNext(p, attempt, elapsed, failure, retryClass, hasKey) { random }

class RetryTest {
    @Test
    fun readsWholeSecondsAndAnHttpDateInTheThreeFormats() {
        assertEquals(5_000L, parseRetryAfter("5", NOW))
        assertEquals(0L, parseRetryAfter("0", NOW))
        assertEquals(7_000L, parseRetryAfter("  7  ", NOW))
        val at = NOW + 90_000
        val http = java.time.format.DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US).withZone(java.time.ZoneOffset.UTC).format(Instant.ofEpochMilli(at))
        assertEquals(at - NOW, parseRetryAfter(http, NOW))
        val rfc850 = java.time.format.DateTimeFormatter.ofPattern("EEEE, dd-MMM-yy HH:mm:ss 'GMT'", java.util.Locale.US).withZone(java.time.ZoneOffset.UTC).format(Instant.ofEpochMilli(at))
        assertEquals(at - NOW, parseRetryAfter(rfc850, NOW))
        val asctime = java.time.format.DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", java.util.Locale.US).withZone(java.time.ZoneOffset.UTC).format(Instant.ofEpochMilli(at))
        assertEquals(at - NOW, parseRetryAfter(asctime, NOW))
    }

    @Test
    fun aSingleDigitDayIsReadInEveryFormatAsWellAsATwoDigitDay() {
        val now = Instant.parse("1994-11-06T08:49:00Z").toEpochMilli()
        assertEquals(37_000L, parseRetryAfter("Sun, 6 Nov 1994 08:49:37 GMT", now))
        assertEquals(37_000L, parseRetryAfter("Sun, 06 Nov 1994 08:49:37 GMT", now))
        assertEquals(37_000L, parseRetryAfter("Sunday, 6-Nov-94 08:49:37 GMT", now))
        assertEquals(37_000L, parseRetryAfter("Sunday, 06-Nov-94 08:49:37 GMT", now))
        assertEquals(37_000L, parseRetryAfter("Sun Nov  6 08:49:37 1994", now))
        assertEquals(37_000L, parseRetryAfter("Sun Nov 06 08:49:37 1994", now))
        assertNull(parseRetryAfter("Sun, 32 Nov 1994 08:49:37 GMT", now))
    }

    @Test
    fun aTwoDigitYearIsTheYearNearestToNowWithinFiftyYears() {
        val now2026 = Instant.parse("2026-12-10T10:00:00Z").toEpochMilli()
        assertEquals(30_000L, parseRetryAfter("Thursday, 10-Dec-26 10:00:30 GMT", now2026))
        assertEquals(0L, parseRetryAfter("Sunday, 06-Nov-94 08:49:37 GMT", now2026))
        val ahead = parseRetryAfter("Thursday, 10-Dec-66 10:00:00 GMT", now2026)!!
        val year = 365L * 24 * 60 * 60 * 1000
        assertTrue(ahead in 39 * year..41 * year, "$ahead")
    }

    @Test
    fun aDateInThePastIsAWaitOfZero() {
        assertEquals(0L, parseRetryAfter("Wed, 21 Oct 2015 07:28:00 GMT", NOW))
    }

    @Test
    fun aMissingNegativeFractionalOrUnreadableValueIsNotGiven() {
        for (bad in listOf(null, "", " ", "-5", "1.5", "NaN", "Infinity", "1e3", "abc 12", "Wed, 99 Foo 2015 07:28:00 GMT", "٣", "５", "12 seconds", "Wed, 21 Oct 2015 07:28:00 UTC", "Wed, 21 Oct 2015 07:28:00 +0000")) {
            assertNull(parseRetryAfter(bad, NOW), "value: $bad")
        }
    }

    @Test
    fun aHugeNumberOfSecondsDoesNotOverflow() {
        assertEquals(Long.MAX_VALUE, parseRetryAfter("99999999999999999999", NOW))
        assertEquals(Long.MAX_VALUE, parseRetryAfter((Long.MAX_VALUE / 1000 + 1).toString(), NOW))
        assertEquals((Long.MAX_VALUE / 1000) * 1000, parseRetryAfter((Long.MAX_VALUE / 1000).toString(), NOW))
    }

    @Test
    fun aNeverCallIsNeverRepeatedWhateverWentWrong() {
        for (failure in listOf(status(429), status(503, 1000), status(502), TryFailure.Network, TryFailure.Timeout)) {
            for (key in listOf(true, false)) assertFalse(mayRetry(RetryClass.NEVER, key, failure), "$failure key=$key")
        }
    }

    @Test
    fun aCallThatMakesSomethingIsRepeatedOnlyWithItsKey() {
        for (failure in listOf(status(429), status(503, 1000), TryFailure.Network, TryFailure.Timeout)) {
            assertFalse(mayRetry(RetryClass.WITH_KEY, false, failure), "$failure")
            assertTrue(mayRetry(RetryClass.WITH_KEY, true, failure), "$failure")
        }
    }

    @Test
    fun aBareGatewayStatusCountsForAKeyedCreateOnlyWhenTheServerSaidWhenToComeBack() {
        for (code in listOf(502, 503, 504)) {
            assertFalse(mayRetry(RetryClass.WITH_KEY, true, status(code)), "$code")
            assertTrue(mayRetry(RetryClass.WITH_KEY, true, status(code, 2000)), "$code")
            assertTrue(mayRetry(RetryClass.SAFE, false, status(code)), "$code")
            assertTrue(mayRetry(RetryClass.IDEMPOTENT, false, status(code)), "$code")
        }
    }

    @Test
    fun otherStatusesAreNotRepeated() {
        for (code in listOf(400, 401, 404, 409, 422, 500, 501, 505)) {
            for (cls in listOf(RetryClass.SAFE, RetryClass.IDEMPOTENT, RetryClass.WITH_KEY)) assertFalse(mayRetry(cls, true, status(code, 1000)), "$code $cls")
        }
    }

    @Test
    fun backoffIsARandomPointUnderADoublingStepThatStopsAtTheCap() {
        assertEquals(0L, backoffMs(policy, 1) { 0.0 })
        assertEquals(250L, backoffMs(policy, 1) { 0.5 })
        assertEquals(500L, backoffMs(policy, 2) { 0.5 })
        assertEquals(1000L, backoffMs(policy, 3) { 0.5 })
        assertEquals(4000L, backoffMs(policy, 20) { 0.5 })
        assertEquals(7999L, backoffMs(policy, 20) { 0.9999 })
        assertEquals(8000L, backoffMs(policy, 20) { 5.0 })
        assertEquals(0L, backoffMs(policy, 20) { -5.0 })
    }

    @Test
    fun theServersWaitWinsOverABackoff() {
        assertEquals(Next.Retry(3000), next(status(429, 3000)))
    }

    @Test
    fun itStopsAtTheLastAttemptOverTheTimeBudgetOrWhenTheServerAsksTooLong() {
        assertEquals(Next.Stop, next(status(429), attempt = 4))
        assertEquals(Next.Retry(1000), next(status(429), attempt = 3))
        assertEquals(Next.Stop, next(status(429), elapsed = 59_950, random = 0.99, attempt = 3))
        assertEquals(Next.Stop, next(status(429, 30_001)))
        assertEquals(Next.Retry(30_000), next(status(429, 30_000)))
    }

    @Test
    fun itNeverWaitsLessThanTheFloorEvenForRetryAfterZeroOrAJitterOfZero() {
        assertEquals(Next.Retry(100), next(status(429, 0)))
        assertEquals(Next.Retry(100), next(TryFailure.Network, random = 0.0))
    }

    @Test
    fun theFloorCountsInTheTimeBudget() {
        assertEquals(Next.Stop, next(status(429, 0), elapsed = 59_950))
        assertEquals(Next.Retry(100), next(status(429, 0), elapsed = 59_900))
    }

    @Test
    fun itNeverRetriesACallTheRulesForbid() {
        assertEquals(Next.Stop, next(TryFailure.Network, retryClass = RetryClass.NEVER))
        assertEquals(Next.Stop, next(TryFailure.Network, retryClass = RetryClass.WITH_KEY, hasKey = false))
        assertEquals(Next.Stop, next(status(500)))
    }

    @Test
    fun hasTheDocumentedDefaults() {
        assertEquals(RetryPolicy(4, 500, 8_000, 60_000, 30_000, 100), RetryPolicy.DEFAULT)
        assertEquals(RetryPolicy.DEFAULT, resolvePolicy(listOf(null, null)))
    }

    @Test
    fun aLaterLayerBeatsAnEarlierOneAndANullValueKeepsTheLayerBelow() {
        val p = resolvePolicy(listOf(RetrySetting.Custom(RetryOverrides(maxAttempts = 2, baseDelayMs = 10)), RetrySetting.Custom(RetryOverrides(maxAttempts = 3, maxDelayMs = 99))))
        assertEquals(3, p.maxAttempts)
        assertEquals(10L, p.baseDelayMs)
        assertEquals(99L, p.maxDelayMs)
        assertEquals(60_000L, p.maxElapsedMs)
    }

    @Test
    fun offMeansOneTryAndALaterLayerCanRaiseItAgain() {
        assertEquals(1, resolvePolicy(listOf(RetrySetting.Off)).maxAttempts)
        assertEquals(3, resolvePolicy(listOf(RetrySetting.Off, RetrySetting.Custom(RetryOverrides(maxAttempts = 3)))).maxAttempts)
        assertEquals(1, resolvePolicy(listOf(RetrySetting.Custom(RetryOverrides(maxAttempts = 3)), RetrySetting.Off)).maxAttempts)
    }

    @Test
    fun refusesNumbersThatCannotWork() {
        for (bad in listOf(RetryOverrides(maxAttempts = 0), RetryOverrides(maxAttempts = -1), RetryOverrides(maxAttempts = 1001), RetryOverrides(baseDelayMs = -1), RetryOverrides(maxDelayMs = -1), RetryOverrides(maxElapsedMs = -1), RetryOverrides(maxRetryAfterMs = -1), RetryOverrides(minDelayMs = -1), RetryOverrides(minDelayMs = MAX_TIMEOUT_MS + 1))) {
            assertFailsWith<OrdinatioUsageException>("$bad") { resolvePolicy(listOf(RetrySetting.Custom(bad))) }
        }
    }

    @Test
    fun aTimeoutIsOneToTwoToThe31MinusOneMilliseconds() {
        assertEquals(1L, assertTimeout(1))
        assertEquals(Int.MAX_VALUE.toLong(), assertTimeout(Int.MAX_VALUE.toLong()))
        assertFailsWith<OrdinatioUsageException> { assertTimeout(0) }
        assertFailsWith<OrdinatioUsageException> { assertTimeout(Int.MAX_VALUE.toLong() + 1) }
        assertFailsWith<OrdinatioUsageException> { assertTimeout(-5) }
    }

    @Test
    fun theLimitsThemselvesAreAllowed() {
        resolvePolicy(listOf(RetrySetting.Custom(RetryOverrides(maxAttempts = 1000, baseDelayMs = MAX_TIMEOUT_MS, maxDelayMs = MAX_TIMEOUT_MS, maxElapsedMs = 0, maxRetryAfterMs = 0, minDelayMs = 0))))
        assertEquals(1000, MAX_ATTEMPTS_LIMIT)
    }

    @Test
    fun addingTheElapsedTimeAndTheWaitCannotOverflowTheRetryingJustStops() {
        val huge = policy.copy(maxElapsedMs = Long.MAX_VALUE, maxRetryAfterMs = Long.MAX_VALUE)
        assertEquals(Next.Stop, planNext(huge, 1, Long.MAX_VALUE - 10, status(429, Long.MAX_VALUE), RetryClass.SAFE, false) { 0.5 })
        assertEquals(Next.Stop, planNext(huge, 1, Long.MAX_VALUE, status(429, 5_000), RetryClass.SAFE, false) { 0.5 })
        assertEquals(Next.Retry(5_000), planNext(huge, 1, 1_000, status(429, 5_000), RetryClass.SAFE, false) { 0.5 })
    }

    @Test
    fun theBackoffOfAnyAttemptWithHugeNumbersIsANumberNotATrap() {
        val huge = policy.copy(baseDelayMs = Long.MAX_VALUE, maxDelayMs = Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE, backoffMs(huge, 40) { 1.0 })
        assertTrue(backoffMs(huge, 1_000_000) { 0.5 } > 0)
        assertEquals(0L, backoffMs(huge, 0) { 0.0 })
    }

    @Test
    fun aLayerThatNamesOnlyOneNumberKeepsTheOtherNumbersOfTheLayersBelow() {
        val p = resolvePolicy(listOf(RetrySetting.Custom(RetryOverrides(maxAttempts = 2, minDelayMs = 7)), RetrySetting.Custom(RetryOverrides(maxElapsedMs = 5_000))))
        assertEquals(2, p.maxAttempts)
        assertEquals(7L, p.minDelayMs)
        assertEquals(5_000L, p.maxElapsedMs)
        assertEquals(RetryPolicy.DEFAULT.baseDelayMs, p.baseDelayMs)
        assertEquals(RetryPolicy.DEFAULT.maxRetryAfterMs, p.maxRetryAfterMs)
    }

    @Test
    fun aLowerLayersNumbersSurviveAnUpperLayerThatDoesNotNameThem() {
        val p = resolvePolicy(listOf(
            RetrySetting.Custom(RetryOverrides(maxElapsedMs = 1_234, maxRetryAfterMs = 2_345, baseDelayMs = 11, maxDelayMs = 22)),
            RetrySetting.Custom(RetryOverrides(maxAttempts = 3)),
        ))
        assertEquals(3, p.maxAttempts)
        assertEquals(1_234L, p.maxElapsedMs)
        assertEquals(2_345L, p.maxRetryAfterMs)
        assertEquals(11L, p.baseDelayMs)
        assertEquals(22L, p.maxDelayMs)
        assertEquals(RetryPolicy.DEFAULT.minDelayMs, p.minDelayMs)
    }

    @Test
    fun theDoublingStopsAtThirtyStepsSoALargeAttemptNumberNeverWrapsAround() {
        val p = policy.copy(baseDelayMs = 1, maxDelayMs = Long.MAX_VALUE)
        assertEquals(1L shl 30, backoffMs(p, 31) { 1.0 })
        assertEquals(1L shl 30, backoffMs(p, 200) { 1.0 })
        assertEquals(1L shl 30, backoffMs(p, 1_000_000) { 1.0 })
        assertEquals(1L shl 29, backoffMs(p, 30) { 1.0 })
        assertEquals(1L, backoffMs(p, 1) { 1.0 })
    }
}
