package io.github.pauloslash.telegram.service

import io.github.pauloslash.telegram.core.Auth
import io.github.pauloslash.telegram.core.ChatInfo
import io.github.pauloslash.telegram.core.Lists
import io.github.pauloslash.telegram.core.Quality
import io.github.pauloslash.telegram.core.Stream
import io.github.pauloslash.telegram.core.Td
import io.github.pauloslash.telegram.core.Tg
import io.github.pauloslash.telegram.core.Vid
import io.github.pauloslash.telegram.core.t
import kotlinx.coroutines.runBlocking
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.ListExtractor.InfoItemsPage
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.MultiInfoItemsCollector
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.channel.ChannelExtractor
import org.schabi.newpipe.extractor.channel.ChannelTabExtractor
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ParsingException
import org.schabi.newpipe.extractor.kiosk.KioskExtractor
import org.schabi.newpipe.extractor.linkhandler.ChannelTabs
import org.schabi.newpipe.extractor.linkhandler.LinkHandler
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler
import org.schabi.newpipe.extractor.linkhandler.SearchQueryHandler
import org.schabi.newpipe.extractor.localization.DateWrapper
import org.schabi.newpipe.extractor.playlist.PlaylistExtractor
import org.schabi.newpipe.extractor.search.SearchExtractor
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.Description
import org.schabi.newpipe.extractor.stream.StreamExtractor
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamInfoItemsCollector
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream

private const val PAGE_SIZE = 60

/** One page (by index) of an in-memory list; the next page carries the index in its id. */
private fun <T> slice(list: List<T>, page: Page?, url: String): Pair<List<T>, Page?> {
    val index = page?.id?.toIntOrNull() ?: 0
    val from = index * PAGE_SIZE
    val items = list.drop(from).take(PAGE_SIZE)
    val next = if (from + PAGE_SIZE < list.size) Page(url, (index + 1).toString()) else null
    return items to next
}

private fun next(url: String, c: Content.Cursor?): Page? = c?.let { Page(url, it.toString()) }

private fun chatIdOf(id: String): Long = id.toLongOrNull() ?: throw ParsingException("Chat inválido: $id")

private fun videosPage(service: StreamingService, vids: List<Vid>, title: String, next: Page?): InfoItemsPage<StreamInfoItem> {
    val c = StreamInfoItemsCollector(service.serviceId)
    vids.forEach { c.commit(VidItem(it, title)) }
    return InfoItemsPage(c, next)
}

// ---------------------------------------------------------------------------------- kiosks

object Kiosks {
    const val CHATS = "Chats"
    const val RECENT = "Recentes"
}

/** The chats of the account (channels and groups); while signed out, the login. */
class ChatsKiosk(service: StreamingService, lh: ListLinkHandler, id: String) : KioskExtractor<InfoItem>(service, lh, id) {
    override fun onFetchPage(downloader: Downloader) = Unit
    override fun getName(): String = Kiosks.CHATS

    override fun getInitialPage(): InfoItemsPage<InfoItem> {
        // the pictures of this page (QR code, chat photos) come from the local server
        Stream.port()
        val c = MultiInfoItemsCollector(serviceId)
        val chats = runBlocking { loginOrNull(c) }
        val allowed = runBlocking { MenuChats.allowed() }
        chats?.filter { allowed == null || it.id in allowed }?.forEach { c.commit(ChatItem(it, kind(it.kind))) }
        return InfoItemsPage(c, null)
    }

    override fun getPage(page: Page?): InfoItemsPage<InfoItem> = InfoItemsPage.emptyPage()

    private fun kind(k: String) = when (k) {
        "channel" -> t("Canal", "Channel")
        "group" -> t("Grupo", "Group")
        else -> ""
    }

    /** Signed in: the chats. Otherwise adds the login items to [c] and returns null. */
    private suspend fun loginOrNull(c: MultiInfoItemsCollector): List<ChatInfo>? {
        if (Td.apiId == 0 || Td.apiHash.isEmpty()) {
            c.commit(InfoItem("status", Td.statusText()))
            c.commit(InfoItem("help", t("Pegue em my.telegram.org → API development tools", "Get them at my.telegram.org → API development tools")))
            return null
        }
        try {
            Td.awaitState()
        } catch (e: Exception) {
            c.commit(InfoItem("status", Td.loadError ?: (e.message ?: e.toString())))
            return null
        }
        if (Td.ready) return Tg.myChats()
        Auth.resumePhone()
        val link = Auth.requestQr()
        if (link != null) {
            c.commit(
                InfoItem(
                    "qr",
                    t(
                        "Escaneie no Telegram do celular: Configurações → Dispositivos → Conectar. Expirou? Atualize.",
                        "Scan in Telegram on your phone: Settings → Devices → Link Desktop Device. Expired? Refresh.",
                    ),
                    Stream.qrUrl(link),
                ),
            )
        }
        c.commit(InfoItem("status", Auth.lastError?.let { "Telegram: $it" } ?: Td.statusText()))
        c.commit(InfoItem("phone", t("Ou pelo telefone: configurações do plugin → 1. Telefone", "Or by phone: plugin settings → 1. Phone")))
        return null
    }
}

