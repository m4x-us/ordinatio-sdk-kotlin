@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.ordinatio.sdk

import ai.ordinatio.sdk.support.Clock
import ai.ordinatio.sdk.support.Fake
import ai.ordinatio.sdk.support.FakeTransport
import ai.ordinatio.sdk.support.TEST_BASE
import ai.ordinatio.sdk.support.TEST_KEY
import ai.ordinatio.sdk.support.bodyJson
import ai.ordinatio.sdk.support.makeClient
import ai.ordinatio.sdk.support.personJson
import ai.ordinatio.sdk.support.thrown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private fun api(status: Int, retry: RetryClass = RetryClass.WITH_KEY): OrdinatioApiException =
    OrdinatioApiException("m", OrdinatioOperation.postPeople, status, ApiErrorCode.of("x"), null, null, 1, null, false, retry, false)

class HardeningTest {
    @Test
    fun aKeyInTheBodyIsCheckedLikeAnyOtherKey() = runTest {
        val t = FakeTransport.always(Fake.json(200, """{"data":{"id":"d1"}}"""))
        thrown<OrdinatioUsageException> { makeClient(t).patchDealsById(id = "d1", body = DealChange(expectedVersion = 1, idempotencyKey = "bad key")) }
        thrown<OrdinatioUsageException> { makeClient(t).patchDealsById(id = "d1", body = DealChange(expectedVersion = 1, idempotencyKey = "a".repeat(65))) }
        thrown<OrdinatioUsageException> { makeClient(t).callRaw(OrdinatioOperation.patchDealsById, path = mapOf("id" to "d1"), body = JsonObject(mapOf("expected_version" to JsonPrimitive(1), "idempotency_key" to JsonPrimitive(7)))) }
        assertEquals(0, t.count)
    }

    @Test
    fun aCallWhoseFactsNameNoKeyIsNotRepeatedBecauseNothingMakesTheRepeatSafeWithAKeyItIs() = runTest {
        val info = OperationInfo("POST", "/people", RetryClass.WITH_KEY, IdempotencyMode.NONE, AnswerShape.ONE, Areas.Full, false, false, false, false, emptyList(), emptyList(), emptyList(), BodyKind.OPTIONAL)
        val t = FakeTransport.always(Fake.error(429, "too_many_requests"))
        val client = makeClient(t)
        runCatching { client.send(OrdinatioOperation.postPeople, info, RawInput(), CallOptions()) }
        assertEquals(1, t.count)
        val withKey = FakeTransport.sequence(Fake.error(429, "too_many_requests"), Fake.json(200))
        client.let { makeClient(withKey) }.send(OrdinatioOperation.postPeople, info.copy2(IdempotencyMode.HEADER), RawInput(), CallOptions())
        assertEquals(2, withKey.count)
    }

    private fun OperationInfo.copy2(mode: IdempotencyMode): OperationInfo =
        OperationInfo(method, path, retry, mode, shape, areas, expectedVersion, dryRunSkipsKey, repeatAnswersNotFound, idOnlyAnswer, pathParams, queryParams, requiredQuery, body)

    @Test
    fun aRedirectOnAWriteOrANeverCallDoesNotSayTheOutcomeIsUnknownAndIsNotRetryable() = runTest {
        for (call in listOf<suspend (OrdinatioClient) -> Unit>({ it.postPeople(body = PersonCreate(email = "a@x.test")) }, { it.postEmailsByIdReply(id = "e", body = EmailReply(body = "x")) })) {
            val e = thrown<OrdinatioNetworkException> { call(makeClient(FakeTransport.always(Fake.json(301, "")))) }
            assertFalse(e.outcomeUnknown)
            assertFalse(e.isRetryable)
        }
    }

    @Test
    fun onlyA409IsAConflict() {
        for (status in listOf(400, 404, 408, 410, 412, 422, 429, 500)) assertFalse(api(status).isConflict, "$status")
        assertTrue(api(409).isConflict)
    }

