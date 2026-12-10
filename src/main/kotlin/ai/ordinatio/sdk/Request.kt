package ai.ordinatio.sdk

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonElement

/** A query value. Lists repeat the name (`a=1&a=2`). */
public sealed interface QueryValue {
    public data class Text(public val value: String) : QueryValue

    public data class Number(public val value: Long) : QueryValue

    public data class Flag(public val value: Boolean) : QueryValue

    public data class Moment(public val value: Instant) : QueryValue

    public data class Many(public val values: List<String>) : QueryValue
}

/** One query value of a call, by its name in the API. */
public data class QueryItem(public val name: String, public val value: QueryValue)

/** The input of one call as plain values: path ids, query values in order, and the JSON body. */
internal class RawInput(val path: Map<String, String> = emptyMap(), val query: List<QueryItem> = emptyList(), val body: JsonElement? = null)

private val localHosts: Set<String> = setOf("localhost", "127.0.0.1", "[::1]", "10.0.2.2")
private val basePattern = Regex("^(https?)://([^/?#@]*@)?(\\[[^\\]]+\\]|[^/:?#]+)(:\\d+)?([^?#]*)([?#].*)?$", RegexOption.IGNORE_CASE)
private val originPattern = Regex("^(https?)://([^/?#]+)", RegexOption.IGNORE_CASE)

/**
 * The base URL without a trailing slash. Plain http is allowed only for a machine's own address (an emulator reaching the host),
 * so a key is never sent in the clear over a network.
 */
internal fun checkedBaseUrl(base: String): String {
    val text = base.trim()
    val m = basePattern.matchEntire(text) ?: throw OrdinatioUsageException("baseUrl must be a web address such as https://www.example.com/api/v1.")
    val secure = m.groupValues[1].lowercase() == "https"
    val host = m.groupValues[3].lowercase()
    if (!secure && host !in localHosts) throw OrdinatioUsageException("baseUrl must start with https:// (http:// is allowed only for localhost, 127.0.0.1 and 10.0.2.2).")
    if (m.groups[2] != null || m.groups[6] != null) throw OrdinatioUsageException("baseUrl must be a plain address: no query, fragment or login.")
    return text.trimEnd('/')
}

/** The scheme and host (with a port that is not the default) of an address, in lower case. Two addresses are the same place only when this text is equal. */
internal fun originOf(address: String): String {
    val m = originPattern.find(address) ?: return ""
    val scheme = m.groupValues[1].lowercase()
    var host = m.groupValues[2].lowercase()
    val defaultPort = if (scheme == "https") ":443" else ":80"
    if (host.endsWith(defaultPort)) host = host.dropLast(defaultPort.length)
    return "$scheme://$host"
}

private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

/** Percent-encodes everything but the unreserved characters, byte by byte in UTF-8. */
internal fun percentEncode(text: String): String {
    val out = StringBuilder()
    for (b in text.toByteArray(Charsets.UTF_8)) {
        val c = (b.toInt() and 0xff).toChar()
        if (c in UNRESERVED) out.append(c) else out.append('%').append("0123456789ABCDEF"[(b.toInt() shr 4) and 0xf]).append("0123456789ABCDEF"[b.toInt() and 0xf])
    }
    return out.toString()
}

private fun pathWithIds(info: OperationInfo, ids: Map<String, String>): String {
    val out = StringBuilder()
    var rest = info.path
    while (true) {
        val open = rest.indexOf('{')
        if (open < 0) break
        val close = rest.indexOf('}', open)
        if (close < 0) break
        out.append(rest, 0, open)
        val name = rest.substring(open + 1, close)
        val value = ids[name].orEmpty()
        if (value.isEmpty()) throw OrdinatioUsageException("The path id \"$name\" is missing.")
        // "." and ".." would be folded into the path by the URL rules and reach another resource.
        if (value == "." || value == "..") throw OrdinatioUsageException("The path id \"$name\" cannot be \".\" or \"..\".")
        if (value.any { it.code < 0x20 || it.code == 0x7f }) throw OrdinatioUsageException("The path id \"$name\" has a control character.")
        out.append(percentEncode(value))
        rest = rest.substring(close + 1)
    }
    return out.append(rest).toString()
}

private val isoMillis: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

private fun queryTexts(value: QueryValue): List<String> = when (value) {
    is QueryValue.Text -> listOf(value.value)
    is QueryValue.Number -> listOf(value.value.toString())
    is QueryValue.Flag -> listOf(if (value.value) "true" else "false")
    is QueryValue.Moment -> listOf(isoMillis.format(value.value))
    is QueryValue.Many -> value.values
}

private fun queryString(info: OperationInfo, query: List<QueryItem>): String {
    val known = info.queryParams.toSet()
    for (item in query) if (item.name !in known) throw OrdinatioUsageException("\"${item.name}\" is not a query value of this call.")
    for (name in info.requiredQuery) if (query.none { it.name == name }) throw OrdinatioUsageException("The query value \"$name\" is required.")
    val parts = query.flatMap { item -> queryTexts(item.value).map { "${percentEncode(item.name)}=${percentEncode(it)}" } }
    return if (parts.isEmpty()) "" else "?" + parts.joinToString("&")
}

internal fun buildUrl(base: String, info: OperationInfo, input: RawInput): String = base + pathWithIds(info, input.path) + queryString(info, input.query)

/** The JSON bytes of the body (keys sorted so the same body always gives the same bytes), or null for a call without one. */
internal fun buildBody(info: OperationInfo, body: JsonElement?): ByteArray? = when {
    info.body == BodyKind.NONE && body != null -> throw OrdinatioUsageException("This call takes no body.")
    info.body == BodyKind.REQUIRED && body == null -> throw OrdinatioUsageException("This call needs a body.")
    body == null -> null
    else -> canonicalJson(body).toByteArray(Charsets.UTF_8)
}
