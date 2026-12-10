package ai.ordinatio.sdk

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val people = OrdinatioOperation.getPeople.info
private val personById = OrdinatioOperation.getPeopleById.info
private val nested = OrdinatioOperation.deleteCompaniesByIdPeopleByPersonId.info
private fun fake(vararg queries: String, required: List<String> = emptyList(), body: BodyKind = BodyKind.NONE): OperationInfo =
    OperationInfo("POST", "/things", RetryClass.SAFE, IdempotencyMode.NONE, AnswerShape.ONE, Areas.Full, false, false, false, false, emptyList(), queries.toList(), required, body)

class RequestTest {
    @Test
    fun theBaseUrlHttpsIsFineAndTrailingSlashesGo() {
        assertEquals("https://a.example.test/api/v1", checkedBaseUrl("https://a.example.test/api/v1/"))
        assertEquals("https://a.example.test/api/v1", checkedBaseUrl("  https://a.example.test/api/v1///  "))
        assertEquals("HTTPS://a.example.test:8443/x", checkedBaseUrl("HTTPS://a.example.test:8443/x/"))
    }

    @Test
    fun plainHttpIsAllowedOnlyForTheMachinesOwnAddress() {
        for (ok in listOf("http://localhost:3001/api/v1", "http://127.0.0.1/api/v1", "http://[::1]:3001/api/v1", "http://10.0.2.2:3001/api/v1", "http://LOCALHOST/x")) checkedBaseUrl(ok)
        for (bad in listOf("http://example.test/api/v1", "http://localhost.evil.com/x", "http://10.0.2.3/x", "http://192.168.1.2/x", "http://0.0.0.0/x", "http://10.0.2.2.evil.com/x", "http://127.0.0.1.evil.com/x", "http://[::2]/x", "http://localhost@evil.com/x")) assertFailsWith<OrdinatioUsageException>(bad) { checkedBaseUrl(bad) }
    }

    @Test
    fun textThatIsNotAnAddressAQueryAFragmentOrALoginAreRefused() {
        for (bad in listOf("", "example.test", "ftp://example.test", "https://", "https://a.example.test/x?y=1", "https://a.example.test/x#f", "https://user:pw@a.example.test/x", "https://user@a.example.test/x", "https:/a.example.test")) {
            assertFailsWith<OrdinatioUsageException>("[$bad]") { checkedBaseUrl(bad) }
        }
    }

    private fun url(info: OperationInfo, path: Map<String, String> = emptyMap(), query: List<QueryItem> = emptyList()): String = buildUrl("https://a.test/api/v1", info, RawInput(path, query))

    @Test
    fun thePathIdsAreFilledInAndPercentEncoded() {
        assertEquals("https://a.test/api/v1/people/abc123", url(personById, mapOf("id" to "abc123")))
        assertEquals("https://a.test/api/v1/people/a%20b%2Fc%3Fd%23e%25f", url(personById, mapOf("id" to "a b/c?d#e%f")))
        assertEquals("https://a.test/api/v1/people/%C3%A9%F0%9F%99%82", url(personById, mapOf("id" to "é🙂")))
        assertEquals("https://a.test/api/v1/companies/c1/people/p1", url(nested, mapOf("id" to "c1", "personId" to "p1")))
    }

    @Test
    fun dotSegmentIdsAreRefusedBecauseTheUrlRulesWouldReachAnotherResource() {
        for (id in listOf(".", "..")) {
            assertFailsWith<OrdinatioUsageException>(id) { url(personById, mapOf("id" to id)) }
            assertFailsWith<OrdinatioUsageException>("nested $id") { url(nested, mapOf("id" to "c1", "personId" to id)) }
            assertFailsWith<OrdinatioUsageException>("first of nested $id") { url(nested, mapOf("id" to id, "personId" to "p1")) }
        }
    }

    @Test
    fun anIdThatOnlyLooksLikeADotSegmentStaysInsideOnePathSegment() {
        assertEquals("https://a.test/api/v1/people/...", url(personById, mapOf("id" to "...")))
        assertEquals("https://a.test/api/v1/people/%2e%2e".replace("%2e", "%252e"), url(personById, mapOf("id" to "%2e%2e")))
        assertEquals("https://a.test/api/v1/people/a%2F..%2Fb", url(personById, mapOf("id" to "a/../b")))
        assertEquals("https://a.test/api/v1/people/%5C..", url(personById, mapOf("id" to "\\..")))
    }

    @Test
    fun anIdWithAControlCharacterIsRefused() {
        for (id in listOf("a\nb", "a\u0000b", "a\tb", "a\u007fb", "\r")) assertFailsWith<OrdinatioUsageException>(id) { url(personById, mapOf("id" to id)) }
    }

