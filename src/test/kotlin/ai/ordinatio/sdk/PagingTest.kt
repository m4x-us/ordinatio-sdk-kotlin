@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.ordinatio.sdk

import ai.ordinatio.sdk.support.Clock
import ai.ordinatio.sdk.support.Fake
import ai.ordinatio.sdk.support.FakeTransport
import ai.ordinatio.sdk.support.makeClient
import ai.ordinatio.sdk.support.personJson
import ai.ordinatio.sdk.support.thrown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private fun cursorOf(request: TransportRequest): String? = Regex("[?&]cursor=([^&]*)").find(request.url)?.groupValues?.get(1)

private fun page(ids: List<String>, next: String?): TransportResponse =
    Fake.json(200, """{"data":[${ids.joinToString(",") { personJson(it) }}],"next_cursor":${next?.let { "\"$it\"" } ?: "null"}}""")

/** A server with these pages, by the cursor asked for (null for the first page). */
private fun server(vararg pages: Pair<String?, TransportResponse>): FakeTransport {
    val byCursor = pages.toMap()
    return FakeTransport { _, r -> byCursor[cursorOf(r)] ?: Fake.error(400, "invalid_request") }
}

private fun trash(pageNumber: Int, limit: Int, total: Int, ids: List<String>): TransportResponse =
    Fake.json(200, """{"data":[${ids.joinToString(",") { """{"id":"$it","name":"n$it","type":"person","deleted_at":null}""" }}],"page":$pageNumber,"limit":$limit,"total":$total}""")

class PagingTest {
    @Test
    fun followsNextCursorKeepsTheCallersFiltersAndStopsOnNull() = runTest {
        val t = server(null to page(listOf("a", "b"), "c2"), "c2" to page(listOf("c"), null))
        val pages = makeClient(t).getPeoplePages(q = "ana", limit = 2).toList()
        assertEquals(listOf(listOf("a", "b"), listOf("c")), pages.map { p -> p.data.map { it.id } })
        assertEquals(2, t.count)
        assertTrue(t.requests.all { it.url.contains("q=ana") && it.url.contains("limit=2") })
        assertEquals("https://app.example.test/api/v1/people?q=ana&limit=2&cursor=c2", t.requests[1].url)
    }

    @Test
    fun theFirstPageUsesTheCursorTheCallerGave() = runTest {
        val t = server("start" to page(listOf("a"), null))
        makeClient(t).getPeoplePages(cursor = "start").toList()
        assertEquals("https://app.example.test/api/v1/people?cursor=start", t.requests.single().url)
    }

    @Test
    fun stopsOnAnEmptyCursorAsWellAsAMissingOne() = runTest {
        val t = server(null to page(listOf("a"), ""))
        assertEquals(1, makeClient(t).getPeoplePages().toList().size)
        assertEquals(1, t.count)
    }

    @Test
    fun throwsWhenTheServerSendsACursorItSentBeforeEvenTwoStepsBack() = runTest {
        val t = server(null to page(listOf("a"), "c1"), "c1" to page(listOf("b"), "c2"), "c2" to page(listOf("c"), "c1"))
        val e = thrown<OrdinatioPagingException> { makeClient(t).getPeoplePages().toList() }
        assertTrue(e.message!!.contains("cursor"))
        assertEquals(3, t.count)
    }

    @Test
    fun keepsThePathIdOnEveryPageOfAListUnderARecord() = runTest {
        val rows = """{"email":"a@x.test","name":"A","person_id":"p1","role":null}"""
        val t = FakeTransport { _, r ->
            if (cursorOf(r) == null) Fake.json(200, """{"data":[$rows],"next_cursor":"n2"}""") else Fake.json(200, """{"data":[$rows],"next_cursor":null}""")
        }
        val all = makeClient(t).getCompaniesByIdPeopleItems(id = "c9", limit = 1).toList()
        assertEquals(2, all.size)
        assertTrue(t.requests.all { it.url.startsWith("https://app.example.test/api/v1/companies/c9/people?limit=1") })
    }

