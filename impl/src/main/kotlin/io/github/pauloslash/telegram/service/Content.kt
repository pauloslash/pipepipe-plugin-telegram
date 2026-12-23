package io.github.pauloslash.telegram.service

import io.github.pauloslash.telegram.core.ChatInfo
import io.github.pauloslash.telegram.core.Feed
import io.github.pauloslash.telegram.core.Group
import io.github.pauloslash.telegram.core.Limits
import io.github.pauloslash.telegram.core.Lists
import io.github.pauloslash.telegram.core.Scan
import io.github.pauloslash.telegram.core.Td
import io.github.pauloslash.telegram.core.Tg
import io.github.pauloslash.telegram.core.Vid
import io.github.pauloslash.telegram.core.td
import io.github.pauloslash.telegram.core.arr
import io.github.pauloslash.telegram.core.str
import io.github.pauloslash.telegram.core.long
import kotlinx.coroutines.runBlocking
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import java.util.concurrent.ConcurrentHashMap

/** Reading chats (blocking: the extractors run on background threads). */
object Content {
    private val chats = ConcurrentHashMap<Long, ChatInfo>()

    fun <T> blocking(block: suspend () -> T): T = runBlocking {
        try {
            Td.ensureReady()
        } catch (e: Td.NotSignedIn) {
            throw ContentNotAvailableException(e.message)
        }
        block()
    }

    suspend fun chat(id: Long): ChatInfo = chats[id] ?: Tg.chat(id).also { chats[id] = it }

    suspend fun title(id: Long): String = runCatching { chat(id).title }.getOrDefault("Telegram")

    private val showGifs: Boolean get() = runCatching { Td.settings.getBoolean("gifs") }.getOrDefault(false)

    suspend fun scan(chatId: Long, texts: Boolean = false): Scan =
        Tg.scan(chatId, texts, limit = Limits.main, gifs = showGifs)

    // ------------------------------------------------------------------ read by pages

    private const val TTL = 10 * 60 * 1000L
    /** Lists of one page of the "playlists" (each period costs a few requests). */
    private const val PERIODS_PAGE = 8
    private const val CHUNKS_READ = 500

    private val bigCache = ConcurrentHashMap<Long, Pair<Long, Boolean>>()
    private val floorCache = ConcurrentHashMap<Long, Pair<Long, Long>>()

    /** A setting that changes the lists: what was worked out with the old one is forgotten. */
    fun forgetLists() {
        bigCache.clear()
        floorCache.clear()
    }

    private fun feed(chatId: Long) = Feed.of(chatId, showGifs)

    /** "The last N videos" of the settings (no limit: Int.MAX_VALUE). */
    private val maxVideos: Int
        get() = Limits.main.let { if (it.startsWith("n")) Limits.count(it) else Int.MAX_VALUE }

    /** Where a page starts: below the message [before] (0: the newest), after [shown] videos. */
    class Cursor(val before: Long, val shown: Int) {
        override fun toString() = "$before.$shown"

        companion object {
            val START = Cursor(0, 0)
            fun of(s: String?): Cursor {
                val p = s.orEmpty().split('.')
                return Cursor(p[0].toLongOrNull() ?: return START, p.getOrNull(1)?.toIntOrNull() ?: 0)
            }
        }
    }

    /** One page of [items] and the cursor of the next one (null: the end). */
    class PageOf<T>(val items: List<T>, val next: Cursor?)

    /** One page of the chat's videos, newest first, up to the limit of the settings or [max]. */
    suspend fun videos(chatId: Long, at: Cursor, size: Int, max: Int = maxVideos, since: Long = Limits.since(Limits.main), floor: Long = 0): PageOf<Vid> {
        val want = minOf(size, max - at.shown)
        if (want <= 0) return PageOf(emptyList(), null)
        val r = feed(chatId).page(at.before, want, since, floor)
        val shown = at.shown + r.vids.size
        return PageOf(r.vids, if (r.next == 0L || shown >= max) null else Cursor(r.next, shown))
    }

    /** The chat is split in lists: the setting is on and it has more than [Lists.BIG] videos. */
    suspend fun split(chatId: Long): Boolean {
        if (!Lists.on) return false
        val now = System.currentTimeMillis()
        bigCache[chatId]?.let { (at, big) -> if (now - at < TTL) return big }
        val big = videos(chatId, Cursor.START, Lists.BIG + 1).items.size > Lists.BIG
        bigCache[chatId] = now to big
        return big
    }

    /** A list of a split chat: its key, its newest video (for the picture) and its size (-1: not known). */
    class ListOf(val key: Lists.Key, val first: Vid, val size: Long)

    /** One page of the lists of a chat, newest first; only what they need is read. */
    suspend fun lists(chatId: Long, at: Cursor): PageOf<ListOf> = if (Lists.byCount) chunks(chatId, at) else periods(chatId, at)

    /** By period: the newest video of each one is found by date, jumping over the others. */
    private suspend fun periods(chatId: Long, at: Cursor): PageOf<ListOf> {
        val since = Limits.since(Limits.main)
        val floor = floor(chatId)
        val months = Lists.months
        val out = ArrayList<ListOf>()
        var before = at.before
        while (out.size < PERIODS_PAGE) {
            val r = feed(chatId).page(before, 1, since, floor)
            val v = r.vids.firstOrNull()
            if (v == null) {
                if (r.next == 0L) return PageOf(out, null)
                before = r.next
                continue
            }
            val p = Lists.periodOf(v.date, months)
            // (a chat whose dates and ids disagree must not give the same list twice)
            if (out.lastOrNull()?.key != p) out += ListOf(p, v, -1)
            before = Feed.beforeDate(chatId, p.start())?.let { minOf(it, v.id) } ?: return PageOf(out, null)
        }
        return PageOf(out, Cursor(before, 0))
    }

