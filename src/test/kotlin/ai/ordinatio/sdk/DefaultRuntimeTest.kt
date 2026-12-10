package ai.ordinatio.sdk

import ai.ordinatio.sdk.support.Fake
import ai.ordinatio.sdk.support.FakeTransport
import ai.ordinatio.sdk.support.TEST_BASE
import ai.ordinatio.sdk.support.TEST_KEY
import ai.ordinatio.sdk.support.blocking
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The parts of the kit that take their time, their randomness and their keys from the system: run here with the DEFAULT runtime, on the real clock. */
class DefaultRuntimeTest {
    private fun client(t: FakeTransport, retry: RetrySetting? = null, runtime: ClientRuntime = ClientRuntime()): OrdinatioClient =
        OrdinatioClient(baseUrl = TEST_BASE, apiKey = TEST_KEY, transport = t, retry = retry, runtime = runtime)

    @Test
    fun theDefaultSleepReallyWaitsTheTimeTheRetryPolicyNames() = blocking {
        val t = FakeTransport.sequence(Fake.error(429, "too_many_requests"), Fake.json(200))
        val started = System.nanoTime()
        client(t, RetrySetting.Custom(RetryOverrides(baseDelayMs = 0, maxDelayMs = 0, minDelayMs = 250))).getPeople()
        val took = (System.nanoTime() - started) / 1_000_000
        assertEquals(2, t.count)
        assertTrue(took in 230..2_500, "waited $took ms")
    }

    @Test
    fun anHttpDateRetryAfterIsResolvedAgainstTheRealClock() = blocking {
        val at = Instant.now().plusSeconds(3)
        val text = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC).format(at)
        val t = FakeTransport.sequence(Fake.error(503, headers = mapOf("retry-after" to text)), Fake.json(200))
        val started = System.nanoTime()
        client(t, RetrySetting.Custom(RetryOverrides(maxRetryAfterMs = 6_000))).getPeople()
        val took = (System.nanoTime() - started) / 1_000_000
        assertEquals(2, t.count)
        assertTrue(took in 1_200..4_500, "waited $took ms")
    }

    @Test
    fun theDefaultJitterVariesFromOneRetryToTheNext() = blocking {
        val waits = mutableListOf<Long>()
        val runtime = ClientRuntime(sleep = { waits.add(it) })
        repeat(60) {
            val t = FakeTransport.sequence(Fake.error(503), Fake.json(200))
            client(t, RetrySetting.Custom(RetryOverrides(baseDelayMs = 1_000, maxDelayMs = 1_000, minDelayMs = 0)), runtime).getPeople()
        }
        assertEquals(60, waits.size)
        assertTrue(waits.all { it in 0..1_000 }, "$waits")
        assertTrue(waits.toSet().size > 20, "the waits hardly vary: ${waits.toSet().size} different values")
        assertTrue(waits.any { it in 1..999 }, "$waits")
    }

    @Test
    fun theDefaultKeyMakerGivesAValidKeyThatIsDifferentEveryTime() = blocking {
        val t = FakeTransport.always(Fake.json(201, """{"data":{"id":"p1"}}"""))
        val c = client(t)
        repeat(5) { c.postPeople(body = PersonCreate(email = "a@x.test")) }
        val keys = t.requests.map { it.headers["Idempotency-Key"]!! }
        assertEquals(5, keys.toSet().size)
        assertTrue(keys.all(::isValidKey))
        assertNotEquals(keys[0], keys[1])
    }

    @Test
    fun theDefaultClockMovesForwardWithRealTime() {
        val runtime = ClientRuntime()
        val a = runtime.now()
        Thread.sleep(30)
        val b = runtime.now()
        assertTrue(b - a in 25..2_000, "${b - a}")
        assertTrue(a > 1_700_000_000_000L)
    }
}