    @Test
    fun anErrorTakesThePlatformsRequestIdWhenTheApiSendsNone() = runTest {
        val e = thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.error(400, "invalid_request", headers = mapOf("x-vercel-id" to "iad1::abc"))), retry = RetrySetting.Off).getPeople() }
        assertEquals("iad1::abc", e.requestId)
        val none = thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.error(400, "invalid_request")), retry = RetrySetting.Off).getPeople() }
        assertNull(none.requestId)
    }

    @Test
    fun anUnexpectedSuccessStatusSaysTheOutcomeIsUnknownForAWriteAndNotForARead() = runTest {
        val write = thrown<OrdinatioDecodingException> { makeClient(FakeTransport.always(Fake.json(202, "{}"))).postEmailsByIdReply(id = "e", body = EmailReply(body = "x")) }
        assertTrue(write.outcomeUnknown)
        assertEquals(202, write.status)
        val raw = makeClient(FakeTransport.always(Fake.json(202, "{}"))).callRaw(OrdinatioOperation.getPeople)
        assertFalse(unexpectedStatus(raw).outcomeUnknown)
    }

    @Test
    fun aCancelledCoroutineIsACancellationForBothKindsOfError() {
        assertTrue(OrdinatioAbortException(outcomeUnknown = false).isCancellation)
        assertTrue(kotlinx.coroutines.CancellationException("x").isCancellation)
        assertFalse(api(500).isCancellation)
        assertFalse(IllegalStateException().isCancellation)
        assertIs<kotlin.coroutines.cancellation.CancellationException>(OrdinatioAbortException(outcomeUnknown = true))
    }

    @Test
    fun theDefaultTimeoutIs30SecondsAClientSettingReplacesItAndACallSettingReplacesBoth() = runTest {
        val hang = FakeTransport { _, _ -> awaitCancellation() }
        thrown<OrdinatioNetworkException> { makeClient(hang, retry = RetrySetting.Off).getPeople() }
        assertEquals(30_000L, currentTime)
        val before = currentTime
        thrown<OrdinatioNetworkException> { makeClient(hang, retry = RetrySetting.Off, timeoutMs = 2_000).getPeople() }
        assertEquals(2_000L, currentTime - before)
        val mid = currentTime
        thrown<OrdinatioNetworkException> { makeClient(hang, retry = RetrySetting.Off, timeoutMs = 2_000).getPeople(options = CallOptions(timeoutMs = 500)) }
        assertEquals(500L, currentTime - mid)
    }

    @Test
    fun theTimerOfATryIsCancelledAsSoonAsTheTryEndsSoNoTimerIsLeftRunning() = runTest {
        makeClient(FakeTransport.always(Fake.json(200))).getPeople()
        advanceUntilIdle()
        assertEquals(0L, currentTime)
        runCatching { makeClient(FakeTransport.always(Fake.error(500)), retry = RetrySetting.Off).getPeople() }
        advanceUntilIdle()
        assertEquals(0L, currentTime)
    }

    @Test
    fun aCallTimeoutOf150MsEndsAHangInWellUnderASecondEvenWhenTheClientAllows20Seconds() = runTest {
        val hang = FakeTransport { _, _ -> awaitCancellation() }
        thrown<OrdinatioNetworkException> { makeClient(hang, retry = RetrySetting.Off, timeoutMs = 20_000).getPeople(options = CallOptions(timeoutMs = 150)) }
        assertTrue(currentTime in 150..160, "took $currentTime")
    }

    @Test
    fun aMaxDelayMsSettingCapsEveryWait() = runTest {
        val clock = Clock()
        val t = FakeTransport.always(Fake.error(503))
        runCatching { makeClient(t, clock, retry = RetrySetting.Custom(RetryOverrides(maxAttempts = 6, baseDelayMs = 1_000, maxDelayMs = 300, minDelayMs = 0)), runtime = clock.runtime(random = 0.99)).getPeople() }
        assertEquals(6, t.count)
        assertTrue(clock.waits.all { it <= 300 }, "${clock.waits}")
        assertEquals(5, clock.waits.size)
    }

    @Test
    fun aServerThatAnswersTheCallersOwnFirstCursorAgainCostsOneRepeatThenAPagingError() = runTest {
        val t = FakeTransport { _, _ -> Fake.json(200, """{"data":[${personJson("a")}],"next_cursor":"c1"}""") }
        val e = thrown<OrdinatioPagingException> { makeClient(t).getPeoplePages(cursor = "c1").toList() }
        assertTrue(e.message!!.contains("before"))
        assertEquals(2, t.count)
    }

    @Test
    fun aPostWithABodyKeepsItsKeysSortedSoTheSameBodyIsTheSameBytes() = runTest {
        val a = FakeTransport.always(Fake.json(201, """{"data":{"id":"x"}}"""))
        makeClient(a).callRaw(OrdinatioOperation.postWebhooks, body = WebhookCreate(events = listOf("b", "a"), name = "n", url = "https://x.test/h").toJson())
        assertEquals("""{"events":["b","a"],"name":"n","url":"https://x.test/h"}""", a.requests.single().body!!.decodeToString())
        assertEquals(JsonPrimitive("n"), (bodyJson(a.requests.single()) as JsonObject)["name"])
    }

    @Test
    fun cancellingAfterAnAnswerArrivedStillReportsACancellationNotAnAnswer() = runTest {
        val t = FakeTransport { _, _ -> awaitCancellation() }
        var caught: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) { try { makeClient(t).postEmailsByIdReply(id = "e", body = EmailReply(body = "x")) } catch (e: Throwable) { caught = e } }
        runCurrent()
        job.cancelAndJoin()
        assertTrue((caught as OrdinatioAbortException).outcomeUnknown)
    }
}
