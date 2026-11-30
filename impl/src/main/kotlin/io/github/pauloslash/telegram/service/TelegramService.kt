package io.github.pauloslash.telegram.service

import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.StreamingService.ServiceInfo.MediaCapability
import org.schabi.newpipe.extractor.channel.ChannelExtractor
import org.schabi.newpipe.extractor.channel.ChannelTabExtractor
import org.schabi.newpipe.extractor.comments.CommentsExtractor
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.kiosk.KioskList
import org.schabi.newpipe.extractor.linkhandler.LinkHandler
import org.schabi.newpipe.extractor.linkhandler.LinkHandlerFactory
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandlerFactory
import org.schabi.newpipe.extractor.linkhandler.SearchQueryHandler
import org.schabi.newpipe.extractor.linkhandler.SearchQueryHandlerFactory
import org.schabi.newpipe.extractor.playlist.PlaylistExtractor
import org.schabi.newpipe.extractor.search.SearchExtractor
import org.schabi.newpipe.extractor.stream.StreamExtractor
import org.schabi.newpipe.extractor.subscription.SubscriptionExtractor
import org.schabi.newpipe.extractor.suggestion.SuggestionExtractor

/** The "Telegram" service: nothing here touches TDLib, it only starts when content is asked for. */
class TelegramService(id: Int) : StreamingService(id, NAME, listOf(MediaCapability.VIDEO)) {
    companion object {
        const val NAME = "Telegram"
    }

    override fun getBaseUrl(): String = Urls.BASE
    override fun getStreamLHFactory(): LinkHandlerFactory = VideoLH
    override fun getChannelLHFactory(): ListLinkHandlerFactory = ChatLH
    override fun getChannelTabLHFactory(): ListLinkHandlerFactory = ChatTabLH
    override fun getPlaylistLHFactory(): ListLinkHandlerFactory = GroupLH
    override fun getSearchQHFactory(): SearchQueryHandlerFactory = SearchQH
    override fun getCommentsLHFactory(): ListLinkHandlerFactory? = null
    override fun getSearchExtractor(queryHandler: SearchQueryHandler): SearchExtractor = TgSearchExtractor(this, queryHandler)
    override fun getSuggestionExtractor(): SuggestionExtractor? = null
    override fun getSubscriptionExtractor(): SubscriptionExtractor? = null

    override fun getKioskList(): KioskList {
        val list = KioskList(this)
        try {
            list.addKioskEntry({ s, url, id -> ChatsKiosk(s, KioskLH.fromUrl(url), id) }, KioskLH, Kiosks.CHATS)
            list.addKioskEntry({ s, url, id -> RecentKiosk(s, KioskLH.fromUrl(url), id) }, KioskLH, Kiosks.RECENT)
            list.setDefaultKiosk(Kiosks.CHATS)
        } catch (e: Exception) {
            throw ExtractionException(e)
        }
        return list
    }

    override fun getChannelExtractor(linkHandler: ListLinkHandler): ChannelExtractor = ChatExtractor(this, linkHandler)
    override fun getChannelTabExtractor(linkHandler: ListLinkHandler): ChannelTabExtractor = ChatTabExtractor(this, linkHandler)
    override fun getPlaylistExtractor(linkHandler: ListLinkHandler): PlaylistExtractor = GroupExtractor(this, linkHandler)
    override fun getStreamExtractor(linkHandler: LinkHandler): StreamExtractor = VideoExtractor(this, linkHandler)
    override fun getCommentsExtractor(linkHandler: ListLinkHandler): CommentsExtractor? = null
}
