package ai.ordinatio.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.serialization.json.JsonElement

/** The answer of a raw call: what the kit learned about it, and the JSON body (null for an empty body). */
public class RawAnswer internal constructor(
    public val meta: ResponseMeta,
    public val body: JsonElement?,
    internal val data: ByteArray,
)

/**
 * The Ordinatio API client. It is a value you create once and share: it holds no state that changes between calls, so calls from many coroutines at once are safe.
 *
 * Sign in with a fixed `apiKey` (servers and scripts) or a `tokenProvider` (an app that keeps a token in the Android Keystore).
 * Never ship an organization API key inside an app.
 *
 * The typed methods (`getPeople`, `postPeople`, ...) are extension functions: `import ai.ordinatio.sdk.*`.
 *
 * @param baseUrl The API base including the version path, e.g. `https://www.example.com/api/v1`. Plain `http` is allowed only for `localhost`, `127.0.0.1`, `[::1]` and `10.0.2.2`.
 * @param apiKey A fixed key. Give this or `tokenProvider`.
 * @param tokenProvider Called for each call, and once more after a 401 with `forceRefresh = true`. Calls that meet a 401 at the same time share one refresh.
 * @param transport How requests are sent. Default [OkHttpTransport].
 * @param userAgent Sent as `User-Agent`. Default `ordinatio-sdk-kotlin/<version>`.
 * @param timeoutMs The longest one try may take. Default 30 000.
 * @param retry The retry setting for every call of this client.
 */
public class OrdinatioClient(
    baseUrl: String,
    apiKey: String? = null,
    tokenProvider: (suspend (forceRefresh: Boolean) -> String)? = null,
    transport: Transport? = null,
    userAgent: String? = null,
    timeoutMs: Long? = null,
    retry: RetrySetting? = null,
    runtime: ClientRuntime = ClientRuntime(),
) {
    internal val baseUrl: String = checkedBaseUrl(baseUrl)
    internal val origin: String = originOf(this.baseUrl)
    internal val key: Secret?
    internal val tokenProvider: (suspend (forceRefresh: Boolean) -> String)?
    internal val transport: Transport
    internal val userAgent: String
    internal val timeoutMs: Long
    internal val retry: RetrySetting?
    internal val runtime: ClientRuntime
    internal val refreshGate: RefreshGate

    init {
        if (timeoutMs != null) assertTimeout(timeoutMs)
        resolvePolicy(listOf(retry))
        if (apiKey != null) assertSecret(apiKey, "The API key")
        val agent = userAgent ?: "ordinatio-sdk-kotlin/$VERSION"
        if (agent.isEmpty() || !agent.all { it.code in 0x20..0x7e }) throw OrdinatioUsageException("userAgent is empty or has a character that cannot go in a header.")
        if ((apiKey == null) == (tokenProvider == null)) throw OrdinatioUsageException("Give exactly one of apiKey and tokenProvider.")
        this.key = apiKey?.let(::Secret)
        this.tokenProvider = tokenProvider
        this.transport = transport ?: OkHttpTransport()
        this.userAgent = agent
        this.timeoutMs = timeoutMs ?: 30_000
        this.retry = retry
        this.runtime = runtime
        this.refreshGate = RefreshGate(runtime.now)
    }

    override fun toString(): String = "OrdinatioClient($baseUrl)"

    /** Sends one operation and returns the answer as plain JSON, with what the kit learned about it. The typed methods use this. */
    public suspend fun callRaw(
        operation: OrdinatioOperation,
        path: Map<String, String> = emptyMap(),
        query: List<QueryItem> = emptyList(),
        body: JsonElement? = null,
        options: CallOptions = CallOptions(),
    ): RawAnswer = send(operation, operation.info, RawInput(path, query, body), options)

    public companion object {
        /** The version of this kit. */
        public const val VERSION: String = "0.1.0"

        /** The version of the contract this kit was made from. */
        public const val CONTRACT_VERSION: String = GENERATED_CONTRACT_VERSION

        /** The version of the API this kit was made for. */
        public const val API_VERSION: String = GENERATED_API_VERSION
    }
}

/** A key or token goes in a header, so it must be visible ASCII without spaces. The value is never echoed in the message. */
internal fun assertSecret(value: String, what: String): String {
    if (value.isEmpty() || !value.all { it.code in 0x21..0x7e }) {
        throw OrdinatioUsageException("$what is empty or has a character that cannot go in a header (spaces, new lines and non-ASCII letters are not allowed).")
    }
    return value
}

/**
 * Shares one token refresh between calls that meet a 401 at the same time: the first starts `forceRefresh = true`, the others wait for its answer.
 * A call that met its 401 after another call had already refreshed gets that newer token without asking again.
 */
internal class RefreshGate(private val now: () -> Long) {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var latest: String? = null
    private var latestAt: Long = 0
    private var inflight: Deferred<String>? = null

    suspend fun refresh(stale: String, provider: suspend (Boolean) -> String): String {
        val task: Deferred<String> = synchronized(lock) {
            val known = latest
            if (known != null && known != stale && now() - latestAt <= WINDOW_MS) return@synchronized CompletableDeferred(known)
            inflight ?: scope.async(start = CoroutineStart.LAZY) {
                try {
                    provider(true).also { finish(it) }
                } catch (e: Throwable) {
                    finish(null)
                    throw e
                }
            }.also { inflight = it }
        }
        task.start()
        return task.await()
    }

    private fun finish(value: String?) {
        synchronized(lock) {
            if (value != null) {
                latest = value
                latestAt = now()
            }
            inflight = null
        }
    }

    companion object {
        /** How long a refreshed token answers the 401s of calls that were sent with an older one, in milliseconds. */
        const val WINDOW_MS: Long = 5_000
    }
}
