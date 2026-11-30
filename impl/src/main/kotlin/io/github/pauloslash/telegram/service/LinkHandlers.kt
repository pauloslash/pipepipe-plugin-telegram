package io.github.pauloslash.telegram.service

import org.schabi.newpipe.extractor.exceptions.ParsingException
import org.schabi.newpipe.extractor.linkhandler.ChannelTabs
import org.schabi.newpipe.extractor.linkhandler.LinkHandlerFactory
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandlerFactory
import org.schabi.newpipe.extractor.linkhandler.SearchQueryHandlerFactory
import org.schabi.newpipe.extractor.search.filter.Filter
import org.schabi.newpipe.extractor.search.filter.FilterItem
import org.schabi.newpipe.extractor.search.filter.SearchFiltersBase
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Every item has a stable https URL on a private host (never fetched):
 * - chat (channel):       https://tg.pipepipe/c/<chatId>
 * - chat tab:             https://tg.pipepipe/c/<chatId>/<tab>[?q=<query>]
 * - group (playlist):     https://tg.pipepipe/g/<chatId>/<groupKey>
 * - video (stream):       https://tg.pipepipe/v/<chatId>/<messageId>
 * - kiosk:                https://tg.pipepipe/k/<kioskId>
 * - search:               https://tg.pipepipe/search?q=<query>&t=<content filter>
 * - login / info items:   https://tg.pipepipe/i/<what>
 */
object Urls {
    const val HOST = "tg.pipepipe"
    const val BASE = "https://$HOST"

    fun chat(chatId: Long) = "$BASE/c/$chatId"
    fun group(chatId: Long, key: String) = "$BASE/g/$chatId/${enc(key)}"
    fun video(chatId: Long, msgId: Long) = "$BASE/v/$chatId/$msgId"
    fun kiosk(id: String) = "$BASE/k/${enc(id)}"
    fun info(what: String) = "$BASE/i/${enc(what)}"

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    fun dec(s: String): String = URLDecoder.decode(s, "UTF-8")

    /** The path segments of one of our URLs, or null for any other URL. */
    fun segments(url: String?): List<String>? {
        if (url == null) return null
        val u = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        if (u.host != HOST) return null
        return (u.rawPath ?: "").trim('/').split('/').filter { it.isNotEmpty() }.map { dec(it) }
    }

    fun query(url: String, name: String): String? {
        val q = runCatching { URI(url.trim()).rawQuery }.getOrNull() ?: return null
        return q.split('&').firstNotNullOfOrNull { p ->
            val i = p.indexOf('=')
            if (i > 0 && p.substring(0, i) == name) dec(p.substring(i + 1)) else null
        }
    }
}

private fun seg(url: String, first: String, size: Int): List<String> {
    val s = Urls.segments(url) ?: throw ParsingException("Not a Telegram URL: $url")
    if (s.size < size || s[0] != first) throw ParsingException("Not a Telegram URL: $url")
    return s
}

object VideoLH : LinkHandlerFactory() {
    override fun getId(url: String): String = seg(url, "v", 3).let { "${it[1]}/${it[2]}" }
    override fun getUrl(id: String): String = "${Urls.BASE}/v/$id"
    override fun onAcceptUrl(url: String): Boolean = Urls.segments(url)?.let { it.size == 3 && it[0] == "v" } ?: false
}

object ChatLH : ListLinkHandlerFactory() {
    override fun getId(url: String): String = seg(url, "c", 2)[1]
    override fun getUrl(id: String, contentFilter: List<FilterItem>?, sortFilter: List<FilterItem>?): String =
        "${Urls.BASE}/c/$id"
    override fun onAcceptUrl(url: String): Boolean = Urls.segments(url)?.let { it.size == 2 && it[0] == "c" } ?: false
}

/** The tabs of a chat: its videos, its groups (playlists) and a search in it. */
object ChatTabLH : ListLinkHandlerFactory() {
    override fun getId(url: String): String = seg(url, "c", 2)[1]
    override fun getUrl(id: String, contentFilter: List<FilterItem>?, sortFilter: List<FilterItem>?): String {
        val tab = contentFilter?.firstOrNull()?.name ?: ChannelTabs.VIDEOS
        return "${Urls.BASE}/c/$id/${Urls.enc(tab)}"
    }
    override fun onAcceptUrl(url: String): Boolean = Urls.segments(url)?.let { it.size == 3 && it[0] == "c" } ?: false

    fun tab(chatId: String, tab: String) =
        fromQuery(chatId, listOf(FilterItem(Filter.ITEM_IDENTIFIER_UNKNOWN, tab)), null)
}

object GroupLH : ListLinkHandlerFactory() {
    override fun getId(url: String): String = seg(url, "g", 3).let { "${it[1]}/${Urls.enc(it[2])}" }
    override fun getUrl(id: String, contentFilter: List<FilterItem>?, sortFilter: List<FilterItem>?): String =
        "${Urls.BASE}/g/$id"
    override fun onAcceptUrl(url: String): Boolean = Urls.segments(url)?.let { it.size == 3 && it[0] == "g" } ?: false
}

object KioskLH : ListLinkHandlerFactory() {
    override fun getId(url: String): String = seg(url, "k", 2)[1]
    override fun getUrl(id: String, contentFilter: List<FilterItem>?, sortFilter: List<FilterItem>?): String = Urls.kiosk(id)
    override fun onAcceptUrl(url: String): Boolean = Urls.segments(url)?.let { it.size == 2 && it[0] == "k" } ?: false
}

class SearchFilters : SearchFiltersBase() {
    init {
        init()
        build()
    }

    override fun evaluateSelectedFilters(searchString: String?): String? = null

    override fun init() {
        val videos = builder.addFilterItem(FilterItem(Filter.ITEM_IDENTIFIER_UNKNOWN, VIDEOS))
        val chats = builder.addFilterItem(FilterItem(Filter.ITEM_IDENTIFIER_UNKNOWN, CHATS))
        defaultContentFilterId = videos
        addContentFilter(
            builder.createSortGroup(null, true, arrayOf(builder.getFilterForId(videos), builder.getFilterForId(chats))),
        )
    }

    companion object {
        const val VIDEOS = "videos"
        const val CHATS = "channels"
    }
}

object SearchQH : SearchQueryHandlerFactory() {
    private val filters = SearchFilters()

    override fun getAvailableContentFilter(): Filter = filters.getContentFilters()

    override fun getFilterItem(filterId: Int): FilterItem = filters.getFilterItem(filterId)

    override fun getUrl(query: String, contentFilter: List<FilterItem>?, sortFilter: List<FilterItem>?): String {
        val type = contentFilter?.firstOrNull()?.name ?: SearchFilters.VIDEOS
        return "${Urls.BASE}/search?q=${Urls.enc(query)}&t=${Urls.enc(type)}"
    }

    override fun getSearchString(url: String): String = Urls.query(url, "q") ?: ""
}
