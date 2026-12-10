package ai.ordinatio.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun obj(vararg pairs: Pair<String, kotlinx.serialization.json.JsonElement>): JsonObject = JsonObject(mapOf(*pairs))

class ModelTest {
    @Test
    fun aFieldLeftAbsentIsNotSentANullIsSentAsNullAValueIsSent() {
        val json = PersonUpdate(name = Field.Absent, phone = Field.Null, company = Field.Value("Acme")).toJson()
        assertFalse(json.containsKey("name"))
        assertEquals(JsonNull, json["phone"])
        assertEquals(JsonPrimitive("Acme"), json["company"])
        assertEquals(JsonObject(emptyMap()), PersonUpdate().toJson())
    }

    @Test
    fun aPlainOptionalIsNotSentWhenNullAndIsSentWhenSet() {
        assertFalse(PersonUpdate().toJson().containsKey("email"))
        assertEquals(JsonPrimitive("a@x.test"), PersonUpdate(email = "a@x.test").toJson()["email"])
        assertEquals(JsonArray(listOf(JsonPrimitive("t1"))), PersonUpdate(tagIds = listOf("t1")).toJson()["tag_ids"])
    }

    @Test
    fun aRequiredPropertyThatMayBeNullIsAlwaysSentAsNullWhenNull() {
        val nullable = nullableBodies()
        assertTrue(nullable.isNotEmpty())
        for (json in nullable) assertEquals(JsonNull, json["person_id"] ?: json["role"])
    }

    private fun nullableBodies(): List<JsonObject> = listOf(MemberRole(role = null).toJson(), EmailPerson(personId = null).toJson())

    @Test
    fun theNullLiteralOfFieldOfIsAClearAndAbsentLeavesTheKeyOut() {
        val noName: String? = null
        assertEquals(Field.Null, Field.of<String>(noName))
        val some: String? = "x"
        assertEquals(Field.Value("x"), Field.of(some))
        assertEquals(JsonNull, PersonUpdate(name = Field.of(noName)).toJson()["name"])
        assertFalse(PersonUpdate(name = Field.Absent).toJson().containsKey("name"))
        assertNotEquals<Field<Any?>>(Field.Absent, Field.Null)
    }

    @Test
    fun aStrictRequestEnumIsSentAsItsTextAndAValueMapOfMixedKindsIsWritten() {
        assertEquals(JsonPrimitive("LEAD"), PersonCreate(email = "a@x.test", stage = PersonCreateStage.LEAD).toJson()["stage"])
        val fields = DealCreate(pipelineId = "p", stageId = "s", title = "T", fields = mapOf("a" to FieldValue.Text("x"), "b" to FieldValue.Bool(true), "c" to FieldValue.Decimal(2.5), "d" to FieldValue.Null)).toJson()["fields"]
        assertEquals(obj("a" to JsonPrimitive("x"), "b" to JsonPrimitive(true), "c" to JsonPrimitive(2.5), "d" to JsonNull), fields)
    }

    @Test
    fun thePropertyNamesFollowTheContractSnakeCaseOnTheWire() {
        val json = TaskCreate(title = "T", assigneeIds = listOf("a"), dueDate = Field.Value("2030-01-01"), personId = Field.Value("p"), tagIds = listOf("t")).toJson()
        assertEquals(setOf("title", "assignee_ids", "due_date", "person_id", "tag_ids"), json.keys)
    }

    @Test
    fun anUnknownFieldIsIgnoredAtTheTopAndInNestedObjects() {
        val text = """{"id":"p1","email":"a@x.test","name":null,"phone":null,"stage":"LEAD","source":"MANUAL","company":null,"companies":[{"id":"c","name":"C","role":null,"zzz":1}],"tags":[],"notes_text":null,"created_at":"x","updated_at":null,"zzz":{"deep":[1]}}"""
        val person = wireJson.decodeFromString(Person.serializer(), text)
        assertEquals("c", person.companies.single().id)
    }

    @Test
    fun anUnknownValueOfAnAnswerEnumIsKeptAndWritesBackAsItCame() {
        val code = wireJson.decodeFromString(ApiErrorCode.serializer(), "\"brand_new_code\"")
        assertEquals("brand_new_code", code.rawValue)
        assertFalse(code.isKnown)
        assertEquals("\"brand_new_code\"", wireJson.encodeToString(ApiErrorCode.serializer(), code))
        assertEquals("\"unauthorized\"", wireJson.encodeToString(ApiErrorCode.serializer(), ApiErrorCode.UNAUTHORIZED))
        assertEquals(TaskStatus.of("DONE"), TaskStatus.of("DONE"))
        assertEquals("DONE".hashCode(), TaskStatus.of("DONE").hashCode())
        assertTrue(TaskStatus.values.all { it.isKnown })
    }

    @Test
    fun aRequiredFieldThatIsMissingIsAnErrorAndAFieldThatIsNullWhereNullIsAllowedIsFine() {
        assertFailsWith<SerializationException> { wireJson.decodeFromString(Person.serializer(), """{"id":"p1"}""") }
        val ok = wireJson.decodeFromString(PersonResponse.serializer(), """{"data":{"id":"p1","email":"a@x.test","name":null,"phone":null,"stage":"LEAD","source":"MANUAL","company":null,"companies":[],"tags":[],"notes_text":null,"created_at":null,"updated_at":null}}""")
        assertNull(ok.data.name)
    }

