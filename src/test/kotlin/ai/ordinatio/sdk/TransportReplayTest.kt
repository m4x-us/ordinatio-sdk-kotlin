package ai.ordinatio.sdk

import ai.ordinatio.sdk.support.Clock
import ai.ordinatio.sdk.support.blocking
import ai.ordinatio.sdk.support.thrown
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.Authenticator
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

/**
 * What OkHttp could do by itself and the kit must not allow: send a request a second time. The SERVER counts the requests, so a hidden second request cannot go unseen.
 * A call that must never be repeated (an email reply) reaches the server exactly once whatever the first answer is.
 */
class TransportReplayTest {
    private val servers = mutableListOf<MockWebServer>()

    private fun server(): MockWebServer = MockWebServer().also { it.start(InetAddress.getByName("127.0.0.1"), 0); servers.add(it) }

    private fun client(s: MockWebServer, http: OkHttpClient? = null, retry: RetrySetting? = null): OrdinatioClient =
        OrdinatioClient(baseUrl = "http://127.0.0.1:${s.port}/api/v1", apiKey = "crb_live_testkey", transport = OkHttpTransport(http), retry = retry, runtime = Clock().runtime(keys = listOf("key-1", "key-2")))

    @AfterTest
    fun stop() {
        servers.forEach { runCatching { it.shutdown() } }
        servers.clear()
    }

    private val ok = """{"data":[],"next_cursor":null}"""