/** The latest videos of all chats (see [RecentFeed]). */
class RecentKiosk(service: StreamingService, lh: ListLinkHandler, id: String) : KioskExtractor<StreamInfoItem>(service, lh, id) {
    override fun onFetchPage(downloader: Downloader) = Unit
    override fun getName(): String = Kiosks.RECENT
    override fun getInitialPage(): InfoItemsPage<StreamInfoItem> = getPage(Page(url, ""))
    override fun getPage(page: Page?): InfoItemsPage<StreamInfoItem> = Content.blocking {
        val (vids, next) = RecentFeed.page(page?.id ?: "")
        val c = StreamInfoItemsCollector(serviceId)
        val allowed = MenuChats.allowed()
        vids.filter { allowed == null || it.chatId in allowed }.forEach { c.commit(VidItem(it, Content.title(it.chatId))) }
        InfoItemsPage(c, if (next.isNotEmpty() && vids.isNotEmpty()) Page(url, next) else null)
    }
}

/** A chat chosen for the menu ("Chats no menu"): its videos, or its lists when it is split; the kiosk id is its name. */
class MenuChatKiosk(service: StreamingService, lh: ListLinkHandler, id: String) : KioskExtractor<InfoItem>(service, lh, id) {
    override fun onFetchPage(downloader: Downloader) = Unit
    override fun getName(): String = id
    override fun getInitialPage(): InfoItemsPage<InfoItem> = getPage(null)
    override fun getPage(page: Page?): InfoItemsPage<InfoItem> = Content.blocking {
        Stream.port()
        val chat = MenuChats.chatOf(id)
        val c = MultiInfoItemsCollector(serviceId)
        // the kind of page goes in its id: a list begun one way goes on the same way
        val (kind, at) = page?.id?.split(':', limit = 2)?.takeIf { it.size == 2 }
            ?: listOf(if (Content.split(chat.id)) "l" else "v", "")
        val cursor = Content.Cursor.of(at)
        val next = if (kind == "l") {
            Content.lists(chat.id, cursor).also { p -> p.items.forEach { c.commit(ListItem(chat.id, chat.title, it)) } }.next
        } else {
            Content.videos(chat.id, cursor, PAGE_SIZE).also { p -> p.items.forEach { c.commit(VidItem(it, chat.title)) } }.next
        }
        InfoItemsPage(c, next?.let { Page(url, "$kind:$it") })
    }
}

// ---------------------------------------------------------------------------------- chats

class ChatExtractor(service: StreamingService, lh: ListLinkHandler) : ChannelExtractor(service, lh) {
    private lateinit var chat: ChatInfo
    private val chatId get() = chatIdOf(id)

    override fun onFetchPage(downloader: Downloader) {
        chat = Content.blocking {
            MenuChats.check(chatId)
            Content.chat(chatId)
        }
    }

    override fun getName(): String = chat.title
    override fun getAvatarUrl(): String? = Stream.photoUrl(chat)
    override fun getBannerUrl(): String? = null
    override fun getSubscriberCount(): Long = -1
    override fun getDescription(): String = runCatching { Content.blocking { Tg.whereText(chat) } }.getOrDefault("")
        .lineSequence().take(2).joinToString("\n")
    override fun getParentChannelName(): String? = null
    override fun getParentChannelUrl(): String? = null
    override fun getParentChannelAvatarUrl(): String? = null
    override fun isVerified(): Boolean = false

    /** Split in lists: these are the playlists, and the groups (series, albums...) go to a tab of their own. */
    override fun getTabs(): List<ListLinkHandler> = listOfNotNull(
        ChatTabLH.tab(id, ChannelTabs.VIDEOS),
        ChatTabLH.tab(id, ChannelTabs.PLAYLISTS),
        if (Content.blocking { Content.split(chatId) }) ChatTabLH.tab(id, ChannelTabs.ALBUMS) else null,
    )

    override fun getInitialPage(): InfoItemsPage<StreamInfoItem> = getPage(null)

    override fun getPage(page: Page?): InfoItemsPage<StreamInfoItem> = Content.blocking {
        val p = Content.videos(chatId, Content.Cursor.of(page?.id), PAGE_SIZE)
        videosPage(service, p.items, Content.title(chatId), next(url, p.next))
    }
}

