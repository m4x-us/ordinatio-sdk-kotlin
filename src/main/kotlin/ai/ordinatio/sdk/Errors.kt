package ai.ordinatio.sdk

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Every failure of the kit is one of the types below, so a caller can tell a refused call (the server answered) from a call that never got an answer.
 * None of them holds a key, a token or a request header.
 */
public interface OrdinatioError

/** The base of the kit's failures, except a cancelled call (see [OrdinatioAbortException]). */
public sealed class OrdinatioException(message: String) : RuntimeException(message), OrdinatioError

/** The caller made a mistake the kit can see before sending: a missing path id, a bad key, a bad address. */
public class OrdinatioUsageException(message: String) : OrdinatioException(message)

/** The server answered with an error. `code` is the server's code as sent: a code this kit does not know is kept, never a failure. */
public class OrdinatioApiException internal constructor(
    message: String,
    public val operation: OrdinatioOperation,
    public val status: Int,
    public val code: ApiErrorCode,
    public val requestId: String?,
    /** The server's Retry-After, in milliseconds. */
    public val retryAfterMs: Long?,
    /** Tries used, the first included. */
    public val attempts: Int,
    public val body: JsonElement?,
    /** True for a 404 on the repeat of a delete whose earlier try got no answer: the earlier try probably worked. */
    public val likelyDoneByEarlierTry: Boolean,
    /** The kind of call this was. */
    public val retryClass: RetryClass,
    /**
     * True when the server may already have done what the call asked (a 5xx, or an unreadable success, on a call that changes things).
     * For a `never` call such as an email reply this means the mail MAY ALREADY BE SENT.
     */
    public val outcomeUnknown: Boolean,
) : OrdinatioException(message) {
    /** True when the same call could work if you send it again later (a rate limit, or the server was unavailable) AND the call is not a `never` call. The kit has already retried what it may. */
    public val isRetryable: Boolean = retryClass != RetryClass.NEVER && status in RETRYABLE_STATUSES

    /** The record changed since it was read (409): read it again and repeat the change. */
    public val isConflict: Boolean get() = status == 409

    private companion object {
        val RETRYABLE_STATUSES = setOf(429, 502, 503, 504)
    }
}

/** No answer came: the connection failed, the call timed out, or the server redirected the call. */
public class OrdinatioNetworkException internal constructor(
    message: String,
    public val reason: Reason,
    public val operation: OrdinatioOperation,
    public val attempts: Int,
    public val retryClass: RetryClass,
) : OrdinatioException(message) {
    public enum class Reason { NETWORK, TIMEOUT, REDIRECT }

    /** True when the server may already have done what the call asked (no answer came, on a call that changes things). For a `never` call such as an email reply the mail MAY ALREADY BE SENT. */
    public val outcomeUnknown: Boolean = reason != Reason.REDIRECT && retryClass != RetryClass.SAFE

    /** True when sending the same call again could work AND the call is not a `never` call. */
    public val isRetryable: Boolean = reason != Reason.REDIRECT && retryClass != RetryClass.NEVER
}

/**
 * The call was cancelled (its coroutine was cancelled). It is never retried. It is a [CancellationException], so structured concurrency treats the
 * coroutine as cancelled, and it says whether the work may already be done.
 */
public class OrdinatioAbortException internal constructor(
    message: String = "The call was cancelled.",
    /** True when the request may already have reached the server and the call changes things (a cancelled email reply may still be sent). False when nothing was sent, or the call is a read. */
    public val outcomeUnknown: Boolean,
) : CancellationException(message), OrdinatioError

/** A list walk went past its page cap, or the server sent the same cursor twice. */
public class OrdinatioPagingException internal constructor(message: String) : OrdinatioException(message)

/** The server answered with success, but the answer does not fit the type this kit expects (a required field is missing, or a field has another type). */
public class OrdinatioDecodingException internal constructor(
    message: String,
    public val operation: OrdinatioOperation,
    public val status: Int,
    public val requestId: String?,
    /** True for a call that changes things: the server did what was asked, and the answer cannot be read. */
    public val outcomeUnknown: Boolean,
) : OrdinatioException(message)

/** True for a cancelled call: a coroutine cancellation or the kit's [OrdinatioAbortException]. Check [OrdinatioAbortException.outcomeUnknown] before sending the work again. */
public val Throwable.isCancellation: Boolean get() = this is CancellationException

private val codeByStatus: Map<Int, String> = mapOf(
    400 to "invalid_request", 401 to "unauthorized", 402 to "payment_required", 403 to "forbidden", 404 to "not_found",
    405 to "method_not_allowed", 409 to "conflict", 413 to "invalid_request", 415 to "invalid_request", 422 to "invalid_request",
    429 to "too_many_requests", 503 to "service_unavailable",
)

internal fun apiError(
    operation: OrdinatioOperation,
    status: Int,
    headers: Map<String, String>,
    data: ByteArray,
    attempts: Int,
    retryAfterMs: Long?,
    retryClass: RetryClass,
    likelyDoneByEarlierTry: Boolean = false,
    outcomeUnknown: Boolean? = null,
): OrdinatioApiException {
    val body: JsonElement? = runCatching { wireJson.parseToJsonElement(data.decodeToString()) }.getOrNull()
    var sentCode: String? = null
    var sentMessage: String? = null
    val error = (body as? JsonObject)?.get("error") as? JsonObject
    val code = error?.get("code") as? JsonPrimitive
    val text = error?.get("message") as? JsonPrimitive
    if (code != null && code.isString && text != null && text.isString) {
        sentCode = code.content
        sentMessage = text.content
    }
    val resolved = sentCode ?: codeByStatus[status] ?: if (status >= 500) "server_error" else "unknown"
    return OrdinatioApiException(
        message = sentMessage ?: "The server answered $status.",
        operation = operation,
        status = status,
        code = ApiErrorCode.of(resolved),
        requestId = headers["x-request-id"] ?: headers["x-vercel-id"],
        retryAfterMs = retryAfterMs,
        attempts = attempts,
        body = body,
        likelyDoneByEarlierTry = likelyDoneByEarlierTry,
        retryClass = retryClass,
        outcomeUnknown = outcomeUnknown ?: (retryClass != RetryClass.SAFE && status >= 500),
    )
}
