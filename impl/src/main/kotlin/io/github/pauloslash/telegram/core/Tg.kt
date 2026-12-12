package io.github.pauloslash.telegram.core

import android.util.Log
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.ObjectStreamClass
import java.io.Serializable
import java.security.MessageDigest
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap

/** A video of a chat (a video message, a video file sent as a document: mkv..., or a Telegram GIF). */
data class Vid(
    val chatId: Long,
    val id: Long,
    val date: Long,
    val caption: String,
    val name: String,
    val size: Long,
    val mime: String,
    val duration: Int,
    val height: Int,
    val album: Long,
    val fileId: Int,
    val thumbFileId: Int,
    /** Versions Telegram made of the video (other resolutions/codecs): `alternative_videos`. */
    val alts: List<VidFile> = emptyList(),
    /** A Telegram GIF (an MP4 without sound): only listed when the source asks for them. */
    val gif: Boolean = false,
) : Serializable {
    /** The original file plus its alternative versions, each file once, highest first. */
    val qualities: List<VidFile>
        get() = (listOf(VidFile(fileId, height, size, "")) + alts)
            .distinctBy { it.fileId }
            .sortedWith(compareByDescending<VidFile> { it.height }.thenBy { if (it.fileId == fileId) 0 else 1 })

    /** The quality the player opens by default (see [Quality]). */
    val preferred: VidFile get() = Quality.order(qualities).first()
}

/** One file of a video: the original or one of Telegram's alternative versions. */
data class VidFile(val fileId: Int, val height: Int, val size: Long, val codec: String) : Serializable {
    val label: String
        get() = listOfNotNull(
            height.takeIf { it > 0 }?.let { "${it}p" },
            Tg.fmtSize(size),
            codec.takeIf { it.isNotEmpty() && it != "h264" },
        ).joinToString(" · ")
}

/**
 * The highest quality the player opens by default (a setting shared by all anime sources). The
 * others stay in the player's quality list.
 */
object Quality {
    const val PREF = "video_quality"
    const val DEFAULT = "max"
    val VALUES = listOf("max", "1080", "720", "480", "360", "min")

    fun labels() = arrayOf(
        t("Máxima disponível", "Highest available"),
        t("Até 1080p", "Up to 1080p"),
        t("Até 720p", "Up to 720p"),
        t("Até 480p", "Up to 480p"),
        t("Até 360p", "Up to 360p"),
        t("Mínima disponível", "Lowest available"),
    )

    fun valid(v: String?) = v?.takeIf { it in VALUES } ?: DEFAULT

    val current: String get() = runCatching { valid(Td.settings.getString(PREF)) }.getOrDefault(DEFAULT)

    /**
     * [qs] (highest first) with the one to open by default first: the highest one up to the cap of
     * [setting] (the lowest one when all are above it); the others follow, highest first.
     */
    fun order(qs: List<VidFile>, setting: String = current): List<VidFile> {
        if (qs.size < 2) return qs
        val pick = when (setting) {
            "max" -> qs.first()
            "min" -> qs.last()
            else -> {
                val cap = setting.toIntOrNull() ?: Int.MAX_VALUE
                qs.firstOrNull { it.height in 1..cap } ?: qs.last()
            }
        }
        return listOf(pick) + (qs - pick)
    }

    /**
     * The versions the player may use: none above the limit (the player picks by its own
     * "default resolution", so a version left in the list could be opened). The chosen one first.
     */
    fun capped(qs: List<VidFile>, setting: String = current): List<VidFile> {
        val ordered = order(qs, setting)
        if (setting == "max" || ordered.size < 2) return ordered
        val pick = ordered.first()
        val limit = if (setting == "min") pick.height else maxOf(setting.toIntOrNull() ?: Int.MAX_VALUE, pick.height)
        // versions of unknown height (0) cannot be judged: only the chosen one stays then
        return ordered.filter { it == pick || it.height in 1..limit }
    }
}

data class ChatInfo(val id: Long, val title: String, val username: String, val photoFileId: Int, val kind: String)

/** A photo (photoFileId != 0) or a text message: covers and descriptions. */
data class Note(val id: Long, val album: Long, val caption: String, val photoFileId: Int) : Serializable

/** What a scan of a chat found, newest first. */
data class Scan(val vids: List<Vid>, val notes: List<Note>)

/** A group of videos: one anime of the catalog. [cover] is the id of its cover photo message (0: none). */
data class Group(val key: String, val name: String, val vids: List<Vid>, val cover: Long = 0, val description: String = "")

/**
 * How far back a chat is read (big chats): everything up to the hard cap, the last N messages, or
 * the last N days. Values: "all", "n<count>", "d<days>".
 */
object Limits {
    const val HARD_CAP = 6000
    val VALUES = listOf("all", "n300", "n1000", "n3000", "d30", "d90", "d180", "d365")
    const val DEFAULT = "all"
    const val PREF = "scan_limit"

