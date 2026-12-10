package ai.ordinatio.sdk.support

import ai.ordinatio.sdk.ClientRuntime
import ai.ordinatio.sdk.OrdinatioClient
import ai.ordinatio.sdk.RetrySetting
import ai.ordinatio.sdk.Transport
import ai.ordinatio.sdk.TransportRequest
import ai.ordinatio.sdk.TransportResponse
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** A transport that records every request and answers from a script. */
class FakeTransport(private val script: suspend (attempt: Int, request: TransportRequest) -> TransportResponse) : Transport {
    private val seen = CopyOnWriteArrayList<TransportRequest>()
    private val counter = AtomicInteger(0)

    val requests: List<TransportRequest> get() = seen.toList()
    val count: Int get() = seen.size

    override suspend fun send(request: TransportRequest): TransportResponse {
        seen.add(request)
        return script(counter.incrementAndGet(), request)
    }

    companion object {
        /** Answers with these results in order, then repeats the last one. A Throwable result is thrown. */
        fun sequence(vararg results: Any): FakeTransport = FakeTransport { attempt, _ ->
            when (val r = results[minOf(attempt - 1, results.size - 1)]) {
                is TransportResponse -> r
                is Throwable -> throw r
                else -> error("bad script entry")
            }
        }

        fun always(response: TransportResponse): FakeTransport = sequence(response)
    }
}

object Fake {
    fun json(status: Int, text: String = """{"data":[],"next_cursor":null}""", headers: Map<String, String> = emptyMap()): TransportResponse =
        TransportResponse(status, headers, text.encodeToByteArray())

    fun error(status: Int, code: String = "server_error", message: String = "Something went wrong.", headers: Map<String, String> = emptyMap()): TransportResponse =
        json(status, """{"error":{"code":"$code","message":"$message"}}""", headers)

    fun dropped(): IOException = IOException("connection lost")
}

/** A clock and a sleep that move together: sleeping adds the time to the clock and returns at once. */
class Clock(private var ms: Long = 1_700_000_000_000L) {
    val waits = CopyOnWriteArrayList<Long>()
    private val keyCounter = AtomicInteger(0)

    fun runtime(random: Double = 0.5, keys: List<String>? = null): ClientRuntime {
        val queue = keys?.toMutableList() ?: mutableListOf()
        return ClientRuntime(
            sleep = { wait ->
                currentCoroutineContext().ensureActive()
                synchronized(this) {
                    waits.add(wait)
                    ms += wait
                }
            },
            random = { random },
            now = { synchronized(this) { ms } },
            generateKey = {
                synchronized(queue) { if (queue.isEmpty()) "key-${keyCounter.incrementAndGet()}" else queue.removeAt(0) }
            },
        )
    }
}

const val TEST_BASE = "https://app.example.test/api/v1"
const val TEST_KEY = "crb_live_testkey"

fun makeClient(
    transport: Transport,
    clock: Clock = Clock(),
    apiKey: String = TEST_KEY,
    retry: RetrySetting? = null,
    timeoutMs: Long? = null,
    userAgent: String? = null,
    runtime: ClientRuntime = clock.runtime(),
): OrdinatioClient = OrdinatioClient(baseUrl = TEST_BASE, apiKey = apiKey, transport = transport, userAgent = userAgent, timeoutMs = timeoutMs, retry = retry, runtime = runtime)

fun header(request: TransportRequest, name: String): String? = request.headers[name]

fun bodyJson(request: TransportRequest): JsonElement? = request.body?.let { Json.parseToJsonElement(it.decodeToString()) }

fun personJson(id: String = "p1"): String =
    """{"id":"$id","name":null,"email":"a@x.test","phone":null,"stage":"LEAD","source":"MANUAL","company":null,"companies":[],"tags":[],"notes_text":null,"created_at":"2024-01-01T00:00:00.000Z","updated_at":null}"""

/** Runs a call and returns the error of the expected type, or fails the test. */
suspend inline fun <reified E : Throwable> thrown(body: () -> Unit): E {
    try {
        body()
    } catch (e: Throwable) {
        if (e is E) return e
        throw AssertionError("The call threw $e instead of ${E::class.simpleName}", e)
    }
    throw AssertionError("The call did not throw")
}
