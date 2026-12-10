package ai.ordinatio.sdk

import kotlin.random.Random
import kotlinx.coroutines.delay

/** How a call may be repeated after a failure. The contract sets this for each operation. */
public enum class RetryClass(public val wire: String) {
    /** A read. It may be repeated. */
    SAFE("safe"),

    /** It does the same thing twice (a delete, a change to a fixed value). It may be repeated. */
    IDEMPOTENT("idempotent"),

    /** It makes something. It may be repeated only with its Idempotency-Key. */
    WITH_KEY("with-key"),

    /** It must not be repeated: the first try may have worked (an email send). */
    NEVER("never"),
}

/** Where an operation takes its Idempotency-Key. */
public enum class IdempotencyMode(public val wire: String) {
    NONE("none"),
    HEADER("header"),
    HEADER_REQUIRED("header-required"),
    HEADER_OR_BODY("header-or-body"),
    BODY("body"),
    NEVER_STORED("never-stored"),
}

/** The shape of an operation's answer. */
public enum class AnswerShape(public val wire: String) {
    ONE("one"),
    CURSOR_LIST("cursor-list"),
    PAGE_LIST("page-list"),
    ARRAY("array"),
}

/** Whether an operation takes a JSON body. */
public enum class BodyKind { NONE, OPTIONAL, REQUIRED }

/** The areas of the product an operation needs. A key limited to some areas can call only the operations those areas cover. */
public sealed interface Areas {
    public data object Full : Areas

    public data class Only(public val areas: List<String>) : Areas
}

/** What the contract says about one operation. */
public data class OperationInfo(
    public val method: String,
    public val path: String,
    public val retry: RetryClass,
    public val idempotency: IdempotencyMode,
    public val shape: AnswerShape,
    public val areas: Areas,
    public val expectedVersion: Boolean,
    public val dryRunSkipsKey: Boolean,
    public val repeatAnswersNotFound: Boolean,
    public val idOnlyAnswer: Boolean,
    public val pathParams: List<String>,
    public val queryParams: List<String>,
    public val requiredQuery: List<String>,
    public val body: BodyKind,
)

/** The retry numbers. Times are in milliseconds. */
public data class RetryPolicy(
    /** Total tries including the first. 1 turns retrying off. */
    public val maxAttempts: Int,
    public val baseDelayMs: Long,
    public val maxDelayMs: Long,
    /** The longest the retrying may go on: no retry starts when its wait would pass this. A single try can still run for its own timeout. */
    public val maxElapsedMs: Long,
    /** A server Retry-After longer than this ends the retrying instead of waiting. */
    public val maxRetryAfterMs: Long,
    /** The shortest wait before a retry, so a `Retry-After: 0` or a lucky jitter of 0 cannot make a tight loop. */
    public val minDelayMs: Long,
) {
    public companion object {
        public val DEFAULT: RetryPolicy = RetryPolicy(maxAttempts = 4, baseDelayMs = 500, maxDelayMs = 8_000, maxElapsedMs = 60_000, maxRetryAfterMs = 30_000, minDelayMs = 100)
    }
}

/** Changes to the retry numbers. A value left null keeps what the layer below set. */
public data class RetryOverrides(
    public val maxAttempts: Int? = null,
    public val baseDelayMs: Long? = null,
    public val maxDelayMs: Long? = null,
    public val maxElapsedMs: Long? = null,
    public val maxRetryAfterMs: Long? = null,
    public val minDelayMs: Long? = null,
)

/** The retry setting of a client or of one call. A call's setting beats the client's. */
public sealed interface RetrySetting {
    /** One try only. A later layer can still raise it. */
    public data object Off : RetrySetting

    public data class Custom(public val overrides: RetryOverrides) : RetrySetting
}

/** What a call reports about its answer. */
public data class ResponseMeta(
    public val operation: OrdinatioOperation,
    public val status: Int,
    /** True when the server answered from the stored copy of an earlier call with the same key (`Idempotent-Replay: true`). */
    public val replayed: Boolean,
    public val requestId: String?,
    /** Tries used, the first included. */
    public val attempts: Int,
    /** Response headers, names in lower case. */
    public val headers: Map<String, String>,
)

/** Options for one call. */
public class CallOptions(
    /** The longest one try may take, in milliseconds. Default 30 000. */
    public val timeoutMs: Long? = null,
    /** Your own idempotency key (1 to 64 letters, digits, `_` or `-`). It is reused across the retries of this call. */
    public val idempotencyKey: String? = null,
    public val retry: RetrySetting? = null,
    /** Called with the status and request id of each successful answer (every page of a list walk). An exception it throws is dropped: the call's answer is still returned. */
    public val onResponse: ((ResponseMeta) -> Unit)? = null,
)

/** The things a client takes from the system: the waiting, the random source, the clock and the key maker. Replace them in tests. */
public class ClientRuntime(
    /** Waits between tries, in milliseconds. It must end early (by throwing) when its coroutine is cancelled. */
    public val sleep: suspend (Long) -> Unit = { delay(it) },
    public val random: () -> Double = { Random.nextDouble() },
    /** Milliseconds since 1970. */
    public val now: () -> Long = { System.currentTimeMillis() },
    public val generateKey: () -> String = { makeKey() },
)
