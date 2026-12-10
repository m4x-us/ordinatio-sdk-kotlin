package ai.ordinatio.sdk

import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody

/** One HTTP request, ready to send. It prints without its `Authorization` header: the value shows as a mask, so a log or a debugger never holds the key. */
public class TransportRequest(
    public val url: String,
    public val method: String,
    public val headers: Map<String, String>,
    public val body: ByteArray?,
) {
    private fun printable(): Map<String, String> = headers.mapValues { (name, value) -> if (name.lowercase() == "authorization" || name.lowercase() == "cookie") "•••" else value }

    override fun toString(): String = "$method $url headers: ${printable().entries.sortedBy { it.key }.joinToString(", ") { "${it.key}=${it.value}" }} body: ${body?.size ?: 0} bytes"
}

/** One HTTP answer. Header names are in lower case. */
public class TransportResponse(
    public val status: Int,
    public val headers: Map<String, String> = emptyMap(),
    public val body: ByteArray = ByteArray(0),
    /** The address the answer came from, when the platform says. */
    public val url: String? = null,
    /** True when the platform followed a redirect to get this answer. */
    public val redirected: Boolean = false,
)

/** A transport throws this when the request itself cannot be built (a header value or an address that is not valid). The kit reports it as a usage error and does not retry. */
public class TransportRequestException(message: String) : RuntimeException(message)

/**
 * Sends requests. The default sends with OkHttp; tests and apps with their own network stack can pass another.
 * A transport must stop its work when its coroutine is cancelled, and must not follow redirects or keep cookies.
 * It throws an `IOException` when no answer came.
 */
public interface Transport {
    public suspend fun send(request: TransportRequest): TransportResponse
}

/** Counts the requests OkHttp sends for one call, and keeps the first answer of a kind that OkHttp itself would answer with a second request. */
private class SendMarker {
    val sends = AtomicInteger(0)

    @Volatile
    var first: TransportResponse? = null
}

/** OkHttp was about to send the same request again by itself. The first answer, when it kept one, is what the call gets instead. */
private class RepeatBlocked(val first: TransportResponse?) : IOException("The HTTP client tried to send the request a second time by itself. The kit does not allow that.")

/** The statuses for which OkHttp may send a follow-up request: redirects, 401, 407, 408, 421 and 503. */
private val FOLLOW_UP_STATUSES: Set<Int> = (300..399).toSet() + setOf(401, 407, 408, 421, 503)
private const val FIRST_ANSWER_LIMIT: Long = 8L * 1024 * 1024

/**
 * A network interceptor that lets exactly ONE request through for each call. OkHttp can send a second request by itself
 * (a 503 with `Retry-After: 0`, a 421, an authenticator, a redirect, a recovery after a connection failure); for a call
 * that must never be repeated, such a hidden second request could send a mail twice. The second request is stopped before it is sent.
 */
private val sendOnce = Interceptor { chain ->
    val marker = chain.request().tag(SendMarker::class.java) ?: return@Interceptor chain.proceed(chain.request())
    if (marker.sends.incrementAndGet() > 1) throw RepeatBlocked(marker.first)
    val response = chain.proceed(chain.request())
    if (response.code in FOLLOW_UP_STATUSES) marker.first = snapshot(response)
    response
}

/** The first answer as the kit reads answers. A network interceptor sees the raw bytes, so a gzip body is unpacked here, as OkHttp does for every other answer (the encoding and length headers are dropped with it). */
private fun snapshot(r: Response): TransportResponse {
    val headers = LinkedHashMap<String, String>()
    for (name in r.headers.names()) headers[name.lowercase()] = r.headers.values(name).joinToString(", ")
    var body = r.peekBody(FIRST_ANSWER_LIMIT).bytes()
    if (r.header("Content-Encoding").equals("gzip", ignoreCase = true) && body.isNotEmpty()) {
        body = runCatching { java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(body)).use { it.readBytes() } }.getOrDefault(body)
        headers.remove("content-encoding")
        headers.remove("content-length")
    }
    return TransportResponse(r.code, headers, body, r.request.url.toString())
}

/**
 * An OkHttp client that sends each request ONCE: it never follows a redirect (the key would go to another address), never answers a 401 or 407 itself
 * (the authenticators are removed), never recovers from a connection failure by sending again, and a network interceptor stops any other second
 * request OkHttp could send by itself (a 503 with `Retry-After: 0`, a 421). It never stores or sends cookies and never caches.
 * What the kit repeats, it repeats itself, by its own rules.
 *
 * The caller's own `OkHttpClient` is made safe in these ways, but its interceptors stay: do not attach a logging interceptor that prints headers
 * (`HttpLoggingInterceptor` at HEADERS or BODY prints `Authorization: Bearer ...`; call `redactHeader("Authorization")`).
 * An application interceptor of the caller's that sends the same call twice has its second send stopped before it is sent (the server still sees one
 * request); that surfaces as a network error. The kit uses its own dispatcher with a high limit on concurrent calls (same threads), so a call
 * does not wait in OkHttp's queue of 5 calls for each host while its timeout runs.
 */
public class OkHttpTransport(client: OkHttpClient? = null) : Transport {
    internal val http: OkHttpClient = (client ?: OkHttpClient()).let { base ->
        // OkHttp lets only 5 calls run at once for one host and queues the rest. The kit's timeout of a try starts before a call is queued,
        // so a queued call would burn its time waiting. The kit's own dispatcher (the same threads, a high limit) keeps the timeout honest.
        val dispatcher = okhttp3.Dispatcher(base.dispatcher.executorService).apply { maxRequests = MAX_CONCURRENT; maxRequestsPerHost = MAX_CONCURRENT }
        base.newBuilder().dispatcher(dispatcher)
    }
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .addNetworkInterceptor(sendOnce)
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        // The kit sets its own timeout for each try, so these limits are made very long.
        .callTimeout(java.time.Duration.ZERO)
        .readTimeout(java.time.Duration.ofHours(1))
        .writeTimeout(java.time.Duration.ofHours(1))
        .connectTimeout(java.time.Duration.ofHours(1))
        .build()

    override suspend fun send(request: TransportRequest): TransportResponse {
        val built = try {
            val builder = Request.Builder().url(request.url)
            for ((name, value) in request.headers) builder.header(name, value)
            val body = request.body?.toRequestBody() ?: if (request.method in BODY_METHODS) ByteArray(0).toRequestBody() else null
            builder.method(request.method, body).tag(SendMarker::class.java, SendMarker()).build()
        } catch (e: IllegalArgumentException) {
            throw TransportRequestException("The request could not be built.")
        }
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(built)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    val first = (e as? RepeatBlocked)?.first
                    if (first != null) continuation.resume(first) else continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { r ->
                            val headers = LinkedHashMap<String, String>()
                            for (name in r.headers.names()) headers[name.lowercase()] = r.headers.values(name).joinToString(", ")
                            val bytes = r.body?.bytes() ?: ByteArray(0)
                            continuation.resume(TransportResponse(r.code, headers, bytes, r.request.url.toString(), redirected = r.priorResponse != null))
                        }
                    } catch (e: IOException) {
                        continuation.resumeWithException(e)
                    }
                }
            })
        }
    }

    private companion object {
        val BODY_METHODS = setOf("POST", "PUT", "PATCH")
        const val MAX_CONCURRENT = 1_000
    }
}