    fun labels() = arrayOf(
        t("Tudo (até $HARD_CAP mensagens)", "Everything (up to $HARD_CAP messages)"),
        t("Últimas 300 mensagens", "Last 300 messages"),
        t("Últimas 1000 mensagens", "Last 1000 messages"),
        t("Últimas 3000 mensagens", "Last 3000 messages"),
        t("Últimos 30 dias", "Last 30 days"),
        t("Últimos 90 dias", "Last 90 days"),
        t("Últimos 6 meses", "Last 6 months"),
        t("Último ano", "Last year"),
    )

    fun valid(v: String?) = v?.takeIf { it in VALUES } ?: DEFAULT

    /** At most this many messages; [full]: the whole chat split in parts (see [Parts]) reads up to [Parts.FULL_CAP]. */
    fun count(v: String, full: Boolean = false): Int {
        val cap = if (full) Parts.FULL_CAP else HARD_CAP
        return if (v.startsWith("n")) (v.drop(1).toIntOrNull() ?: cap).coerceAtMost(cap) else cap
    }

    /** Only messages from this moment on (ms; 0: no date limit). */
    fun since(v: String): Long =
        if (v.startsWith("d")) System.currentTimeMillis() - (v.drop(1).toLongOrNull() ?: 0L) * 24 * 3600 * 1000 else 0L

    /** The setting of the main "Telegram" source (shared by both extensions). */
    val main: String get() = runCatching { valid(Td.settings.getString(PREF)) }.getOrDefault(DEFAULT)
}

/**
 * "The whole chat as one" split in parts, from the first post to the last: manga chapters of at most
 * [size] pages (the GIFs a manga of their own, in chapters of [size] GIFs), or animes of at most
 * [size] episodes ("Part 1", "Part 2"...). Parts count from the oldest post, so they don't change
 * when new posts arrive: only the last one grows. The names end with the dates they cover.
 * The chat is read further back than usual: "Everything" goes up to [FULL_CAP] messages.
 */
object Parts {
    const val PREF_ON = "parts"
    const val PREF_SIZE = "part_size"
    const val DEFAULT_SIZE = 100
    const val FULL_CAP = 30000

    /** The size of a part from the settings, or 0 when off. */
    fun size(on: String?, size: String?): Int = if (on == "on") valid(size) else 0

    fun valid(size: String?): Int = size?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.coerceAtMost(5000) ?: DEFAULT_SIZE

    private fun fmt(ms: Long): String = java.text.SimpleDateFormat(t("dd/MM/yyyy", "yyyy-MM-dd"), java.util.Locale.ROOT).format(java.util.Date(ms))

    /** "first date – last date", one date when both are the same day. */
    fun span(from: Long, to: Long): String {
        val a = fmt(minOf(from, to))
        val b = fmt(maxOf(from, to))
        return if (a == b) a else "$a – $b"
    }

    /** " (first date – last date)": the end of a part's name. */
    fun range(from: Long, to: Long): String = " (${span(from, to)})"

    fun labels() = arrayOf(t("Não dividir", "Don't split"), t("Dividir em partes", "Split in parts"))
}

/**
 * How chapters/episodes get their numbers. Every item always gets a number of its own (never -1 and
 * never the same twice): the apps read a number out of the name when it is -1 ("Post 1234", a year
 * in the caption...), and Suwayomi carries the read state between items with the same number, so a
 * missing or repeated number ends up marking many items as read.
 * - "auto": the numbers in the captions when every item has one and none repeats, otherwise 1, 2,
 *   3... in posting order
 * - "order": always 1, 2, 3... in posting order
 * - "caption": the caption's number; an item without one (or repeating one) goes right after the
 *   previous one (5 → 5.01)
 */
object Numbering {
    val VALUES = listOf("auto", "order", "caption")
    const val DEFAULT = "auto"
    const val PREF = "numbering"

    fun labels() = arrayOf(
        t("Automático: número da legenda se todos tiverem e não repetir, senão ordem de postagem", "Automatic: the caption's number if every item has one and none repeats, else posting order"),
        t("Sempre pela ordem de postagem (1, 2, 3…)", "Always by posting order (1, 2, 3…)"),
        t("Sempre pelo número da legenda", "Always by the caption's number"),
    )

    fun valid(v: String?) = v?.takeIf { it in VALUES } ?: DEFAULT

    /** [items] with their numbers, newest/highest first. [id] gives the posting order. */
    fun <T> number(items: List<T>, id: (T) -> Long, parsed: (T) -> Float?, mode: String): List<Pair<Float, T>> {
        val asc = items.sortedBy(id)
        val nums = asc.map(parsed)
        val useCaption = when (valid(mode)) {
            "order" -> false
            "caption" -> nums.any { it != null }
            else -> nums.all { it != null } && nums.toSet().size == nums.size
        }
        val out = if (!useCaption) {
            asc.mapIndexed { i, it -> (i + 1).toFloat() to it }
        } else {
            val used = HashSet<Float>()
            var last = 0f
            asc.mapIndexed { i, it ->
                var n = nums[i]?.takeIf { v -> v !in used } ?: (last + 0.01f)
                while (n in used) n += 0.01f
                n = Math.round(n * 100) / 100f
                used.add(n)
                last = n
                n to it
            }
        }
        return out.sortedWith(compareByDescending<Pair<Float, T>> { it.first }.thenByDescending { id(it.second) })
    }
}

