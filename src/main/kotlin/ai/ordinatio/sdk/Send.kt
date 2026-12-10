@file:OptIn(ExperimentalSerializationApi::class)

package ai.ordinatio.sdk

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.cancellation.CancellationException

private sealed interface Tried {
    class Answer(val response: TransportResponse) : Tried

    data object Timeout : Tried

    data object Network : Tried

    data object Invalid : Tried

    data object Aborted : Tried
}

private class Keyed(val body: JsonElement?, val key: String?, val header: String?)

/** The body with the idempotency key put in, when the contract wants it in the body. Returns the key that governs the call and the header to send. */
private fun OrdinatioClient.bodyWithKey(info: OperationInfo, body: JsonElement?, supplied: String?): Keyed {
    val given = (body as? JsonObject)?.get("idempotency_key")
    if (body is JsonObject && given != null) {
        if (info.idempotency != IdempotencyMode.BODY && info.idempotency != IdempotencyMode.HEADER_OR_BODY) {
            throw OrdinatioUsageException("This call does not take an idempotency_key in the body. Use the idempotencyKey option; the kit puts it in the header.")
        }
        if (given !is JsonPrimitive || !given.isString) throw OrdinatioUsageException("The idempotency_key in the body must be text.")
        assertValidKey(given.content)
        if (supplied != null && supplied != given.content) throw OrdinatioUsageException("The idempotency key in the body and the one in the options differ.")
        return Keyed(body, given.content, null)
    }
    return when (val placed = placeKey(info, supplied, body, runtime.generateKey)) {
        is KeyPlacement.Body -> Keyed(JsonObject(((body as? JsonObject) ?: JsonObject(emptyMap())) + ("idempotency_key" to JsonPrimitive(placed.key))), placed.key, null)
        is KeyPlacement.Header -> Keyed(body, placed.key, placed.key)
        KeyPlacement.None -> Keyed(body, null, null)
    }
}

private suspend fun OrdinatioClient.token(): String {
    key?.let { return it.value }
    return assertSecret(tokenProvider!!(false), "The token from tokenProvider")
}

/** One try: the request under a timeout. The caller's cancellation, a timeout or a dropped connection is reported as a value. */
private suspend fun OrdinatioClient.tryOnce(request: TransportRequest, timeoutMs: Long): Tried {
    return try {
        val response = withTimeoutOrNull(timeoutMs) { transport.send(request) }
        if (response == null) Tried.Timeout else Tried.Answer(response)
    } catch (e: TimeoutCancellationException) {
        if (currentCoroutineContext().isActive) Tried.Timeout else Tried.Aborted
    } catch (e: CancellationException) {
        Tried.Aborted
    } catch (e: TransportRequestException) {
        Tried.Invalid
    } catch (e: Exception) {
        Tried.Network
    }
}