    /** By number of videos: these are read (some lists at a time) to know where each one starts. */
    private suspend fun chunks(chatId: Long, at: Cursor): PageOf<ListOf> {
        val n = Lists.count
        val size = n * (CHUNKS_READ / n).coerceAtLeast(1)
        val first = videos(chatId, at, size)
        val vids = ArrayList(first.items)
        var next = first.next
        // at least one whole list (a read comes short among many documents that are not videos)
        while (vids.size < n) {
            val more = videos(chatId, next ?: break, size - vids.size)
            vids += more.items
            next = more.next
        }
        var parts = vids.chunked(n)
        // The page came short: a list cut in the middle is left for the next page
        if (next != null && parts.size > 1 && parts.last().size < n) {
            parts = parts.dropLast(1)
            next = Cursor(parts.last().last().id, at.shown + parts.size * n)
        }
        return PageOf(parts.map { ListOf(Lists.chunk(it), it.first(), it.size.toLong()) }, next)
    }

    /** The oldest message of "the last N videos" (0: no such limit), for the lists by period. */
    private suspend fun floor(chatId: Long): Long {
        val max = maxVideos
        if (max == Int.MAX_VALUE) return 0
        val now = System.currentTimeMillis()
        floorCache[chatId]?.let { (at, id) -> if (now - at < TTL) return id }
        var id = 0L
        var at: Cursor? = Cursor.START
        while (at != null) {
            val r = videos(chatId, at, 1000)
            r.items.lastOrNull()?.let { id = it.id }
            at = r.next
        }
        floorCache[chatId] = now to id
        return id
    }

    /** One page of the videos of a list, newest first. */
    suspend fun listVideos(chatId: Long, key: Lists.Key, at: Cursor, size: Int): PageOf<Vid> = when (key) {
        is Lists.Chunk -> videos(chatId, if (at.before == 0L) Cursor(Feed.after(key.newest), 0) else at, size, key.count, 0)
        is Lists.Period -> {
            val since = maxOf(key.start(), Limits.since(Limits.main))
            val end = key.end()
            val from = when {
                at.before != 0L -> at
                end > System.currentTimeMillis() -> Cursor.START
                else -> Feed.beforeDate(chatId, end)?.let { Cursor(it, 0) }
            }
            if (from == null) PageOf(emptyList(), null) else videos(chatId, from, size, Int.MAX_VALUE, since, floor(chatId))
        }
    }

    // ------------------------------------------------------------------ groups (the whole chat read)

    /**
     * The chat's videos grouped like tgsource does ("auto": albums, hashtags, names in the
     * captions, a cover photo before the episodes...). Empty when the chat has no such grouping.
     */
    suspend fun groups(chatId: Long): List<Group> {
        var s = scan(chatId)
        val mode = Tg.detect(s)
        if (mode == "none") return emptyList()
        if (Tg.needsTexts(mode)) s = scan(chatId, texts = true)
        return Tg.group(s, mode, null, title(chatId))
    }

    suspend fun group(chatId: Long, key: String): Group =
        groups(chatId).firstOrNull { it.key == key }
            ?: throw ContentNotAvailableException("Grupo não encontrado: $key")

    /** Videos of all chats matching [query] (empty: the most recent ones). */
    suspend fun searchVideos(query: String, offset: String): Pair<List<Vid>, String> {
        val r = Td.call(
            td(
                "searchMessages",
                "chat_list" to null,
                "query" to query,
                "offset" to offset,
                "limit" to 50,
                "filter" to td("searchMessagesFilterVideo"),
                "chat_type_filter" to null,
                "min_date" to 0,
                "max_date" to 0,
            ),
        )
        return r.arr("messages").mapNotNull { Tg.parseVid(it) } to r.str("next_offset")
    }

    /** Videos of one chat matching [query], from message [from] back. */
    suspend fun searchChat(chatId: Long, query: String, from: Long): Pair<List<Vid>, Long> {
        val r = Td.call(
            td(
                "searchChatMessages",
                "chat_id" to chatId,
                "topic_id" to null,
                "query" to query,
                "sender_id" to null,
                "from_message_id" to from,
                "offset" to 0,
                "limit" to 50,
                "filter" to td("searchMessagesFilterVideo"),
            ),
        )
        return r.arr("messages").mapNotNull { Tg.parseVid(it) } to r.long("next_from_message_id")
    }

    /** Chats matching [query]: yours first, then public ones. */
    suspend fun searchChats(query: String): List<ChatInfo> {
        val ids = LinkedHashSet<Long>()
        runCatching { Td.call(td("searchChats", "query" to query, "limit" to 50)) }.getOrNull()
            ?.let { ids.addAll(longs(it, "chat_ids")) }
        runCatching { Td.call(td("searchPublicChats", "query" to query)) }.getOrNull()
            ?.let { ids.addAll(longs(it, "chat_ids")) }
        return ids.mapNotNull { runCatching { chat(it) }.getOrNull() }
    }

    private fun longs(o: kotlinx.serialization.json.JsonObject, k: String): List<Long> =
        (o[k] as? kotlinx.serialization.json.JsonArray)?.mapNotNull {
            (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
        } ?: emptyList()
}
