package ai.ordinatio.sdk

import ai.ordinatio.sdk.support.Clock
import ai.ordinatio.sdk.support.Fake
import ai.ordinatio.sdk.support.FakeTransport
import ai.ordinatio.sdk.support.bodyJson
import ai.ordinatio.sdk.support.header
import ai.ordinatio.sdk.support.makeClient
import ai.ordinatio.sdk.support.personJson
import ai.ordinatio.sdk.support.thrown
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val ok = Fake.json(200)
private fun retryAfter(seconds: String) = mapOf("retry-after" to seconds)
private val created = Fake.json(201, """{"data":${personJson("p1")}}""")
private val newPerson = PersonCreate(email = "a@x.test")
private val reply = EmailReply(body = "hi")

class ClientRetryTest {
    @Test
    fun retriesAfter429AndWaitsWhatRetryAfterSays() = runTest {
        val clock = Clock()
        val t = FakeTransport.sequence(Fake.error(429, "too_many_requests", headers = retryAfter("2")), ok)
        val answer = makeClient(t, clock).callRaw(OrdinatioOperation.getPeople)
        assertEquals(2, t.count)
        assertEquals(listOf(2000L), clock.waits)
        assertEquals(2, answer.meta.attempts)
    }

    @Test
    fun retriesAfter503WithoutRetryAfterWithAJitteredBackoffAndAfterADroppedConnection() = runTest {
        val clock = Clock()
        val t = FakeTransport.sequence(Fake.error(503), Fake.dropped(), Fake.error(504), ok)
        makeClient(t, clock).getPeople()
        assertEquals(4, t.count)
        assertEquals(listOf(250L, 500L, 1000L), clock.waits)
    }