    @Test
    fun throwsPastThePageCapInsteadOfEndingQuietly() = runTest {
        var n = 0
        val t = FakeTransport { _, _ -> page(listOf("p${n}"), "c${++n}") }
        val e = thrown<OrdinatioPagingException> { makeClient(t).getPeoplePages(paging = PagingOptions(maxPages = 3)).toList() }
        assertTrue(e.message!!.contains("3 pages"))
        assertEquals(3, t.count)
    }

    @Test
    fun aPageThatFailsEndsTheWalkWithItsError() = runTest {
        val t = server(null to page(listOf("a"), "c2"), "c2" to Fake.error(404, "not_found"))
        val seen = mutableListOf<String>()
        val e = thrown<OrdinatioApiException> { makeClient(t).getPeoplePages().collect { p -> seen.addAll(p.data.map { it.id }) } }
        assertEquals(404, e.status)
        assertEquals(listOf("a"), seen)
    }

    @Test
    fun yieldsEveryRowAndDropsARowWithAnIdItHasAlreadyYielded() = runTest {
        val t = server(null to page(listOf("a", "b"), "c2"), "c2" to page(listOf("b", "c"), null))
        assertEquals(listOf("a", "b", "c"), makeClient(t).getPeopleItems().toList().map { it.id })
    }

    @Test
    fun keepsRepeatedRowsWhenDedupeIsOff() = runTest {
        val t = server(null to page(listOf("a", "b"), "c2"), "c2" to page(listOf("b", "c"), null))
        assertEquals(listOf("a", "b", "b", "c"), makeClient(t).getPeopleItems(paging = PagingOptions(dedupe = false)).toList().map { it.id })
    }

    @Test
    fun yieldsNothingAndAsksForNothingWhenMaxItemsIsZeroOrLess() = runTest {
        for (max in listOf(0, -3)) {
            val t = server(null to page(listOf("a"), null))
            assertEquals(0, makeClient(t).getPeopleItems(paging = PagingOptions(maxItems = max)).toList().size)
            assertEquals(0, t.count)
        }
    }

    @Test
    fun stopsAfterExactlyOneRowForMaxItems1AndQuietlyAfterMaxItemsWithoutAskingForAnotherPage() = runTest {
        val t = server(null to page(listOf("a", "b"), "c2"), "c2" to page(listOf("c", "d"), null))
        assertEquals(listOf("a"), makeClient(t).getPeopleItems(paging = PagingOptions(maxItems = 1)).toList().map { it.id })
        assertEquals(1, t.count)
        val t2 = server(null to page(listOf("a", "b"), "c2"), "c2" to page(listOf("c", "d"), "c3"), "c3" to page(listOf("e"), null))
        assertEquals(listOf("a", "b", "c", "d"), makeClient(t2).getPeopleItems(paging = PagingOptions(maxItems = 4)).toList().map { it.id })
        assertEquals(2, t2.count)
    }

    @Test
    fun rowsWithoutAnIdAreAllKept() = runTest {
        val row = """{"email":"a@x.test","name":"A","person_id":"p1","role":null}"""
        val t = FakeTransport { _, _ -> Fake.json(200, """{"data":[$row,$row],"next_cursor":null}""") }
        assertEquals(2, makeClient(t).getCompaniesByIdPeopleItems(id = "c1").toList().size)
    }

    @Test
    fun countsPagesUpFromTheOneAskedForUntilTheTotalIsReached() = runTest {
        val t = FakeTransport { _, r ->
            when (Regex("page=(\\d+)").find(r.url)?.groupValues?.get(1)) {
                null, "1" -> trash(1, 2, 5, listOf("a", "b"))
                "2" -> trash(2, 2, 5, listOf("c", "d"))
                else -> trash(3, 2, 5, listOf("e"))
            }
        }
        val pages = makeClient(t).getTrashPages(type = GetTrashType.PERSON, limit = 2).toList()
        assertEquals(3, pages.size)
        assertEquals(listOf("a", "b", "c", "d", "e"), pages.flatMap { p -> p.data.map { it.id } })
        assertEquals(3, t.count)
    }

