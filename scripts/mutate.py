#!/usr/bin/env python3
"""A hand mutation sweep for the Kotlin kit: it changes one thing in a COPY of the package, runs the tests, and puts the file back.

Usage: python3 scripts/mutate.py <copy-dir> auto|manual|generator [first] [last]

- The copy is made by the caller (cp -R of the package without build folders); the real files are never touched.
- A mutation is killed when the build or a test fails. A survivor is listed for a person to judge (some change nothing: equivalent).
- `generator` mutations change the generator, run it, and test the new generated code (regenerate mode).
- Set ONLY to a list of texts separated by "||" to run only the mutations whose label holds one of them (a re-check of survivors).
"""
import json
import os
import pathlib
import re
import subprocess
import sys

HAND = ['Retry', 'Request', 'IdempotencyKey', 'Send', 'Client', 'Errors', 'Paging', 'Versioned', 'Transport', 'Json']
SRC = 'src/main/kotlin/ai/ordinatio/sdk'

OPERATORS = [(' >= ', ' > '), (' <= ', ' < '), (' > ', ' >= '), (' < ', ' <= '), (' == ', ' != '), (' != ', ' == '), (' && ', ' || '), (' || ', ' && '), ('true', 'false'), ('false', 'true')]


def outside_strings(line: str):
    parts = re.split(r'("(?:[^"\\]|\\.)*")', line)
    return parts


def auto_mutations(root: pathlib.Path):
    out = []
    for name in HAND:
        path = f'{SRC}/{name}.kt'
        lines = (root / path).read_text().split('\n')
        for i, line in enumerate(lines):
            stripped = line.strip()
            if stripped.startswith(('//', '*', '/**', '@', 'import', 'package')):
                continue
            parts = outside_strings(line)
            for old, new in OPERATORS:
                for j in range(0, len(parts), 2):
                    if old in parts[j]:
                        mutated = parts[:]
                        mutated[j] = parts[j].replace(old, new, 1)
                        out.append({'file': path, 'line': i + 1, 'old': old.strip(), 'new': new.strip(), 'text': ''.join(mutated), 'orig': line})
                        break
    return out


