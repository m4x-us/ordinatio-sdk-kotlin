package ai.ordinatio.sdk

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Locale

/** The longest timeout or wait a setting may name, in milliseconds (about 24 days). Every retry number is held to it, so adding two of them can never overflow. */
internal const val MAX_TIMEOUT_MS: Long = Int.MAX_VALUE.toLong()

/** The most tries a policy may allow. */
internal const val MAX_ATTEMPTS_LIMIT: Int = 1000

internal fun assertTimeout(value: Long): Long {
    if (value < 1 || value > MAX_TIMEOUT_MS) throw OrdinatioUsageException("timeoutMs must be a number from 1 to $MAX_TIMEOUT_MS.")
    return value
}

/**
 * Later layers win: the call's setting beats the client's, which beats the defaults. A null value does not erase a default.
 * `Off` means one try, and a later layer may still raise it. A number that cannot work is a usage error.
 */
internal fun resolvePolicy(layers: List<RetrySetting?>): RetryPolicy {
    var policy = RetryPolicy.DEFAULT
    for (layer in layers) {
        when (layer) {
            null -> continue
            RetrySetting.Off -> policy = policy.copy(maxAttempts = 1)
            is RetrySetting.Custom -> {
                val o = layer.overrides
                policy = policy.copy(
                    maxAttempts = o.maxAttempts ?: policy.maxAttempts,
                    baseDelayMs = o.baseDelayMs ?: policy.baseDelayMs,
                    maxDelayMs = o.maxDelayMs ?: policy.maxDelayMs,
                    maxElapsedMs = o.maxElapsedMs ?: policy.maxElapsedMs,
                    maxRetryAfterMs = o.maxRetryAfterMs ?: policy.maxRetryAfterMs,
                    minDelayMs = o.minDelayMs ?: policy.minDelayMs,
                )
            }
        }
    }
    if (policy.maxAttempts < 1 || policy.maxAttempts > MAX_ATTEMPTS_LIMIT) throw OrdinatioUsageException("retry.maxAttempts must be a whole number from 1 to $MAX_ATTEMPTS_LIMIT.")
    val numbers = listOf("baseDelayMs" to policy.baseDelayMs, "maxDelayMs" to policy.maxDelayMs, "maxElapsedMs" to policy.maxElapsedMs, "maxRetryAfterMs" to policy.maxRetryAfterMs, "minDelayMs" to policy.minDelayMs)
    for ((name, value) in numbers) {
        if (value < 0 || value > MAX_TIMEOUT_MS) throw OrdinatioUsageException("retry.$name must be a number of milliseconds from 0 to $MAX_TIMEOUT_MS.")
    }
    return policy
}

private val FULL_YEAR_FORMATS: List<DateTimeFormatter> = listOf(
    DateTimeFormatter.ofPattern("d MMM yyyy HH:mm:ss 'GMT'", Locale.US),
    DateTimeFormatter.ofPattern("MMM d HH:mm:ss yyyy", Locale.US),
)

/** The obsolete format with a two-digit year. As the HTTP rules say, a year that would be more than 50 years ahead of now is the latest year in the past with the same last two digits. */
private fun twoDigitYearFormat(nowMs: Long): DateTimeFormatter = DateTimeFormatterBuilder()
    .parseCaseInsensitive()
    .appendPattern("d-MMM-")
    .appendValueReduced(ChronoField.YEAR, 2, 2, Instant.ofEpochMilli(nowMs).atZone(ZoneOffset.UTC).year - 50)
    .appendPattern(" HH:mm:ss 'GMT'")
    .toFormatter(Locale.US)

private fun httpDate(text: String, nowMs: Long): Long? {
    // The day of the week is dropped: it adds nothing, and a wrong one must not make a good date fail.
    val rest = text.replace(Regex("^[A-Za-z]+,?\\s+"), "").replace(Regex("\\s+"), " ")
    for (format in FULL_YEAR_FORMATS + twoDigitYearFormat(nowMs)) {
        val parsed = runCatching { LocalDateTime.parse(rest, format) }.getOrNull() ?: continue
        return parsed.toInstant(ZoneOffset.UTC).toEpochMilli()
    }
    return null
}

