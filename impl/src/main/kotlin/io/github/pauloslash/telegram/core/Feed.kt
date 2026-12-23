package io.github.pauloslash.telegram.core

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * The videos of a chat read a page at a time, newest first: only what is shown is asked of
 * Telegram. The videos, the video files (documents) and the GIFs are separate searches, merged by
 * message id; a page holds only the part all of them have already reached, so none is skipped.
 * Nothing is kept between pages: a page starts below a message id.
 */
class Feed(private val filters: List<String>, private val read: suspend (filter: String, from: Long, limit: Int) -> Batch) {
    class Msg(val id: Long, val date: Long, val vid: Vid?)

    /** One answer of a search; [next]: where the following one starts (0: the end). */
    class Batch(val msgs: List<Msg>, val next: Long)

    /** [next]: the page after this one starts below this id (0: no more). */
    class Result(val vids: List<Vid>, val next: Long)

    private class Source(val filter: String, var cursor: Long) {
        /** Every message from this id up is known. */
        var reached = Long.MAX_VALUE
        val found = ArrayList<Vid>()
    }

    /**
     * Up to [want] videos below the message [before] (0: from the newest), none older than [since]
     * (ms) or than the message [floor]. May come short (with a [Result.next]) in a chat whose
     * documents are mostly not videos.
     */
    suspend fun page(before: Long, want: Int, since: Long = 0, floor: Long = 0): Result {
        val sources = filters.map { Source(it, before) }
        val limit = want.coerceIn(20, 100)
        var reads = 0
        while (true) {
            val reached = sources.maxOf { it.reached }
            val ready = sources.flatMap { it.found }.filter { it.id >= reached }.distinctBy { it.id }.sortedByDescending { it.id }
            val enough = ready.size >= want || (reads >= MAX_READS && ready.isNotEmpty()) || reads >= MAX_EMPTY_READS
            if (reached == 0L || enough) {
                val out = ready.take(want)
                val next = when {
                    ready.size > want -> out.last().id
                    reached == 0L -> 0L
                    ready.size == want -> out.last().id
                    else -> reached
                }
                return Result(out, next)
            }
            // the searches that are behind (at first, all of them) go on together
            coroutineScope {
                sources.filter { it.reached == reached }.map { s -> async { advance(s, before, limit, since, floor) } }.awaitAll()
            }
            reads++
        }
    }

    private suspend fun advance(s: Source, before: Long, limit: Int, since: Long, floor: Long) {
        val b = read(s.filter, s.cursor, limit)
        var end = b.next == 0L || (s.cursor != 0L && b.next >= s.cursor)
        for (m in b.msgs) {
            if (before != 0L && m.id >= before) continue
            if (m.date < since || m.id < floor) {
                end = true
                break
            }
            m.vid?.let { s.found += it }
        }
        s.cursor = b.next
        s.reached = if (end) 0L else b.next
    }

    companion object {
        private const val MAX_READS = 20
        private const val MAX_EMPTY_READS = 60

        /** The id right after a message's own (server messages are 2^20 apart): "below it" includes it. */
        fun after(id: Long): Long = id + (1L shl 20)

        fun of(chatId: Long, gifs: Boolean) = Feed(
            listOf("searchMessagesFilterVideo", "searchMessagesFilterDocument") +
                if (gifs) listOf("searchMessagesFilterAnimation") else emptyList(),
        ) { filter, from, limit ->
            val r = Td.call(
                td(
                    "searchChatMessages",
                    "chat_id" to chatId,
                    "topic_id" to null,
                    "query" to "",
                    "sender_id" to null,
                    "from_message_id" to from,
                    "offset" to 0,
                    "limit" to limit,
                    "filter" to td(filter),
                ),
            )
            Batch(
                r.arr("messages").map { m -> Msg(m.long("id"), m.long("date") * 1000, Tg.parseVid(m)?.takeIf { gifs || !it.gif }) },
                r.long("next_from_message_id"),
            )
        }

        /** "Below this id" for the messages sent before [ms]; null when there is none. */
        suspend fun beforeDate(chatId: Long, ms: Long): Long? = try {
            after(Td.call(td("getChatMessageByDate", "chat_id" to chatId, "date" to (ms / 1000 - 1))).long("id"))
        } catch (e: TdError) {
            if (e.code == 404) null else throw e
        }
    }
}
