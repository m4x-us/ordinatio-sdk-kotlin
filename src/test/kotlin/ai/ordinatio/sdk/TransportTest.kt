package ai.ordinatio.sdk

import ai.ordinatio.sdk.support.Clock
import ai.ordinatio.sdk.support.blocking
import ai.ordinatio.sdk.support.FakeTransport
import ai.ordinatio.sdk.support.personJson
import ai.ordinatio.sdk.support.thrown
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy

class TransportTest {
    private val servers = mutableListOf<MockWebServer>()

    private fun server(): MockWebServer = MockWebServer().also { it.start(InetAddress.getByName("127.0.0.1"), 0); servers.add(it) }

    private fun client(s: MockWebServer, retry: RetrySetting? = null, transport: Transport? = null, key: String = "crb_live_testkey", timeoutMs: Long? = null): OrdinatioClient =
        OrdinatioClient(baseUrl = "http://127.0.0.1:${s.port}/api/v1", apiKey = key, transport = transport, retry = retry, runtime = Clock().runtime(), timeoutMs = timeoutMs)

    @AfterTest
    fun stop() {
        servers.forEach { runCatching { it.shutdown() } }
        servers.clear()
    }

    @Test
    fun sendsARealRequestWithItsHeadersAndBodyAndReadsTheRealAnswer() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(201).setHeader("x-request-id", "req-7").setHeader("idempotent-replay", "true").setBody("""{"data":${personJson("p7")}}"""))
        val answer = client(s).postPeople(body = PersonCreate(email = "ana@example.test", name = Field.Value("Ana")), options = CallOptions(idempotencyKey = "my-key-1"))
        assertEquals("p7", (answer as PersonOrSavedIdOnlyResponse.PersonCase).data.id)
        val r = s.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", r.method)
        assertEquals("/api/v1/people", r.path)
        assertEquals("Bearer crb_live_testkey", r.getHeader("Authorization"))
        assertEquals("my-key-1", r.getHeader("Idempotency-Key"))
        assertEquals("application/json", r.getHeader("Content-Type"))
        assertEquals("application/json", r.getHeader("Accept"))
        assertTrue(r.getHeader("User-Agent")!!.startsWith("ordinatio-sdk-kotlin/"))
        assertEquals("""{"email":"ana@example.test","name":"Ana"}""", r.body.readUtf8())
    }

    @Test
    fun readsTheReplayFlagAndTheRequestIdFromTheRealHeaders() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(200).setHeader("X-Request-Id", "req-7").setHeader("Idempotent-Replay", "true").setBody("""{"data":[],"next_cursor":null}"""))
        val seen = mutableListOf<ResponseMeta>()
        client(s).getPeople(options = CallOptions(onResponse = { seen.add(it) }))
        assertEquals("req-7", seen.single().requestId)
        assertTrue(seen.single().replayed)
        assertEquals("req-7", seen.single().headers["x-request-id"])
    }

    @Test
    fun doesNotFollowARedirectTheKeyNeverReachesTheOtherAddress() = blocking {
        val other = server()
        val s = server()
        s.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://127.0.0.1:${other.port}/stolen"))
        val e = thrown<OrdinatioNetworkException> { client(s).getPeople() }
        assertEquals(OrdinatioNetworkException.Reason.REDIRECT, e.reason)
        assertEquals(1, s.requestCount)
        assertEquals(0, other.requestCount)
    }

    @Test
    fun keepsNoCookiesACookieTheServerSetsIsNotSentBack() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(200).setHeader("Set-Cookie", "sid=SECRET; Path=/").setBody("""{"data":[],"next_cursor":null}"""))
        s.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":[],"next_cursor":null}"""))
        val c = client(s)
        c.getPeople()
        c.getPeople()
        s.takeRequest(5, TimeUnit.SECONDS)
        assertNull(s.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Cookie"))
    }

    @Test
    fun answersAnErrorStatusWithTheTypedErrorAndReadsA429RetryAfter() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "7").setBody("""{"error":{"code":"too_many_requests","message":"Slow down."}}"""))
        val e = thrown<OrdinatioApiException> { client(s, retry = RetrySetting.Off).getPeople() }
        assertEquals(429, e.status)
        assertEquals(7_000L, e.retryAfterMs)
        assertEquals(ApiErrorCode.TOO_MANY_REQUESTS, e.code)
        assertTrue(e.isRetryable)
    }

    @Test
    fun aConnectionThatIsRefusedIsANetworkErrorAndAReadIsRetried() = blocking {
        val s = server()
        val port = s.port
        s.shutdown()
        val clock = Clock()
        val c = OrdinatioClient(baseUrl = "http://127.0.0.1:$port/api/v1", apiKey = "k", runtime = clock.runtime())
        val e = thrown<OrdinatioNetworkException> { c.getPeople() }
        assertEquals(OrdinatioNetworkException.Reason.NETWORK, e.reason)
        assertEquals(4, e.attempts)
        assertEquals(3, clock.waits.size)
    }

    @Test
    fun aServerThatDropsTheConnectionAfterTheRequestIsSeenOnceForAReplyBecauseNothingRepeatsIt() = blocking {
        val s = server()
        s.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        s.enqueue(MockResponse().setResponseCode(201).setBody("""{"data":{"id":"e1"}}"""))
        val e = thrown<OrdinatioNetworkException> { client(s).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi")) }
        assertEquals(1, s.requestCount)
        assertTrue(e.outcomeUnknown)
        assertFalse(e.isRetryable)
    }

    @Test
    fun theHttpClientDoesNotRepeatARequestByItselfAfterAConnectionFailure() = blocking {
        val s = server()
        s.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        s.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        thrown<OrdinatioNetworkException> { client(s, retry = RetrySetting.Off).getPeople() }
        assertEquals(1, s.requestCount)
    }

    @Test
    fun cancellingTheCoroutineCancelsTheRequestInFlight() = blocking {
        val s = server()
        s.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        var caught: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) { try { client(s).getPeople() } catch (e: Throwable) { caught = e } }
        assertNotNull(s.takeRequest(5, TimeUnit.SECONDS))
        withTimeout(5_000) { job.cancelAndJoin() }
        assertTrue(caught is OrdinatioAbortException)
        assertFalse((caught as OrdinatioAbortException).outcomeUnknown)
    }

    @Test
    fun cancellingTheCoroutineCancelsTheOkHttpCall() = blocking {
        val s = server()
        s.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val cancelled = java.util.concurrent.CountDownLatch(1)
        val own = okhttp3.OkHttpClient.Builder().eventListener(object : okhttp3.EventListener() {
            override fun canceled(call: okhttp3.Call) { cancelled.countDown() }
        }).build()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { runCatching { client(s, transport = OkHttpTransport(own)).getPeople() } }
        assertNotNull(s.takeRequest(5, TimeUnit.SECONDS))
        withTimeout(5_000) { job.cancelAndJoin() }
        assertTrue(cancelled.await(5, TimeUnit.SECONDS), "OkHttp was never told to cancel the call")
    }

    @Test
    fun theAnswerCarriesTheAddressItCameFromAndNeverSaysItWasRedirected() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(200).setHeader("X-Thing", "a").addHeader("X-Thing", "b").setBody("{}"))
        val url = "http://127.0.0.1:${s.port}/api/v1/people"
        val answer = OkHttpTransport().send(TransportRequest(url, "GET", mapOf("Accept" to "application/json"), null))
        assertEquals(url, answer.url)
        assertFalse(answer.redirected)
        assertEquals("a, b", answer.headers["x-thing"])
        assertEquals("{}", answer.body.decodeToString())
    }

    @Test
    fun manyCallsAtOnceDoNotBurnTheirTimeoutWaitingInOkHttpsQueueOfFiveForEachHost() = blocking {
        val s = server()
        repeat(12) { s.enqueue(MockResponse().setResponseCode(200).setHeadersDelay(700, TimeUnit.MILLISECONDS).setBody("""{"data":[],"next_cursor":null}""")) }
        val c = client(s, retry = RetrySetting.Off, timeoutMs = 2_000)
        val answers = kotlinx.coroutines.coroutineScope { (1..12).map { async { runCatching { c.getPeople() } } }.awaitAll() }
        assertEquals(12, answers.count { it.isSuccess }, answers.mapNotNull { it.exceptionOrNull()?.message }.toString())
        assertEquals(12, s.requestCount)
        assertEquals(1_000, OkHttpTransport().http.dispatcher.maxRequestsPerHost)
    }

    @Test
    fun aSlowServerIsCutAtTheTimeoutOfTheKit() = blocking {
        val s = server()
        s.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val started = System.nanoTime()
        val e = thrown<OrdinatioNetworkException> { client(s, retry = RetrySetting.Off, timeoutMs = 300).getPeople() }
        assertEquals(OrdinatioNetworkException.Reason.TIMEOUT, e.reason)
        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue(took in 250..3_000, "took $took ms")
    }

    @Test
    fun keepsNoCacheCredentialsOrCookieJarAndDoesNotRepeatOrFollowByItself() {
        val http = OkHttpTransport().http
        assertFalse(http.followRedirects)
        assertFalse(http.followSslRedirects)
        assertFalse(http.retryOnConnectionFailure)
        assertNull(http.cache)
        assertEquals(okhttp3.CookieJar.NO_COOKIES, http.cookieJar)
        assertEquals(okhttp3.Authenticator.NONE, http.authenticator)
        assertEquals(0, http.callTimeoutMillis)
        assertTrue(http.readTimeoutMillis >= 3_600_000)
    }

    @Test
    fun aCallersOwnHttpClientIsMadeSafeToo() {
        val jar = object : okhttp3.CookieJar {
            override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) = Unit
            override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> = emptyList()
        }
        val own = okhttp3.OkHttpClient.Builder()
            .followRedirects(true).followSslRedirects(true).retryOnConnectionFailure(true).cookieJar(jar)
            .cache(okhttp3.Cache(java.nio.file.Files.createTempDirectory("kit-cache").toFile(), 1024 * 1024))
            .callTimeout(java.time.Duration.ofMillis(5)).build()
        val http = OkHttpTransport(own).http
        assertFalse(http.followRedirects)
        assertFalse(http.followSslRedirects)
        assertFalse(http.retryOnConnectionFailure)
        assertEquals(okhttp3.CookieJar.NO_COOKIES, http.cookieJar)
        assertNull(http.cache)
        assertEquals(0, http.callTimeoutMillis)
    }

    @Test
    fun aBadAddressIsAUsageErrorBeforeAnyNetworkWorkAndIsNotRetried() = blocking {
        val c = OrdinatioClient(baseUrl = "https://exa mple.test/api/v1", apiKey = "k", runtime = Clock().runtime())
        val e = thrown<OrdinatioUsageException> { c.getPeople() }
        assertTrue(e.message!!.contains("could not be built"))
    }

    @Test
    fun aTransportErrorThatMeansTheRequestCouldNotBeBuiltIsAUsageErrorAndIsNotRetried() = blocking {
        val t = FakeTransport { _, _ -> throw TransportRequestException("bad header") }
        val c = OrdinatioClient(baseUrl = "https://app.example.test/api/v1", apiKey = "k", transport = t, runtime = Clock().runtime())
        thrown<OrdinatioUsageException> { c.getPeople() }
        assertEquals(1, t.count)
    }

    @Test
    fun otherTransportErrorsAreNetworkErrorsWhateverTheirKind() = blocking {
        for (error in listOf<Throwable>(java.io.IOException("x"), IllegalStateException("y"), RuntimeException("z"), java.net.SocketTimeoutException("t"), javax.net.ssl.SSLException("tls"))) {
            val t = FakeTransport { _, _ -> throw error }
            val c = OrdinatioClient(baseUrl = "https://app.example.test/api/v1", apiKey = "k", transport = t, retry = RetrySetting.Off, runtime = Clock().runtime())
            val e = thrown<OrdinatioNetworkException> { c.getPeople() }
            assertEquals(OrdinatioNetworkException.Reason.NETWORK, e.reason, "$error")
        }
    }

    @Test
    fun aPostWithNoBodyIsSentWithAnEmptyBody() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":{"id":"e1"}}"""))
        client(s).postEmailsByIdArchive(id = "e1")
        val r = s.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", r.method)
        assertEquals(0L, r.bodySize)
        assertNotNull(r.getHeader("Idempotency-Key"))
        assertNull(r.getHeader("Content-Type"))
    }

    @Test
    fun aRequestHasNoBodyWhenNoneWasGiven() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":[],"next_cursor":null}"""))
        client(s).getPeople()
        val r = s.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", r.method)
        assertEquals(0L, r.bodySize)
        assertEquals("/api/v1/people", r.path)
    }
}
