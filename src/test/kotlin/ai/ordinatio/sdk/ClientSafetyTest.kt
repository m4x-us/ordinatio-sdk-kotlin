@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.ordinatio.sdk

import ai.ordinatio.sdk.support.Clock
import ai.ordinatio.sdk.support.Fake
import ai.ordinatio.sdk.support.FakeTransport
import ai.ordinatio.sdk.support.TEST_BASE
import ai.ordinatio.sdk.support.TEST_KEY
import ai.ordinatio.sdk.support.header
import ai.ordinatio.sdk.support.makeClient
import ai.ordinatio.sdk.support.thrown
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val CANARY = "crb_live_CANARY_9f3a1c7e"

private fun trace(e: Throwable): String = StringWriter().also { e.printStackTrace(PrintWriter(it)) }.toString()

class ClientSafetyTest {
    @Test
    fun doesNotFollowARedirectAndSaysWhyAny3xxAnAnswerFromAnotherAddressOrOneThePlatformSaysWasRedirected() = runTest {
        for (response in listOf(
            Fake.json(302, "", headers = mapOf("location" to "https://other.test/")),
            Fake.json(301, ""), Fake.json(399, ""), Fake.json(307, ""),
            TransportResponse(200, body = "{}".encodeToByteArray(), url = "https://evil.test/api/v1/people"),
            TransportResponse(200, body = "{}".encodeToByteArray(), url = "https://app.example.test.evil.test/api/v1/people"),
            TransportResponse(200, body = "{}".encodeToByteArray(), url = "https://app.example.test:8443/api/v1/people"),
            TransportResponse(200, body = "{}".encodeToByteArray(), redirected = true),
        )) {
            val error = thrown<OrdinatioNetworkException> { makeClient(FakeTransport.always(response)).getPeople() }
            assertEquals(OrdinatioNetworkException.Reason.REDIRECT, error.reason)
            assertTrue(error.message!!.contains("does not follow redirects"))
        }
    }

    @Test
    fun anAnswerFromTheSameOriginWithAnExplicitDefaultPortIsNotARedirect() = runTest {
        val t = FakeTransport.always(TransportResponse(200, body = """{"data":[],"next_cursor":null}""".encodeToByteArray(), url = "https://APP.example.test:443/api/v1/people"))
        assertEquals(0, makeClient(t).getPeople().data.size)
    }

    @Test
    fun aRedirectOnACallThatMustNeverRepeatIsNotRepeatedAndCountsTheTries() = runTest {
        val t = FakeTransport.always(Fake.json(302, ""))
        val error = thrown<OrdinatioNetworkException> { makeClient(t).postEmailsByIdReply(id = "e1", body = EmailReply(body = "x")) }
        assertEquals(1, t.count)
        assertEquals(1, error.attempts)
        assertFalse(error.outcomeUnknown)
        assertFalse(error.isRetryable)
    }

    @Test
    fun neverPutsTheKeyInAUrlAnErrorADescriptionOrAThrownObject() = runTest {
        val t = FakeTransport.always(Fake.error(500, message = "Boom."))
        val client = OrdinatioClient(baseUrl = TEST_BASE, apiKey = CANARY, transport = t, runtime = Clock().runtime(), retry = RetrySetting.Off)
        val errors = listOf<Throwable>(
            thrown<OrdinatioApiException> { client.getPeople() },
            thrown<OrdinatioNetworkException> { OrdinatioClient(baseUrl = TEST_BASE, apiKey = CANARY, transport = FakeTransport { _, _ -> throw Fake.dropped() }, retry = RetrySetting.Off).getPeople() },
            thrown<OrdinatioUsageException> { client.getPeopleById(id = "") },
            thrown<OrdinatioNetworkException> { OrdinatioClient(baseUrl = TEST_BASE, apiKey = CANARY, transport = FakeTransport.always(Fake.json(302, ""))).getPeople() },
        )
        for (e in errors) {
            assertFalse(trace(e).contains(CANARY), e.toString())
            assertFalse(e.toString().contains(CANARY))
        }
        assertFalse(client.toString().contains(CANARY))
        assertEquals("OrdinatioClient($TEST_BASE)", client.toString())
        assertTrue(t.requests.none { it.url.contains(CANARY) })
        assertFalse(t.requests.single().toString().contains(CANARY))
    }