    @Test
    fun aTimelineItemIsToldApartByItsTypeAndAnUnknownKindIsKeptWhole() {
        val list = wireJson.decodeFromString(
            TimelineItemListResponse.serializer(),
            """{"data":[{"type":"hologram","id":"h1","extra":[1,2]},{"type":"note","id":"n1","occurred_at":"2024-01-01T00:00:00.000Z","text":"hi","author":null,"edited":false,"person_id":null}],"next_cursor":null}""",
        )
        val unknown = list.data[0]
        assertIs<TimelineItem.UnknownCase>(unknown)
        assertEquals(JsonPrimitive("hologram"), (unknown.raw as JsonObject)["type"])
        assertEquals(JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))), (unknown.raw as JsonObject)["extra"])
        val note = list.data[1]
        assertIs<TimelineItem.NoteCase>(note)
        assertEquals("hi", note.item.text)
    }

    @Test
    fun anIdOnlyUnionTriesTheFullFormFirstAndFallsBackToTheIdOnlyForm() {
        val full = wireJson.decodeFromString(PersonOrSavedIdOnlyResponse.serializer(), """{"data":{"id":"p1","email":"a@x.test","name":null,"phone":null,"stage":"LEAD","source":"MANUAL","company":null,"companies":[],"tags":[],"notes_text":null,"created_at":null,"updated_at":null}}""")
        assertIs<PersonOrSavedIdOnlyResponse.PersonCase>(full)
        val idOnly = wireJson.decodeFromString(PersonOrSavedIdOnlyResponse.serializer(), """{"data":{"id":"p2"}}""")
        assertIs<PersonOrSavedIdOnlyResponse.SavedIdOnlyCase>(idOnly)
        assertEquals("p2", idOnly.id)
        assertFailsWith<SerializationException> { wireJson.decodeFromString(PersonOrSavedIdOnlyResponse.serializer(), """{"nodata":1}""") }
        assertFailsWith<SerializationException> { wireJson.decodeFromString(PersonOrSavedIdOnlyResponse.serializer(), """{"data":{"name":"no id"}}""") }
    }

    @Test
    fun aValueThatIsOneOfSeveralPlainKindsDecodesToTheRightCase() {
        fun read(text: String): FieldValue = wireJson.decodeFromString(FieldValue.serializer(), text)
        assertEquals(FieldValue.Text("x"), read("\"x\""))
        assertEquals(FieldValue.Bool(true), read("true"))
        assertEquals(FieldValue.Decimal(2.5), read("2.5"))
        assertEquals(FieldValue.Decimal(3.0), read("3"))
        assertEquals(FieldValue.Null, read("null"))
        assertFailsWith<SerializationException> { read("[1]") }
        assertEquals(FieldValue.Text("true"), read("\"true\""))
    }

    @Test
    fun aFreeFormObjectKeepsAnyJson() {
        val detail = wireJson.decodeFromString(
            DealDetail.serializer(),
            """{"id":"d1","archived":false,"fields":{"a":[1,{"b":null}],"c":"x"},"pipeline_id":"p","stage_id":"s","status":"OPEN","tag_ids":[],"tags":[],"version":3}""",
        )
        assertEquals(buildJsonObject { put("c", "x") }["c"], detail.fields["c"])
        assertEquals(3L, detail.version)
        assertTrue(detail.fields["a"] is JsonArray)
    }

    @Test
    fun aModelMadeByHandComparesAndHashesByItsValues() {
        assertEquals(PersonCreate(email = "a@x.test"), PersonCreate(email = "a@x.test"))
        assertEquals(PersonCreate(email = "a@x.test").hashCode(), PersonCreate(email = "a@x.test").hashCode())
        assertNotEquals(PersonCreate(email = "a@x.test"), PersonCreate(email = "b@x.test"))
        assertNotEquals(PersonUpdate(name = Field.Absent), PersonUpdate(name = Field.Null))
    }

    @Test
    fun aSecretPrintsAsStarsInEveryWayAValueCanBePrintedAndStaysReadable() {
        val text = """{"data":{"address":"https://x.test/h","created_at":"2024-01-01T00:00:00.000Z","enabled":true,"events":["person.created"],"failed_attempts":0,"id":"w1","name":"hook","secret":"whsec_CANARY_5b2d"}}"""
        val full = wireJson.decodeFromString(WebhookCreatedOrWebhookCreatedIdOnlyResponse.serializer(), text)
        assertIs<WebhookCreatedOrWebhookCreatedIdOnlyResponse.WebhookCreatedCase>(full)
        assertEquals("whsec_CANARY_5b2d", full.data.secret)
        for (printed in listOf(full.data.toString(), "${full.data}", full.toString(), listOf(full).toString(), mapOf("k" to full.data).toString())) {
            assertFalse(printed.contains("CANARY"), printed)
        }
        assertTrue(full.data.toString().contains("secret=***"))
        assertTrue(full.data.toString().contains("id=w1"))
        val idOnly = wireJson.decodeFromString(WebhookCreatedIdOnly.serializer(), """{"id":"w2","secret":"whsec_CANARY_77"}""")
        assertEquals("WebhookCreatedIdOnly(id=w2, secret=***)", idOnly.toString())
        assertEquals("whsec_CANARY_77", idOnly.secret)
    }

    @Test
    fun theGeneratorMasksEveryPropertyWithASecretLikeNameAndOnlyThose() {
        val models = this::class.java.getResourceAsStream("/openapi.json")!!.readBytes().decodeToString()
        val names = Regex("\"(secret|signing_secret|client_secret|token|access_token|refresh_token|id_token|password|passwd|api_key|apikey|private_key|authorization)\"\\s*:\\s*\\{").findAll(models).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("secret"), names)
    }
}