    @Test
    fun startsAtThePageTheCallerAskedForAndAsksForThePageAfterTheOneTheServerSaidItAnsweredWith() = runTest {
        val t = FakeTransport { _, r ->
            when (Regex("page=(\\d+)").find(r.url)?.groupValues?.get(1)) {
                "2" -> trash(2, 2, 5, listOf("c", "d"))
                "3" -> trash(3, 2, 5, listOf("e"))
                else -> trash(1, 2, 5, listOf("a", "b"))
            }
        }
        val pages = makeClient(t).getTrashPages(type = GetTrashType.PERSON, page = 2, limit = 2).toList()
        assertEquals(2, pages.size)
        assertTrue(t.requests[0].url.contains("page=2"))
        assertTrue(t.requests[1].url.contains("page=3"))
    }

    @Test
    fun asksForThePageAfterTheOneTheServerSaidItAnsweredWithNotAfterTheOneAskedFor() = runTest {
        val t = FakeTransport { _, r ->
            if (r.url.contains("page=6")) trash(6, 2, 12, listOf("y", "z")) else trash(5, 2, 12, listOf("w", "x"))
        }
        val pages = makeClient(t).getTrashPages(type = GetTrashType.PERSON, page = 2, limit = 2).toList()
        assertEquals(2, pages.size)
        assertTrue(t.requests[0].url.contains("page=2"))
        assertTrue(t.requests[1].url.contains("page=6"), t.requests[1].url)
    }

    @Test
    fun stopsWhenTheLastPageEndsExactlyAtTheTotalAndOnAnEmptyPage() = runTest {
        val exact = FakeTransport { _, r -> if (r.url.contains("page=2")) trash(2, 2, 4, listOf("c", "d")) else trash(1, 2, 4, listOf("a", "b")) }
        assertEquals(2, makeClient(exact).getTrashPages(type = GetTrashType.PERSON, limit = 2).toList().size)
        assertEquals(2, exact.count)
        val empty = FakeTransport.always(trash(1, 2, 9, emptyList()))
        assertEquals(1, makeClient(empty).getTrashPages(type = GetTrashType.PERSON, limit = 2).toList().size)
        assertEquals(1, empty.count)
    }

    @Test
    fun rowsAreWalkedPageAfterPageWithTheirIdsDroppingRepeats() = runTest {
        val t = FakeTransport { _, r -> if (r.url.contains("page=2")) trash(2, 2, 4, listOf("b", "c")) else trash(1, 2, 4, listOf("a", "b")) }
        assertEquals(listOf("a", "b", "c"), makeClient(t).getTrashItems(type = GetTrashType.PERSON, limit = 2).toList().map { it.id })
    }

    @Test
    fun onResponseIsCalledForEveryPageAPerCallRetryAppliesToEveryPageAndATimeoutAppliesToEveryPage() = runTest {
        val seen = mutableListOf<ResponseMeta>()
        val t = server(null to page(listOf("a"), "c2"), "c2" to page(listOf("b"), null))
        makeClient(t).getPeoplePages(options = CallOptions(onResponse = { seen.add(it) })).toList()
        assertEquals(2, seen.size)
        // A per-call retry setting applies to every page: the second page fails twice and then answers.
        var failures = 0
        val flaky = FakeTransport { _, r ->
            if (cursorOf(r) == null) page(listOf("a"), "c2") else if (failures++ < 2) Fake.error(503) else page(listOf("b"), null)
        }
        val items = makeClient(flaky, retry = RetrySetting.Off).getPeopleItems(options = CallOptions(retry = RetrySetting.Custom(RetryOverrides(maxAttempts = 3)))).toList()
        assertEquals(listOf("a", "b"), items.map { it.id })
        val hang = FakeTransport { n, r -> if (cursorOf(r) == null) page(listOf("a"), "c2") else kotlinx.coroutines.awaitCancellation() }
        thrown<OrdinatioNetworkException> { makeClient(hang, retry = RetrySetting.Off).getPeoplePages(options = CallOptions(timeoutMs = 50)).toList() }
    }

