package io.github.pauloslash.telegram.service

import io.github.pauloslash.telegram.core.ChatInfo
import io.github.pauloslash.telegram.core.Group
import io.github.pauloslash.telegram.core.Limits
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

    /** The chat's videos, newest first. */
    suspend fun videos(chatId: Long): List<Vid> = scan(chatId).vids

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
