package ai.ordinatio.sdk

import ai.ordinatio.sdk.support.Fake
import ai.ordinatio.sdk.support.FakeTransport
import ai.ordinatio.sdk.support.TEST_KEY
import ai.ordinatio.sdk.support.bodyJson
import ai.ordinatio.sdk.support.header
import ai.ordinatio.sdk.support.makeClient
import ai.ordinatio.sdk.support.personJson
import ai.ordinatio.sdk.support.thrown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ClientBehaviourTest {
    @Test
    fun sendsTheKeyAsABearerTokenAsksForJsonNamesTheKitAndReturnsTheAnswer() = runTest {
        val t = FakeTransport.always(Fake.json(200, """{"data":[${personJson("p1")}],"next_cursor":"c2"}"""))
        val answer = makeClient(t).getPeople(q = "ana", limit = 25)
        assertEquals("p1", answer.data.single().id)
        assertEquals("c2", answer.nextCursor)
        val r = t.requests.single()
        assertEquals("GET", r.method)
        assertEquals("https://app.example.test/api/v1/people?q=ana&limit=25", r.url)
        assertEquals("Bearer $TEST_KEY", header(r, "Authorization"))
        assertEquals("application/json", header(r, "Accept"))
        assertEquals("ordinatio-sdk-kotlin/${OrdinatioClient.VERSION}", header(r, "User-Agent"))
        assertNull(r.body)
        assertNull(header(r, "Content-Type"))
    }

    @Test
    fun sendsAJsonBodyWithItsContentTypeAndTheCallersUserAgent() = runTest {
        val t = FakeTransport.always(Fake.json(201, """{"data":${personJson("p9")}}"""))
        val created = makeClient(t, userAgent = "my-app/1.2").postPeople(body = PersonCreate(email = "ana@example.test", stage = PersonCreateStage.LEAD))
        assertIs<PersonOrSavedIdOnlyResponse.PersonCase>(created)
        assertEquals("p9", created.id)
        val r = t.requests.single()
        assertEquals("POST", r.method)
        assertEquals("application/json", header(r, "Content-Type"))
        assertEquals("my-app/1.2", header(r, "User-Agent"))
        assertEquals(JsonObject(mapOf("email" to JsonPrimitive("ana@example.test"), "stage" to JsonPrimitive("LEAD"))), bodyJson(r))
        assertNotNull(header(r, "Idempotency-Key"))
    }

    @Test
    fun writesTheQueryFromTypedArgumentsInTheContractsOrderSkippingWhatIsNull() = runTest {
        val t = FakeTransport.always(Fake.json(200))
        makeClient(t).getPeople(stage = PersonCreateStage.ACTIVE, limit = 3, tagId = "t1")
        assertEquals("https://app.example.test/api/v1/people?stage=ACTIVE&tag_id=t1&limit=3", t.requests.single().url)
    }

    @Test
    fun theDealsStatusFilterAndTheStageOutcomeShareOneNamedEnum() = runTest {
        val t = FakeTransport.always(Fake.json(200, """{"data":[],"next_cursor":null}"""))
        makeClient(t).getDeals(status = StageOutcome.WON)
        assertEquals("https://app.example.test/api/v1/deals?status=won", t.requests.single().url)
        assertEquals(JsonPrimitive("lost"), PipelineCreate.StagesItem(name = "Closed", outcome = StageOutcome.LOST).toJson()["outcome"])
    }

    @Test
    fun toleratesAnswerFieldsItDoesNotKnowAndAValueItDoesNotKnowInAnAnswerEnum() = runTest {
        val body = """{"data":[{"id":"p1","email":"a@x.test","name":"A","phone":null,"stage":"LEAD","source":"MANUAL","company":null,"companies":[{"id":"c1","name":"C","role":null,"extra":1}],"tags":[],"notes_text":null,"created_at":"2024-01-01T00:00:00.000Z","updated_at":null,"brand_new_field":{"a":[1,2]}}],"next_cursor":null,"added_at_top":true}"""
        val t = FakeTransport.always(Fake.json(200, body))
        val people = makeClient(t).getPeople()
        assertEquals("c1", people.data.single().companies.single().id)
        val error = thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.error(400, code = "a_code_from_the_future")), retry = RetrySetting.Off).getPeople() }
        assertEquals("a_code_from_the_future", error.code.rawValue)
        assertFalse(error.code.isKnown)
        assertTrue(ApiErrorCode.INVALID_REQUEST.isKnown)
        assertEquals(ApiErrorCode.of("invalid_request"), ApiErrorCode.INVALID_REQUEST)
    }

    @Test
    fun givesTheStatusTheReplayFlagAndTheRequestIdToOnResponse() = runTest {
        val seen = mutableListOf<ResponseMeta>()
        val t = FakeTransport.always(Fake.json(200, headers = mapOf("x-request-id" to "req-1", "idempotent-replay" to "true")))
        makeClient(t).getPeople(options = CallOptions(onResponse = { seen.add(it) }))
        val meta = seen.single()
        assertEquals(200, meta.status)
        assertTrue(meta.replayed)
        assertEquals("req-1", meta.requestId)
        assertEquals(1, meta.attempts)
        assertEquals(OrdinatioOperation.getPeople, meta.operation)
        assertEquals("req-1", meta.headers["x-request-id"])
    }

    @Test
    fun aCallbackThatThrowsDoesNotTurnACallThatWorkedIntoAnError() = runTest {
        val t = FakeTransport.always(Fake.json(201, """{"data":{"id":"p1"}}"""))
        var called = 0
        val answer = makeClient(t).postPeople(body = PersonCreate(email = "a@x.test"), options = CallOptions(onResponse = { called += 1; throw IllegalStateException("my logger is broken") }))
        assertEquals("p1", answer.id)
        assertEquals(1, called)
        assertEquals(1, t.count)
        val cancelling = makeClient(FakeTransport.always(Fake.json(200))).getPeople(options = CallOptions(onResponse = { throw kotlin.coroutines.cancellation.CancellationException("x") }))
        assertEquals(0, cancelling.data.size)
    }

    @Test
    fun saysReplayedOnlyForTheExactValueTrueAndFallsBackToThePlatformRequestId() = runTest {
        val seen = mutableListOf<ResponseMeta>()
        for (value in listOf("false", "True", "1", "")) {
            makeClient(FakeTransport.always(Fake.json(200, headers = mapOf("idempotent-replay" to value, "x-vercel-id" to "v-1")))).getPeople(options = CallOptions(onResponse = { seen.add(it) }))
        }
        assertTrue(seen.none { it.replayed })
        assertTrue(seen.all { it.requestId == "v-1" })
    }

    @Test
    fun everyTwoHundredStatusIsASuccessAnd199And300AreNot() = runTest {
        for (status in listOf(200, 201, 204, 299)) {
            val t = FakeTransport.always(Fake.json(status, if (status == 204) "" else """{"data":[],"next_cursor":null}"""))
            val meta = makeClient(t).callRaw(OrdinatioOperation.getPeople)
            assertEquals(status, meta.meta.status)
        }
        thrown<OrdinatioNetworkException> { makeClient(FakeTransport.always(Fake.json(300, "{}")), retry = RetrySetting.Off).callRaw(OrdinatioOperation.getPeople) }
        thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.json(199, "{}")), retry = RetrySetting.Off).callRaw(OrdinatioOperation.getPeople) }
    }

    @Test
    fun theApisRequestIdWinsOverThePlatformsOnASuccessToo() = runTest {
        val seen = mutableListOf<ResponseMeta>()
        val t = FakeTransport.always(Fake.json(200, headers = mapOf("x-vercel-id" to "platform-1", "x-request-id" to "api-1")))
        makeClient(t).getPeople(options = CallOptions(onResponse = { seen.add(it) }))
        assertEquals("api-1", seen.single().requestId)
    }

    @Test
    fun theApisRequestIdWinsOverThePlatformsWhenBothAreSent() = runTest {
        val t = FakeTransport.always(Fake.error(400, code = "invalid_request", headers = mapOf("x-request-id" to "api-1", "x-vercel-id" to "platform-1")))
        val error = thrown<OrdinatioApiException> { makeClient(t).getPeople() }
        assertEquals("api-1", error.requestId)
    }

    @Test
    fun refusesABadCallBeforeSendingAnything() = runTest {
        val t = FakeTransport.always(Fake.json(200))
        val client = makeClient(t)
        thrown<OrdinatioUsageException> { client.getPeopleById(id = "") }
        thrown<OrdinatioUsageException> { client.getPeopleById(id = "..") }
        thrown<OrdinatioUsageException> { client.getPeople(options = CallOptions(timeoutMs = 0)) }
        thrown<OrdinatioUsageException> { client.postPeople(body = PersonCreate(email = "a@x.test"), options = CallOptions(idempotencyKey = "bad key")) }
        assertEquals(0, t.count)
    }

    @Test
    fun aSuccessThatIsNotJsonIsAnErrorThatSaysTheOutcomeIsUnknownForAWriteButNotForARead() = runTest {
        val html = Fake.json(200, "<html>proxy page</html>")
        val read = thrown<OrdinatioApiException> { makeClient(FakeTransport.always(html)).getPeople() }
        assertEquals("invalid_response", read.code.rawValue)
        assertFalse(read.outcomeUnknown)
        assertFalse(read.likelyDoneByEarlierTry)
        val write = thrown<OrdinatioApiException> { makeClient(FakeTransport.always(html)).postPeople(body = PersonCreate(email = "a@x.test")) }
        assertTrue(write.outcomeUnknown)
        assertFalse(write.likelyDoneByEarlierTry)
    }

    @Test
    fun anEmptySuccessBodyIsNoBodyAndATypedCallThenReportsItCouldNotBeRead() = runTest {
        val raw = makeClient(FakeTransport.always(Fake.json(204, ""))).callRaw(OrdinatioOperation.getPeople)
        assertNull(raw.body)
        val error = thrown<OrdinatioDecodingException> { makeClient(FakeTransport.always(Fake.json(204, ""))).getPeople() }
        assertEquals(204, error.status)
        assertFalse(error.outcomeUnknown)
    }

    @Test
    fun aSuccessThatDoesNotFitTheTypeSaysWhatIsMissingWithoutTheData() = runTest {
        val body = """{"data":[{"id":"p1","secret_looking_value":"hunter2"}],"next_cursor":null}"""
        val error = thrown<OrdinatioDecodingException> { makeClient(FakeTransport.always(Fake.json(200, body))).getPeople() }
        assertTrue(error.message!!.contains("missing"), error.message)
        assertFalse(error.message!!.contains("hunter2"))
        assertEquals(200, error.status)
    }

    @Test
    fun aCallThatListsTwoSuccessStatusesAnswersWithTheOneThatCame() = runTest {
        val dryBody = """{"data":{"dry_run":true,"would_send":{"bcc":[],"body_text_characters":2,"cc":[],"from":"a@x.test","kind":"reply","subject":"Re: hi","to":["b@x.test"]}}}"""
        val dry = makeClient(FakeTransport.always(Fake.json(200, dryBody))).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi", dryRun = true))
        assertIs<PostEmailsByIdReplyAnswer.Ok>(dry)
        assertTrue(dry.value.data.dryRun)
        assertEquals(EmailDryRunWouldSendKind.REPLY, dry.value.data.wouldSend.kind)
        val sent = makeClient(FakeTransport.always(Fake.json(201, """{"data":{"id":"e9"}}"""))).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi"))
        assertIs<PostEmailsByIdReplyAnswer.Created>(sent)
        assertEquals("e9", sent.value.id)
        val unexpected = thrown<OrdinatioDecodingException> { makeClient(FakeTransport.always(Fake.json(202, "{}")), retry = RetrySetting.Off).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi")) }
        assertTrue(unexpected.outcomeUnknown)
        assertEquals(202, unexpected.status)
    }

    @Test
    fun anIdOnlyAnswerDecodesAsTheIdOnlyFormAndTheFullAnswerAsTheFullForm() = runTest {
        val idOnly = makeClient(FakeTransport.always(Fake.json(201, """{"data":{"id":"p5"}}"""))).postPeople(body = PersonCreate(email = "a@x.test"))
        assertIs<PersonOrSavedIdOnlyResponse.SavedIdOnlyCase>(idOnly)
        assertEquals("p5", idOnly.id)
        val full = makeClient(FakeTransport.always(Fake.json(201, """{"data":${personJson("p6")}}"""))).postPeople(body = PersonCreate(email = "a@x.test"))
        assertIs<PersonOrSavedIdOnlyResponse.PersonCase>(full)
        assertEquals("a@x.test", full.data.email)
    }

    @Test
    fun turnsAnErrorAnswerIntoATypedErrorWithTheServersCodeMessageAndRequestId() = runTest {
        val t = FakeTransport.always(Fake.error(422, code = "invalid_request", message = "email is not valid.", headers = mapOf("x-request-id" to "r-9")))
        val error = thrown<OrdinatioApiException> { makeClient(t).postPeople(body = PersonCreate(email = "nope")) }
        assertEquals(422, error.status)
        assertEquals(ApiErrorCode.INVALID_REQUEST, error.code)
        assertEquals("email is not valid.", error.message)
        assertEquals("r-9", error.requestId)
        assertEquals(1, error.attempts)
        assertNotNull(error.body)
        assertEquals(OrdinatioOperation.postPeople, error.operation)
    }

    @Test
    fun fallsBackToAPlainSentenceAndACodeFromTheStatusWhenTheBodyIsNotTheErrorShape() = runTest {
        val expectations = mapOf(400 to "invalid_request", 401 to "unauthorized", 402 to "payment_required", 403 to "forbidden", 404 to "not_found", 405 to "method_not_allowed", 409 to "conflict", 413 to "invalid_request", 415 to "invalid_request", 422 to "invalid_request", 429 to "too_many_requests", 503 to "service_unavailable", 500 to "server_error", 502 to "server_error", 418 to "unknown")
        for ((status, code) in expectations) {
            val error = thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.json(status, "not json at all")), retry = RetrySetting.Off).getPeople() }
            assertEquals(code, error.code.rawValue, "$status")
            assertEquals("The server answered $status.", error.message)
        }
    }

    @Test
    fun marksAsRetryableOnlyTheStatusesThatCanPassLaterAndNeverForANeverCall() = runTest {
        for ((status, expected) in mapOf(429 to true, 502 to true, 503 to true, 504 to true, 400 to false, 404 to false, 500 to false, 409 to false)) {
            val error = thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.error(status)), retry = RetrySetting.Off).getPeople() }
            assertEquals(expected, error.isRetryable, "$status")
        }
        val never = thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.error(503)), retry = RetrySetting.Off).postEmailsByIdReply(id = "e1", body = EmailReply(body = "hi")) }
        assertFalse(never.isRetryable)
    }

    @Test
    fun theOutcomeIsUnknownForA5xxOnAWriteNeverForAReadOrA4xx() = runTest {
        val off = RetrySetting.Off
        assertFalse(thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.error(503)), retry = off).getPeople() }.outcomeUnknown)
        assertTrue(thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.error(503)), retry = off).postPeople(body = PersonCreate(email = "a@x.test")) }.outcomeUnknown)
        assertFalse(thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.error(422)), retry = off).postPeople(body = PersonCreate(email = "a@x.test")) }.outcomeUnknown)
        assertTrue(thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.error(500)), retry = off).deletePeopleById(id = "p1") }.outcomeUnknown)
    }

    @Test
    fun aDroppedConnectionAndATimeoutAreNetworkErrorsWithTheClassOfTheCall() = runTest {
        val dropped = thrown<OrdinatioNetworkException> { makeClient(FakeTransport { _, _ -> throw Fake.dropped() }, retry = RetrySetting.Off).getPeople() }
        assertEquals(OrdinatioNetworkException.Reason.NETWORK, dropped.reason)
        assertEquals(RetryClass.SAFE, dropped.retryClass)
        assertFalse(dropped.outcomeUnknown)
        val write = thrown<OrdinatioNetworkException> { makeClient(FakeTransport { _, _ -> throw Fake.dropped() }, retry = RetrySetting.Off).postPeople(body = PersonCreate(email = "a@x.test")) }
        assertTrue(write.outcomeUnknown)
        assertTrue(write.isRetryable)
        val hang = thrown<OrdinatioNetworkException> { makeClient(FakeTransport { _, _ -> kotlinx.coroutines.awaitCancellation() }, retry = RetrySetting.Off, timeoutMs = 50).getPeople() }
        assertEquals(OrdinatioNetworkException.Reason.TIMEOUT, hang.reason)
    }

    @Test
    fun flagsThe404OfARepeatedDeleteWhenTheFirstTryGotNoAnswerOrA5xxButNotAfterA429() = runTest {
        val afterDrop = thrown<OrdinatioApiException> { makeClient(FakeTransport.sequence(Fake.dropped(), Fake.error(404, code = "not_found"))).deletePeopleById(id = "p1") }
        assertTrue(afterDrop.likelyDoneByEarlierTry)
        assertEquals(2, afterDrop.attempts)
        val after5xx = thrown<OrdinatioApiException> { makeClient(FakeTransport.sequence(Fake.error(503), Fake.error(404, code = "not_found"))).deletePeopleById(id = "p1") }
        assertTrue(after5xx.likelyDoneByEarlierTry)
        val after429 = thrown<OrdinatioApiException> { makeClient(FakeTransport.sequence(Fake.error(429, code = "too_many_requests"), Fake.error(404, code = "not_found"))).deletePeopleById(id = "p1") }
        assertFalse(after429.likelyDoneByEarlierTry)
    }

    @Test
    fun flagsOnlyA404AndOnlyOnACallThatAnswers404OnARepeat() = runTest {
        val not404 = thrown<OrdinatioApiException> { makeClient(FakeTransport.sequence(Fake.dropped(), Fake.error(403, code = "forbidden"))).deletePeopleById(id = "p1") }
        assertFalse(not404.likelyDoneByEarlierTry)
        val firstTry = thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.error(404, code = "not_found"))).deletePeopleById(id = "p1") }
        assertFalse(firstTry.likelyDoneByEarlierTry)
        val otherCall = thrown<OrdinatioApiException> { makeClient(FakeTransport.sequence(Fake.dropped(), Fake.error(404, code = "not_found"))).getPeopleById(id = "p1") }
        assertFalse(otherCall.likelyDoneByEarlierTry)
        assertTrue(OrdinatioOperation.deletePeopleById.info.repeatAnswersNotFound)
        assertFalse(OrdinatioOperation.getPeopleById.info.repeatAnswersNotFound)
    }

    @Test
    fun errorTextNamesTheKindAndNeverHoldsAKey() = runTest {
        val error = thrown<OrdinatioApiException> { makeClient(FakeTransport.always(Fake.error(500, message = "Boom.")), retry = RetrySetting.Off).getPeople() }
        assertTrue(error.toString().contains("OrdinatioApiException"))
        assertFalse(error.toString().contains(TEST_KEY))
        assertFalse(listOf(error.message, error.cause?.toString(), error.body?.toString()).any { it?.contains(TEST_KEY) == true })
    }
}