    @Test
    fun readsTheHttpDateFormOfRetryAfter() = runTest {
        val clock = Clock()
        val at = Instant.ofEpochMilli(1_700_000_000_000L + 5_000)
        val text = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC).format(at)
        makeClient(FakeTransport.sequence(Fake.error(503, headers = retryAfter(text)), ok), clock).getPeople()
        assertEquals(listOf(5000L), clock.waits)
    }

    @Test
    fun stopsAtTheAttemptCapAndThrowsTheLastErrorWithTheAttemptCount() = runTest {
        val t = FakeTransport.always(Fake.error(503, message = "Down."))
        val error = thrown<OrdinatioApiException> { makeClient(t).getPeople() }
        assertEquals(4, t.count)
        assertEquals(4, error.attempts)
        assertEquals(503, error.status)
    }

    @Test
    fun doesNotRetryA500A501A404OrA400() = runTest {
        for (status in listOf(500, 501, 404, 400, 401, 409, 422)) {
            val t = FakeTransport.always(Fake.error(status))
            thrown<OrdinatioApiException> { makeClient(t).getPeople() }
            assertEquals(1, t.count, "$status")
        }
    }

    @Test
    fun stopsWhenTheServerAsksForAWaitLongerThanTheCap() = runTest {
        val t = FakeTransport.always(Fake.error(429, "too_many_requests", headers = retryAfter("31")))
        val error = thrown<OrdinatioApiException> { makeClient(t).getPeople() }
        assertEquals(1, t.count)
        assertEquals(31_000L, error.retryAfterMs)
        val allowed = FakeTransport.sequence(Fake.error(429, "too_many_requests", headers = retryAfter("30")), ok)
        makeClient(allowed).getPeople()
        assertEquals(2, allowed.count)
    }

    @Test
    fun stopsWhenTheTimeBudgetWouldBePassed() = runTest {
        val t = FakeTransport.always(Fake.error(429, "too_many_requests", headers = retryAfter("20")))
        thrown<OrdinatioApiException> { makeClient(t, retry = RetrySetting.Custom(RetryOverrides(maxAttempts = 10, maxElapsedMs = 50_000))).getPeople() }
        assertEquals(3, t.count)
    }

    @Test
    fun retryingCanBeTurnedOffForOneClientOrForOneCallAndACallCanRaiseItAgain() = runTest {
        val off = FakeTransport.always(Fake.error(503))
        thrown<OrdinatioApiException> { makeClient(off, retry = RetrySetting.Off).getPeople() }
        assertEquals(1, off.count)
        val callOff = FakeTransport.always(Fake.error(503))
        thrown<OrdinatioApiException> { makeClient(callOff).getPeople(options = CallOptions(retry = RetrySetting.Off)) }
        assertEquals(1, callOff.count)
        val raised = FakeTransport.always(Fake.error(503))
        thrown<OrdinatioApiException> { makeClient(raised, retry = RetrySetting.Off).getPeople(options = CallOptions(retry = RetrySetting.Custom(RetryOverrides(maxAttempts = 3)))) }
        assertEquals(3, raised.count)
    }

    @Test
    fun aClientOnlyRetrySettingAppliesToEveryCallOfThatClient() = runTest {
        val t = FakeTransport.always(Fake.error(503))
        val client = makeClient(t, retry = RetrySetting.Custom(RetryOverrides(maxAttempts = 2)))
        thrown<OrdinatioApiException> { client.getPeople() }
        assertEquals(2, t.count)
        thrown<OrdinatioApiException> { client.getTags() }
        assertEquals(4, t.count)
    }

    @Test
    fun theCallsPolicyBeatsTheClientsInBothDirections() = runTest {
        val a = FakeTransport.always(Fake.error(503))
        thrown<OrdinatioApiException> { makeClient(a, retry = RetrySetting.Custom(RetryOverrides(maxAttempts = 5))).getPeople(options = CallOptions(retry = RetrySetting.Custom(RetryOverrides(maxAttempts = 2)))) }
        assertEquals(2, a.count)
        val b = FakeTransport.always(Fake.error(503))
        thrown<OrdinatioApiException> { makeClient(b, retry = RetrySetting.Custom(RetryOverrides(maxAttempts = 2))).getPeople(options = CallOptions(retry = RetrySetting.Custom(RetryOverrides(maxAttempts = 5)))) }
        assertEquals(5, b.count)
    }

    @Test
    fun aWaitNeverGoesUnderTheFloorEvenForRetryAfterZero() = runTest {
        val clock = Clock()
        makeClient(FakeTransport.sequence(Fake.error(429, "too_many_requests", headers = retryAfter("0")), ok), clock).getPeople()
        assertEquals(listOf(100L), clock.waits)
    }

    @Test
    fun attemptsAreCountedOnASuccessAfterRetriesAndOnAnError() = runTest {
        val seen = mutableListOf<ResponseMeta>()
        makeClient(FakeTransport.sequence(Fake.error(503), Fake.error(503), ok)).getPeople(options = CallOptions(onResponse = { seen.add(it) }))
        assertEquals(3, seen.single().attempts)
        val api = thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.error(503))).getPeople() }
        assertEquals(4, api.attempts)
        val net = thrown<OrdinatioNetworkException> { makeClient(FakeTransport { _, _ -> throw Fake.dropped() }).getPeople() }
        assertEquals(4, net.attempts)
    }

    @Test
    fun aTimeoutIsRetriedForARead() = runTest {
        val t = FakeTransport { attempt, _ -> if (attempt == 1) awaitCancellation() else ok }
        makeClient(t, timeoutMs = 50).getPeople()
        assertEquals(2, t.count)
    }

    @Test
    fun aDeleteIsRetriedAfterADroppedConnectionAndAfterA503WithoutRetryAfterAndSendsNoKey() = runTest {
        val t = FakeTransport.sequence(Fake.dropped(), Fake.error(503), Fake.json(200, """{"data":${personJson()}}"""))
        makeClient(t).deletePeopleById(id = "p1")
        assertEquals(3, t.count)
        assertTrue(t.requests.all { header(it, "Idempotency-Key") == null })
    }

    @Test
    fun aChangeToAFixedValueIsRetried() = runTest {
        val t = FakeTransport.sequence(Fake.error(502), Fake.json(200, """{"data":${personJson()}}"""))
        makeClient(t).patchPeopleById(id = "p1", body = PersonUpdate(name = Field.Value("A")))
        assertEquals(2, t.count)
    }

    @Test
    fun sendsAMadeKeyInTheHeaderAndReusesTheSameKeyOnEveryRetry() = runTest {
        val t = FakeTransport.sequence(Fake.error(429, "too_many_requests"), Fake.dropped(), created)
        makeClient(t).postPeople(body = newPerson)
        assertEquals(3, t.count)
        assertEquals(setOf("key-1"), t.requests.map { header(it, "Idempotency-Key") }.toSet())
    }

    @Test
    fun makesANewKeyForTheNextLogicalCall() = runTest {
        val t = FakeTransport.always(created)
        val client = makeClient(t)
        client.postPeople(body = newPerson)
        client.postPeople(body = newPerson)
        assertEquals(listOf("key-1", "key-2"), t.requests.map { header(it, "Idempotency-Key") })
    }

    @Test
    fun usesTheKeyTheCallerGaveAndRefusesOneThatIsNotValidBeforeSending() = runTest {
        val t = FakeTransport.always(created)
        makeClient(t).postPeople(body = newPerson, options = CallOptions(idempotencyKey = "mine-42"))
        assertEquals("mine-42", header(t.requests.single(), "Idempotency-Key"))
        thrown<OrdinatioUsageException> { makeClient(t).postPeople(body = newPerson, options = CallOptions(idempotencyKey = "not valid!")) }
        assertEquals(1, t.count)
    }

    @Test
    fun a429IsRetriedABare503IsNotAnd503WithRetryAfterIs() = runTest {
        val a = FakeTransport.sequence(Fake.error(429, "too_many_requests"), created)
        makeClient(a).postPeople(body = newPerson)
        assertEquals(2, a.count)
        val b = FakeTransport.always(Fake.error(503))
        val error = thrown<OrdinatioApiException> { makeClient(b).postPeople(body = newPerson) }
        assertEquals(1, b.count)
        assertTrue(error.outcomeUnknown)
        val c = FakeTransport.sequence(Fake.error(503, headers = retryAfter("1")), created)
        makeClient(c).postPeople(body = newPerson)
        assertEquals(2, c.count)
    }

    @Test
    fun aKeyTheContractTakesInTheBodyGoesInTheBodyNotTheHeaderAndStaysTheSameAcrossRetries() = runTest {
        val t = FakeTransport.sequence(Fake.error(429, "too_many_requests"), Fake.json(200, """{"data":{"id":"d1"}}"""))
        makeClient(t).patchDealsById(id = "d1", body = DealChange(expectedVersion = 3, title = "T"))
        assertEquals(2, t.count)
        for (r in t.requests) {
            assertNull(header(r, "Idempotency-Key"))
            assertEquals(JsonPrimitive("key-1"), (bodyJson(r) as JsonObject)["idempotency_key"])
        }
    }

    @Test
    fun aKeyAlreadyInTheBodyIsKeptAndTwoDifferentKeysAreRefused() = runTest {
        val t = FakeTransport.always(Fake.json(200, """{"data":{"id":"d1"}}"""))
        makeClient(t).patchDealsById(id = "d1", body = DealChange(expectedVersion = 1, idempotencyKey = "body-key"))
        assertEquals(JsonPrimitive("body-key"), (bodyJson(t.requests.single()) as JsonObject)["idempotency_key"])
        thrown<OrdinatioUsageException> { makeClient(t).patchDealsById(id = "d1", body = DealChange(expectedVersion = 1, idempotencyKey = "body-key"), options = CallOptions(idempotencyKey = "other-key")) }
        assertEquals(1, t.count)
    }

    @Test
    fun aCallThatMayTakeTheKeyInEitherPlaceGetsItInTheHeader() = runTest {
        val t = FakeTransport.always(Fake.json(201, """{"data":{"id":"d1"}}"""))
        makeClient(t).postDeals(body = DealCreate(pipelineId = "p", stageId = "s", title = "T"))
        val r = t.requests.single()
        assertEquals("key-1", header(r, "Idempotency-Key"))
        assertFalse((bodyJson(r) as JsonObject).containsKey("idempotency_key"))
    }

    @Test
    fun aKeyTheCallerPutInTheBodyOfACallThatTakesItInEitherPlaceIsKeptThereWithNoHeader() = runTest {
        val t = FakeTransport.always(Fake.json(201, """{"data":{"id":"d1"}}"""))
        makeClient(t).postDeals(body = DealCreate(pipelineId = "p", stageId = "s", title = "T", idempotencyKey = "in-body"))
        val r = t.requests.single()
        assertNull(header(r, "Idempotency-Key"))
        assertEquals(JsonPrimitive("in-body"), (bodyJson(r) as JsonObject)["idempotency_key"])
    }

    @Test
    fun aStaleVersion409IsNotRetriedAndSaysItIsAConflict() = runTest {
        val t = FakeTransport.always(Fake.error(409, "conflict"))
        val error = thrown<OrdinatioApiException> { makeClient(t).patchDealsById(id = "d1", body = DealChange(expectedVersion = 1)) }
        assertEquals(1, t.count)
        assertTrue(error.isConflict)
    }

    @Test
    fun aKeyInTheBodyOfACallThatTakesItInTheHeaderIsRefusedBeforeSending() = runTest {
        val t = FakeTransport.always(created)
        thrown<OrdinatioUsageException> {
            makeClient(t).callRaw(OrdinatioOperation.postCompanies, body = JsonObject(mapOf("name" to JsonPrimitive("C"), "idempotency_key" to JsonPrimitive("k1"))))
        }
        assertEquals(0, t.count)
    }

    @Test
    fun sendsAKeyForAReplyButNeverRetriesItOnAnyFailure() = runTest {
        val failures: List<Any> = listOf(Fake.error(503), Fake.error(429, "too_many_requests", headers = retryAfter("1")), Fake.error(502, headers = retryAfter("1")), Fake.dropped())
        for (failure in failures) {
            val t = FakeTransport.sequence(failure, Fake.json(201, """{"data":{"id":"e1"}}"""))
            val outcome = runCatching { makeClient(t).postEmailsByIdReply(id = "e1", body = reply) }
            assertEquals(1, t.count, "$failure")
            assertEquals("key-1", header(t.requests.single(), "Idempotency-Key"))
            assertTrue(outcome.isFailure)
        }
    }

    @Test
    fun aTimeoutOnAReplyIsNotRepeatedEither() = runTest {
        val t = FakeTransport { _, _ -> awaitCancellation() }
        val error = thrown<OrdinatioNetworkException> { makeClient(t, timeoutMs = 40).postEmailsByIdReply(id = "e1", body = reply) }
        assertEquals(1, t.count)
        assertEquals(OrdinatioNetworkException.Reason.TIMEOUT, error.reason)
        assertTrue(error.outcomeUnknown)
        assertFalse(error.isRetryable)
    }

    @Test
    fun aDryRunReplySendsNoKeyAndIsStillNeverRetried() = runTest {
        val t = FakeTransport.sequence(Fake.error(503), Fake.json(200, """{"data":{"dry_run":true}}"""))
        runCatching { makeClient(t).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi", dryRun = true)) }
        assertEquals(1, t.count)
        assertNull(header(t.requests.single(), "Idempotency-Key"))
        assertEquals(JsonPrimitive(true), (bodyJson(t.requests.single()) as JsonObject)["dry_run"])
    }

    @Test
    fun neverRetriesAnArchiveOrAWebhookCreateAndSendsNoKeyForTheWebhook() = runTest {
        val archive = FakeTransport.sequence(Fake.error(503), Fake.json(200, """{"data":{"id":"e1"}}"""))
        runCatching { makeClient(archive).postEmailsByIdArchive(id = "e1") }
        assertEquals(1, archive.count)
        assertEquals("key-1", header(archive.requests.single(), "Idempotency-Key"))
        val hook = FakeTransport.sequence(Fake.dropped(), Fake.json(201, "{}"))
        runCatching { makeClient(hook).postWebhooks(body = WebhookCreate(events = listOf("person.created"), name = "n", url = "https://x.test/hook")) }
        assertEquals(1, hook.count)
        assertNull(header(hook.requests.single(), "Idempotency-Key"))
    }

    @Test
    fun aReplyThatRaisesA503SaysTheMailMayAlreadyBeSentAndIsNotRetryable() = runTest {
        val error = thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.error(503))).postEmailsByIdReply(id = "e1", body = reply) }
        assertTrue(error.outcomeUnknown)
        assertFalse(error.isRetryable)
        assertEquals(RetryClass.NEVER, error.retryClass)
        assertNotEquals(RetryClass.SAFE, error.retryClass)
    }
}
