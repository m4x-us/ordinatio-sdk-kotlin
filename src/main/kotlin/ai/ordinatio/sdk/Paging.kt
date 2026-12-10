package ai.ordinatio.sdk

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take

/** How a list walk is bounded. */
public data class PagingOptions(
    /** A safety cap. Walking past it throws [OrdinatioPagingException] instead of ending quietly. Default 1000. */
    public val maxPages: Int = 1000,
    /** Stop quietly after this many rows (rows walks only). */
    public val maxItems: Int? = null,
    /** A list changes while it is walked, so a row can come twice. Rows with an id already seen are skipped. Default true. */
    public val dedupe: Boolean = true,
)

/** Where a walk starts: the cursor the caller gave (cursor lists) or the page number (page lists). */
public sealed interface PageStart {
    public data class Cursor(public val value: String?) : PageStart

    public data class Page(public val number: Long) : PageStart
}

/** How to read one list answer: its rows, the next cursor (cursor lists), the page number, size and total (page-number lists), and the id of a row. */
internal class PageAccess<P, I>(
    val rows: (P) -> List<I>,
    val nextCursor: ((P) -> String?)? = null,
    val pageNumber: ((P) -> Long?)? = null,
    val pageLimit: ((P) -> Long?)? = null,
    val total: ((P) -> Long?)? = null,
    val itemId: ((I) -> String?)? = null,
)

/**
 * Every page of a list, as the full answers. The first request uses the caller's own cursor or page; after that the cursor or page number comes from the server.
 * Cancelling the collector ends the walk.
 */
internal fun <P, I> pageFlow(start: PageStart, paging: PagingOptions, access: PageAccess<P, I>, fetch: suspend (cursor: String?, page: Long) -> P): Flow<P> = flow {
    var count = 0
    var page = (start as? PageStart.Page)?.number ?: 1L
    var walkCursor: String? = null
    val seen = HashSet<String>()
    var done = false
    while (!done) {
        if (count >= paging.maxPages) throw OrdinatioPagingException("The list went past ${paging.maxPages} pages. Raise maxPages if that is expected.")
        val isCursorList = start is PageStart.Cursor
        val cursorNow = if (start is PageStart.Cursor) walkCursor ?: start.value else null
        val result = fetch(cursorNow, page)
        count += 1
        if (isCursorList) {
            val next = access.nextCursor?.invoke(result)
            if (next.isNullOrEmpty()) {
                done = true
            } else {
                if (next == walkCursor || next in seen) throw OrdinatioPagingException("The server sent a cursor it had sent before.")
                seen.add(next)
                walkCursor = next
            }
        } else {
            val rows = access.rows(result)
            val number = access.pageNumber?.invoke(result) ?: page
            val reached = number * (access.pageLimit?.invoke(result) ?: rows.size.toLong())
            if (rows.isEmpty() || reached >= (access.total?.invoke(result) ?: 0L)) done = true else page = number + 1
        }
        emit(result)
    }
}

/** Every row of a list, page after page. The call options apply to every page request, and cancelling the collector ends the walk. */
internal fun <P, I> itemFlow(pages: Flow<P>, access: PageAccess<P, I>, paging: PagingOptions): Flow<I> {
    val max = paging.maxItems
    if (max != null && max <= 0) return emptyFlow()
    val rows: Flow<I> = flow {
        val seen = HashSet<String>()
        pages.collect { page ->
            for (item in access.rows(page)) {
                val id = if (paging.dedupe) access.itemId?.invoke(item) else null
                if (id != null && !seen.add(id)) continue
                emit(item)
            }
        }
    }
    return if (max == null) rows else rows.take(max)
}