    @Test
    fun theKeyNeverPrintsFromTheSecretWrapper() {
        val s = Secret(CANARY)
        assertFalse("$s".contains(CANARY))
        assertFalse(s.toString().contains(CANARY))
        assertEquals("•••", s.toString())
    }

    @Test
    fun aRequestPrintsWithoutItsKeyOrCookieInEveryWayItCanBePrinted() {
        val r = TransportRequest("https://x.test/a", "GET", mapOf("Authorization" to "Bearer $CANARY", "Cookie" to "sid=SECRETCOOKIE", "Accept" to "application/json"), null)
        for (text in listOf(r.toString(), "$r", r.toString().lowercase())) {
            assertFalse(text.contains(CANARY))
            assertFalse(text.contains("SECRETCOOKIE", ignoreCase = true))
        }
        assertTrue(r.toString().contains("Accept=application/json"))
    }

    @Test
    fun theHeaderNamesThatHoldSecretsAreMaskedWhateverTheirLetterCase() {
        for (name in listOf("Authorization", "authorization", "AUTHORIZATION", "Cookie", "cookie", "COOKIE")) {
            val r = TransportRequest("https://x.test/a", "GET", mapOf(name to "SECRETVALUE", "Accept" to "application/json"), null)
            assertFalse(r.toString().contains("SECRETVALUE"), name)
            assertTrue(r.toString().contains("$name=•••"), name)
        }
    }

    @Test
    fun aKeyTokenOrUserAgentThatCannotGoInAHeaderIsRefusedWithoutEchoingIt() {
        for (bad in listOf("has space", "new\nline", "tab\there", "é-key", "", "ctl\u0001")) {
            val e = assertFailsWith<OrdinatioUsageException>("[$bad]") { OrdinatioClient(baseUrl = TEST_BASE, apiKey = bad) }
            assertFalse(bad.isNotEmpty() && e.message!!.contains(bad))
        }
        for (bad in listOf("", "new\nline", "é")) assertFailsWith<OrdinatioUsageException>("[$bad]") { OrdinatioClient(baseUrl = TEST_BASE, apiKey = "k", userAgent = bad) }
    }

    @Test
    fun aTokenFromTheProviderThatCannotBeSentIsRefusedBeforeSending() = runTest {
        val t = FakeTransport.always(Fake.json(200))
        val client = OrdinatioClient(baseUrl = TEST_BASE, tokenProvider = { "bad token\n" }, transport = t)
        val e = thrown<OrdinatioUsageException> { client.getPeople() }
        assertFalse(e.message!!.contains("bad token"))
        assertEquals(0, t.count)
    }

    @Test
    fun needsExactlyOneWayToSignInASafeBaseUrlAndSaneNumbers() {
        assertFailsWith<OrdinatioUsageException> { OrdinatioClient(baseUrl = TEST_BASE) }
        assertFailsWith<OrdinatioUsageException> { OrdinatioClient(baseUrl = TEST_BASE, apiKey = "k", tokenProvider = { "t" }) }
        assertFailsWith<OrdinatioUsageException> { OrdinatioClient(baseUrl = "http://example.test/api", apiKey = "k") }
        assertFailsWith<OrdinatioUsageException> { OrdinatioClient(baseUrl = TEST_BASE, apiKey = "k", timeoutMs = 0) }
        assertFailsWith<OrdinatioUsageException> { OrdinatioClient(baseUrl = TEST_BASE, apiKey = "k", retry = RetrySetting.Custom(RetryOverrides(maxAttempts = 0))) }
        OrdinatioClient(baseUrl = "http://10.0.2.2:3001/api/v1", apiKey = "k")
    }

    @Test
    fun aBadCallOptionIsRefusedBeforeSending() = runTest {
        val t = FakeTransport.always(Fake.json(200))
        val client = makeClient(t)
        thrown<OrdinatioUsageException> { client.getPeople(options = CallOptions(timeoutMs = -1)) }
        thrown<OrdinatioUsageException> { client.getPeople(options = CallOptions(timeoutMs = Int.MAX_VALUE.toLong() + 1)) }
        thrown<OrdinatioUsageException> { client.getPeople(options = CallOptions(retry = RetrySetting.Custom(RetryOverrides(maxAttempts = 0)))) }
        thrown<OrdinatioUsageException> { client.getPeople(options = CallOptions(retry = RetrySetting.Custom(RetryOverrides(minDelayMs = -5)))) }
        assertEquals(0, t.count)
    }

