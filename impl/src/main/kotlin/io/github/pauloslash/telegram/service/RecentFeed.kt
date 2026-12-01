package io.github.pauloslash.telegram.service

import io.github.pauloslash.telegram.core.Td
import io.github.pauloslash.telegram.core.Tg
import io.github.pauloslash.telegram.core.Vid
import io.github.pauloslash.telegram.core.arr
import io.github.pauloslash.telegram.core.str
import io.github.pauloslash.telegram.core.td
import java.util.Collections
import java.util.LinkedHashMap
import java.util.UUID

/**
 * The "Recentes" tab: the newest videos of all chats, newest first, from two Telegram searches
 * merged by date: real videos and video files sent as documents (optional). A chat gives at most
 * "recent_per_chat" videos to the tab, so that one busy channel does not fill it.
 *
 * Telegram's cursors only go forward, so the state of each page (cursors, videos read but not
 * shown yet, videos shown per chat) is kept in memory under the id of the next page.
 */
object RecentFeed {
    const val PREF_PER_CHAT = "recent_per_chat"
    const val PREF_FILES = "recent_files"
    private const val PAGE = 30
    private const val BATCH = 50
    /** Messages read for one page at most (a page may come short when chats hit their limit). */
    private const val MAX_READ = 600

    private class Cursor(val filter: String) {
        var offset = ""
        var done = false
        val buffer = ArrayDeque<Vid>()

        fun copy() = Cursor(filter).also { it.offset = offset; it.done = done; it.buffer.addAll(buffer) }
    }

    private class State(val videos: Cursor, val files: Cursor?, val perChat: HashMap<Long, Int>) {
        fun copy() = State(videos.copy(), files?.copy(), HashMap(perChat))
    }

    private val states: MutableMap<String, State> = Collections.synchronizedMap(
        object : LinkedHashMap<String, State>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, State>?) = size > 30
        },
    )

    private val limit: Int
        get() = Td.settings.getString(PREF_PER_CHAT)?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 5

    private val withFiles: Boolean
        get() = runCatching { Td.settings.getBoolean(PREF_FILES) }.getOrDefault(true)

    /** One page: the videos and the id of the next page ("" at the end). [pageId] "" = first page. */
    suspend fun page(pageId: String): Pair<List<Vid>, String> {
        val state = (if (pageId.isEmpty()) null else states[pageId]?.copy())
            ?: State(Cursor("searchMessagesFilterVideo"), if (withFiles) Cursor("searchMessagesFilterDocument") else null, HashMap())
        val cap = limit
        val out = ArrayList<Vid>()
        val seen = HashSet<Pair<Long, Long>>()
        var read = 0
        while (out.size < PAGE && read < MAX_READ) {
            for (c in listOfNotNull(state.videos, state.files)) {
                if (c.buffer.isEmpty() && !c.done) read += fill(c)
            }
            // the newest head of the two lists (a list still being read must have a head)
            val heads = listOfNotNull(state.videos, state.files).filter { it.buffer.isNotEmpty() }
            if (heads.isEmpty()) break
            val c = heads.maxByOrNull { it.buffer.first().date }!!
            val v = c.buffer.removeFirst()
            if (!seen.add(v.chatId to v.id)) continue
            val n = state.perChat[v.chatId] ?: 0
            if (cap > 0 && n >= cap) continue
            state.perChat[v.chatId] = n + 1
            out += v
        }
        val more = listOfNotNull(state.videos, state.files).any { !it.done || it.buffer.isNotEmpty() }
        val next = if (more) UUID.randomUUID().toString().also { states[it] = state } else ""
        return out to next
    }

    /** Reads the next batch of one search; returns how many messages were read. */
    private suspend fun fill(c: Cursor): Int {
        val r = Td.call(
            td(
                "searchMessages",
                "chat_list" to null,
                "query" to "",
                "offset" to c.offset,
                "limit" to BATCH,
                "filter" to td(c.filter),
                "chat_type_filter" to null,
                "min_date" to 0,
                "max_date" to 0,
            ),
        )
        val messages = r.arr("messages")
        // documents that are not videos are dropped by parseVid
        messages.mapNotNullTo(c.buffer) { Tg.parseVid(it) }
        c.offset = r.str("next_offset")
        if (c.offset.isEmpty() || messages.isEmpty()) c.done = true
        return messages.size
    }
}