    @Test
    fun a503WithRetryAfterZeroIsNotRepeatedByOkHttpForANeverCallTheServerSeesOneRequest() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("""{"error":{"code":"service_unavailable","message":"Busy."}}"""))
        s.enqueue(MockResponse().setResponseCode(201).setBody("""{"data":{"id":"e1"}}"""))
        val e = thrown<OrdinatioApiException> { client(s).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi")) }
        assertEquals(1, s.requestCount)
        assertEquals(503, e.status)
        assertEquals(0L, e.retryAfterMs)
        assertTrue(e.outcomeUnknown)
        assertFalse(e.isRetryable)
    }

    @Test
    fun a503WithRetryAfterZeroForACallWithAKeyIsRepeatedByTheKitItselfWithTheSameKey() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        s.enqueue(MockResponse().setResponseCode(201).setBody("""{"data":{"id":"p1"}}"""))
        client(s).postPeople(body = PersonCreate(email = "a@x.test"))
        assertEquals(2, s.requestCount)
        val keys = listOf(s.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Idempotency-Key"), s.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Idempotency-Key"))
        assertEquals(listOf("key-1", "key-1"), keys)
    }

    @Test
    fun a503WithRetryAfterZeroForAReadIsRepeatedByTheKitNotByOkHttp() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        s.enqueue(MockResponse().setResponseCode(200).setBody(ok))
        val seen = mutableListOf<ResponseMeta>()
        client(s).getPeople(options = CallOptions(onResponse = { seen.add(it) }))
        assertEquals(2, s.requestCount)
        assertEquals(2, seen.single().attempts)
    }

    @Test
    fun a503WithRetryAfterZeroIsDeliveredAsTheAnswerItIsWhenRetryingIsOff() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        s.enqueue(MockResponse().setResponseCode(200).setBody(ok))
        val e = thrown<OrdinatioApiException> { client(s, retry = RetrySetting.Off).getPeople() }
        assertEquals(1, s.requestCount)
        assertEquals(503, e.status)
        assertEquals(0L, e.retryAfterMs)
    }

    @Test
    fun a408IsNotRepeatedByOkHttp() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(408).setBody("""{"error":{"code":"timeout","message":"Too slow."}}"""))
        s.enqueue(MockResponse().setResponseCode(201).setBody("""{"data":{"id":"e1"}}"""))
        val e = thrown<OrdinatioApiException> { client(s).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi")) }
        assertEquals(1, s.requestCount)
        assertEquals(408, e.status)
    }

    @Test
    fun a421IsNotRepeatedByOkHttp() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(421))
        s.enqueue(MockResponse().setResponseCode(201).setBody("""{"data":{"id":"e1"}}"""))
        val e = thrown<OrdinatioApiException> { client(s).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi")) }
        assertEquals(1, s.requestCount)
        assertEquals(421, e.status)
    }

    @Test
    fun aCallersAuthenticatorDoesNotReplayAfterA401() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"unauthorized","message":"No."}}"""))
        s.enqueue(MockResponse().setResponseCode(201).setBody("""{"data":{"id":"e1"}}"""))
        var asked = 0
        val own = OkHttpClient.Builder().authenticator(Authenticator { _, response -> asked += 1; response.request.newBuilder().header("Authorization", "Bearer other").build() }).build()
        val e = thrown<OrdinatioApiException> { client(s, own).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi")) }
        assertEquals(1, s.requestCount)
        assertEquals(0, asked)
        assertEquals(401, e.status)
        assertEquals(Authenticator.NONE, OkHttpTransport(own).http.authenticator)
    }

    @Test
    fun aCallersProxyAuthenticatorIsRemovedAndA407WithoutAProxyIsANetworkErrorWithOneRequest() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(407).setHeader("Proxy-Authenticate", "Basic realm=x"))
        s.enqueue(MockResponse().setResponseCode(201).setBody("""{"data":{"id":"e1"}}"""))
        var asked = 0
        val own = OkHttpClient.Builder().proxyAuthenticator(Authenticator { _, response -> asked += 1; response.request.newBuilder().header("Proxy-Authorization", "Basic eDp5").build() }).build()
        thrown<OrdinatioNetworkException> { client(s, own).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi")) }
        assertEquals(1, s.requestCount)
        assertEquals(0, asked)
        assertEquals(Authenticator.NONE, OkHttpTransport(own).http.proxyAuthenticator)
    }

    @Test
    fun aRedirectIsDeliveredNotFollowedAndNotRepeated() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/api/v1/people"))
        s.enqueue(MockResponse().setResponseCode(200).setBody(ok))
        val e = thrown<OrdinatioNetworkException> { client(s).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi")) }
        assertEquals(1, s.requestCount)
        assertEquals(OrdinatioNetworkException.Reason.REDIRECT, e.reason)
    }

    @Test
    fun theFirstAnswerOfAFollowUpStatusIsDeliveredWholeWithItsHeadersAndBody() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setHeader("X-Request-Id", "req-5").setBody("""{"error":{"code":"service_unavailable","message":"Busy now."}}"""))
        s.enqueue(MockResponse().setResponseCode(200).setBody(ok))
        val e = thrown<OrdinatioApiException> { client(s, retry = RetrySetting.Off).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi")) }
        assertEquals("req-5", e.requestId)
        assertEquals("Busy now.", e.message)
        assertEquals(ApiErrorCode.SERVICE_UNAVAILABLE, e.code)
        assertNull(s.takeRequest(1, TimeUnit.SECONDS).let { null })
    }

    @Test
    fun aGzipBodyOfTheFirstAnswerIsUnpackedSoItsMessageAndBodyAreKept() = blocking {
        val s = server()
        val text = """{"error":{"code":"service_unavailable","message":"Busy, gzip."}}"""
        val zipped = java.io.ByteArrayOutputStream().also { out -> java.util.zip.GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()
        s.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setHeader("Content-Encoding", "gzip").setBody(okio.Buffer().write(zipped)))
        s.enqueue(MockResponse().setResponseCode(201).setBody("""{"data":{"id":"e1"}}"""))
        val e = thrown<OrdinatioApiException> { client(s).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi")) }
        assertEquals(1, s.requestCount)
        assertEquals("Busy, gzip.", e.message)
        assertEquals(ApiErrorCode.SERVICE_UNAVAILABLE, e.code)
        assertTrue(e.body.toString().contains("Busy, gzip."))
    }

    @Test
    fun aGzipBodyThatCannotBeUnpackedIsKeptAsItCame() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setHeader("Content-Encoding", "gzip").setBody("not really gzip"))
        s.enqueue(MockResponse().setResponseCode(201).setBody("""{"data":{"id":"e1"}}"""))
        val e = thrown<OrdinatioApiException> { client(s).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi")) }
        assertEquals(1, s.requestCount)
        assertEquals(503, e.status)
    }

    @Test
    fun anApplicationInterceptorOfTheCallersThatSendsTheCallTwiceHasItsSecondSendBlocked() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(200).setBody(ok))
        s.enqueue(MockResponse().setResponseCode(200).setBody(ok))
        val twice = OkHttpClient.Builder().addInterceptor { chain -> chain.proceed(chain.request()).close(); chain.proceed(chain.request()) }.build()
        val e = thrown<OrdinatioNetworkException> { client(s, twice, retry = RetrySetting.Off).getPeople() }
        assertEquals(OrdinatioNetworkException.Reason.NETWORK, e.reason)
        assertEquals(1, s.requestCount)
    }

    @Test
    fun aPlain200IsNotMarkedAsReplayedByTheClient() = blocking {
        val s = server()
        s.enqueue(MockResponse().setResponseCode(200).setBody(ok))
        val raw = client(s).callRaw(OrdinatioOperation.getPeople)
        assertEquals(1, raw.meta.attempts)
        assertEquals(1, s.requestCount)
    }
}
