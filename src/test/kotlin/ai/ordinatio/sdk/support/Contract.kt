package ai.ordinatio.sdk.support

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The contract file, read straight from JSON. The tests use it as an independent record of what the API says, so nothing here goes through the kit's generated code. */
class ContractFile private constructor(val root: JsonObject) {
    class Param(val name: String, val required: Boolean, val schema: JsonObject)

    class Op(
        val id: String,
        val method: String,
        val path: String,
        val pathParams: List<String>,
        val query: List<Param>,
        val bodySchema: JsonObject?,
        val bodyRequired: Boolean,
        val facts: Map<String, JsonElement>,
        val successSchemas: Map<Int, String>,
        val statuses: Set<Int>,
    ) {
        val retry: String get() = facts.getValue("x-ordinatio-retry").jsonPrimitive.content
        val idempotency: String get() = facts.getValue("x-ordinatio-idempotency").jsonPrimitive.content
        val needsKey: Boolean get() = idempotency in setOf("header", "header-required", "header-or-body", "body") && retry in setOf("with-key", "never")
        fun flag(name: String): Boolean = facts[name]?.jsonPrimitive?.booleanOrNull == true
    }

    val schemas: JsonObject = root["components"]!!.jsonObject["schemas"]!!.jsonObject
    val operations: List<Op>

    init {
        val params = root["components"]!!.jsonObject["parameters"]!!.jsonObject
        val ops = mutableListOf<Op>()
        for ((path, item) in root["paths"]!!.jsonObject.entries.sortedBy { it.key }) {
            for ((method, raw) in item.jsonObject) {
                val op = raw.jsonObject
                val all = (op["parameters"]?.jsonArray ?: JsonArray(emptyList())).map { p ->
                    val o = p.jsonObject
                    o["\$ref"]?.let { params[it.jsonPrimitive.content.substringAfterLast('/')]!!.jsonObject } ?: o
                }
                val bodyObj = op["requestBody"]?.jsonObject
                val body = bodyObj?.get("content")?.jsonObject?.get("application/json")?.jsonObject
                val success = mutableMapOf<Int, String>()
                val statuses = mutableSetOf<Int>()
                for ((status, response) in op["responses"]!!.jsonObject) {
                    status.toIntOrNull()?.let { statuses.add(it) }
                    if (status.startsWith("2")) {
                        val schema = response.jsonObject["content"]!!.jsonObject["application/json"]!!.jsonObject["schema"]!!.jsonObject
                        success[status.toInt()] = schema["\$ref"]!!.jsonPrimitive.content.substringAfterLast('/')
                    }
                }
                ops.add(
                    Op(
                        id = op["operationId"]!!.jsonPrimitive.content,
                        method = method.uppercase(),
                        path = path,
                        pathParams = all.filter { it["in"]!!.jsonPrimitive.content == "path" }.map { it["name"]!!.jsonPrimitive.content },
                        query = all.filter { it["in"]!!.jsonPrimitive.content == "query" }.map { Param(it["name"]!!.jsonPrimitive.content, it["required"]?.jsonPrimitive?.booleanOrNull == true, it["schema"]!!.jsonObject) },
                        bodySchema = body?.get("schema")?.jsonObject,
                        bodyRequired = bodyObj?.get("required")?.jsonPrimitive?.booleanOrNull == true,
                        facts = op.filterKeys { it.startsWith("x-ordinatio-") },
                        successSchemas = success,
                        statuses = statuses,
                    ),
                )
            }
        }
        operations = ops.sortedBy { it.id }
    }

    fun operation(id: String): Op = operations.first { it.id == id }

    /** A schema with its reference followed. */
    fun resolved(schema: JsonObject): JsonObject = schema["\$ref"]?.let { schemas[it.jsonPrimitive.content.substringAfterLast('/')]!!.jsonObject } ?: schema

    /** The smallest valid value for a schema: the first enum value, the required properties only, the first kind of a union that is not null. */
    fun sample(schema: JsonObject): JsonElement {
        schema["\$ref"]?.let { return sample(schemas[it.jsonPrimitive.content.substringAfterLast('/')]!!.jsonObject) }
        schema["enum"]?.let { return it.jsonArray.first() }
        schema["const"]?.let { return it }
        schema["properties"]?.let { props ->
            val required = schema["required"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
            return JsonObject(required.associateWith { sample(props.jsonObject[it]!!.jsonObject) })
        }
        schema["anyOf"]?.let { variants -> return sample(variants.jsonArray.first { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull != "null" }.jsonObject) }
        return when (schema["type"]?.jsonPrimitive?.contentOrNull) {
            "string" -> JsonPrimitive("x")
            "integer" -> JsonPrimitive(schema["minimum"]?.jsonPrimitive?.int ?: 1)
            "number" -> JsonPrimitive(1)
            "boolean" -> JsonPrimitive(true)
            "array" -> JsonArray(emptyList())
            else -> JsonObject(emptyMap())
        }
    }

    /** The text and the typed value of a query sample: the first enum value, an integer at its minimum, or "x1". */
    fun querySample(schema: JsonObject): Pair<String, ai.ordinatio.sdk.QueryValue> {
        schema["enum"]?.let { val first = it.jsonArray.first().jsonPrimitive.content; return first to ai.ordinatio.sdk.QueryValue.Text(first) }
        if (schema["type"]?.jsonPrimitive?.contentOrNull == "integer") {
            val n = schema["minimum"]?.jsonPrimitive?.int ?: 1
            return n.toString() to ai.ordinatio.sdk.QueryValue.Number(n.toLong())
        }
        return "x1" to ai.ordinatio.sdk.QueryValue.Text("x1")
    }

    companion object {
        val shared: ContractFile by lazy {
            val text = ContractFile::class.java.getResourceAsStream("/openapi.json")!!.readBytes().decodeToString()
            ContractFile(Json.parseToJsonElement(text).jsonObject)
        }
    }
}

