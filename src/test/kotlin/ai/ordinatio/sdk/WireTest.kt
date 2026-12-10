package ai.ordinatio.sdk

import ai.ordinatio.sdk.support.ContractFile
import ai.ordinatio.sdk.support.Fake
import ai.ordinatio.sdk.support.FakeTransport
import ai.ordinatio.sdk.support.TEST_BASE
import ai.ordinatio.sdk.support.bodyJson
import ai.ordinatio.sdk.support.makeClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val contract = ContractFile.shared

class WireTest {
    @Test
    fun aCallWithEveryQueryValueAndEveryBodyFieldSetSendsExactlyWhatTheContractNames() = runTest {
        assertEquals(85, GeneratedWire.all.size)
        for (case in GeneratedWire.all) {
            val t = FakeTransport.always(Fake.json(200, "{}"))
            case.run(makeClient(t))
            assertEquals(1, t.count, case.id)
            val r = t.requests[0]
            assertEquals(TEST_BASE + case.target, r.url, case.id)
            if (case.body == null) assertNull(r.body, case.id) else assertEquals(Json.parseToJsonElement(case.body), bodyJson(r)?.let { stripMade(it, case.body) }, case.id)
        }
    }

    /** A key the kit made itself is not part of what the caller set, so it is dropped before the comparison. */
    private fun stripMade(sent: kotlinx.serialization.json.JsonElement, expected: String): kotlinx.serialization.json.JsonElement {
        val want = Json.parseToJsonElement(expected) as? JsonObject ?: return sent
        if (sent !is JsonObject || want.containsKey("idempotency_key")) return sent
        return JsonObject(sent.filterKeys { it != "idempotency_key" })
    }

    @Test
    fun theNamesTheTableExpectsAreTheContractsOwnPathEveryQueryNameInOrderEveryBodyProperty() {
        for (case in GeneratedWire.all) {
            val op = contract.operation(case.id)
            var path = op.path
            for (p in op.pathParams) path = path.replace("{$p}", "${p}1")
            val query = if (op.query.isEmpty()) "" else "?" + op.query.joinToString("&") { "${it.name}=${contract.querySample(it.schema).first}" }
            assertEquals(path + query, case.target, case.id)
            if (op.bodySchema != null) {
                val props = contract.resolved(op.bodySchema)["properties"]!!.jsonObject.keys
                val sent = Json.parseToJsonElement(case.body!!).jsonObject.keys
                assertEquals(props, sent, case.id)
                assertEquals(op.bodySchema["\$ref"]!!.jsonPrimitive.content.substringAfterLast('/'), case.model, case.id)
            } else {
                assertNull(case.body, case.id)
                assertNull(case.model, case.id)
            }
        }
    }

    @Test
    fun everyOneOfTheContractsRequestModelsIsBuiltAtLeastOnceWithAllItsFieldsSet() {
        val bodies = contract.operations.mapNotNull { op -> op.bodySchema?.get("\$ref")?.jsonPrimitive?.content?.substringAfterLast('/') }.toSet()
        val built = GeneratedWire.all.mapNotNull { it.model }.toSet()
        assertEquals(bodies, built)
        assertTrue(bodies.size >= 25, "only ${bodies.size} request models")
        assertNotNull(GeneratedWire.all.firstOrNull { it.model == "DealChange" })
    }

    @Test
    fun aNestedRequestValueIsCoveredTooAListOfObjectsAndAMapOfValuesReachTheWireWithTheirOwnKeys() = runTest {
        val create = GeneratedWire.all.first { it.id == "postPipelines" }
        val t = FakeTransport.always(Fake.json(200, "{}"))
        create.run(makeClient(t))
        val sent = bodyJson(t.requests.single()) as JsonObject
        val stages = sent["stages"]!!.toString()
        assertTrue(stages.startsWith("[{"), stages)
        val deal = GeneratedWire.all.first { it.id == "postDeals" }
        val t2 = FakeTransport.always(Fake.json(200, "{}"))
        deal.run(makeClient(t2))
        assertTrue((bodyJson(t2.requests.single()) as JsonObject)["fields"]!!.jsonObject.containsKey("k1"))
    }
}
