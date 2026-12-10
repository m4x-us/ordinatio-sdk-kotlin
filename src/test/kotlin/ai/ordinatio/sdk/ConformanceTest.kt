package ai.ordinatio.sdk

import ai.ordinatio.sdk.support.ContractFile
import ai.ordinatio.sdk.support.Fake
import ai.ordinatio.sdk.support.FakeTransport
import ai.ordinatio.sdk.support.TEST_BASE
import ai.ordinatio.sdk.support.TEST_KEY
import ai.ordinatio.sdk.support.bodyJson
import ai.ordinatio.sdk.support.header
import ai.ordinatio.sdk.support.makeClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val contract = ContractFile.shared

class ConformanceTest {
    @Test
    fun theKitHasExactlyTheOperationsOfTheContract() {
        val ours = OrdinatioOperation.entries.map { it.name }.toSet()
        val theirs = contract.operations.map { it.id }.toSet()
        assertEquals(85, theirs.size)
        assertEquals(theirs, ours)
        assertEquals(85, OrdinatioOperation.entries.size)
        assertEquals(contract.root["info"]!!.jsonObject["version"]!!.jsonPrimitive.content, OrdinatioClient.CONTRACT_VERSION)
        assertEquals(contract.root["x-ordinatio-api-version"]!!.jsonPrimitive.content, OrdinatioClient.API_VERSION)
    }

    @Test
    fun whatTheKitKnowsAboutAnOperationIsWhatTheContractSays() {
        for (op in contract.operations) {
            val info = OperationInfo::class.java.let { OrdinatioOperation.valueOf(op.id).info }
            assertEquals(op.method, info.method, op.id)
            assertEquals(op.path, info.path, op.id)
            assertEquals(op.retry, info.retry.wire, op.id)
            assertEquals(op.idempotency, info.idempotency.wire, op.id)
            assertEquals(op.facts["x-ordinatio-answer-shape"]!!.jsonPrimitive.content, info.shape.wire, op.id)
            val areas = op.facts["x-ordinatio-areas"]
            if (areas is JsonArray) assertEquals(Areas.Only(areas.map { it.jsonPrimitive.content }), info.areas, op.id) else assertEquals(Areas.Full, info.areas, op.id)
            assertEquals(op.flag("x-ordinatio-expected-version"), info.expectedVersion, op.id)
            assertEquals(op.flag("x-ordinatio-dry-run-skips-key"), info.dryRunSkipsKey, op.id)
            assertEquals(op.flag("x-ordinatio-repeat-answers-not-found"), info.repeatAnswersNotFound, op.id)
            assertEquals(op.flag("x-ordinatio-answer-may-be-id-only"), info.idOnlyAnswer, op.id)
            assertEquals(op.pathParams, info.pathParams, op.id)
            assertEquals(op.query.map { it.name }, info.queryParams, op.id)
            assertEquals(op.query.filter { it.required }.map { it.name }, info.requiredQuery, op.id)
            assertEquals(if (op.bodySchema == null) BodyKind.NONE else if (op.bodyRequired) BodyKind.REQUIRED else BodyKind.OPTIONAL, info.body, op.id)
        }
    }

    private suspend fun call(op: ContractFile.Op, allQuery: Boolean, dryRun: Boolean = false): TransportRequest {
        val t = FakeTransport.always(Fake.json(200, "{}"))
        val client = makeClient(t, runtime = ai.ordinatio.sdk.support.Clock().runtime(keys = listOf("key-1")))
        val ids = op.pathParams.associateWith { "${it}1" }
        val query = op.query.filter { allQuery || it.required }.map { QueryItem(it.name, contract.querySample(it.schema).second) }
        var body: kotlinx.serialization.json.JsonElement? = null
        if (op.bodySchema != null && (op.bodyRequired || allQuery)) {
            body = contract.sample(op.bodySchema)
            if (dryRun && body is JsonObject) body = JsonObject(body + ("dry_run" to JsonPrimitive(true)))
        }
        runCatching { client.callRaw(OrdinatioOperation.valueOf(op.id), path = ids, query = query, body = body) }
        assertEquals(1, t.count, op.id)
        return t.requests[0]
    }

    private fun expectedUrl(op: ContractFile.Op, allQuery: Boolean): String {
        var path = op.path
        for (p in op.pathParams) path = path.replace("{$p}", "${p}1")
        val pairs = op.query.filter { allQuery || it.required }.map { "${it.name}=${contract.querySample(it.schema).first}" }
        return TEST_BASE + path + (if (pairs.isEmpty()) "" else "?" + pairs.joinToString("&"))
    }

    @Test
    fun theRequestTheKitBuildsIsTheOneTheContractDescribes() = runTest {
        for (op in contract.operations) for (allQuery in listOf(false, true)) {
            val label = "${op.id} allQuery=$allQuery"
            val r = call(op, allQuery)
            assertEquals(op.method, r.method, label)
            assertEquals(expectedUrl(op, allQuery), r.url, label)
            assertEquals("Bearer $TEST_KEY", header(r, "Authorization"), label)
            assertEquals("application/json", header(r, "Accept"), label)
            val sent = bodyJson(r)
            if (op.bodySchema != null && (op.bodyRequired || allQuery)) {
                var expected = contract.sample(op.bodySchema)
                if (op.needsKey && op.idempotency == "body" && expected is JsonObject) expected = JsonObject(expected + ("idempotency_key" to JsonPrimitive("key-1")))
                assertEquals(expected, sent, label)
                assertEquals("application/json", header(r, "Content-Type"), label)
            } else {
                assertNull(r.body, label)
                assertNull(header(r, "Content-Type"), label)
            }
            if (op.needsKey && op.idempotency != "body") assertEquals("key-1", header(r, "Idempotency-Key"), label) else assertNull(header(r, "Idempotency-Key"), label)
        }
    }

    @Test
    fun aDryRunTheContractSaysNeedsNoKeyIsSentWithoutOne() = runTest {
        val ops = contract.operations.filter { it.flag("x-ordinatio-dry-run-skips-key") }
        assertTrue(ops.isNotEmpty())
        for (op in ops) {
            val r = call(op, allQuery = true, dryRun = true)
            assertNull(header(r, "Idempotency-Key"), op.id)
            assertEquals(JsonPrimitive(true), (bodyJson(r) as JsonObject)["dry_run"], op.id)
        }
    }

    @Test
    fun everyTypedCallIsMadeForEveryOperationAndSendsItsMethodAndPath() = runTest {
        assertEquals(85, GeneratedCalls.all.size)
        assertEquals(contract.operations.map { it.id }.toSet(), GeneratedCalls.all.map { it.id }.toSet())
        for (entry in GeneratedCalls.all) {
            val t = FakeTransport.always(Fake.json(200, "{}"))
            entry.run(makeClient(t))
            assertTrue(t.count >= 1, entry.id)
            val op = contract.operation(entry.id)
            val r = t.requests[0]
            assertEquals(op.method, r.method, entry.id)
            var path = op.path
            for (p in op.pathParams) path = path.replace("{$p}", "${p}1")
            assertEquals(path, r.url.removePrefix(TEST_BASE).substringBefore('?'), entry.id)
        }
        assertNotNull(contract)
        assertTrue(booleanOrNullOf(contract.root["x-ordinatio-answers-open"]) == true)
    }

    private fun booleanOrNullOf(e: kotlinx.serialization.json.JsonElement?): Boolean? = (e as? JsonPrimitive)?.booleanOrNull
}