internal suspend fun OrdinatioClient.send(operation: OrdinatioOperation, info: OperationInfo, input: RawInput, call: CallOptions): RawAnswer {
    val url = buildUrl(baseUrl, info, input)
    val keyed = bodyWithKey(info, input.body, call.idempotencyKey)
    val bodyData = buildBody(info, keyed.body)
    val policy = resolvePolicy(listOf(retry, call.retry))
    val timeoutMs = assertTimeout(call.timeoutMs ?: this.timeoutMs)
    val hasKey = keyed.key != null
    val startedAt = runtime.now()
    var secret = token()
    var refreshed = false
    var uncertain = false
    var attempt = 0

    while (true) {
        attempt += 1
        if (!currentCoroutineContext().isActive) throw OrdinatioAbortException(outcomeUnknown = uncertain && info.retry != RetryClass.SAFE)
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json"
        headers["Authorization"] = "Bearer $secret"
        headers["User-Agent"] = userAgent
        if (bodyData != null) headers["Content-Type"] = "application/json"
        keyed.header?.let { headers["Idempotency-Key"] = it }

        val tried = tryOnce(TransportRequest(url, info.method, headers, bodyData), timeoutMs)
        val failure: TryFailure
        val failedWith: OrdinatioException
        when (tried) {
            is Tried.Answer -> {
                val response = tried.response
                val elsewhere = response.url?.let { it.isNotEmpty() && originOf(it) != origin } ?: false
                if (response.redirected || elsewhere || response.status in 300..399) {
                    throw OrdinatioNetworkException(
                        "The server redirected the call. The kit does not follow redirects, because the key would go to another address. Use the final base URL.",
                        OrdinatioNetworkException.Reason.REDIRECT, operation, attempt, info.retry,
                    )
                }
                if (response.status in 200..299) return finish(operation, info, response, attempt, call)
                if (response.status == 401 && tokenProvider != null && !refreshed) {
                    refreshed = true
                    val fresh = assertSecret(refreshGate.refresh(secret, tokenProvider), "The token from tokenProvider")
                    if (fresh != secret) {
                        secret = fresh
                        continue
                    }
                }
                val retryAfterMs = parseRetryAfter(response.headers["retry-after"], runtime.now())
                failure = TryFailure.Status(response.status, retryAfterMs)
                failedWith = apiError(
                    operation, response.status, response.headers, response.body, attempt, retryAfterMs, info.retry,
                    likelyDoneByEarlierTry = response.status == 404 && info.repeatAnswersNotFound && uncertain,
                )
                if (response.status >= 500) uncertain = true
            }
            Tried.Aborted -> throw OrdinatioAbortException(outcomeUnknown = info.retry != RetryClass.SAFE)
            Tried.Invalid -> throw OrdinatioUsageException("The request could not be built: a header value or the address is not valid. Check apiKey, userAgent and baseUrl.")
            Tried.Timeout, Tried.Network -> {
                val isTimeout = tried == Tried.Timeout
                failure = if (isTimeout) TryFailure.Timeout else TryFailure.Network
                uncertain = true
                failedWith = OrdinatioNetworkException(
                    if (isTimeout) "The call took longer than $timeoutMs ms." else "The call could not reach the server.",
                    if (isTimeout) OrdinatioNetworkException.Reason.TIMEOUT else OrdinatioNetworkException.Reason.NETWORK, operation, attempt, info.retry,
                )
            }
        }

        val next = planNext(policy, attempt, runtime.now() - startedAt, failure, info.retry, hasKey, runtime.random)
        if (next !is Next.Retry) throw failedWith
        try {
            runtime.sleep(next.waitMs)
        } catch (e: CancellationException) {
            throw OrdinatioAbortException(outcomeUnknown = uncertain && info.retry != RetryClass.SAFE)
        }
    }
}

private fun OrdinatioClient.finish(operation: OrdinatioOperation, info: OperationInfo, response: TransportResponse, attempts: Int, call: CallOptions): RawAnswer {
    var body: JsonElement? = null
    if (response.body.isNotEmpty()) {
        body = runCatching { wireJson.parseToJsonElement(response.body.decodeToString()) }.getOrNull()
        if (body == null) {
            val text = """{"error":{"code":"invalid_response","message":"The server answered with something that is not JSON."}}"""
            throw apiError(operation, response.status, response.headers, text.encodeToByteArray(), attempts, null, info.retry, outcomeUnknown = info.retry != RetryClass.SAFE)
        }
    }
    val meta = ResponseMeta(
        operation = operation,
        status = response.status,
        replayed = response.headers["idempotent-replay"] == "true",
        requestId = response.headers["x-request-id"] ?: response.headers["x-vercel-id"],
        attempts = attempts,
        headers = response.headers,
    )
    // A callback that throws must not turn a call that worked into an error: the answer is returned and the callback's exception is dropped.
    try { call.onResponse?.invoke(meta) } catch (e: Exception) { /* dropped on purpose, see above */ }
    return RawAnswer(meta, body, response.body)
}

/** Decodes the answer into its type. A success that does not fit the type is an [OrdinatioDecodingException]; for a call that changes things it says the outcome is unknown, because the server did what was asked. */
internal fun <T> decode(serializer: KSerializer<T>, answer: RawAnswer): T {
    try {
        return wireJson.decodeFromString(serializer, answer.data.decodeToString())
    } catch (e: SerializationException) {
        throw decodingError(answer, "The answer could not be read as ${serializer.descriptor.serialName.substringAfterLast('.')}: ${describe(e)}")
    } catch (e: IllegalArgumentException) {
        throw decodingError(answer, "The answer could not be read as ${serializer.descriptor.serialName.substringAfterLast('.')}: unreadable")
    }
}

/** A decoding failure in words, without the data that failed. */
private fun describe(error: SerializationException): String =
    if (error is MissingFieldException) "missing ${error.missingFields.joinToString(", ") { "\"$it\"" }}" else "wrong type or damaged data"

private fun decodingError(answer: RawAnswer, message: String): OrdinatioDecodingException =
    OrdinatioDecodingException(message, answer.meta.operation, answer.meta.status, answer.meta.requestId, answer.meta.operation.info.retry != RetryClass.SAFE)

/** A success status the contract does not list for this call. */
internal fun unexpectedStatus(answer: RawAnswer): OrdinatioDecodingException =
    decodingError(answer, "The server answered with status ${answer.meta.status}, which this call does not expect.")