/** A tab of a chat: videos, groups (playlists), or a search in it. */
class ChatTabExtractor(service: StreamingService, lh: ListLinkHandler) : ChannelTabExtractor(service, lh) {
    private val chatId get() = chatIdOf(id)

    override fun onFetchPage(downloader: Downloader) = Unit
    override fun getInitialPage(): InfoItemsPage<InfoItem> = getPage(null)

    override fun getPage(page: Page?): InfoItemsPage<InfoItem> = Content.blocking {
        MenuChats.check(chatId)
        val title = Content.title(chatId)
        val c = MultiInfoItemsCollector(serviceId)
        val next: Page? = when (tab) {
            ChannelTabs.PLAYLISTS -> if (Content.split(chatId)) {
                val p = Content.lists(chatId, Content.Cursor.of(page?.id))
                p.items.forEach { c.commit(ListItem(chatId, title, it)) }
                next(url, p.next)
            } else {
                groups(c, title, page)
            }
            ChannelTabs.ALBUMS -> groups(c, title, page)
            ChannelTabs.SEARCH -> {
                val query = Urls.query(url, "query") ?: ""
                val (vids, from) = Content.searchChat(chatId, query, page?.id?.toLongOrNull() ?: 0L)
                vids.forEach { c.commit(VidItem(it, title)) }
                if (from != 0L && vids.isNotEmpty()) Page(url, from.toString()) else null
            }
            else -> {
                val p = Content.videos(chatId, Content.Cursor.of(page?.id), PAGE_SIZE)
                p.items.forEach { c.commit(VidItem(it, title)) }
                next(url, p.next)
            }
        }
        InfoItemsPage(c, next)
    }

    private suspend fun groups(c: MultiInfoItemsCollector, title: String, page: Page?): Page? {
        val (groups, next) = slice(Content.groups(chatId), page, url)
        groups.forEach { c.commit(GroupItem(chatId, title, it)) }
        return next
    }
}

// ---------------------------------------------------------------------------------- groups

class GroupExtractor(service: StreamingService, lh: ListLinkHandler) : PlaylistExtractor(service, lh) {
    private val chatId: Long
    private val key: String
    private lateinit var group: io.github.pauloslash.telegram.core.Group
    private var title = ""

    init {
        val i = lh.id.indexOf('/')
        chatId = chatIdOf(lh.id.substring(0, i))
        key = Urls.dec(lh.id.substring(i + 1))
    }

    override fun onFetchPage(downloader: Downloader) {
        Content.blocking {
            MenuChats.check(chatId)
            group = Content.group(chatId, key)
            title = Content.title(chatId)
        }
    }

    override fun getName(): String = group.name
    override fun getThumbnailUrl(): String =
        if (group.cover != 0L) Stream.messageUrl(chatId, group.cover) else group.vids.firstNotNullOfOrNull { Stream.thumbUrl(it) } ?: ""
    override fun getUploaderUrl(): String = Urls.chat(chatId)
    override fun getUploaderName(): String = title
    override fun getUploaderAvatarUrl(): String = Stream.photoUrl(chatId)
    override fun isUploaderVerified(): Boolean = false
    override fun getStreamCount(): Long = group.vids.size.toLong()

    /** Episodes in posting order (oldest first), as a series is watched. */
    override fun getInitialPage(): InfoItemsPage<StreamInfoItem> = getPage(null)

    override fun getPage(page: Page?): InfoItemsPage<StreamInfoItem> {
        if (!::group.isInitialized) onFetchPage(downloader)
        val (vids, next) = slice(group.vids.sortedBy { it.id }, page, url)
        return videosPage(service, vids, title, next)
    }
}

/** A list of a split chat (see [Lists]): its videos newest first, read a page at a time. */
class ListExtractor(service: StreamingService, lh: ListLinkHandler, private val chatId: Long, private val key: Lists.Key) : PlaylistExtractor(service, lh) {
    private lateinit var first: Content.PageOf<Vid>

    override fun onFetchPage(downloader: Downloader) {
        first = read(null)
    }

    private fun read(page: Page?) = Content.blocking {
        MenuChats.check(chatId)
        Content.listVideos(chatId, key, Content.Cursor.of(page?.id), PAGE_SIZE)
    }

    private val title: String by lazy { Content.blocking { Content.title(chatId) } }

    override fun getName(): String = key.name
    override fun getThumbnailUrl(): String = first.items.firstNotNullOfOrNull { Stream.thumbUrl(it) } ?: ""
    override fun getUploaderUrl(): String = Urls.chat(chatId)
    override fun getUploaderName(): String = title
    override fun getUploaderAvatarUrl(): String = Stream.photoUrl(chatId)
    override fun isUploaderVerified(): Boolean = false
    override fun getStreamCount(): Long = when {
        key is Lists.Chunk -> key.count.toLong()
        first.next == null -> first.items.size.toLong()
        else -> -1
    }