    @Test
    fun keepsNoStateBetweenClients() = runTest {
        val a = FakeTransport.always(Fake.json(200))
        val b = FakeTransport.always(Fake.json(200))
        makeClient(a, apiKey = "key-a").getPeople()
        makeClient(b, apiKey = "key-b").getPeople()
        assertEquals("Bearer key-a", header(a.requests.single(), "Authorization"))
        assertEquals("Bearer key-b", header(b.requests.single(), "Authorization"))
    }

    private fun providerClient(t: FakeTransport, calls: MutableList<Boolean>, tokens: List<String>, clock: Clock = Clock()): OrdinatioClient {
        val n = AtomicInteger(0)
        return OrdinatioClient(
            baseUrl = TEST_BASE,
            tokenProvider = { force ->
                calls.add(force)
                if (force) tokens[minOf(n.incrementAndGet(), tokens.size - 1)] else tokens[0]
            },
            transport = t, runtime = clock.runtime(),
        )
    }

    private fun answerWith(vararg good: String) = FakeTransport { _, r ->
        if (good.any { r.headers["Authorization"] == "Bearer $it" }) Fake.json(200) else Fake.error(401, "unauthorized")
    }

    @Test
    fun asksForATokenForEachCallAndOnceMoreAfterA401WithARefreshRequest() = runTest {
        val calls = mutableListOf<Boolean>()
        val t = answerWith("new")
        val client = providerClient(t, calls, listOf("old", "new"))
        client.getPeople()
        assertEquals(listOf(false, true), calls)
        assertEquals(listOf("Bearer old", "Bearer new"), t.requests.map { it.headers["Authorization"] })
        calls.clear()
        client.getPeople()
        assertEquals(listOf(false), calls.take(1))
    }

    @Test
    fun aRefreshedTokenAnswersLater401sOnlyForAFewSecondsThenTheProviderIsAskedAgain() = runTest {
        val calls = mutableListOf<Boolean>()
        val clock = Clock()
        val t = FakeTransport { _, r -> if (r.headers["Authorization"] == "Bearer new") Fake.json(200) else Fake.error(401, "unauthorized") }
        val client = providerClient(t, calls, listOf("old", "new", "newer"), clock)
        client.getPeople()
        assertEquals(1, calls.count { it })
        // Another call that was sent with the old token and meets its 401 right away gets the fresh token without asking again.
        val gate = RefreshGate { 1_000L }
        val started = AtomicInteger(0)
        val first = gate.refresh("old") { started.incrementAndGet(); "fresh" }
        val second = gate.refresh("old") { started.incrementAndGet(); "fresher" }
        assertEquals("fresh", first)
        assertEquals("fresh", second)
        assertEquals(1, started.get())
        var now = 1_000L
        val gate2 = RefreshGate { now }
        gate2.refresh("old") { "fresh" }
        now += RefreshGate.WINDOW_MS + 1
        assertEquals("fresher", gate2.refresh("old") { "fresher" })
    }

    @Test
    fun twentyCallsThatMeetA401AtTheSameMomentShareOneForceRefresh() = runTest {
        val forced = AtomicInteger(0)
        val t = FakeTransport { _, r -> if (r.headers["Authorization"] == "Bearer new") Fake.json(200) else Fake.error(401, "unauthorized") }
        val client = OrdinatioClient(
            baseUrl = TEST_BASE,
            tokenProvider = { force -> if (force) { forced.incrementAndGet(); kotlinx.coroutines.delay(30); "new" } else "old" },
            transport = t, runtime = Clock().runtime(),
        )
        coroutineScope { (1..20).map { async { client.getPeople() } }.awaitAll() }
        assertEquals(1, forced.get())
        assertEquals(20, t.requests.count { it.headers["Authorization"] == "Bearer new" })
    }

    @Test
    fun aRefreshThatFailsIsSharedByTheCallsWaitingForItAndTheNextCallMayTryAgain() = runTest {
        val forced = AtomicInteger(0)
        val t = FakeTransport { _, r -> if (r.headers["Authorization"] == "Bearer new") Fake.json(200) else Fake.error(401, "unauthorized") }
        val client = OrdinatioClient(
            baseUrl = TEST_BASE,
            tokenProvider = { force -> if (!force) "old" else { val n = forced.incrementAndGet(); delay(20); if (n == 1) throw IllegalStateException("login down") else "new" } },
            transport = t, runtime = Clock().runtime(),
        )
        val results = coroutineScope { (1..5).map { async { runCatching { client.getPeople() } } }.awaitAll() }
        assertTrue(results.all { it.exceptionOrNull() is IllegalStateException })
        assertEquals(1, forced.get())
        client.getPeople()
        assertEquals(2, forced.get())
    }

