# ordinatio-sdk-kotlin

The Kotlin kit for the Ordinatio public API. It is made from [`@ordinatio/sdk-contract`](https://www.npmjs.com/package/@ordinatio/sdk-contract) 0.1.0 (API 1.7.0) and behaves like the TypeScript kit [`@ordinatio/sdk`](https://www.npmjs.com/package/@ordinatio/sdk) and the Swift kit: the same retry rules, the same key rules, the same errors.

- One typed `suspend` function for each of the 85 operations, plus paging as `Flow`.
- Dependencies: OkHttp (the network), kotlinx.serialization (JSON) and kotlinx.coroutines. Nothing else.
- Kotlin 2.2 on the JVM, `jvmToolchain(17)`. It uses `java.time`, so an Android app needs minSdk 26 (Android 8) or core library desugaring.
- It is a kit for a **key**: sign in with an organization API key (servers, scripts, tools) or with a token your app keeps (`tokenProvider`). **Never put an organization API key inside an app you ship.** Member sign-in for apps is not built yet (see "Not done").

## Install

Nothing is published yet. Publication (a Maven repository and its coordinates, `ai.ordinatio:sdk` is the planned name) is the owner's step. Until then use this folder as a Gradle included build:

<!-- example: not compiled -->
```kotlin
// settings.gradle.kts of your app or tool
includeBuild("../system_1701/packages/ordinatio-sdk-kotlin")

// build.gradle.kts
dependencies {
    implementation("ai.ordinatio:sdk")
}
```

The typed functions are extension functions of `OrdinatioClient`: `import ai.ordinatio.sdk.*`.

## Quick start

<!-- example: construct -->
```kotlin
// A server or a script, with an organization API key (read from the environment, never from source):
val client = OrdinatioClient(baseUrl = "https://www.cranberrycrm.com/api/v1", apiKey = System.getenv("CRANBERRY_KEY") ?: "crb_live_example")

// An app that keeps a token (for example in the Android Keystore) and refreshes it:
val appClient = OrdinatioClient(baseUrl = "https://www.cranberrycrm.com/api/v1", tokenProvider = { forceRefresh ->
    MyTokenStore.token(refresh = forceRefresh) // see "The token provider" below
})
```

<!-- example: usage -->
```kotlin
val people = client.getPeople(q = "ana", limit = 25)                 // PersonListResponse
val created = client.postPeople(body = PersonCreate(email = "ana@example.com", stage = PersonCreateStage.LEAD))
val one = client.getPeopleById(id = "p1")                            // PersonResponse: one.data.email

// Change a record: Field.Absent keeps the value, Field.Null clears it, Field.Value sets it.
client.patchPeopleById(id = "p1", body = PersonUpdate(name = Field.Value("Ana Lee"), phone = Field.Null))
```

The functions are named after the contract's operation ids (`getPeople`, `patchPeopleById`, ...) and take the path ids, the body when it is required, the required query values, the other query values, then `options`. Pass the arguments by name. Open the generated `Methods.kt` for the full list: each function has its summary and route in its doc comment.

## Models

- **Answers are open.** A field the kit does not know is ignored. A value the kit does not know in an answer enum becomes a value that keeps its text (for example `ApiErrorCode.of("a_new_code")`, with `isKnown` false), never a crash. A kind of timeline item the kit does not know becomes `TimelineItem.UnknownCase`, which keeps the whole item.
- **Requests are closed.** A request body is a data class with exactly the fields the API takes; its enums have no unknown value.
- **Changes tell absent, null and a value apart.** Every clearable property of a change body is a `Field<T>`: `Field.Absent` (the key is left out), `Field.Null` (sent as `null`: clear it), `Field.Value(x)`. A Kotlin nullable you already hold goes through `Field.of(x)`: `Field.of(user.name)` is `Field.Null` when `user.name` is null and `Field.Value(name)` otherwise, so the value of a variable can never leave a field out by accident. A property that is required but may be `null` is a plain nullable that is always sent.
- **Answers that may be only an id** (a save the server answers with just the id of the record) decode as a sealed interface: `PersonOrSavedIdOnlyResponse` is `PersonCase` (tried first) or `SavedIdOnlyCase`. `.id` works for both.
- **A call with two success statuses** returns a sealed interface (`postEmailsByIdReply` gives `Ok` for a dry run or `Created` for a sent mail).
- Dates stay `String` (ISO 8601, as the API sends them). Whole numbers are `Long`. Money is a decimal string, as in the API.
- Free-form values are `JsonElement` (kotlinx.serialization).
- The generated names: an enum is named after the schema that first uses it (`PersonCreateStage`, `TaskUpdateStatus`); a query-only enum shared by several calls is `List<Name>` (`ListSort`). `Task` is `OrdinatioTask`, so it never hides another `Task` in your code.

## Errors

Every failure is one of these (all implement `OrdinatioError`, none holds a key or a header):

| Type | When | Useful fields |
| --- | --- | --- |
| `OrdinatioApiException` | The server answered with an error | `status`, `code` (`ApiErrorCode`, tolerant), `message`, `requestId`, `retryAfterMs`, `attempts`, `retryClass`, `outcomeUnknown`, `isRetryable`, `isConflict`, `likelyDoneByEarlierTry`, `body` |
| `OrdinatioNetworkException` | No answer: `NETWORK`, `TIMEOUT`, or `REDIRECT` | `reason`, `attempts`, `retryClass`, `outcomeUnknown`, `isRetryable` |
| `OrdinatioAbortException` | The coroutine was cancelled | `outcomeUnknown` |
| `OrdinatioUsageException` | You made a mistake the kit can see before sending (a missing id, a bad key, a bad address) | `message` |
| `OrdinatioDecodingException` | The server answered with success but the answer does not fit the type | `message`, `status`, `outcomeUnknown` |
| `OrdinatioPagingException` | A list walk went past its page cap or the server repeated a cursor | `message` |

- `outcomeUnknown` is true when the server may already have done what you asked: a 5xx, a dropped connection, a timeout, a cancel, or an unreadable success, on a call that changes things. For an email reply or forward this means **the mail may already be sent**. Do not send it again; look at the mailbox.
- `isRetryable` is false for every call that must never be repeated (email reply, forward, archive, webhook create), whatever went wrong. A loop such as `if (e.isRetryable) retry` can never send an email twice.
- A cancelled coroutine throws `OrdinatioAbortException`. It is a `CancellationException`, so structured concurrency treats the coroutine as cancelled and nothing is swallowed; it also says whether the work may already be done. `Throwable.isCancellation` is true for any cancellation.

<!-- example: errors -->
```kotlin
try {
    client.postEmailsByIdReply(id = "e1", body = EmailReply(body = "Thanks!"))
} catch (e: OrdinatioApiException) {
    when {
        e.outcomeUnknown -> return "the mail may already be sent: look at the mailbox, do not send it again"
        e.isRetryable -> return "try again later"
        else -> return "refused: ${e.code.rawValue}"
    }
} catch (e: OrdinatioNetworkException) {
    return if (e.outcomeUnknown) "no answer: the mail may already be sent" else "no answer"
} catch (e: OrdinatioDecodingException) {
    // The server answered with success, but the answer cannot be read: the mail may have been sent.
    return if (e.outcomeUnknown) "the answer could not be read: the mail may have been sent" else "the answer could not be read"
} catch (e: OrdinatioAbortException) {
    // Cancelled: the request may already have reached the server.
    if (e.outcomeUnknown) return "cancelled: the mail may already be sent"
    throw e
}
```

## Retries

The contract gives each operation a retry class, and the kit follows it:

| Class | Meant for | After a rate limit (429), a gateway status (502/503/504) or no answer |
| --- | --- | --- |
| `SAFE` | reads | repeated |
| `IDEMPOTENT` | a delete, a change to a fixed value | repeated |
| `WITH_KEY` | a call that makes something | repeated only with its Idempotency-Key; a bare 502/503/504 only when the server sent `Retry-After` |
| `NEVER` | email reply, forward, archive, webhook create | **never repeated**, whatever went wrong |

- 500, 501 and 505 are never repeated. A `Retry-After` (whole seconds or an HTTP date) is obeyed, up to a cap of 30 seconds. Otherwise the wait is a random point under a doubling step (500 ms, 1 s, 2 s, ... up to 8 s), never under 100 ms.
- Defaults: 4 tries, 60 seconds of retrying, 30 seconds for one try. A client setting beats the defaults and a call setting beats the client's. `RetrySetting.Off` means one try.
- `maxElapsedMs` is a budget for *starting* a retry: no retry starts when its wait would pass it. One try can still run for its own timeout, so the worst case is the budget plus one timeout.
- Every number is held between 0 and 2^31-1 milliseconds, and the arithmetic cannot overflow: a huge `Retry-After` ends the retrying instead of crashing.

<!-- example: options -->
```kotlin
// One call with its own timeout, its own retry numbers and an idempotency key of its own:
client.postPeople(
    body = PersonCreate(email = "bo@example.com"),
    options = CallOptions(timeoutMs = 10_000, idempotencyKey = "signup-4711", retry = RetrySetting.Custom(RetryOverrides(maxAttempts = 2))),
)
```

## Idempotency keys

A call that makes something sends an `Idempotency-Key` (yours from `CallOptions.idempotencyKey`, or one the kit makes) so a repeat cannot make it twice. The same key is used on every retry of one call; the next call gets a new one. The contract says where the key goes (header, body, or either); the kit follows it. A dry run the contract says needs no key sends none. A key is 1 to 64 letters, digits, `_` or `-`.

## Paging

Lists come back a page at a time. The `...Pages` functions give every page as a `Flow` of the full answers; the `...Items` functions give every row. Rows with an id already seen are skipped (a list changes while it is walked), a repeated cursor and a walk past `maxPages` (1000) throw `OrdinatioPagingException`, and cancelling the collecting coroutine ends the walk. The call options apply to every page request.

<!-- example: paging -->
```kotlin
// Every row of a list, page after page. Cancelling the collecting coroutine ends the walk.
val everyone: List<Person> = client.getPeopleItems(q = "ana").toList()

// The full answers, one page at a time:
val pages: List<PersonListResponse> = client.getPeoplePages(limit = 50).toList()
```

## The token provider

`tokenProvider` is called for each call (`forceRefresh = false`) and once more after a 401 (`forceRefresh = true`). Calls that meet a 401 at the same moment **share one refresh**: the kit starts one `forceRefresh = true` and the others wait for its answer, so a provider with rotating refresh tokens is safe. A refreshed token answers 401s of calls that were sent with the old one for five seconds. If the refreshed token is the same as the old one the 401 is the answer. The send after a 401 happens even when retries are off and even for a `never` call (a reply, for example): a 401 means the server did not process the call, so one more send is safe. It is the only case where a `never` call is sent a second time.

## Android notes

- The default transport is OkHttp, and it sends **each request once**. What is guaranteed:
  - It follows no redirects (the key would go to another address), answers no 401 or 407 itself (the authenticators are removed, also on a client you pass in), keeps no cookies, has no disk cache, and does not send again after a connection failure (`retryOnConnectionFailure(false)`).
  - OkHttp has other ways to send a second request by itself: a 503 with `Retry-After: 0`, a 421 on a shared HTTP/2 connection. A network interceptor stops any second request before it is sent, and the server's FIRST answer is what the call gets. A test with a loopback server counts the requests the server sees: an email reply reaches it exactly once.
  - What the kit repeats, the kit repeats itself, by its own rules (retry class, key, `Retry-After`).
  - A request on a reused connection that the server had already closed fails instead of being sent again: it is a network error, and for a call that makes something `outcomeUnknown` is true.
- The kit uses its own OkHttp dispatcher (the same threads of your client, a limit of 1000 calls at once instead of 5 for each host), so a call does not spend its timeout waiting in OkHttp's queue.
- An application interceptor of yours that sends the same call twice has its second send stopped before it is sent: the server still sees one request, and the call ends as a network error. A body the server sent with gzip is unpacked in the same way as any other answer.
- If you pass your own `OkHttpClient`, its interceptors stay. **Do not attach a logging interceptor that prints headers**: `HttpLoggingInterceptor` at HEADERS or BODY prints `Authorization: Bearer ...`. Call `redactHeader("Authorization")` (and `"Cookie"`) on it, or log at BASIC.
- `http://` is allowed only for `localhost`, `127.0.0.1`, `[::1]` and `10.0.2.2` (the emulator's name for the computer it runs on). Everything else must be `https://`.
- Keep the token in the Android Keystore (or encrypted preferences) yourself. The kit never writes a key or a token anywhere.
- A cancelled coroutine (for example a screen that goes away) cancels the request in flight. Check `outcomeUnknown` of an `OrdinatioAbortException` before sending a write again.

## Versions

`OrdinatioClient.VERSION` is the kit, `CONTRACT_VERSION` is the contract it was made from and `API_VERSION` the API it was made for. The generated files are written by `node scripts/generate.mts` from the pinned contract file (`contract.pin` holds its version and sha256); `--check` fails when they differ from a fresh run. `node scripts/sync-contract.mts <version>` says whether the pinned file is that published version.

## Release checklist

This folder has no `package.json` on purpose: it sits under `packages/*`, so a `package.json` would make it a pnpm workspace member (a lockfile change, and `pnpm -r test` would then need a JDK on every machine). Run these by hand before a release:

```
./gradlew test                       # the JVM tests, one Gradle process at a time
node --test scripts/generate.test.mts
node scripts/generate.mts --check    # the generated files match the pinned contract
node scripts/sync-contract.mts 0.1.0 # the pinned file is that published version
./scripts/consumer-check.sh          # a scratch project uses the kit as a customer does (fails if OkHttp is not an api dependency)
```

`scripts/mutate.py` runs a mutation sweep on a COPY of the package (see its header).

## Not done

- **Member sign-in** (an app user signing in with their own account) is not built; it waits for the API's member mode.
- **An offline queue** for writes made without a connection is not built.
- **Proof on an Android device or emulator.** The tests run on the JVM (a loopback server for the real OkHttp transport). Nothing here ran on a phone, a tablet or an Android emulator, and the library is not built as an Android `.aar`.
- **Publication** (a Maven repository, a signing key) is not done.
- A runtime check that an answer matches its type is limited to decoding: a field of the wrong type is a `OrdinatioDecodingException`.
