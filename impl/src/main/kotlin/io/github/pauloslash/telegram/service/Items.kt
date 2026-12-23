package io.github.pauloslash.telegram.service

import io.github.pauloslash.telegram.core.ChatInfo
import io.github.pauloslash.telegram.core.Group
import io.github.pauloslash.telegram.core.Stream
import io.github.pauloslash.telegram.core.Tg
import io.github.pauloslash.telegram.core.Vid
import org.schabi.newpipe.extractor.channel.ChannelInfoItemExtractor
import org.schabi.newpipe.extractor.localization.DateWrapper
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItemExtractor
import org.schabi.newpipe.extractor.stream.StreamInfoItemExtractor
import org.schabi.newpipe.extractor.stream.StreamType
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

fun dateOf(ms: Long): DateWrapper? {
    if (ms <= 0) return null
    val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
    c.timeInMillis = ms
    return DateWrapper(c)
}

fun textDate(ms: Long): String? =
    if (ms <= 0) null else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(ms))

/** A video of a chat. [chatTitle]: its uploader name. */
class VidItem(private val v: Vid, private val chatTitle: String) : StreamInfoItemExtractor {
    override fun getName(): String = Tg.titleOf(v)
    override fun getUrl(): String = Urls.video(v.chatId, v.id)
    override fun getThumbnailUrl(): String? = Stream.thumbUrl(v)
    override fun getStreamType(): StreamType = StreamType.VIDEO_STREAM
    override fun getDuration(): Long = v.duration.toLong().takeIf { it > 0 } ?: -1
    override fun getViewCount(): Long = -1
    override fun getUploaderName(): String = chatTitle
    override fun getUploaderUrl(): String = Urls.chat(v.chatId)
    override fun getUploaderAvatarUrl(): String = Stream.photoUrl(v.chatId)
    override fun isUploaderVerified(): Boolean = false
    override fun getTextualUploadDate(): String? = textDate(v.date)
    override fun getUploadDate(): DateWrapper? = dateOf(v.date)
}

/** A chat (channel or group). */
class ChatItem(private val c: ChatInfo, private val description: String = "") : ChannelInfoItemExtractor {
    override fun getName(): String = c.title
    override fun getUrl(): String = Urls.chat(c.id)
    override fun getThumbnailUrl(): String? = Stream.photoUrl(c)
    override fun getDescription(): String = description
    override fun getSubscriberCount(): Long = -1
    override fun getStreamCount(): Long = -1
    override fun isVerified(): Boolean = false
}

/** A group of videos of a chat (a series, an album...), as a playlist. */
class GroupItem(private val chatId: Long, private val chatTitle: String, private val g: Group) : PlaylistInfoItemExtractor {
    override fun getName(): String = g.name
    override fun getUrl(): String = Urls.group(chatId, g.key)
    override fun getThumbnailUrl(): String? =
        if (g.cover != 0L) Stream.messageUrl(chatId, g.cover) else g.vids.firstNotNullOfOrNull { Stream.thumbUrl(it) }
    override fun getUploaderName(): String = chatTitle
    override fun getUploaderUrl(): String = Urls.chat(chatId)
    override fun getStreamCount(): Long = g.vids.size.toLong()
}

/** A list of a big chat: a period, or a number of videos (see [io.github.pauloslash.telegram.core.Lists]). */
class ListItem(private val chatId: Long, private val chatTitle: String, private val l: Content.ListOf) : PlaylistInfoItemExtractor {
    override fun getName(): String = l.key.name
    override fun getUrl(): String = Urls.group(chatId, l.key.text)
    override fun getThumbnailUrl(): String? = Stream.thumbUrl(l.first)
    override fun getUploaderName(): String = chatTitle
    override fun getUploaderUrl(): String = Urls.chat(chatId)
    override fun getStreamCount(): Long = l.size
}

/**
 * A line of text on a page (login status, instructions), as a stream item that opens nothing.
 * [thumbnail]: e.g. the login QR code.
 */
class InfoItem(private val id: String, private val text: String, private val thumbnail: String? = null) : StreamInfoItemExtractor {
    override fun getName(): String = text
    override fun getUrl(): String = Urls.info(id)
    override fun getThumbnailUrl(): String? = thumbnail
    override fun getStreamType(): StreamType = StreamType.VIDEO_STREAM
    override fun getDuration(): Long = -1
    override fun getViewCount(): Long = -1
    override fun getUploaderName(): String = "Telegram"
    override fun getUploaderUrl(): String? = null
    override fun getTextualUploadDate(): String? = null
    override fun getUploadDate(): DateWrapper? = null
}
