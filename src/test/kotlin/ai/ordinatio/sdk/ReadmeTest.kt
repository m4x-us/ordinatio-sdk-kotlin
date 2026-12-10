@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ai.ordinatio.sdk

import ai.ordinatio.sdk.support.Fake
import ai.ordinatio.sdk.support.FakeTransport
import ai.ordinatio.sdk.support.makeClient
import ai.ordinatio.sdk.support.personJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class ReadmeTest {
    @Test
    fun theConstructExampleBuildsBothKindsOfClient() = runTest {
        val (client, appClient) = ReadmeExamples.construct()
        assertEquals("OrdinatioClient(https://www.cranberrycrm.com/api/v1)", client.toString())
        assertEquals("OrdinatioClient(https://www.cranberrycrm.com/api/v1)", appClient.toString())
    }

    @Test
    fun theUsageExampleMakesTheCallsItShows() = runTest {
        val t = FakeTransport { _, r ->
            when {
                r.method == "GET" && r.url.contains("/people?") -> Fake.json(200, """{"data":[${personJson("p1")}],"next_cursor":null}""")
                r.method == "POST" -> Fake.json(201, """{"data":${personJson("p2")}}""")
                else -> Fake.json(200, """{"data":${personJson("p1")}}""")
            }
        }
        ReadmeExamples.usage(makeClient(t))
        assertEquals(listOf("GET", "POST", "GET", "PATCH"), t.requests.map { it.method })
        assertEquals("""{"name":"Ana Lee","phone":null}""", t.requests[3].body!!.decodeToString())
    }

    @Test
    fun thePagingExampleWalksEveryPage() = runTest {
        val t = FakeTransport { _, _ -> Fake.json(200, """{"data":[${personJson("p1")}],"next_cursor":null}""") }
        assertEquals(listOf("p1"), ReadmeExamples.paging(makeClient(t)).map { it.id })
        assertEquals(2, t.count)
    }

    @Test
    fun theErrorsExampleTellsAMaybeSentMailFromARefusal() = runTest {
        assertTrue(ReadmeExamples.errors(makeClient(FakeTransport.always(Fake.error(503)))).contains("may already be sent"))
        assertEquals("refused: invalid_request", ReadmeExamples.errors(makeClient(FakeTransport.always(Fake.error(422, "invalid_request")))))
        assertTrue(ReadmeExamples.errors(makeClient(FakeTransport { _, _ -> throw Fake.dropped() })).contains("no answer"))
        assertEquals("sent", ReadmeExamples.errors(makeClient(FakeTransport.always(Fake.json(201, """{"data":{"id":"e1"}}""")))))
        assertTrue(ReadmeExamples.errors(makeClient(FakeTransport.always(Fake.json(202, "{}")))).contains("the mail may have been sent"))
        var message: String? = null
        val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { message = ReadmeExamples.errors(makeClient(FakeTransport { _, _ -> kotlinx.coroutines.awaitCancellation() })) }
        runCurrent()
        job.cancelAndJoin()
        assertEquals("cancelled: the mail may already be sent", message)
    }

    @Test
    fun theOptionsExampleSendsTheKeyItNamesAndStopsAfterTwoTries() = runTest {
        val t = FakeTransport.always(Fake.error(429, "too_many_requests"))
        runCatching { ReadmeExamples.options(makeClient(t)) }
        assertEquals(2, t.count)
        assertEquals("signup-4711", t.requests[0].headers["Idempotency-Key"])
        assertEquals("signup-4711", t.requests[1].headers["Idempotency-Key"])
    }
}