MANUAL = [
    # (file, old, new, what)
    ('Transport.kt', '.followRedirects(false)', '.followRedirects(true)', 'follows redirects'),
    ('Transport.kt', '.followSslRedirects(false)', '.followSslRedirects(true)', 'follows https redirects'),
    ('Transport.kt', '.retryOnConnectionFailure(false)', '.retryOnConnectionFailure(true)', 'the client repeats a request by itself'),
    ('Transport.kt', '.cookieJar(CookieJar.NO_COOKIES)', '', 'keeps cookies'),
    ('Transport.kt', 'continuation.invokeOnCancellation { call.cancel() }', '', 'cancel does not stop the request'),
    ('Transport.kt', '.callTimeout(java.time.Duration.ZERO)', '.callTimeout(java.time.Duration.ofMillis(1))', 'call timeout of 1 ms'),
    ('Transport.kt', 'if (name.lowercase() == "authorization" || name.lowercase() == "cookie") "•••" else value', 'value', 'a request prints its key'),
    ('Transport.kt', 'r.request.url.toString(), redirected = r.priorResponse != null', 'null, redirected = false', 'the answer address is lost'),
    ('Transport.kt', 'val BODY_METHODS = setOf("POST", "PUT", "PATCH")', 'val BODY_METHODS = setOf("PUT")', 'a POST without a body fails'),
    ('Send.kt', 'headers["Authorization"] = "Bearer $secret"', 'headers["Authorization"] = secret', 'no Bearer'),
    ('Send.kt', 'if (response.status in 200..299) return finish', 'if (response.status in 200..298) return finish', 'a 299 is no success'),
    ('Send.kt', 'response.status in 300..399', 'response.status in 301..399', 'a 300 is no redirect'),
    ('Send.kt', 'keyed.header?.let { headers["Idempotency-Key"] = it }', '', 'no key header'),
    ('Send.kt', 'val hasKey = keyed.key != null', 'val hasKey = true', 'every call counts as keyed'),
    ('Send.kt', 'response.status == 404 && info.repeatAnswersNotFound && uncertain', 'response.status == 404 && info.repeatAnswersNotFound', 'likely done without an unsure earlier try'),
    ('Send.kt', 'if (response.status >= 500) uncertain = true', '', 'a 5xx does not make the outcome unsure'),
    ('Send.kt', 'throw OrdinatioAbortException(outcomeUnknown = info.retry != RetryClass.SAFE)', 'throw OrdinatioAbortException(outcomeUnknown = false)', 'a cancelled write says nothing is at risk'),
    ('Send.kt', 'throw OrdinatioAbortException(outcomeUnknown = uncertain && info.retry != RetryClass.SAFE)\n        }\n    }\n}', 'throw OrdinatioAbortException(outcomeUnknown = false)\n        }\n    }\n}', 'a cancelled wait forgets the earlier try'),
    ('Send.kt', 'if (!currentCoroutineContext().isActive) throw', 'if (false) throw', 'no check at the loop top'),
    ('Send.kt', 'val response = withTimeoutOrNull(timeoutMs) { transport.send(request) }', 'val response = transport.send(request)', 'no timeout'),
    ('Send.kt', 'catch (e: TransportRequestException) {\n        Tried.Invalid', 'catch (e: TransportRequestException) {\n        Tried.Network', 'a build error is a network error'),
    ('Send.kt', 'refreshed = true', '', 'asks for a new token on every 401'),
    ('Send.kt', 'if (fresh != secret) {', 'if (true) {', 'retries a 401 with the same token'),
    ('Send.kt', 'tokenProvider != null && !refreshed', 'tokenProvider != null', 'refresh needs no first 401 check'),
    ('Send.kt', 'headers["User-Agent"] = userAgent', '', 'no user agent'),
    ('Send.kt', 'if (bodyData != null) headers["Content-Type"] = "application/json"', '', 'no content type'),
    ('Send.kt', 'if (body is JsonObject && given != null) {', 'if (false) {', 'a key in the body is ignored'),
    ('Send.kt', 'assertValidKey(given.content)', '', 'a key in the body is not checked'),
    ('Send.kt', 'if (supplied != null && supplied != given.content) throw', 'if (false) throw', 'two different keys are accepted'),
    ('Send.kt', 'info.idempotency != IdempotencyMode.BODY && info.idempotency != IdempotencyMode.HEADER_OR_BODY', 'false', 'a body key on a header call is accepted'),
    ('Send.kt', 'replayed = response.headers["idempotent-replay"] == "true"', 'replayed = response.headers.containsKey("idempotent-replay")', 'replayed on any header'),
    ('Send.kt', 'response.headers["x-request-id"] ?: response.headers["x-vercel-id"]', 'response.headers["x-vercel-id"] ?: response.headers["x-request-id"]', 'request id order'),
    ('Send.kt', 'outcomeUnknown = info.retry != RetryClass.SAFE)\n        }\n    }\n    val meta', 'outcomeUnknown = false)\n        }\n    }\n    val meta', 'an unreadable success on a write is sure'),
    ('Send.kt', 'answer.meta.operation.info.retry != RetryClass.SAFE)', 'false)', 'a decoding failure on a write is sure'),
    ('Send.kt', 'TimeoutCancellationException) {\n        if (currentCoroutineContext().isActive) Tried.Timeout else Tried.Aborted', 'TimeoutCancellationException) {\n        Tried.Timeout', 'a cancel looks like a timeout'),
    ('Retry.kt', 'if (retryClass == RetryClass.NEVER) return false', '', 'a never call may be repeated'),
    ('Retry.kt', 'if (retryClass == RetryClass.WITH_KEY && !hasKey) return false', '', 'a create without a key is repeated'),
    ('Retry.kt', 'if (failure.status == 429) return true', '', 'a 429 is not repeated'),
    ('Retry.kt', 'if (failure.status != 502 && failure.status != 503 && failure.status != 504) return false', 'if (failure.status != 503) return false', 'only 503 is a gateway status'),
    ('Retry.kt', 'return if (retryClass == RetryClass.WITH_KEY) failure.retryAfterMs != null else true', 'return true', 'a bare gateway status counts for a create'),
    ('Retry.kt', 'if (attempt >= policy.maxAttempts) return Next.Stop', '', 'no attempt cap'),
    ('Retry.kt', 'if (asked != null && asked > policy.maxRetryAfterMs) return Next.Stop', '', 'a long server wait is accepted'),
    ('Retry.kt', 'maxOf(asked ?: backoffMs(policy, attempt, random), policy.minDelayMs)', 'asked ?: backoffMs(policy, attempt, random)', 'no wait floor'),
    ('Retry.kt', 'if (total > policy.maxElapsedMs) return Next.Stop', '', 'no time budget'),
    ('Retry.kt', 'val factor = 1L shl minOf(maxOf(attempt - 1, 0), 30)', 'val factor = 1L', 'no doubling'),
    ('Retry.kt', 'val step = minOf(policy.maxDelayMs, doubled)', 'val step = doubled', 'no delay cap'),
    ('Retry.kt', 'random().coerceIn(0.0, 1.0)', 'random()', 'jitter not held to 0..1'),
    ('Retry.kt', 'return if (seconds > Long.MAX_VALUE / 1000) Long.MAX_VALUE else seconds * 1000', 'return seconds * 1000', 'a huge Retry-After overflows'),
    ('Retry.kt', 'val seconds = text.toLongOrNull() ?: return Long.MAX_VALUE', 'val seconds = text.toLongOrNull() ?: return null', 'a number too big to hold is not given'),
    ('Retry.kt', 'return maxOf(0L, at - nowMs)', 'return at - nowMs', 'a past date is a negative wait'),
    ('Retry.kt', 'text.all { it in \'0\'..\'9\' }', 'text.all { it.isDigit() }', 'other scripts count as digits'),
    ('Retry.kt', 'RetrySetting.Off -> policy = policy.copy(maxAttempts = 1)', 'RetrySetting.Off -> Unit', 'off does nothing'),
    ('Retry.kt', 'if (policy.maxAttempts < 1 || policy.maxAttempts > MAX_ATTEMPTS_LIMIT) throw', 'if (false) throw', 'any attempt count'),
    ('Retry.kt', 'if (value < 0 || value > MAX_TIMEOUT_MS) throw', 'if (false) throw', 'any retry number'),
    ('Retry.kt', 'if (value < 1 || value > MAX_TIMEOUT_MS) throw', 'if (false) throw', 'any timeout'),
    ('Retry.kt', 'val total = try { Math.addExact(elapsedMs, waitMs) } catch (e: ArithmeticException) { return Next.Stop }', 'val total = elapsedMs + waitMs', 'the sum can overflow'),
    ('Retry.kt', 'runCatching { Math.multiplyExact(policy.baseDelayMs, factor) }.getOrDefault(Long.MAX_VALUE)', 'policy.baseDelayMs * factor', 'the backoff can overflow'),
    ('Retry.kt', '.replace(Regex("^[A-Za-z]+,?\\\\s+"), "")', '', 'the weekday is not dropped'),
    ('Request.kt', 'if (value == "." || value == "..") throw', 'if (false) throw', 'dot ids are accepted'),
    ('Request.kt', 'if (value.any { it.code < 0x20 || it.code == 0x7f }) throw', 'if (false) throw', 'control characters are accepted'),
    ('Request.kt', 'if (value.isEmpty()) throw', 'if (false) throw', 'an empty id is accepted'),
    ('Request.kt', 'if (!secure && host !in localHosts) throw', 'if (false) throw', 'plain http everywhere'),
    ('Request.kt', 'private val localHosts: Set<String> = setOf("localhost", "127.0.0.1", "[::1]", "10.0.2.2")', 'private val localHosts: Set<String> = setOf("localhost", "127.0.0.1", "[::1]", "10.0.2.2", "example.test")', 'one more local host'),
    ('Request.kt', 'if (m.groups[2] != null || m.groups[6] != null) throw', 'if (false) throw', 'login and query in the base'),
    ('Request.kt', 'for (item in query) if (item.name !in known) throw', 'for (item in query) if (false) throw', 'unknown query names'),
    ('Request.kt', 'for (name in info.requiredQuery) if (query.none { it.name == name }) throw', 'for (name in info.requiredQuery) if (false) throw', 'a required query value is optional'),
    ('Request.kt', 'info.body == BodyKind.NONE && body != null -> throw', 'info.body == BodyKind.NONE && false -> throw', 'a body on a call without one'),
    ('Request.kt', 'info.body == BodyKind.REQUIRED && body == null -> throw', 'info.body == BodyKind.REQUIRED && false -> throw', 'a missing required body'),
    ('Request.kt', 'private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"', 'private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~/"', 'slash is not encoded'),
    ('Request.kt', 'text.trimEnd(\'/\')', 'text', 'trailing slashes stay'),
    ('Request.kt', 'if (host.endsWith(defaultPort)) host = host.dropLast(defaultPort.length)', '', 'default port stays in the origin'),
    ('Request.kt', 'is QueryValue.Many -> value.values', 'is QueryValue.Many -> value.values.take(1)', 'a list keeps one value'),
    ('Request.kt', 'is QueryValue.Flag -> listOf(if (value.value) "true" else "false")', 'is QueryValue.Flag -> listOf(if (value.value) "1" else "0")', 'flags as numbers'),
    ('Json.kt', 'is JsonObject -> JsonObject(value.entries.sortedBy { it.key }', 'is JsonObject -> JsonObject(value.entries', 'keys not sorted'),
    ('IdempotencyKey.kt', 'if (key.isEmpty() || key.length > 64) return false', 'if (key.isEmpty() || key.length > 65) return false', 'a 65 character key'),
    ('IdempotencyKey.kt', "it == '-' || it == '_'", "it == '-'", 'underscore not allowed'),
    ('IdempotencyKey.kt', 'if (mode == IdempotencyMode.NONE || mode == IdempotencyMode.NEVER_STORED) return KeyPlacement.None', 'if (mode == IdempotencyMode.NONE) return KeyPlacement.None', 'a key for the never stored call'),
    ('IdempotencyKey.kt', 'if (info.dryRunSkipsKey && isDryRun(body)) return KeyPlacement.None', '', 'a dry run gets a key'),
    ('IdempotencyKey.kt', 'if (info.retry == RetryClass.IDEMPOTENT || info.retry == RetryClass.SAFE) return KeyPlacement.None', '', 'a read gets a made key'),
    ('IdempotencyKey.kt', 'if (mode == IdempotencyMode.BODY) KeyPlacement.Body(key) else KeyPlacement.Header(key)', 'KeyPlacement.Header(key)', 'the body mode uses the header'),
    ('IdempotencyKey.kt', 'if (supplied != null) assertValidKey(supplied)', '', 'the callers key is not checked'),
    ('IdempotencyKey.kt', 'UUID.randomUUID().toString().lowercase()', '"fixed-key"', 'the made key is always the same'),
    ('IdempotencyKey.kt', 'return !flag.isString && flag.content == "true"', 'return flag.content == "true"', 'the text true is a dry run'),
    ('Client.kt', 'if ((apiKey == null) == (tokenProvider == null)) throw', 'if (false) throw', 'any sign-in setup'),
    ('Client.kt', 'if (agent.isEmpty() || !agent.all { it.code in 0x20..0x7e }) throw', 'if (false) throw', 'any user agent'),
    ('Client.kt', 'if (value.isEmpty() || !value.all { it.code in 0x21..0x7e }) {', 'if (false) {', 'any key text'),
    ('Client.kt', 'override fun toString(): String = "OrdinatioClient($baseUrl)"', 'override fun toString(): String = "OrdinatioClient($baseUrl, ${key?.value})"', 'the client prints its key'),
    ('Client.kt', 'if (known != null && known != stale && now() - latestAt <= WINDOW_MS) return@synchronized CompletableDeferred(known)', '', 'no shared fresh token'),
    ('Client.kt', 'inflight ?: scope.async', 'scope.async', 'no single flight'),
    ('Client.kt', 'const val WINDOW_MS: Long = 5_000', 'const val WINDOW_MS: Long = 0', 'no window'),
    ('Client.kt', 'this.timeoutMs = timeoutMs ?: 30_000', 'this.timeoutMs = timeoutMs ?: 60_000', 'default timeout 60 s'),
    ('Client.kt', 'if (timeoutMs != null) assertTimeout(timeoutMs)', '', 'a bad client timeout'),
    ('Client.kt', 'resolvePolicy(listOf(retry))', '', 'a bad client retry'),
    ('Errors.kt', 'public val isRetryable: Boolean = retryClass != RetryClass.NEVER && status in RETRYABLE_STATUSES', 'public val isRetryable: Boolean = status in RETRYABLE_STATUSES', 'a never call is retryable'),
    ('Errors.kt', 'val RETRYABLE_STATUSES = setOf(429, 502, 503, 504)', 'val RETRYABLE_STATUSES = setOf(429, 503)', 'fewer retryable statuses'),
    ('Errors.kt', 'public val isConflict: Boolean get() = status == 409', 'public val isConflict: Boolean get() = status == 409 || status == 412', '412 is a conflict'),
    ('Errors.kt', 'public val outcomeUnknown: Boolean = reason != Reason.REDIRECT && retryClass != RetryClass.SAFE', 'public val outcomeUnknown: Boolean = retryClass != RetryClass.SAFE', 'a redirect is unsure'),
    ('Errors.kt', 'public val isRetryable: Boolean = reason != Reason.REDIRECT && retryClass != RetryClass.NEVER', 'public val isRetryable: Boolean = retryClass != RetryClass.NEVER', 'a redirect is retryable'),
    ('Errors.kt', 'outcomeUnknown = outcomeUnknown ?: (retryClass != RetryClass.SAFE && status >= 500)', 'outcomeUnknown = outcomeUnknown ?: (status >= 500)', 'a read is unsure on 5xx'),
    ('Errors.kt', 'requestId = headers["x-request-id"] ?: headers["x-vercel-id"]', 'requestId = headers["x-request-id"]', 'no platform request id'),
    ('Errors.kt', 'val resolved = sentCode ?: codeByStatus[status] ?: if (status >= 500) "server_error" else "unknown"', 'val resolved = sentCode ?: "unknown"', 'no status fallback'),
    ('Errors.kt', 'sentMessage ?: "The server answered $status."', 'sentMessage ?: ""', 'no fallback sentence'),
    ('Errors.kt', 'public val Throwable.isCancellation: Boolean get() = this is CancellationException', 'public val Throwable.isCancellation: Boolean get() = this is OrdinatioAbortException', 'only own aborts are cancellations'),
    ('Paging.kt', 'if (count >= paging.maxPages) throw', 'if (false) throw', 'no page cap'),
    ('Paging.kt', 'if (next == walkCursor || next in seen) throw', 'if (next == walkCursor) throw', 'two step cursor cycles'),
    ('Paging.kt', 'val cursorNow = if (start is PageStart.Cursor) walkCursor ?: start.value else null', 'val cursorNow = if (start is PageStart.Cursor) start.value else null', 'the cursor never moves'),
    ('Paging.kt', 'if (next.isNullOrEmpty()) {', 'if (next == null) {', 'an empty cursor goes on'),
    ('Paging.kt', 'if (rows.isEmpty() || reached >= (access.total?.invoke(result) ?: 0L)) done = true else page = number + 1', 'if (reached >= (access.total?.invoke(result) ?: 0L)) done = true else page = number + 1', 'an empty page goes on'),
    ('Paging.kt', 'else page = number + 1', 'else page = page + 1', 'the page after the one asked for'),
    ('Paging.kt', 'if (id != null && !seen.add(id)) continue', '', 'no dedupe'),
    ('Paging.kt', 'val id = if (paging.dedupe) access.itemId?.invoke(item) else null', 'val id = access.itemId?.invoke(item)', 'dedupe cannot be turned off'),
    ('Paging.kt', 'if (max != null && max <= 0) return emptyFlow()', '', 'maxItems 0 asks the server'),
    ('Paging.kt', 'return if (max == null) rows else rows.take(max)', 'return rows', 'no maxItems'),
    ('Paging.kt', 'val reached = number * (access.pageLimit?.invoke(result) ?: rows.size.toLong())', 'val reached = number', 'the page size is ignored'),
    ('Versioned.kt', 'if (!error.isConflict || round >= maxRounds) throw error', 'if (!error.isConflict) throw error', 'unlimited rounds'),
    ('Versioned.kt', 'round += 1', '', 'the round count never moves'),
    ('Transport.kt', '.addNetworkInterceptor(sendOnce)', '', 'NEW: no guard against a second request'),
    ('Transport.kt', '.authenticator(Authenticator.NONE)', '', 'NEW: the authenticator stays'),
    ('Transport.kt', '.proxyAuthenticator(Authenticator.NONE)', '', 'NEW: the proxy authenticator stays'),
    ('Transport.kt', 'if (marker.sends.incrementAndGet() > 1) throw RepeatBlocked(marker.first)', 'if (marker.sends.incrementAndGet() > 2) throw RepeatBlocked(marker.first)', 'NEW: a second request is allowed'),
    ('Transport.kt', 'if (response.code in FOLLOW_UP_STATUSES) marker.first = snapshot(response)', '', 'NEW: the first answer is not kept'),
    ('Transport.kt', '(300..399).toSet() + setOf(401, 407, 408, 421, 503)', '(300..399).toSet() + setOf(401, 407, 408, 421)', 'NEW: a 503 answer is not kept'),
    ('Transport.kt', 'val first = (e as? RepeatBlocked)?.first', 'val first: TransportResponse? = null', 'NEW: the kept answer is not delivered'),
    ('Transport.kt', '.tag(SendMarker::class.java, SendMarker())', '', 'NEW: a request carries no marker'),
    ('Transport.kt', 'private const val FIRST_ANSWER_LIMIT: Long = 8L * 1024 * 1024', 'private const val FIRST_ANSWER_LIMIT: Long = 1', 'NEW: the kept answer is cut short'),
    ('Retry.kt', 'val factor = 1L shl minOf(maxOf(attempt - 1, 0), 30)', 'val factor = 1L shl maxOf(attempt - 1, 0)', 'NEW: the doubling wraps around'),
    ('Retry.kt', 'maxAttempts = o.maxAttempts ?: policy.maxAttempts,', 'maxAttempts = o.maxAttempts ?: 4,', 'NEW: a layer without maxAttempts resets it'),
    ('Retry.kt', 'maxElapsedMs = o.maxElapsedMs ?: policy.maxElapsedMs,', 'maxElapsedMs = o.maxElapsedMs ?: 60_000,', 'NEW: a layer without maxElapsedMs resets it'),
    ('Client.kt', 'if (known != null && known != stale && now()', 'if (known != null && now()', 'NEW: a same token is reused'),
    ('Options.kt', 'public val sleep: suspend (Long) -> Unit = { delay(it) },', 'public val sleep: suspend (Long) -> Unit = { delay(it / 1000) },', 'NEW: the default sleep is too short'),
    ('Options.kt', 'public val random: () -> Double = { Random.nextDouble() },', 'public val random: () -> Double = { 0.0 },', 'NEW: the default random is zero'),
    ('Options.kt', 'public val random: () -> Double = { Random.nextDouble() },', 'public val random: () -> Double = { 1.0 },', 'NEW: the default random is one'),
    ('Options.kt', 'public val now: () -> Long = { System.currentTimeMillis() },', 'public val now: () -> Long = { 0L },', 'NEW: the default clock is zero'),
    ('Options.kt', 'public val generateKey: () -> String = { makeKey() },', 'public val generateKey: () -> String = { "fixed-key" },', 'NEW: the default key is fixed'),
    ('Send.kt', 'catch (e: TimeoutCancellationException) {\n        if (currentCoroutineContext().isActive) Tried.Timeout else Tried.Aborted', 'catch (e: TimeoutCancellationException) {\n        Tried.Timeout', 'NEW: an outer timeout looks like a kit timeout'),
    ('Transport.kt', 'if (name.lowercase() == "authorization" || name.lowercase() == "cookie") "•••" else value', 'if (name == "Authorization" || name == "Cookie") "•••" else value', 'NEW: the mask is case sensitive'),
    ('Transport.kt', 'body = runCatching { java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(body)).use { it.readBytes() } }.getOrDefault(body)', '', 'NEW2: a gzip body of the first answer stays packed'),
    ('Transport.kt', 'val dispatcher = okhttp3.Dispatcher(base.dispatcher.executorService).apply { maxRequests = MAX_CONCURRENT; maxRequestsPerHost = MAX_CONCURRENT }', 'val dispatcher = base.dispatcher', 'NEW2: calls wait in the queue of five'),
    ('Send.kt', 'try { call.onResponse?.invoke(meta) } catch (e: Exception) { /* dropped on purpose, see above */ }', 'call.onResponse?.invoke(meta)', 'NEW2: a throwing callback turns a success into an error'),
    ('Retry.kt', 'DateTimeFormatter.ofPattern("d MMM yyyy HH:mm:ss \'GMT\'", Locale.US)', 'DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm:ss \'GMT\'", Locale.US)', 'NEW2: a one-digit day is not read'),
    ('Retry.kt', '.appendValueReduced(ChronoField.YEAR, 2, 2, Instant.ofEpochMilli(nowMs).atZone(ZoneOffset.UTC).year - 50)', '.appendValueReduced(ChronoField.YEAR, 2, 2, 2000)', 'NEW2: a two-digit year always means 20xx'),
]

