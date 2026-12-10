package ai.ordinatio.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private fun info(retry: RetryClass, mode: IdempotencyMode, dryRunSkipsKey: Boolean = false): OperationInfo =
    OperationInfo("POST", "/x", retry, mode, AnswerShape.ONE, Areas.Full, false, dryRunSkipsKey, false, false, emptyList(), emptyList(), emptyList(), BodyKind.OPTIONAL)

private fun place(i: OperationInfo, supplied: String? = null, body: JsonObject? = null): KeyPlacement = placeKey(i, supplied, body) { "made-1" }

class IdempotencyTest {
    @Test
    fun aKeyIs1To64LettersDigitsUnderscoreAndDash() {
        assertTrue(isValidKey("a"))
        assertTrue(isValidKey("a".repeat(64)))
        assertTrue(isValidKey("Az09_-"))
        assertFalse(isValidKey(""))
        assertFalse(isValidKey("a".repeat(65)))
        for (c in listOf(" ", ".", "é", "/", "\n", "[", "`", "{", "@", ":", "0".replace("0", "!"))) assertFalse(isValidKey("a${c}b"), "char: $c")
        assertTrue(isValidKey("0") && isValidKey("9") && isValidKey("A") && isValidKey("Z") && isValidKey("a") && isValidKey("z"))
        assertFailsWith<OrdinatioUsageException> { assertValidKey("bad key") }
    }

    @Test
    fun makeKeyMakesValidKeysThatAreAllDifferent() {
        val keys = (1..2_000).map { makeKey() }
        assertEquals(2_000, keys.toSet().size)
        assertTrue(keys.all(::isValidKey))
    }

    @Test
    fun aMadeKeyGoesInTheHeaderForTheHeaderModesAndInTheBodyForTheBodyMode() {
        for (mode in listOf(IdempotencyMode.HEADER, IdempotencyMode.HEADER_REQUIRED, IdempotencyMode.HEADER_OR_BODY)) assertEquals(KeyPlacement.Header("made-1"), place(info(RetryClass.WITH_KEY, mode)), "$mode")
        assertEquals(KeyPlacement.Body("made-1"), place(info(RetryClass.WITH_KEY, IdempotencyMode.BODY)))
        assertEquals(KeyPlacement.Header("made-1"), place(info(RetryClass.NEVER, IdempotencyMode.HEADER_REQUIRED)))
    }

    @Test
    fun aCallWithNoKeyModeAndTheOneWhoseAnswerIsNeverStoredTakeNone() {
        for (mode in listOf(IdempotencyMode.NONE, IdempotencyMode.NEVER_STORED)) {
            assertEquals(KeyPlacement.None, place(info(RetryClass.WITH_KEY, mode)), "$mode")
            assertEquals(KeyPlacement.None, place(info(RetryClass.WITH_KEY, mode), supplied = "mine"), "$mode with a key given")
        }
    }

    @Test
    fun aCallThatRepeatsSafelyOnItsOwnGetsNoMadeKeyButKeepsTheOneTheCallerGave() {
        for (cls in listOf(RetryClass.IDEMPOTENT, RetryClass.SAFE)) {
            assertEquals(KeyPlacement.None, place(info(cls, IdempotencyMode.HEADER)), "$cls")
            assertEquals(KeyPlacement.Header("mine"), place(info(cls, IdempotencyMode.HEADER), supplied = "mine"), "$cls")
        }
    }

    @Test
    fun theCallersKeyIsCheckedAndUsedInsteadOfAMadeOne() {
        assertEquals(KeyPlacement.Header("mine-1"), place(info(RetryClass.WITH_KEY, IdempotencyMode.HEADER), supplied = "mine-1"))
        assertEquals(KeyPlacement.Body("mine-1"), place(info(RetryClass.WITH_KEY, IdempotencyMode.BODY), supplied = "mine-1"))
        assertFailsWith<OrdinatioUsageException> { place(info(RetryClass.WITH_KEY, IdempotencyMode.HEADER), supplied = "not valid") }
        assertFailsWith<OrdinatioUsageException> { place(info(RetryClass.WITH_KEY, IdempotencyMode.NONE).copy(idempotency = IdempotencyMode.HEADER), supplied = "") }
    }

    @Test
    fun aDryRunTheContractSaysNeedsNoKeyGetsNoneUnlessTheCallerGaveOne() {
        val dry = JsonObject(mapOf("dry_run" to JsonPrimitive(true)))
        val wet = JsonObject(mapOf("dry_run" to JsonPrimitive(false)))
        val text = JsonObject(mapOf("dry_run" to JsonPrimitive("true")))
        val op = info(RetryClass.NEVER, IdempotencyMode.HEADER_REQUIRED, dryRunSkipsKey = true)
        assertEquals(KeyPlacement.None, place(op, body = dry))
        assertEquals(KeyPlacement.Header("mine"), place(op, supplied = "mine", body = dry))
        assertEquals(KeyPlacement.Header("made-1"), place(op, body = wet))
        assertEquals(KeyPlacement.Header("made-1"), place(op, body = text))
        assertEquals(KeyPlacement.Header("made-1"), place(op, body = null))
        assertEquals(KeyPlacement.Header("made-1"), place(info(RetryClass.NEVER, IdempotencyMode.HEADER_REQUIRED, dryRunSkipsKey = false), body = dry))
    }
}

private fun OperationInfo.copy(idempotency: IdempotencyMode): OperationInfo = info(retry, idempotency)