object Tg {
    private const val SCAN_LIMIT = 3000
    private const val SCAN_TTL = 10 * 60 * 1000L
    /**
     * A scan saved on disk is completed with the new messages; after "full_rescan_hours" (5 by
     * default) it is read again whole, which drops deleted messages and takes edits. 0 = always whole.
     */
    const val PREF_RESCAN = "full_rescan_hours"
    private const val DEFAULT_RESCAN_H = 5.0

    private val diskTtl: Long
        get() = ((runCatching { Td.settings.getString(PREF_RESCAN) }.getOrNull()?.trim()?.replace(',', '.')?.toDoubleOrNull()
            ?.coerceAtLeast(0.0) ?: DEFAULT_RESCAN_H) * 3600_000).toLong()
    /** Saved scans not used for this long are deleted by [trimScans]. */
    private const val DISK_KEEP = 14 * 24 * 3600 * 1000L
    private const val SCAN_FORMAT = 1
    private val VIDEO_EXT = Regex("""\.(mp4|mkv|webm|avi|mov|m4v|ts|flv|wmv|3gp)$""", RegexOption.IGNORE_CASE)

    private val scans = ConcurrentHashMap<String, Pair<Long, Scan>>()

    // ------------------------------------------------------------------ chats

    fun chatInfo(c: JsonObject): ChatInfo {
        val type = c.obj("type")
        val kind = when (type?.type) {
            "chatTypeSupergroup" -> if (type.bool("is_channel")) "channel" else "group"
            "chatTypeBasicGroup" -> "group"
            "chatTypePrivate", "chatTypeSecret" -> "private"
            else -> ""
        }
        return ChatInfo(c.long("id"), c.str("title"), "", c.obj("photo")?.obj("small")?.int("id") ?: 0, kind)
    }

    suspend fun chat(id: Long): ChatInfo = chatInfo(Td.call(td("getChat", "chat_id" to id)))