    override fun getInitialPage(): InfoItemsPage<StreamInfoItem> = videosPage(service, first.items, title, next(url, first.next))

    override fun getPage(page: Page?): InfoItemsPage<StreamInfoItem> {
        val p = read(page)
        return videosPage(service, p.items, title, next(url, p.next))
    }

    companion object {
        /** The extractor of a playlist URL: a list of a split chat, or a group. */
        fun of(service: StreamingService, lh: ListLinkHandler): PlaylistExtractor {
            val (chat, key) = lh.id.split('/', limit = 2)
            val list = Lists.parse(Urls.dec(key)) ?: return GroupExtractor(service, lh)
            return ListExtractor(service, lh, chatIdOf(chat), list)
        }
    }
}

// ---------------------------------------------------------------------------------- videos

class VideoExtractor(service: StreamingService, lh: LinkHandler) : StreamExtractor(service, lh) {
    private lateinit var vid: Vid
    private var title = ""

    override fun onFetchPage(downloader: Downloader) {
        val parts = id.split('/')
        if (parts.size != 2) throw ParsingException("Vídeo inválido: $id")
        Content.blocking {
            MenuChats.check(chatIdOf(parts[0]))
            vid = Tg.message(chatIdOf(parts[0]), parts[1].toLong())
                ?: throw ContentNotAvailableException(t("A mensagem não tem vídeo.", "The message has no video."))
            title = Content.title(vid.chatId)
        }
    }

    override fun getName(): String = Tg.titleOf(vid)
    override fun getThumbnailUrl(): String = Stream.thumbUrl(vid) ?: ""
    override fun getUploaderUrl(): String = Urls.chat(vid.chatId)
    override fun getUploaderName(): String = title
    override fun getUploaderAvatarUrl(): String = Stream.photoUrl(vid.chatId)
    override fun getTextualUploadDate(): String? = textDate(vid.date)
    override fun getUploadDate(): DateWrapper? = dateOf(vid.date)
    override fun getLength(): Long = vid.duration.toLong()
    override fun getDescription(): Description = Description(vid.caption, Description.PLAIN_TEXT)
    override fun getStreamType(): StreamType = StreamType.VIDEO_STREAM
    override fun getAudioStreams(): List<AudioStream> = emptyList()
    override fun getVideoOnlyStreams(): List<VideoStream> = emptyList()

    /** The versions Telegram has of the video, none above the quality limit; the chosen one first. */
    override fun getVideoStreams(): List<VideoStream> {
        val format = when {
            vid.mime.contains("webm") -> MediaFormat.WEBM
            vid.mime.contains("mp4") || vid.name.endsWith(".mp4", true) -> MediaFormat.MPEG_4
            else -> null
        }
        return Quality.capped(vid.qualities).map { q ->
            VideoStream.Builder()
                .setId("tg-${q.fileId}")
                .setContent(Stream.url(vid, q), true)
                .setIsVideoOnly(false)
                .setMediaFormat(format)
                .setResolution(if (q.height > 0) "${q.height}p" else q.label.ifEmpty { "original" })
                .setHeight(q.height)
                .setCacheable(false)
                .build()
        }
    }
}

// ---------------------------------------------------------------------------------- search

class TgSearchExtractor(service: StreamingService, lh: SearchQueryHandler) : SearchExtractor(service, lh) {
    override fun onFetchPage(downloader: Downloader) = Unit
    override fun getSearchSuggestion(): String = ""
    override fun isCorrectedSearch(): Boolean = false

    private val chats: Boolean get() = linkHandler.contentFilters.firstOrNull()?.name == SearchFilters.CHATS

    override fun getInitialPageInternal(): InfoItemsPage<InfoItem> = getPageInternal(Page(url, ""))

    override fun getPageInternal(page: Page?): InfoItemsPage<InfoItem> = Content.blocking {
        val c = MultiInfoItemsCollector(serviceId)
        if (chats) {
            // with the list hidden: only the menu chats
            val allowed = MenuChats.allowed()
            Content.searchChats(searchString).filter { allowed == null || it.id in allowed }.forEach { c.commit(ChatItem(it)) }
            InfoItemsPage(c, null)
        } else {
            val allowed = MenuChats.allowed()
            val (vids, next) = Content.searchVideos(searchString, page?.id ?: "")
            vids.filter { allowed == null || it.chatId in allowed }.forEach { c.commit(VidItem(it, Content.title(it.chatId))) }
            InfoItemsPage(c, if (next.isNotEmpty() && vids.isNotEmpty()) Page(url, next) else null)
        }
    }
}
