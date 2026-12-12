package io.github.pauloslash.telegram.core

import android.util.Log
import kotlinx.serialization.json.JsonObject
import java.io.File
import kotlin.concurrent.thread

/**
 * The space the plugin takes, and cleaning it up.
 *
 * - Cache ([Td.cacheDir], emptied by Android's "Clear cache"): the files TDLib downloaded (videos,
 *   thumbnails, photos), the list cache of [Tg.scan] and the log. All of it comes back by itself.
 * - Data ([Td.dataDir]): TDLib's database (the login, chats and messages) and the library. Clearing
 *   it means signing in again, so it is only shown.
 */
object Storage {
    const val PREF_LIMIT = "cache_limit_mb"
    private const val DEFAULT_LIMIT_MB = 500L
    private const val MB = 1024L * 1024
    /** Files not opened for this long go at the automatic trim. */
    private const val TTL_S = 14 * 24 * 3600
    /** Files newer than this stay at the automatic trim (the video being watched). */
    private const val IMMUNITY_S = 3600

    val limitMb: Long
        get() = runCatching { Td.settings.getString(PREF_LIMIT) }.getOrNull()?.trim()?.toLongOrNull()?.coerceAtLeast(0)
            ?: DEFAULT_LIMIT_MB

    /** What one chat (0: files of no chat, like profile photos) has on disk, by file type. */
    data class ChatUse(val chatId: Long, val size: Long, val count: Int, val byType: List<Pair<String, Long>>)

    /** The whole picture. [chats] null: TDLib is not signed in (only the folder sizes are known). */
    data class Report(
        val cacheSize: Long,
        val filesSize: Long,
        val listCacheSize: Long,
        val logSize: Long,
        val databaseSize: Long,
        val librarySize: Long,
        val chats: List<ChatUse>?,
        val types: List<String>,
    )

    fun dirSize(f: File): Long = when {
        !f.exists() -> 0L
        f.isFile -> f.length()
        else -> f.listFiles()?.sumOf { dirSize(it) } ?: 0L
    }

    private val filesDir: File get() = File(Td.cacheDir, "files")
    private val logFiles: List<File> get() = listOf(File(Td.cacheDir, "td.log"), File(Td.cacheDir, "td.log.old"))

    /** Blocking (asks TDLib when signed in). */
    fun report(): Report {
        val chats = if (Td.ready) runCatching { byChat() }.onFailure { Log.w(Td.TAG, "storage statistics", it) }.getOrNull() else null
        return Report(
            cacheSize = dirSize(Td.cacheDir),
            filesSize = dirSize(filesDir),
            listCacheSize = dirSize(Tg.scanDir),
            logSize = logFiles.sumOf { dirSize(it) },
            databaseSize = dirSize(File(Td.dataDir, "db")),
            librarySize = dirSize(File(Td.dataDir, "lib")),
            chats = chats?.first,
            types = chats?.second ?: emptyList(),
        )
    }

    /** TDLib's statistics: every chat with files, biggest first, and the file types it found. */
    private fun byChat(): Pair<List<ChatUse>, List<String>> {
        val r = Td.callBlocking(td("getStorageStatistics", "chat_limit" to 1000), 120_000)
        val types = LinkedHashSet<String>()
        val list = r.arr("by_chat").map { c ->
            val byType = c.arr("by_file_type").map { t ->
                val type = t.obj("file_type")?.type ?: ""
                if (type.isNotEmpty()) types += type
                type to t.long("size")
            }.filter { it.second > 0 }.sortedByDescending { it.second }
            ChatUse(c.long("chat_id"), c.long("size"), c.int("count"), byType)
        }.filter { it.size > 0 }.sortedByDescending { it.size }
        return list to types.toList()
    }

    private fun optimize(size: Long, ttl: Int, count: Int, immunity: Int, types: List<String>, chats: List<Long>): JsonObject =
        td(
            "optimizeStorage",
            "size" to size,
            "ttl" to ttl,
            "count" to count,
            "immunity_delay" to immunity,
            // empty would leave thumbnails and profile photos out: name every type found
            "file_types" to types.map { td(it) },
            "chat_ids" to chats,
            "exclude_chat_ids" to emptyList<Long>(),
            "return_deleted_file_statistics" to false,
            "chat_limit" to 0,
        )

    /**
     * Deletes the files of [chatIds] (0 = files of no chat), or with null every downloaded file
     * and the list cache (the log stays: TDLib keeps it at 2 MB). Blocking. Refused while a video is playing.
     */
    fun clear(chatIds: List<Long>?, alsoListCache: Boolean) {
        if (Td.activeStreams > 0) throw Exception(t("Pare o vídeo antes de limpar.", "Stop the video before clearing."))
        Stream.dropCurrent()
        if (Td.ready && (chatIds == null || chatIds.isNotEmpty())) {
            val (_, types) = byChat()
            if (types.isNotEmpty()) Td.callBlocking(optimize(0, 0, 0, 0, types, chatIds ?: emptyList()), 300_000)
        }
        if (chatIds == null) {
            // partial downloads and whatever TDLib does not count (signed out: everything)
            File(filesDir, "temp").listFiles()?.forEach { it.deleteRecursively() }
            if (!Td.ready) filesDir.listFiles()?.forEach { it.deleteRecursively() }
        }
        if (alsoListCache || chatIds == null) Tg.clearScans()
    }

    /** On sign-in: the cache trimmed to [limitMb] (least used first) and old files dropped. */
    fun autoTrim() {
        val mb = limitMb
        if (mb <= 0) return
        thread(name = "tg-trim", isDaemon = true) {
            runCatching {
                Thread.sleep(5_000)
                if (!Td.ready) return@thread
                val types = byChat().second
                if (types.isEmpty()) return@thread
                Td.callBlocking(optimize(mb * MB, TTL_S, -1, IMMUNITY_S, types, emptyList()), 300_000)
                Tg.trimScans()
            }.onFailure { Log.w(Td.TAG, "trim", it) }
        }
    }

    fun fmt(n: Long): String = Tg.fmtSize(n)

    /** "vídeos", "miniaturas"... for a TDLib file type. */
    fun typeLabel(type: String): String = when (type) {
        "fileTypeVideo" -> t("vídeos", "videos")
        "fileTypeDocument" -> t("arquivos", "files")
        "fileTypeThumbnail" -> t("miniaturas", "thumbnails")
        "fileTypePhoto" -> t("fotos", "photos")
        "fileTypeProfilePhoto" -> t("fotos de perfil", "profile photos")
        "fileTypeAnimation" -> "GIFs"
        "fileTypeVideoNote" -> t("vídeos redondos", "video notes")
        "fileTypeAudio", "fileTypeVoiceNote" -> t("áudios", "audio")
        "fileTypeSticker" -> "stickers"
        else -> type.removePrefix("fileType").lowercase()
    }
}