    @Test
    fun aMissingOrEmptyPathIdIsRefused() {
        assertFailsWith<OrdinatioUsageException> { url(personById) }
        assertFailsWith<OrdinatioUsageException> { url(personById, mapOf("id" to "")) }
        assertFailsWith<OrdinatioUsageException> { url(nested, mapOf("id" to "c1")) }
    }

    @Test
    fun theQueryIsWrittenInTheOrderGivenAndEncoded() {
        assertEquals("https://a.test/api/v1/people?q=a%20b%26c&limit=5", url(people, query = listOf(QueryItem("q", QueryValue.Text("a b&c")), QueryItem("limit", QueryValue.Number(5)))))
        assertEquals("https://a.test/api/v1/people?limit=5&q=x", url(people, query = listOf(QueryItem("limit", QueryValue.Number(5)), QueryItem("q", QueryValue.Text("x")))))
        assertEquals("https://a.test/api/v1/people", url(people))
        assertEquals("https://a.test/api/v1/people?q=%C3%A9", url(people, query = listOf(QueryItem("q", QueryValue.Text("é")))))
    }

    @Test
    fun booleansDatesAndListsAreWrittenTheWayAFormDoesAndAListRepeatsTheName() {
        val info = fake("a", "b", "c", "d")
        val query = listOf(
            QueryItem("a", QueryValue.Flag(true)), QueryItem("b", QueryValue.Flag(false)),
            QueryItem("c", QueryValue.Moment(Instant.parse("2024-05-06T07:08:09Z"))), QueryItem("d", QueryValue.Many(listOf("x", "y z"))),
        )
        assertEquals("https://a.test/api/v1/things?a=true&b=false&c=2024-05-06T07%3A08%3A09.000Z&d=x&d=y%20z", url(info, query = query))
        assertEquals("https://a.test/api/v1/things", url(info, query = listOf(QueryItem("d", QueryValue.Many(emptyList())))))
    }

    @Test
    fun anUnknownQueryNameOrAMissingRequiredOneIsRefused() {
        assertFailsWith<OrdinatioUsageException> { url(people, query = listOf(QueryItem("nope", QueryValue.Text("x")))) }
        val needs = fake("type", "page", required = listOf("type"))
        assertFailsWith<OrdinatioUsageException> { url(needs) }
        assertFailsWith<OrdinatioUsageException> { url(needs, query = listOf(QueryItem("page", QueryValue.Number(1)))) }
        assertEquals("https://a.test/api/v1/things?type=t", url(needs, query = listOf(QueryItem("type", QueryValue.Text("t")))))
    }

    @Test
    fun theBodyIsJsonWithSortedKeysABodyOnACallWithoutOneOrAMissingRequiredOneIsRefused() {
        val required = fake(body = BodyKind.REQUIRED)
        val body = JsonObject(mapOf("b" to JsonPrimitive(1), "a" to JsonObject(mapOf("z" to JsonPrimitive(true), "y" to JsonArray(listOf(JsonPrimitive("q"), JsonObject(mapOf("n" to JsonPrimitive(2), "m" to JsonPrimitive(1)))))))))
        assertEquals("""{"a":{"y":["q",{"m":1,"n":2}],"z":true},"b":1}""", buildBody(required, body)!!.decodeToString())
        assertFailsWith<OrdinatioUsageException> { buildBody(fake(), body) }
        assertFailsWith<OrdinatioUsageException> { buildBody(required, null) }
        assertNull(buildBody(fake(), null))
    }

    @Test
    fun slashesInABodyAreNotEscapedAndUnicodeIsKept() {
        val required = fake(body = BodyKind.REQUIRED)
        assertEquals("""{"u":"https://x.test/a/b","w":"é🙂"}""", buildBody(required, JsonObject(mapOf("w" to JsonPrimitive("é🙂"), "u" to JsonPrimitive("https://x.test/a/b"))))!!.decodeToString())
    }

    @Test
    fun anOptionalBodyCanBeLeftOut() {
        assertNull(buildBody(fake(body = BodyKind.OPTIONAL), null))
        assertTrue(buildBody(fake(body = BodyKind.OPTIONAL), JsonObject(emptyMap()))!!.decodeToString() == "{}")
    }

    @Test
    fun anOriginIsTheSchemeAndHostInLowerCaseWithoutTheDefaultPort() {
        assertEquals("https://a.test", originOf("HTTPS://A.test:443/x/y"))
        assertEquals("http://a.test", originOf("http://a.test:80/x"))
        assertEquals("https://a.test:8443", originOf("https://a.test:8443/x"))
        assertEquals("", originOf("not an address"))
        assertTrue(originOf("https://a.test.evil.com/x") != originOf("https://a.test/x"))
        assertTrue(originOf("https://a.test@evil.com/x") != originOf("https://a.test/x"))
    }
}
