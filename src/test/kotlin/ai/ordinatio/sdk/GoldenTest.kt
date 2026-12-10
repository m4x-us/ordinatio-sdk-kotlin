package ai.ordinatio.sdk

import ai.ordinatio.sdk.support.ContractFile
import ai.ordinatio.sdk.support.FakeTransport
import ai.ordinatio.sdk.support.makeClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int

private class Golden(val method: String, val path: String, val status: Int, val body: JsonElement, val scenario: String)

private val contract = ContractFile.shared

private val entries: List<Golden> by lazy {
    val text = GoldenTest::class.java.getResourceAsStream("/golden-answers.json")!!.readBytes().decodeToString()
    Json.parseToJsonElement(text).jsonObject["entries"]!!.jsonArray.map {
        val o = it.jsonObject
        Golden(o["method"]!!.jsonPrimitive.content, o["path"]!!.jsonPrimitive.content, o["status"]!!.jsonPrimitive.int, o["body"]!!, o["scenario"]!!.jsonPrimitive.content)
    }
}

private fun operationFor(g: Golden): ContractFile.Op? {
    val parts = g.path.split('/').filter { it.isNotEmpty() }
    val matches = contract.operations.filter { op ->
        if (op.method != g.method) return@filter false
        val template = op.path.split('/').filter { it.isNotEmpty() }
        template.size == parts.size && template.zip(parts).all { (a, b) -> a.startsWith("{") || a == b }
    }
    return matches.minByOrNull { op -> -op.path.count { it == '{' }.let { 0 } + op.path.count { it == '{' } }
}

class GoldenTest {
    @Test
    fun theRecordedAnswersAreTheOnesTheContractWasProvenAgainst() {
        assertEquals(917, entries.size)
        assertEquals(38, entries.count { it.status in 200..299 })
    }

    @Test
    fun everyRecordedSuccessDecodesIntoTheTypeOfItsOperation() {
        var decoded = 0
        var withData = 0
        for (entry in entries.filter { it.status in 200..299 }) {
            val op = assertNotNull(operationFor(entry), "no operation for ${entry.method} ${entry.path}")
            val schema = assertNotNull(op.successSchemas[entry.status], "${op.id} lists no ${entry.status}")
            val decoder = assertNotNull(GeneratedDecoders.all[schema], "no decoder for $schema")
            decoder(entry.body.toString())
            decoded += 1
            val data = (entry.body as? JsonObject)?.get("data")
            if ((data is JsonArray && data.isNotEmpty()) || data is JsonObject) withData += 1
        }
        assertEquals(38, decoded)
        assertTrue(withData >= 10, "only $withData answers carried data")
    }

    @Test
    fun everyRecordedErrorIsAnErrorTheKitCanReadWithACodeItKnows() {
        var count = 0
        for (entry in entries.filter { it.status >= 400 }) {
            val error = wireJson.decodeFromString(ApiError.serializer(), entry.body.toString())
            assertTrue(error.error.message.isNotEmpty(), entry.scenario)
            assertTrue(error.error.code.isKnown, "${entry.scenario}: the kit does not know the code ${error.error.code.rawValue}")
            count += 1
        }
        assertEquals(879, count)
    }

    @Test
    fun everyRecordedErrorBecomesATypedErrorWithTheRightCodeThroughTheClient() = runTest {
        var checked = 0
        val candidates = entries.filter { it.status >= 400 && it.status != 429 && it.status != 503 }
        val withOperation = candidates.count { operationFor(it) != null }
        for (entry in candidates) {
            val op = operationFor(entry) ?: continue
            val ours = OrdinatioOperation.valueOf(op.id)
            val t = FakeTransport.always(TransportResponse(entry.status, body = entry.body.toString().encodeToByteArray()))
            val client = makeClient(t, retry = RetrySetting.Off)
            val ids = op.pathParams.associateWith { "x" }
            val query = op.query.filter { it.required }.map { QueryItem(it.name, contract.querySample(it.schema).second) }
            val body = if (op.bodyRequired) contract.sample(op.bodySchema!!) else null
            val error = runCatching { client.callRaw(ours, path = ids, query = query, body = body) }.exceptionOrNull()
            assertTrue(error is OrdinatioApiException, "${entry.scenario}: $error")
            assertEquals(entry.status, error.status, entry.scenario)
            assertTrue(error.code.isKnown, entry.scenario)
            checked += 1
        }
        assertEquals(withOperation, checked)
        assertTrue(checked > 500, "only $checked errors went through the client")
        assertTrue(candidates.size - withOperation < 400, "too many recorded errors have no operation: ${candidates.size - withOperation}")
        assertFalse(entries.isEmpty())
    }
}