    /** The public @username of a chat (channels and supergroups), or "". */
    suspend fun username(chatId: Long): String {
        val type = Td.call(td("getChat", "chat_id" to chatId)).obj("type") ?: return ""
        if (type.type != "chatTypeSupergroup") return ""
        val sg = Td.call(td("getSupergroup", "supergroup_id" to type.long("supergroup_id")))
        val names = sg.obj("usernames")?.get("active_usernames") as? kotlinx.serialization.json.JsonArray
        return (names?.firstOrNull() as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""
    }

    /** Where a chat is, for the description: its id and its t.me link, and how to add it as a source. */
    suspend fun whereText(info: ChatInfo): String {
        val user = info.username.ifEmpty { runCatching { username(info.id) }.getOrDefault("") }
        val link = if (user.isNotEmpty()) "https://t.me/$user" else t("(privado: sem link público)", "(private: no public link)")
        return t(
            "ID: ${info.id}\nLink: $link\nPara virar uma fonte: configurações da extensão → \"Adicionar dos seus chats\".",
            "ID: ${info.id}\nLink: $link\nTo make it a source: extension settings → \"Add from your chats\".",
        )
    }

    /** The chats of the main list (channels and groups first). */
    suspend fun myChats(): List<ChatInfo> {
        // getChats only returns chats already known locally: load the main list first
        runCatching { Td.call(td("loadChats", "chat_list" to null, "limit" to 500)) }
        val ids = Td.call(td("getChats", "chat_list" to null, "limit" to 500))
        val list = (ids["chat_ids"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull {
            (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
        } ?: emptyList()
        return list.mapNotNull { runCatching { chat(it) }.getOrNull() }
            .filter { it.kind == "channel" || it.kind == "group" }
    }

    /** @username, t.me/name, t.me/+invite, t.me/joinchat/..., or a chat id. */
    suspend fun resolve(input: String): ChatInfo {
        val s = input.trim().removeSuffix("/")
        s.toLongOrNull()?.let { return chat(it) }
        val link = Regex("""(?:https?://)?(?:t\.me|telegram\.me|telegram\.dog)/(.+)""", RegexOption.IGNORE_CASE).find(s)
        val path = link?.groupValues?.get(1)?.substringBefore('?') ?: s.removePrefix("@")
        if (path.startsWith("+") || path.startsWith("joinchat/")) {
            val info = Td.call(td("checkChatInviteLink", "invite_link" to "https://t.me/$path"))
            val id = info.long("chat_id")
            if (id == 0L) throw Exception(t("Você ainda não é membro: entre no grupo pelo app do Telegram.", "You are not a member yet: join it in the Telegram app."))
            return chat(id)
        }
        // t.me/c/123456/789 (private chat links)
        Regex("""^c/(\d+)""").find(path)?.let { return chat(-1000000000000L - it.groupValues[1].toLong()) }
        val username = path.substringBefore('/')
        return chatInfo(Td.call(td("searchPublicChat", "username" to username))).copy(username = username)
    }

    // ------------------------------------------------------------------ messages

    fun parseVid(m: JsonObject): Vid? {
        val content = m.obj("content") ?: return null
        val caption = content.obj("caption")?.str("text") ?: ""
        val (media, file, mime, name) = when (content.type) {
            "messageVideo" -> {
                val v = content.obj("video") ?: return null
                Quad(v, v.obj("video"), v.str("mime_type"), v.str("file_name"))
            }
            "messageDocument" -> {
                val d = content.obj("document") ?: return null
                val mt = d.str("mime_type")
                val fn = d.str("file_name")
                if (!mt.startsWith("video/") && !VIDEO_EXT.containsMatchIn(fn)) return null
                Quad(d, d.obj("document"), mt, fn)
            }
            "messageAnimation" -> {
                val a = content.obj("animation") ?: return null
                // Old animations can still be real GIF files: the player can't play those
                if (!a.str("mime_type").let { it.isEmpty() || it.startsWith("video/") }) return null
                Quad(a, a.obj("animation"), a.str("mime_type"), a.str("file_name"))
            }
            else -> return null
        }
        file ?: return null
        val alts = if (content.type == "messageVideo") {
            content.arr("alternative_videos").mapNotNull { a ->
                val f = a.obj("video") ?: return@mapNotNull null
                val sz = f.long("size").takeIf { it > 0 } ?: f.long("expected_size")
                if (f.int("id") == 0 || sz <= 0) null else VidFile(f.int("id"), a.int("height"), sz, a.str("codec"))
            }
        } else {
            emptyList()
        }
        return Vid(
            chatId = m.long("chat_id"),
            id = m.long("id"),
            date = m.long("date") * 1000,
            caption = caption,
            name = name,
            size = file.long("size").takeIf { it > 0 } ?: file.long("expected_size"),
            mime = mime.ifEmpty { "video/mp4" },
            duration = media.int("duration"),
            height = media.int("height"),
            album = m.long("media_album_id"),
            fileId = file.int("id"),
            thumbFileId = media.obj("thumbnail")?.obj("file")?.int("id") ?: 0,
            alts = alts,
            gif = content.type == "messageAnimation",
        )
    }

    /** A photo (cover candidate) or a text message (description candidate). */
    fun parseNote(m: JsonObject): Note? {
        val content = m.obj("content") ?: return null
        return when (content.type) {
            "messagePhoto" -> Note(m.long("id"), m.long("media_album_id"), content.obj("caption")?.str("text") ?: "", photoFile(content.obj("photo")))
            "messageText" -> Note(m.long("id"), 0, content.obj("text")?.str("text") ?: "", 0)
            else -> null
        }
    }

    /** The file of the photo size closest to a cover (largest up to 1280 px wide), or the largest one. */
    fun photoFile(photo: JsonObject?, largest: Boolean = false): Int {
        val sizes = photo?.arr("sizes") ?: return 0
        val pick = if (largest) {
            sizes.maxByOrNull { it.int("width") * it.int("height") }
        } else {
            sizes.filter { it.int("width") <= 1280 }.maxByOrNull { it.int("width") } ?: sizes.lastOrNull()
        }
        return pick?.obj("photo")?.int("id") ?: 0
    }

    /** The picture of a message: its photo, an image sent as a file, a video or GIF thumbnail, or its link preview's photo. */
    fun pictureFile(m: JsonObject, largest: Boolean): Int {
        val c = m.obj("content") ?: return 0
        return when (c.type) {
            "messagePhoto" -> photoFile(c.obj("photo"), largest)
            "messageDocument" -> c.obj("document")?.let { d ->
                if (d.str("mime_type").startsWith("image/")) d.obj("document")?.int("id") else d.obj("thumbnail")?.obj("file")?.int("id")
            } ?: 0
            "messageText" -> photoFile(c.obj("link_preview")?.obj("type")?.obj("photo"), largest)
            "messageAnimation" -> c.obj("animation")?.obj("thumbnail")?.obj("file")?.int("id") ?: 0
            else -> parseVid(m)?.thumbFileId ?: 0
        }
    }

    /** The photos of a page's Instant View (Telegraph and the sites Telegram has templates for). */
    suspend fun instantViewPhotos(url: String): List<JsonObject> {
        val iv = Td.call(td("getWebPageInstantView", "url" to url, "only_local" to false))
        val out = ArrayList<JsonObject>()
        fun walk(b: JsonObject?) {
            b ?: return
            when (b.type) {
                "pageBlockPhoto" -> b.obj("photo")?.let { out.add(it) }
                "pageBlockCover" -> walk(b.obj("cover"))
                "pageBlockCollage", "pageBlockSlideshow", "pageBlockDetails", "pageBlockList" -> b.arr("blocks").forEach { walk(it) }
            }
        }
        iv.arr("blocks").forEach { walk(it) }
        return out
    }

    private data class Quad(val a: JsonObject, val b: JsonObject?, val c: String, val d: String)

    suspend fun rawMessage(chatId: Long, msgId: Long): JsonObject =
        Td.call(td("getMessage", "chat_id" to chatId, "message_id" to msgId))

    suspend fun message(chatId: Long, msgId: Long): Vid? = parseVid(rawMessage(chatId, msgId))

    // ------------------------------------------------------------------ scans

    /** A scan kept on disk ([scanDir]): [at] = when it was read whole, [newest] = its newest message. */
    private class Saved(val at: Long, val newest: Long, val vids: List<Vid>, val notes: List<Note>) : Serializable

    /** The saved scans (in the cache: "Clear cache" empties it, the lists are read again). */
    val scanDir: File get() = File(Td.cacheDir, "scans")

    private fun scanFile(key: String) = File(scanDir, "v$SCAN_FORMAT-" + sha1(key).take(20) + ".bin")

    private fun loadSaved(key: String): Saved? = runCatching {
        val f = scanFile(key)
        if (!f.isFile) return null
        PluginObjectInput(FileInputStream(f).buffered()).use { it.readObject() as Saved }
    }.onFailure { Log.w(Td.TAG, "saved scan", it) }.getOrNull()

    private fun save(key: String, s: Saved) {
        runCatching {
            scanDir.mkdirs()
            val f = scanFile(key)
            val tmp = File(f.path + ".tmp")
            ObjectOutputStream(FileOutputStream(tmp).buffered()).use { it.writeObject(s) }
            if (!tmp.renameTo(f)) tmp.delete()
        }.onFailure { Log.w(Td.TAG, "save scan", it) }
    }

    /** Reads the plugin's classes (the default would look in the host's class loader). */
    private class PluginObjectInput(input: InputStream) : ObjectInputStream(input) {
        override fun resolveClass(desc: ObjectStreamClass): Class<*> =
            runCatching { Class.forName(desc.name, false, Tg::class.java.classLoader) }.getOrElse { super.resolveClass(desc) }
    }

    /** Forgets every scan (memory and disk). */
    fun clearScans() {
        scans.clear()
        scanDir.listFiles()?.forEach { it.delete() }
    }

    /** Deletes the saved scans not used for a while (and the ones of an older format). */
    fun trimScans() {
        val now = System.currentTimeMillis()
        scanDir.listFiles()?.forEach { f ->
            if (!f.name.startsWith("v$SCAN_FORMAT-") || now - f.lastModified() > DISK_KEEP) f.delete()
        }
    }

    /**
     * The chat's videos and photos (from TDLib's search filters, fast), or with [texts] its whole
     * history in order (needed when covers and descriptions come in separate messages).
     * Kept 10 min in memory and on disk: the next time only the messages newer than the saved ones
     * are read (the whole chat again every "full_rescan_hours", to drop deleted messages), so a big chat opens
     * at once after the first time. The searches of the three filters run together.
     * [gifs]: Telegram GIFs too (as videos with [Vid.gif]). [full]: as far back as [Parts] needs.
     */
    suspend fun scan(chatId: Long, texts: Boolean, refresh: Boolean = false, limit: String = Limits.DEFAULT, gifs: Boolean = false, full: Boolean = false): Scan {
        val key = "$chatId:$texts:$limit:$gifs:$full"
        val max = Limits.count(limit, full)
        val since = Limits.since(limit)
        val hit = scans[key]
        val now = System.currentTimeMillis()
        if (hit != null && !refresh && now - hit.first < SCAN_TTL) return hit.second
        val ttl = diskTtl
        val saved = if (ttl > 0) loadSaved(key)?.takeIf { now - it.at in 0 until ttl } else null
        // messages at or below this id are already in [saved]
        val stopAt = saved?.newest ?: 0L
        val vids = LinkedHashMap<Long, Vid>()
        val notes = LinkedHashMap<Long, Note>()
        fun take(m: JsonObject) {
            val id = m.long("id")
            val v = parseVid(m)?.takeIf { gifs || !it.gif }
            if (v != null) vids.putIfAbsent(id, v) else parseNote(m)?.let { notes.putIfAbsent(id, it) }
        }
        var newest = stopAt
        if (texts) {
            var from = 0L
            var count = 0
            history@ while (count < max) {
                val r = Td.call(td("getChatHistory", "chat_id" to chatId, "from_message_id" to from, "offset" to 0, "limit" to 100, "only_local" to false))
                val msgs = r.arr("messages")
                if (msgs.isEmpty()) break
                for (m in msgs) {
                    if (count >= max || (since > 0 && m.long("date") * 1000 < since) || m.long("id") <= stopAt) break@history
                    newest = maxOf(newest, m.long("id"))
                    take(m)
                    count++
                }
                from = msgs.last().long("id")
            }
        } else {
            val filters = listOf("searchMessagesFilterVideo", "searchMessagesFilterDocument", "searchMessagesFilterPhoto") +
                if (gifs) listOf("searchMessagesFilterAnimation") else emptyList()
            val cap = if (full) max else minOf(SCAN_LIMIT, max)
            val found = coroutineScope {
                filters.map { filter -> async { searchAll(chatId, filter, cap, since, stopAt) } }.awaitAll()
            }
            for (list in found) for (m in list) {
                newest = maxOf(newest, m.long("id"))
                take(m)
            }
        }
        // what was saved, under the new messages
        saved?.vids?.forEach { if (since <= 0 || it.date >= since) vids.putIfAbsent(it.id, it) }
        saved?.notes?.forEach { notes.putIfAbsent(it.id, it) }
        // A count limit: the newest [max] of what the searches found together
        val keep = if (limit.startsWith("n")) (vids.keys + notes.keys).sortedDescending().take(max).toHashSet() else null
        val s = Scan(
            vids.values.filter { keep == null || it.id in keep }.sortedByDescending { it.id },
            notes.values.filter { keep == null || it.id in keep }.sortedByDescending { it.id },
        )
        scans[key] = now to s
        save(key, Saved(saved?.at ?: now, newest, s.vids, s.notes))
        return s
    }

    /** The messages of one search filter, newest first, down to [stopAt] (exclusive). */
    private suspend fun searchAll(chatId: Long, filter: String, cap: Int, since: Long, stopAt: Long): List<JsonObject> {
        val out = ArrayList<JsonObject>()
        var from = 0L
        search@ while (out.size < cap) {
            val r = Td.call(
                td(
                    "searchChatMessages",
                    "chat_id" to chatId,
                    "topic_id" to null,
                    "query" to "",
                    "sender_id" to null,
                    "from_message_id" to from,
                    "offset" to 0,
                    "limit" to 100,
                    "filter" to td(filter),
                ),
            )
            val msgs = r.arr("messages")
            if (msgs.isEmpty()) break
            for (m in msgs) {
                if ((since > 0 && m.long("date") * 1000 < since) || m.long("id") <= stopAt) break@search
                out += m
            }
            from = r.long("next_from_message_id")
            if (from == 0L) break
        }
        return out
    }

    // ------------------------------------------------------------------ grouping rules

    // S01E05, Ep 5, Ep. 05, Episódio 5, Cap 5, E05, #ep5
    private val EP_PATTERNS = listOf(
        Regex("""\bS\d{1,2}\s*E(\d{1,4})\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:ep|eps|epis[oó]dio|episode|cap|cap[ií]tulo|chapter|ch)\.?\s*(\d{1,4}(?:[.,]\d)?)\b""", RegexOption.IGNORE_CASE),
        Regex("""\bE(\d{1,4})\b"""),
        Regex("""#(?:ep|e|cap)?(\d{1,4})\b""", RegexOption.IGNORE_CASE),
    )

    // What comes after the name in a caption: the episode part and the rest
    private val EP_TAIL = Regex(
        """[\s\-–—|:\[(]*(?:\bS\d{1,2}\s*E\d{1,4}\b|\b(?:ep|eps|epis[oó]dio|episode|cap|cap[ií]tulo|chapter|ch)\.?\s*\d{1,4}(?:[.,]\d)?\b|\bE\d{1,4}\b|#\w*\d+\b).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val HASHTAG = Regex("""#(\w+)""")
    private val EP_TAG = Regex("""^(?:ep|e|cap)?\d+$""", RegexOption.IGNORE_CASE)
    private val SPACES = Regex("""\s+""")

    /** "auto" picks one of the others by looking at the chat. */
    val MODES = listOf("auto", "none", "channel", "album", "hashtag", "caption", "post")

    /** Modes that need the whole history (covers and descriptions in their own messages). */
    fun needsTexts(mode: String) = mode == "post"

    /** Preview settings: "off", "auto" (a short video right before a much bigger one), or minutes. */
    val PREVIEWS = listOf("off", "auto", "1", "2", "3", "5")

    fun firstLine(s: String): String = s.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: ""

    private fun stripExt(name: String) = name.replace(Regex("""\.[A-Za-z0-9]{2,4}$"""), "")

    private fun cleanName(name: String) = stripExt(name).replace('_', ' ').replace('.', ' ').trim()

    fun titleOf(v: Vid): String = (firstLine(v.caption).ifEmpty { cleanName(v.name) }.ifEmpty { "Vídeo ${v.id shr 20}" }).take(150)

    fun hasOwnTitle(v: Vid) = v.caption.isNotBlank() || v.name.isNotBlank()

    fun compile(rx: String): Regex? = rx.trim().takeIf { it.isNotEmpty() }?.let {
        runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull()
    }

    fun epNumber(v: Vid, custom: Regex?): Float? {
        val texts = listOf(firstLine(v.caption), v.caption, cleanName(v.name))
        val pats = if (custom != null) listOf(custom) else EP_PATTERNS
        for (text in texts) {
            for (p in pats) {
                val m = p.find(text) ?: continue
                val s = if (m.groupValues.size > 1) m.groupValues[1] else m.value
                s.replace(',', '.').toFloatOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun tagOf(text: String): String? = HASHTAG.findAll(text).map { it.groupValues[1] }.firstOrNull { !EP_TAG.matches(it) }

    /** A name from a caption: hashtags and the episode part out ("#anime #ep7 Name - Ep 07" -> "Name"). */
    fun nameFrom(text: String): String {
        val line = firstLine(text)
        return EP_TAIL.replace(HASHTAG.replace(line, " ").replace(SPACES, " "), "")
            .trim(' ', '-', '–', '—', '|', ':', '[', ']', '(', ')')
            .ifEmpty { tagOf(line)?.let { "#$it" } ?: "" }
            .take(150)
    }

    /** Takes out the previews (see [PREVIEWS]). Telegram GIFs are short by nature: they always stay. */
    fun dropPreviews(vids: List<Vid>, setting: String): List<Vid> {
        if (setting == "off") return vids
        setting.toIntOrNull()?.let { min -> return vids.filter { it.gif || it.duration == 0 || it.duration >= min * 60 } }
        val asc = vids.filter { !it.gif }.sortedBy { it.id }
        val previews = HashSet<Long>()
        for (i in 0 until asc.size - 1) {
            val v = asc[i]
            val w = asc[i + 1]
            val short = v.duration in 1..300 || (v.duration == 0 && v.size < 60L * 1024 * 1024)
            val bigger = if (v.duration > 0 && w.duration > 0) w.duration >= v.duration * 4 else w.size >= v.size * 4
            if (short && bigger) previews.add(v.id)
        }
        return vids.filter { it.id !in previews }
    }

    /** What the chat looks like: the mode "auto" stands for. */
    fun detect(s: Scan): String {
        // Telegram GIFs (when listed) don't say how the chat is organized
        val vids = s.vids.filter { !it.gif }
        if (vids.size < 2) return "none"
        // A photo right before a video, many times: covers
        val merged = (vids.map { it.id to true } + s.notes.filter { it.photoFileId != 0 }.map { it.id to false }).sortedBy { it.first }
        val covers = merged.zipWithNext().count { (a, b) -> !a.second && b.second }
        if (covers >= 3 && covers * 5 >= vids.size) return "post"
        val inAlbums = vids.filter { it.album != 0L }.groupBy { it.album }.filter { it.value.size >= 2 }.values.sumOf { it.size }
        if (inAlbums * 2 >= vids.size) return "album"
        val tags = vids.mapNotNull { tagOf(it.caption) }
        if (tags.size * 10 >= vids.size * 6 && tags.toSet().size * 10 <= tags.size * 7) return "hashtag"
        val names = vids.map { nameFrom(it.caption.ifEmpty { cleanName(it.name) }) }.filter { it.isNotEmpty() }
        val withNumber = vids.count { epNumber(it, null) != null }
        if (withNumber * 2 >= vids.size && names.toSet().size * 10 <= vids.size * 7) return "caption"
        return "none"
    }

    private class Builder(val key: String, var name: String, val cover: Long = 0, val desc: StringBuilder = StringBuilder()) {
        val vids = ArrayList<Vid>()
        fun addDesc(text: String) {
            if (text.isBlank()) return
            if (desc.isNotEmpty()) desc.append("\n\n")
            desc.append(text.trim())
        }
        fun build(fallback: (Vid) -> String) =
            Group(key, name.ifEmpty { fallback(vids.maxBy { it.id }) }, vids.sortedByDescending { it.id }, cover, desc.toString())
    }

    /**
     * The videos of [s] grouped by [mode] (already resolved, not "auto"), newest group first.
     * [parts] > 0: the "channel" mode in animes of at most that many episodes (see [Parts]).
     */
    fun group(s: Scan, mode: String, rx: Regex?, chatTitle: String, previews: String = "off", parts: Int = 0): List<Group> {
        val vids = dropPreviews(s.vids, previews)
        if (mode == "channel" && parts > 0) return channelParts(vids, chatTitle, parts)
        val groups = LinkedHashMap<String, Builder>()
        when (mode) {
            "post" -> {
                // In message order: a photo opens an anime (its caption, and the texts right after it,
                // give the name and the description); the videos after it are its episodes.
                val items = (vids.map { it.id to it } + s.notes.map { it.id to it }).sortedBy { it.first }
                var cur: Builder? = null
                for ((_, item) in items) {
                    when {
                        item is Vid -> {
                            val b = cur ?: groups.getOrPut("v${item.id}") { Builder("v${item.id}", "") }
                            b.vids.add(item)
                        }
                        item is Note && item.photoFileId != 0 -> {
                            val c = cur
                            if (c != null && c.vids.isEmpty() && c.cover != 0L) {
                                // More photos before the videos (an album of covers): same anime
                                c.addDesc(item.caption)
                                if (c.name.isEmpty()) c.name = nameFrom(item.caption)
                            } else {
                                val b = Builder("p${item.id}", nameFrom(item.caption), item.id)
                                b.addDesc(item.caption)
                                groups[b.key] = b
                                cur = b
                            }
                        }
                        item is Note -> {
                            val c = cur
                            if (c != null && c.vids.isEmpty()) {
                                c.addDesc(item.caption)
                                if (c.name.isEmpty()) c.name = nameFrom(item.caption)
                            }
                        }
                    }
                }
            }
            "hashtag" -> {
                for (v in vids) {
                    val tag = tagOf(v.caption)
                    val k = if (tag == null) "none" else sha1(tag.lowercase()).take(12)
                    groups.getOrPut(k) { Builder(k, if (tag == null) t("(sem hashtag)", "(no hashtag)") else "#$tag") }.vids.add(v)
                }
                // Cover and description: the oldest photo with the same hashtag
                val photos = s.notes.filter { it.photoFileId != 0 }.sortedBy { it.id }
                for ((k, b) in groups.toList()) {
                    if (k == "none") continue
                    val p = photos.firstOrNull { n -> tagOf(n.caption)?.let { sha1(it.lowercase()).take(12) } == k } ?: continue
                    val nb = Builder(k, nameFrom(p.caption).takeIf { it.isNotEmpty() && !it.startsWith("#") } ?: b.name, p.id)
                    nb.addDesc(p.caption)
                    nb.vids.addAll(b.vids)
                    groups[k] = nb
                }
            }
            else -> for (v in vids) {
                val name = when (mode) {
                    // The whole chat: its videos, and its Telegram GIFs (when listed) as a second anime
                    "channel" -> if (v.gif) "$chatTitle · GIFs" else chatTitle
                    "caption" -> {
                        val src = v.caption.ifEmpty { cleanName(v.name) }
                        if (rx != null) {
                            rx.find(src)?.let { m -> (if (m.groupValues.size > 1) m.groupValues[1] else m.value).trim() }
                                ?: t("(não reconhecido)", "(not recognized)")
                        } else {
                            nameFrom(src)
                        }.ifEmpty { t("(sem nome)", "(no name)") }
                    }
                    else -> ""
                }
                val k = when (mode) {
                    "channel" -> if (v.gif) "gifs" else "all"
                    "caption" -> sha1(name).take(12)
                    "album" -> (if (v.album != 0L) v.album else v.id).toString()
                    else -> v.id.toString()
                }
                groups.getOrPut(k) { Builder(k, name) }.vids.add(v)
            }
        }
        val fallback: (Vid) -> String = { titleOf(it) }
        return groups.values
            .filter { it.vids.isNotEmpty() }
            .map { b ->
                if (mode == "album" && b.name.isEmpty()) {
                    b.name = b.vids.sortedBy { it.id }.let { l -> titleOf(l.firstOrNull { it.caption.isNotBlank() } ?: l.first()) }
                }
                b.build(fallback)
            }
            // The videos before the GIFs (the "channel" mode's two animes)
            .sortedWith(compareBy<Group> { it.key == "gifs" && mode == "channel" }.thenByDescending { g -> g.vids.first().id })
    }

    /**
     * The whole chat in animes of at most [size] episodes, from the oldest video ("all.1", "all.2"...),
     * and its Telegram GIFs the same way ("gifs.1"...). Names: "<chat> · Part N (first – last date)".
     */
    private fun channelParts(vids: List<Vid>, chatTitle: String, size: Int): List<Group> {
        val out = ArrayList<Group>()
        val part = t("Parte", "Part")
        for (gif in listOf(false, true)) {
            val label = if (gif) "$chatTitle · GIFs" else chatTitle
            vids.filter { it.gif == gif }.sortedBy { it.id }.chunked(size).forEachIndexed { i, p ->
                val n = i + 1
                out.add(
                    Group(
                        "${if (gif) "gifs" else "all"}.$n",
                        "$label · $part $n" + Parts.range(p.first().date, p.last().date),
                        p.sortedByDescending { it.id },
                    ),
                )
            }
        }
        // Videos before GIFs, the newest part first
        return out.sortedWith(compareBy<Group> { it.key.startsWith("gifs") }.thenByDescending { g -> g.vids.first().id })
    }

    fun fold(s: String): String = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("""\p{Mn}+"""), "")

    fun sha1(s: String): String = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    fun fmtSize(n: Long): String {
        var x = n.toDouble()
        for (u in listOf("B", "KB", "MB", "GB")) {
            if (x < 1024 || u == "GB") return if (u == "B") "$n B" else "%.1f %s".format(x, u)
            x /= 1024
        }
        return "$n B"
    }
}
