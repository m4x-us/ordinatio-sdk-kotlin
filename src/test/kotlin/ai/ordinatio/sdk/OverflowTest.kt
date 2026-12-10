@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.ordinatio.sdk

import ai.ordinatio.sdk.support.Clock
import ai.ordinatio.sdk.support.Fake
import ai.ordinatio.sdk.support.FakeTransport
import ai.ordinatio.sdk.support.TEST_BASE
import ai.ordinatio.sdk.support.TEST_KEY
import ai.ordinatio.sdk.support.thrown
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class OverflowTest {
    @Test
    fun aWaitIsNeverLongerThanTheTimeBudgetWhateverTheNumbersAre() {
        val random = Random(42)
        repeat(2_000) {
            val p = RetryPolicy(
                random.nextInt(1, 50), random.nextLong(0, MAX_TIMEOUT_MS), random.nextLong(0, MAX_TIMEOUT_MS), random.nextLong(0, MAX_TIMEOUT_MS), random.nextLong(0, MAX_TIMEOUT_MS), random.nextLong(0, MAX_TIMEOUT_MS),
            )
            val elapsed = random.nextLong(0, MAX_TIMEOUT_MS)
            val next = planNext(p, random.nextInt(1, 50), elapsed, TryFailure.Status(429, if (random.nextBoolean()) random.nextLong(0, Long.MAX_VALUE) else null), RetryClass.SAFE, false) { random.nextDouble() }
            if (next is Next.Retry) assertTrue(elapsed + next.waitMs <= p.maxElapsedMs, "$p $elapsed $next")
        }
    }

    @Test
    fun aRetryAfterOf99999999999999999999EndsTheRetryingWithTheServersErrorAtOnce() = runTest {
        val clock = Clock()
        val t = FakeTransport.always(Fake.error(429, "too_many_requests", headers = mapOf("retry-after" to "99999999999999999999")))
        val e = thrown<OrdinatioApiException> { OrdinatioClient(baseUrl = TEST_BASE, apiKey = TEST_KEY, transport = t, runtime = clock.runtime()).getPeople() }
        assertEquals(1, t.count)
        assertEquals(Long.MAX_VALUE, e.retryAfterMs)
        assertTrue(clock.waits.isEmpty())
    }

    @Test
    fun aClientWithTheBiggestAllowedNumbersStillWaitsABoundedTimeAndRetriesOnceTheServerAsksForALongOne() = runTest {
        val clock = Clock()
        val t = FakeTransport.sequence(Fake.error(429, "too_many_requests", headers = mapOf("retry-after" to "1000000")), Fake.json(200))
        val big = RetryOverrides(maxAttempts = 1000, baseDelayMs = MAX_TIMEOUT_MS, maxDelayMs = MAX_TIMEOUT_MS, maxElapsedMs = MAX_TIMEOUT_MS, maxRetryAfterMs = MAX_TIMEOUT_MS, minDelayMs = MAX_TIMEOUT_MS)
        OrdinatioClient(baseUrl = TEST_BASE, apiKey = TEST_KEY, transport = t, runtime = clock.runtime(), retry = RetrySetting.Custom(big)).getPeople()
        assertEquals(2, t.count)
        assertEquals(listOf(MAX_TIMEOUT_MS), clock.waits)
    }

    @Test
    fun theDefaultSleepTakesAnyNumberAndStopsWhenItsCoroutineIsCancelled() = runTest {
        val runtime = ClientRuntime()
        var finished = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) { runtime.sleep(Long.MAX_VALUE); finished = true }
        runCurrent()
        job.cancelAndJoin()
        assertTrue(!finished)
        val negative = launch { runtime.sleep(-5); runtime.sleep(0) }
        negative.join()
        assertTrue(negative.isCompleted)
    }
}