GENERATOR = [
    ('scripts/generate/models.mts', "if (pos === 'answer') kind = isRequired && !nullable ? 'plain' : 'optional';", "if (pos === 'answer') kind = 'plain';", 'every answer property is required'),
    ('scripts/generate/models.mts', "else if (isRequired) kind = nullable ? 'nullable' : 'plain';", "else if (isRequired) kind = 'plain';", 'a required nullable body property is plain'),
    ('scripts/generate/models.mts', "else kind = nullable ? 'field' : 'optional';", "else kind = 'optional';", 'a clearable property is not a field'),
    ('scripts/generate/models.mts', "if (p.kind === 'plain') write.push(", "if (p.kind === 'plain' && false) write.push(", 'a required property is not written'),
    ('scripts/generate/models.mts', "?.let { v -> ${this.enc(p.ref, 'v')} } ?: JsonNull)", "?.let { v -> ${this.enc(p.ref, 'v')} })", 'a nullable body property without null'),
    ('scripts/generate/models.mts', "is Field.Null -> put(${key}, JsonNull)", "is Field.Null -> Unit", 'a null field is left out'),
    ('scripts/generate/models.mts', "case 'int': return 'Long';", "case 'int': return 'Int';", 'whole numbers are 32 bit'),
    ('scripts/generate/models.mts', "@SerialName(${kString(p.json)}) ", "", 'no wire names'),
    ('scripts/generate/models.mts', "const serial = p.kt.replace(/`/g, '') === p.json ? '' : ", "const serial = '' + ", 'no wire names (all)'),
    ('scripts/generate/models.mts', "runCatching { input.json.decodeFromJsonElement(${c.type}.serializer(), data) }.getOrNull()?.let { return ${name}.${c.label}(it) }", "return ${name}.${c.label}(input.json.decodeFromJsonElement(${c.type}.serializer(), data))", 'the id-only form is never tried'),
    ('scripts/generate/models.mts', "`            else -> ${name}.UnknownCase(raw)`", "`            else -> throw SerializationException(\"unknown kind\")`", 'an unknown timeline kind fails'),
    ('scripts/generate/models.mts', 'export type Pos', 'export type Pos', 'CONTROL: no change, so this one must survive'),
    ('scripts/generate/models.mts', "public fun of(rawValue: String): ${name} = values.firstOrNull { it.rawValue == rawValue } ?: ${name}(rawValue)", "public fun of(rawValue: String): ${name} = values.first { it.rawValue == rawValue }", 'an unknown enum value fails'),
    ('scripts/generate/models.mts', "'    public val isKnown: Boolean get() = values.any { it.rawValue == rawValue }'", "'    public val isKnown: Boolean get() = true'", 'an unknown value counts as known'),
    ('scripts/generate/models.mts', "if (info?.kind === 'enum') return `JsonPrimitive(${expr}.wire)`;", "if (info?.kind === 'enum') return `JsonPrimitive(${expr}.name)`;", 'an enum is written by its constant name'),
    ('scripts/generate/methods.mts', "const first = cursorList ? 'PageStart.Cursor(cursor)' : 'PageStart.Page(page ?: 1L)';", "const first = cursorList ? 'PageStart.Cursor(null)' : 'PageStart.Page(1L)';", 'the callers first cursor or page is lost'),
    ('scripts/generate/methods.mts', "if (q.required) lines.push(`    query.add(QueryItem(${kString(q.wire)}, ${value}))`);", "if (q.required) lines.push(`    query.add(QueryItem(${kString(q.wire + 'x')}, ${value}))`);", 'a required query name is wrong'),
    ('scripts/generate/methods.mts', "else lines.push(`    if (${q.kt} != null) query.add(QueryItem(${kString(q.wire)}, ${value}))`);", "else lines.push(`    if (${q.kt} != null) query.add(QueryItem(${kString(q.kt)}, ${value}))`);", 'an optional query name is the Kotlin name'),
    ('scripts/generate/methods.mts', "const body = op.bodyRef === undefined ? 'null' : op.bodyRequired ? 'body.toJson()' : 'body?.toJson()';", "const body = 'null';", 'the body is never sent'),
    ('scripts/generate/methods.mts', "retry = RetryClass.${enumName(op.retry)}", "retry = RetryClass.SAFE", 'every call is a read'),
    ('scripts/generate/methods.mts', "idempotency = IdempotencyMode.${enumName(op.idempotency)}", "idempotency = IdempotencyMode.NONE", 'no call takes a key'),
    ('scripts/generate/methods.mts', "dryRunSkipsKey = ${op.dryRunSkipsKey}", "dryRunSkipsKey = false", 'a dry run gets a key'),
    ('scripts/generate/methods.mts', "repeatAnswersNotFound = ${op.repeatAnswersNotFound}", "repeatAnswersNotFound = false", 'no repeat 404 facts'),
    ('scripts/generate/methods.mts', "requiredQuery = ${list(op.queryParams.filter((q) => q.required).map((q) => q.name))}", "requiredQuery = listOf()", 'no required query values'),
    ('scripts/generate/methods.mts', "queryParams = ${list(op.queryParams.map((q) => q.name))}", "queryParams = listOf()", 'no query names'),
    ('scripts/generate/methods.mts', "path = ${kString(op.path)}", "path = ${kString(op.path + '/')}", 'a wrong path'),
    ('scripts/generate/methods.mts', "${s.status === 200 ? 'Ok' : 'Created'}(decode(", "Ok(decode(", 'two statuses both Ok'),
    ('scripts/generate/models.mts', "export const SECRET_NAME = /^(secret|", "export const SECRET_NAME = /^(zzsecret|", 'NEW: no property is masked'),
    ('scripts/generate/models.mts', "SECRET_NAME.test(p.json)", "SECRET_NAME.test(p.json) && false", 'NEW: the masking is never written'),
    ('scripts/generate/models.mts', "'PipelineCreate.stages.outcome': 'StageOutcome'", "'PipelineCreate.stages.outcomeX': 'StageOutcome'", 'NEW: the shared enum is named after its first user'),
    ('scripts/generate/methods.mts', "op.bodyRequired ? 'body.toJson()' : 'body?.toJson()'", "'body.toJson()'", 'NEW: an optional body is written as required'),
    ('scripts/generate/methods.mts', "...(op.bodyRef !== undefined && !op.bodyRequired ? [`body: ${bodyType(op)}? = null`] : []),", "", 'NEW: an optional body parameter is dropped'),
]