    @Test
    fun asksForANewTokenOnlyOncePerCallHoweverMany401sCome() = runTest {
        val calls = mutableListOf<Boolean>()
        val t = FakeTransport.always(Fake.error(401, "unauthorized"))
        val e = thrown<OrdinatioApiException> { providerClient(t, calls, listOf("old", "new", "newer")).getPeople() }
        assertEquals(401, e.status)
        assertEquals(1, calls.count { it })
        assertEquals(2, t.count)
    }

    @Test
    fun doesNotRetryA401WhenTheRefreshedTokenIsTheSameOrWhenAFixedKeyIsUsed() = runTest {
        val calls = mutableListOf<Boolean>()
        val same = FakeTransport.always(Fake.error(401, "unauthorized"))
        thrown<OrdinatioApiException> { providerClient(same, calls, listOf("old", "old")).getPeople() }
        assertEquals(1, same.count)
        val fixed = FakeTransport.always(Fake.error(401, "unauthorized"))
        thrown<OrdinatioApiException> { makeClient(fixed).getPeople() }
        assertEquals(1, fixed.count)
    }

    @Test
    fun anErrorThrownByTheProviderReachesTheCaller() = runTest {
        val client = OrdinatioClient(baseUrl = TEST_BASE, tokenProvider = { throw IllegalStateException("keystore locked") }, transport = FakeTransport.always(Fake.json(200)))
        val e = thrown<IllegalStateException> { client.getPeople() }
        assertEquals("keystore locked", e.message)
    }

    @Test
    fun aCoroutineThatIsAlreadyCancelledThrowsAnAbortErrorAndSendsNothing() = runTest {
        val t = FakeTransport.always(Fake.json(200))
        val client = makeClient(t)
        var caught: Throwable? = null
        val job = launch {
            currentCoroutineContext().job.cancel()
            try { client.getPeople() } catch (e: Throwable) { caught = e }
        }
        job.join()
        assertIs<OrdinatioAbortException>(caught)
        assertFalse((caught as OrdinatioAbortException).outcomeUnknown)
        assertEquals(0, t.count)
    }

    @Test
    fun aWriteWhoseCoroutineWasAlreadyCancelledSaysNothingWasSent() = runTest {
        val t = FakeTransport.always(created201())
        var caught: Throwable? = null
        val job = launch {
            currentCoroutineContext().job.cancel()
            try { makeClient(t).postPeople(body = PersonCreate(email = "a@x.test")) } catch (e: Throwable) { caught = e }
        }
        job.join()
        assertFalse((caught as OrdinatioAbortException).outcomeUnknown)
        assertEquals(0, t.count)
    }

    private fun created201() = Fake.json(201, """{"data":{"id":"p1"}}""")