/**
 * `Retry-After` as whole seconds or as an HTTP date, in milliseconds from now. A missing, negative, fractional or unreadable value is "not given" (null).
 * A date in the past is 0. A number too large to hold counts as the largest number, so the caller's cap ends the retrying.
 */
internal fun parseRetryAfter(value: String?, nowMs: Long): Long? {
    if (value == null) return null
    val text = value.trim()
    if (text.isNotEmpty() && text.all { it in '0'..'9' }) {
        val seconds = text.toLongOrNull() ?: return Long.MAX_VALUE
        return if (seconds > Long.MAX_VALUE / 1000) Long.MAX_VALUE else seconds * 1000
    }
    val at = httpDate(text, nowMs) ?: return null
    return maxOf(0L, at - nowMs)
}

/** What went wrong with one try. */
internal sealed interface TryFailure {
    data class Status(val status: Int, val retryAfterMs: Long?) : TryFailure

    data object Network : TryFailure

    data object Timeout : TryFailure
}

/**
 * Whether a failed try may be repeated. Reads and calls that do the same thing twice (`SAFE`, `IDEMPOTENT`) may be repeated after a rate limit, a gateway status or no answer.
 * A call that makes something (`WITH_KEY`) may only be repeated with its Idempotency-Key, and a bare gateway status counts only when the server said when to come back.
 * A `NEVER` call is never repeated: the first try may have worked.
 */
internal fun mayRetry(retryClass: RetryClass, hasKey: Boolean, failure: TryFailure): Boolean {
    if (retryClass == RetryClass.NEVER) return false
    if (retryClass == RetryClass.WITH_KEY && !hasKey) return false
    if (failure !is TryFailure.Status) return true
    if (failure.status == 429) return true
    if (failure.status != 502 && failure.status != 503 && failure.status != 504) return false
    return if (retryClass == RetryClass.WITH_KEY) failure.retryAfterMs != null else true
}

/** Full jitter: a random wait between zero and the capped exponential step. */
internal fun backoffMs(policy: RetryPolicy, attempt: Int, random: () -> Double): Long {
    val factor = 1L shl minOf(maxOf(attempt - 1, 0), 30)
    val doubled = runCatching { Math.multiplyExact(policy.baseDelayMs, factor) }.getOrDefault(Long.MAX_VALUE)
    val step = minOf(policy.maxDelayMs, doubled)
    val point = Math.floor(random().coerceIn(0.0, 1.0) * step.toDouble())
    return if (point >= Long.MAX_VALUE.toDouble()) Long.MAX_VALUE else point.toLong()
}

internal sealed interface Next {
    data class Retry(val waitMs: Long) : Next

    data object Stop : Next
}

/** The wait before the next try, or the decision to stop (too many tries, too long, or a server wait that is too long). */
internal fun planNext(policy: RetryPolicy, attempt: Int, elapsedMs: Long, failure: TryFailure, retryClass: RetryClass, hasKey: Boolean, random: () -> Double): Next {
    if (attempt >= policy.maxAttempts) return Next.Stop
    if (!mayRetry(retryClass, hasKey, failure)) return Next.Stop
    val asked = (failure as? TryFailure.Status)?.retryAfterMs
    if (asked != null && asked > policy.maxRetryAfterMs) return Next.Stop
    val waitMs = maxOf(asked ?: backoffMs(policy, attempt, random), policy.minDelayMs)
    val total = try { Math.addExact(elapsedMs, waitMs) } catch (e: ArithmeticException) { return Next.Stop }
    if (total > policy.maxElapsedMs) return Next.Stop
    return Next.Retry(waitMs)
}