def run_gradle(work: pathlib.Path):
    # A mutation can make a test wait for ever; a run that takes this long counts as killed (a hang).
    try:
        p = subprocess.run(['./gradlew', 'test', '--console=plain', '-q'], cwd=work, capture_output=True, text=True, timeout=300)
        return p.returncode, p.stdout + p.stderr
    except subprocess.TimeoutExpired:
        subprocess.run(['pkill', '-f', f'{work}.*Gradle Test Executor'], capture_output=True)
        return 124, 'HANG: the tests did not finish in 300 seconds'


def run_node(work: pathlib.Path):
    p = subprocess.run(['node', '--test', 'scripts/generate.test.mts'], cwd=work, capture_output=True, text=True, timeout=300)
    return p.returncode, p.stdout + p.stderr


def classify(output: str) -> str:
    if output.startswith('HANG'):
        return 'hang'
    if 'Compilation error' in output or re.search(r'^e: ', output, re.M):
        return 'compile'
    return 'tests'


def main():
    work = pathlib.Path(sys.argv[1]).resolve()
    mode = sys.argv[2]
    first = int(sys.argv[3]) if len(sys.argv) > 3 else 0
    last = int(sys.argv[4]) if len(sys.argv) > 4 else 10**9
    base_code, base_out = run_gradle(work)
    if base_code != 0:
        print('THE COPY DOES NOT PASS BEFORE MUTATING:', base_out[-500:])
        sys.exit(2)
    if mode == 'auto':
        items = auto_mutations(work)
    elif mode == 'manual':
        items = [{'file': f'{SRC}/{f}', 'old': o, 'new': n, 'what': w} for f, o, n, w in MANUAL]
    else:
        items = [{'file': f, 'old': o, 'new': n, 'what': w} for f, o, n, w in GENERATOR]
    killed = survived = missing = 0
    for index, item in enumerate(items):
        if index < first or index > last:
            continue
        path = work / item['file']
        original = path.read_text()
        if mode == 'auto':
            lines = original.split('\n')
            lines[item['line'] - 1] = item['text']
            mutated = '\n'.join(lines)
            label = f"{item['file'].split('/')[-1]}:{item['line']} {item['old']} -> {item['new']} | {item['orig'].strip()[:90]}"
        else:
            if item['old'] not in original:
                print(f"NOTFOUND {index} {item['file']} | {item['what']}")
                missing += 1
                continue
            mutated = original.replace(item['old'], item['new'], 1)
            label = f"{item['file'].split('/')[-1]} | {item['what']}"
        only = [t for t in os.environ.get('ONLY', '').split('||') if t]
        if only and not any(t in label for t in only):
            continue
        try:
            path.write_text(mutated)
            if mode == 'generator':
                subprocess.run(['node', 'scripts/generate.mts'], cwd=work, capture_output=True, text=True)
            code, out = run_gradle(work)
            if code == 0 and mode == 'generator':
                code, out = run_node(work)
            if code == 0:
                survived += 1
                print(f'SURVIVED {index} {label}', flush=True)
            else:
                killed += 1
                print(f'KILLED({classify(out)}) {index} {label}', flush=True)
        finally:
            path.write_text(original)
            if mode == 'generator':
                subprocess.run(['node', 'scripts/generate.mts'], cwd=work, capture_output=True, text=True)
    print(json.dumps({'mode': mode, 'killed': killed, 'survived': survived, 'notfound': missing}))


if __name__ == '__main__':
    main()