    @Test
    fun cancellingDuringATryThrowsAnAbortErrorAtOnceStopsTheTransportAndDoesNotRetry() = runTest {
        var transportCancelled = false
        val t = FakeTransport { _, _ -> try { awaitCancellation() } finally { transportCancelled = true } }
        var caught: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) { try { makeClient(t).postPeople(body = PersonCreate(email = "a@x.test")) } catch (e: Throwable) { caught = e } }
        runCurrent()
        assertEquals(1, t.count)
        job.cancelAndJoin()
        assertIs<OrdinatioAbortException>(caught)
        assertTrue((caught as OrdinatioAbortException).outcomeUnknown)
        assertIs<CancellationException>(caught)
        assertTrue(transportCancelled)
        assertEquals(1, t.count)
    }

    @Test
    fun cancellingAReadSaysNothingIsAtRisk() = runTest {
        val t = FakeTransport { _, _ -> awaitCancellation() }
        var caught: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) { try { makeClient(t).getPeople() } catch (e: Throwable) { caught = e } }
        runCurrent()
        job.cancelAndJoin()
        assertFalse((caught as OrdinatioAbortException).outcomeUnknown)
    }

    @Test
    fun cancellingDuringTheWaitBetweenTriesStopsTheWaitingAndKeepsTheUnknownOutcomeOfTheEarlierTry() = runTest {
        val t = FakeTransport.always(Fake.error(429, "too_many_requests", headers = mapOf("retry-after" to "20")))
        val runtime = ClientRuntime(sleep = { delay(it) }, random = { 0.5 }, now = { currentTime })
        var caught: Throwable? = null
        val client = OrdinatioClient(baseUrl = TEST_BASE, apiKey = TEST_KEY, transport = t, runtime = runtime)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { try { client.postPeople(body = PersonCreate(email = "a@x.test")) } catch (e: Throwable) { caught = e } }
        runCurrent()
        advanceTimeBy(5_000)
        job.cancelAndJoin()
        assertIs<OrdinatioAbortException>(caught)
        assertEquals(1, t.count)
        assertFalse((caught as OrdinatioAbortException).outcomeUnknown)
        val network = FakeTransport { _, _ -> throw Fake.dropped() }
        var second: Throwable? = null
        val job2 = launch(start = CoroutineStart.UNDISPATCHED) { try { OrdinatioClient(baseUrl = TEST_BASE, apiKey = TEST_KEY, transport = network, runtime = runtime).postPeople(body = PersonCreate(email = "a@x.test")) } catch (e: Throwable) { second = e } }
        runCurrent()
        job2.cancelAndJoin()
        assertTrue((second as OrdinatioAbortException).outcomeUnknown)
    }

    @Test
    fun aCancelThatArrivesAsTheWaitEndsIsSeenAtTheTopOfTheLoopAndKeepsTheUnknownOutcome() = runTest {
        suspend fun run(unknownExpected: Boolean, write: Boolean) {
            val runtime = ClientRuntime(sleep = { currentCoroutineContext().job.cancel() }, random = { 0.5 }, now = { 0L })
            val t = FakeTransport { _, _ -> throw Fake.dropped() }
            var caught: Throwable? = null
            val client = OrdinatioClient(baseUrl = TEST_BASE, apiKey = TEST_KEY, transport = t, runtime = runtime)
            val job = launch { try { if (write) client.postPeople(body = PersonCreate(email = "a@x.test")) else client.getPeople() } catch (e: Throwable) { caught = e } }
            job.join()
            assertIs<OrdinatioAbortException>(caught)
            assertEquals(unknownExpected, (caught as OrdinatioAbortException).outcomeUnknown)
            assertEquals(1, t.count)
        }
        run(unknownExpected = true, write = true)
        run(unknownExpected = false, write = false)
    }

    @Test
    fun anAnswerThatArrivesAfterTheCoroutineWasCancelledIsNotKept() = runTest {
        val t = FakeTransport { _, _ -> currentCoroutineContext().job.cancel(); Fake.json(200) }
        var caught: Throwable? = null
        val job = launch { try { makeClient(t).getPeople() } catch (e: Throwable) { caught = e } }
        job.join()
        assertIs<OrdinatioAbortException>(caught)
    }

    @Test
    fun aTimeoutThrownByAnInnerTransportIsATimeoutWhileTheCallIsStillWanted() = runTest {
        val t = FakeTransport { _, _ -> withTimeout(5) { awaitCancellation() } }
        val e = thrown<OrdinatioNetworkException> { makeClient(t, retry = RetrySetting.Off).getPeople() }
        assertEquals(OrdinatioNetworkException.Reason.TIMEOUT, e.reason)
    }

    @Test
    fun aRefreshThatReturnsTheSameTokenIsNotReusedForALaterCallThatMetTheSame401() = runTest {
        val gate = RefreshGate { 1_000L }
        var asked = 0
        assertEquals("same", gate.refresh("same") { asked += 1; "same" })
        assertEquals("same", gate.refresh("same") { asked += 1; "same" })
        assertEquals(2, asked)
    }

    @Test
    fun manyParallel401sOnTheRealThreadsMakeExactlyOneRefreshCall() = runBlocking(Dispatchers.Default) {
        val gate = RefreshGate { System.currentTimeMillis() }
        val asked = AtomicInteger(0)
        val tokens = (1..300).map { async { gate.refresh("old") { asked.incrementAndGet(); delay(20); "fresh" } } }.awaitAll()
        assertEquals(1, asked.get())
        assertTrue(tokens.all { it == "fresh" })
    }

    @Test
    fun cancellingTheWaitAfterA503OnACallWithAKeySaysTheOutcomeIsUnknown() = runTest {
        val t = FakeTransport.always(Fake.error(503, headers = mapOf("retry-after" to "20")))
        val runtime = ClientRuntime(sleep = { delay(it) }, random = { 0.5 }, now = { currentTime })
        var caught: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) { try { OrdinatioClient(baseUrl = TEST_BASE, apiKey = TEST_KEY, transport = t, runtime = runtime).postPeople(body = PersonCreate(email = "a@x.test")) } catch (e: Throwable) { caught = e } }
        runCurrent()
        advanceTimeBy(1_000)
        job.cancelAndJoin()
        assertIs<OrdinatioAbortException>(caught)
        assertTrue((caught as OrdinatioAbortException).outcomeUnknown)
        assertEquals(1, t.count)
    }

    @Test
    fun aCallersOuterTimeoutAroundANeverCallIsAnAbortNotATimeoutErrorOfTheKit() = runTest {
        val t = FakeTransport { _, _ -> awaitCancellation() }
        var caught: Throwable? = null
        runCatching {
            withTimeout(100) {
                try { makeClient(t, timeoutMs = 60_000).postEmailsByIdReply(id = "e1", body = EmailReply(body = "x")) } catch (e: Throwable) { caught = e; throw e }
            }
        }
        assertIs<OrdinatioAbortException>(caught)
        assertTrue((caught as OrdinatioAbortException).outcomeUnknown)
        assertEquals(1, t.count)
        assertEquals(100L, currentTime)
    }

    @Test
    fun aRefreshedTokenAnswersA401ExactlyAtTheEndOfTheWindowButNotAfter() = runTest {
        var now = 10_000L
        val gate = RefreshGate { now }
        assertEquals("fresh", gate.refresh("old") { "fresh" })
        assertEquals(5_000L, RefreshGate.WINDOW_MS)
        now += 5_000
        assertEquals("fresh", gate.refresh("old") { "other" })
        now += 1
        assertEquals("other", gate.refresh("old") { "other" })
    }

    @Test
    fun aCallThatTakesLongerThanTheTimeoutIsATimeoutErrorThatStopsTheTransport() = runTest {
        var stopped = false
        val t = FakeTransport { _, _ -> try { awaitCancellation() } finally { stopped = true } }
        val e = thrown<OrdinatioNetworkException> { makeClient(t, timeoutMs = 100, retry = RetrySetting.Off).getPeople() }
        assertEquals(OrdinatioNetworkException.Reason.TIMEOUT, e.reason)
        assertTrue(stopped)
        assertEquals(100L, currentTime)
    }

    @Test
    fun aCallCanOverrideTheTimeout() = runTest {
        val t = FakeTransport { _, _ -> awaitCancellation() }
        thrown<OrdinatioNetworkException> { makeClient(t, timeoutMs = 20_000, retry = RetrySetting.Off).getPeople(options = CallOptions(timeoutMs = 150)) }
        assertEquals(150L, currentTime)
    }

    @Test
    fun aCallThatAnswersWithinTheTimeoutIsNotCutShortAndAHangIsCutAtAboutTheTimeout() = runTest {
        val t = FakeTransport { _, _ -> delay(80); Fake.json(200) }
        makeClient(t, timeoutMs = 100).getPeople()
        assertEquals(80L, currentTime)
        val slow = FakeTransport { _, _ -> delay(500); Fake.json(200) }
        thrown<OrdinatioNetworkException> { makeClient(slow, timeoutMs = 100, retry = RetrySetting.Off).getPeople() }
        assertEquals(180L, currentTime)
    }

    @Test
    fun twoHundredCallsAtOnceAllFinishAndEveryCreateGetsItsOwnKey() = runTest {
        val t = FakeTransport { _, _ -> delay(1); Fake.json(201, """{"data":{"id":"x"}}""") }
        val client = OrdinatioClient(baseUrl = TEST_BASE, apiKey = TEST_KEY, transport = t)
        coroutineScope { (1..200).map { async { client.postPeople(body = PersonCreate(email = "a@x.test")) } }.awaitAll() }
        assertEquals(200, t.count)
        assertEquals(200, t.requests.map { header(it, "Idempotency-Key") }.toSet().size)
        assertNotNull(t.requests.first().headers["Idempotency-Key"])
        assertNull(t.requests.first().headers["Cookie"])
    }
}
