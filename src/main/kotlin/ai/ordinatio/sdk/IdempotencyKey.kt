package ai.ordinatio.sdk

import java.util.UUID

/** A key is 1 to 64 letters, digits, `_` or `-`. */
internal fun isValidKey(key: String): Boolean {
    if (key.isEmpty() || key.length > 64) return false
    return key.all { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' || it == '-' || it == '_' }
}

internal fun assertValidKey(key: String) {
    if (!isValidKey(key)) throw OrdinatioUsageException("An idempotency key is 1 to 64 letters, digits, \"_\" or \"-\".")
}

/** A random key from the system's secure random source. */
internal fun makeKey(): String = UUID.randomUUID().toString().lowercase()

internal sealed interface KeyPlacement {
    data object None : KeyPlacement

    data class Header(val key: String) : KeyPlacement

    data class Body(val key: String) : KeyPlacement
}

/**
 * Where the key goes for this call. Calls that make something send a key (the caller's, or a made one) so a repeat cannot make it twice.
 * A dry run that the contract says needs no key sends none unless the caller gave one. Calls with no key mode (and the one whose answer is never stored)
 * take none, and a key the caller gave for them is ignored.
 */
internal fun placeKey(info: OperationInfo, supplied: String?, body: kotlinx.serialization.json.JsonElement?, make: () -> String): KeyPlacement {
    val mode = info.idempotency
    if (mode == IdempotencyMode.NONE || mode == IdempotencyMode.NEVER_STORED) return KeyPlacement.None
    if (supplied != null) assertValidKey(supplied)
    fun place(key: String): KeyPlacement = if (mode == IdempotencyMode.BODY) KeyPlacement.Body(key) else KeyPlacement.Header(key)
    if (supplied != null) return place(supplied)
    if (info.dryRunSkipsKey && isDryRun(body)) return KeyPlacement.None
    if (info.retry == RetryClass.IDEMPOTENT || info.retry == RetryClass.SAFE) return KeyPlacement.None
    return place(make())
}

private fun isDryRun(body: kotlinx.serialization.json.JsonElement?): Boolean {
    val flag = (body as? kotlinx.serialization.json.JsonObject)?.get("dry_run") as? kotlinx.serialization.json.JsonPrimitive ?: return false
    return !flag.isString && flag.content == "true"
}