    @Test
    fun cancellingTheCoroutineBetweenPagesEndsTheWalk() = runTest {
        var n = 0
        val t = FakeTransport { _, _ -> page(listOf("p${n}"), "c${++n}") }
        val seen = mutableListOf<String>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            makeClient(t).getPeopleItems().collect { seen.add(it.id); if (seen.size == 3) kotlinx.coroutines.currentCoroutineContext().let { c -> c[kotlinx.coroutines.Job]!!.cancel() } }
        }
        runCurrent()
        job.cancelAndJoin()
        assertTrue(t.count < 6, "the walk went on after cancellation: ${t.count}")
        assertEquals(3, seen.size)
    }

    @Test
    fun theFirstRowFlowStopsAfterOnePage() = runTest {
        val t = server(null to page(listOf("a", "b"), "c2"), "c2" to page(listOf("c"), null))
        assertEquals("a", makeClient(t).getPeopleItems().first().id)
        assertEquals(1, t.count)
    }

    @Test
    fun writesWithTheVersionItJustRead() = runTest {
        var written = -1L
        val result = updateWithVersion(read = { 7L }, write = { v -> written = v; "ok" })
        assertEquals("ok", result)
        assertEquals(7L, written)
    }

    private fun conflict(): OrdinatioApiException = runCatching { throw OrdinatioApiException("c", OrdinatioOperation.patchDealsById, 409, ApiErrorCode.CONFLICT, null, null, 1, null, false, RetryClass.WITH_KEY, false) }.exceptionOrNull() as OrdinatioApiException

    @Test
    fun readsAgainAfterAConflictAndWritesWithTheNewerVersion() = runTest {
        val versions = ArrayDeque(listOf(1L, 2L))
        val written = mutableListOf<Long>()
        val result = updateWithVersion(read = { versions.removeFirst() }, write = { v -> written.add(v); if (v == 1L) throw conflict() else "done" })
        assertEquals("done", result)
        assertEquals(listOf(1L, 2L), written)
    }

    @Test
    fun givesUpAfterTheRoundsAreUsedAndThrowsTheLastConflictThreeRoundsByDefault() = runTest {
        var rounds = 0
        assertFailsWith<OrdinatioApiException> { updateWithVersion(read = { 1L }, write = { _ -> rounds += 1; throw conflict() }) }
        assertEquals(3, rounds)
        var two = 0
        assertFailsWith<OrdinatioApiException> { updateWithVersion(maxRounds = 2, read = { 1L }, write = { _ -> two += 1; throw conflict() }) }
        assertEquals(2, two)
    }

    @Test
    fun doesNotRepeatForAnErrorThatIsNotAConflict() = runTest {
        var rounds = 0
        val other = OrdinatioApiException("x", OrdinatioOperation.patchDealsById, 422, ApiErrorCode.INVALID_REQUEST, null, null, 1, null, false, RetryClass.WITH_KEY, false)
        assertFailsWith<OrdinatioApiException> { updateWithVersion(read = { 1L }, write = { _ -> rounds += 1; throw other }) }
        assertEquals(1, rounds)
    }

    @Test
    fun worksTogetherWithATypedCallAStaleVersionIsReadAgain() = runTest {
        var attempt = 0
        val t = FakeTransport { _, _ -> if (++attempt == 1) Fake.error(409, "conflict") else Fake.json(200, """{"data":{"id":"d1"}}""") }
        val client = makeClient(t, Clock())
        var version = 1L
        val answer = updateWithVersion(read = { version++ }, write = { v -> client.patchDealsById(id = "d1", body = DealChange(expectedVersion = v, title = "T")) })
        assertEquals("d1", answer.id)
        assertEquals(2, t.count)
    }
}
