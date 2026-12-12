package io.github.pauloslash.telegram.core

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * A tiny HTTP server on 127.0.0.1 inside the app: the player asks it for byte ranges and it serves
 * them from TDLib, which downloads the file from that offset on demand (seeking works). Like a
 * normal stream, TDLib only fetches a window of [AHEAD] bytes in front of what the player reads
 * (not the whole file), and only the video being watched is kept on disk: it is deleted when
 * another one starts or [RELEASE_MS] after it stopped. It also serves the pictures (thumbnails,
 * chat photos, covers) and the login QR code, so the app can show them like any other image.
 *
 * It listens on a fixed port when it can, so the picture URLs the app keeps (history, playlists)
 * still work after a restart.
 */
object Stream {
    private const val PORT = 47933
    private const val BUF = 256 * 1024
    private const val STALL_MS = 60_000L
    /** How far in front of the player TDLib downloads. */
    private const val AHEAD = 48L * 1024 * 1024
    /** The window is moved on when less than this is ready in front of the player... */
    private const val LOW = 16L * 1024 * 1024
    /** ...asking TDLib again at most every this many bytes read. */
    private const val STEP = 4L * 1024 * 1024
    /** The video is deleted this long after the player stopped asking for it. */
    private const val RELEASE_MS = 5 * 60 * 1000L

    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "tg-stream").apply { isDaemon = true } }

    @Volatile private var currentFile = 0
    /** The file and position of the last window asked of TDLib. */
    @Volatile private var askedFile = 0
    @Volatile private var askedPos = -1L
    /** When the last video connection ended (0: one is open, or nothing played yet). */
    @Volatile private var lastEnd = 0L

    /** The file of the video being watched (0: none). */
    val current: Int get() = currentFile

    @Synchronized
    fun port(): Int {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        val addr = InetAddress.getByName("127.0.0.1")
        val s = runCatching { ServerSocket(PORT, 16, addr) }.getOrElse { ServerSocket(0, 16, addr) }
        server = s
        Thread({
            while (!s.isClosed) {
                val sock = try {
                    s.accept()
                } catch (e: Exception) {
                    break
                }
                pool.execute { runCatching { handle(sock) }.onFailure { Log.w(Td.TAG, "stream", it) } }
            }
        }, "tg-stream-accept").apply { isDaemon = true }.start()
        return s.localPort
    }

    private fun base() = "http://127.0.0.1:${port()}"

    /** The URL of file [q] of [v] (one of [Vid.qualities]; default: the original). */
    fun url(v: Vid, q: VidFile? = null): String {
        val name = URLEncoder.encode(v.name.ifEmpty { "video.mp4" }, "UTF-8").replace("+", "%20")
        val file = q?.takeIf { it.fileId != v.fileId }?.let { "/q${it.fileId}" } ?: ""
        return "${base()}/v/${v.chatId}/${v.id}$file/$name"
    }

    fun thumbUrl(v: Vid): String? = if (v.thumbFileId != 0) "${base()}/thumb/${v.chatId}/${v.id}" else null

    /** The cover photo posted in the chat (message [msgId]). */
    fun messageUrl(chatId: Long, msgId: Long): String = "${base()}/msg/$chatId/$msgId"

    fun photoUrl(c: ChatInfo): String? = if (c.photoFileId != 0) "${base()}/photo/${c.id}" else null

    fun photoUrl(chatId: Long): String = "${base()}/photo/$chatId"

    /** The QR code of [link]; the link is in the URL so that a new one is not taken from a cache. */
    fun qrUrl(link: String): String = "${base()}/qr/${Tg.sha1(link).take(16)}.png"

    private val VIDEO = Regex("""^/v/(-?\d+)/(\d+)(?:/q(\d+))?(?:/.*)?$""")

    private fun handle(sock: Socket) {
        sock.use { s ->
            s.soTimeout = 120_000
            val input = BufferedInputStream(s.getInputStream())
            val out = s.getOutputStream()
            val requestLine = readLine(input) ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: return
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            }
            val parts = requestLine.split(' ')
            val method = parts.getOrNull(0) ?: ""
            val path = parts.getOrNull(1)?.substringBefore('?') ?: ""
            if (method != "GET" && method != "HEAD") return status(out, 405, "Method Not Allowed")
            val m = VIDEO.find(path)
            if (m == null) return picture(path, method == "HEAD", out)
            val vid = try {
                runBlocking {
                    Td.ensureReady()
                    Tg.message(m.groupValues[1].toLong(), m.groupValues[2].toLong())
                }
            } catch (e: Exception) {
                null
            } ?: return status(out, 404, "Not Found")
            // Only a file of this message (the original when the asked one is not)
            val qId = m.groupValues[3].toIntOrNull()
            val q = vid.qualities.firstOrNull { it.fileId == qId } ?: vid.qualities.first { it.fileId == vid.fileId }
            synchronized(this) {
                Td.activeStreams++
                lastEnd = 0L
            }
            try {
                serve(vid, q, method == "HEAD", headers["range"], out)
            } finally {
                synchronized(this) {
                    Td.activeStreams--
                    if (Td.activeStreams == 0) lastEnd = System.currentTimeMillis()
                }
                Td.touch()
            }
        }
    }

    private fun serve(v: Vid, q: VidFile, head: Boolean, range: String?, out: OutputStream) {
        val size = q.size
        var start = 0L
        var end = size - 1
        val r = range?.let { Regex("""bytes=(\d*)-(\d*)""").find(it) }
        if (r != null) {
            val (a, b) = r.destructured
            if (a.isEmpty() && b.isNotEmpty()) {
                start = maxOf(0, size - b.toLong())
            } else {
                start = a.toLongOrNull() ?: 0
                if (b.isNotEmpty()) end = minOf(b.toLong(), size - 1)
            }
            if (start >= size) {
                out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
        }
        val partial = r != null
        val head1 = buildString {
            append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${v.mime}\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ${end - start + 1}\r\n")
            if (partial) append("Content-Range: bytes $start-$end/$size\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head1.toByteArray())
        out.flush()
        if (head) return
        switchTo(q.fileId)
        val buf = ByteArray(BUF)
        var pos = start
        var raf: RandomAccessFile? = null
        try {
            while (pos <= end) {
                val (path, avail) = waitFor(q.fileId, pos, size) ?: return
                if (raf == null) raf = RandomAccessFile(File(path), "r")
                raf.seek(pos)
                val n = raf.read(buf, 0, minOf(avail, end - pos + 1, BUF.toLong()).toInt())
                if (n <= 0) continue
                out.write(buf, 0, n)
                pos += n
                Td.touch()
            }
            out.flush()
        } catch (e: Exception) {
            // The player closed the connection (seek, stop)
        } finally {
            raf?.close()
        }
    }

    /** Deletes the previous video when another starts: only one stays on disk. */
    @Synchronized
    private fun switchTo(fileId: Int) {
        val old = currentFile
        if (old == fileId) return
        currentFile = fileId
        askedFile = 0
        if (old != 0) delete(old)
    }

    private fun delete(fileId: Int) {
        runCatching {
            Td.callBlocking(td("cancelDownloadFile", "file_id" to fileId, "only_if_pending" to false), 10_000)
            Td.callBlocking(td("deleteFile", "file_id" to fileId), 10_000)
        }
    }

    /** Called every minute: the video is deleted [RELEASE_MS] after the player let it go. */
    @Synchronized
    fun releaseIdle() {
        val f = currentFile
        if (f == 0 || Td.activeStreams > 0 || lastEnd == 0L) return
        if (System.currentTimeMillis() - lastEnd < RELEASE_MS) return
        Log.i(Td.TAG, "deleting the last video (not played for a while)")
        currentFile = 0
        askedFile = 0
        delete(f)
    }

    /** Deletes the last video now (storage cleanup; nothing is playing). */
    @Synchronized
    fun dropCurrent() {
        val f = currentFile
        currentFile = 0
        askedFile = 0
        if (f != 0) delete(f)
    }

    /**
     * Waits until the bytes at [pos] are on disk and keeps TDLib's download window ahead of the
     * player. Returns the local path and how many bytes are ready from [pos].
     */
    private fun waitFor(fileId: Int, pos: Long, size: Long): Pair<String, Long>? {
        var lastProgress = System.currentTimeMillis()
        var lastAvail = -1L
        while (System.currentTimeMillis() - lastProgress < STALL_MS) {
            val avail = Td.callBlocking(td("getFileDownloadedPrefixSize", "file_id" to fileId, "offset" to pos), 30_000).long("size")
            val f = Td.files[fileId] ?: Td.callBlocking(td("getFile", "file_id" to fileId), 30_000).also { Td.files[fileId] = it }
            val local = f.obj("local")
            val path = local?.str("path") ?: ""
            if (avail < LOW && pos + avail < size) ask(fileId, pos, size, coming(local, pos))
            if (avail > 0 && path.isNotEmpty()) return path to avail
            if (avail != lastAvail) {
                lastAvail = avail
                lastProgress = System.currentTimeMillis()
            }
            synchronized(Td.fileLock) { Td.fileLock.wait(500) }
        }
        return null
    }

    /**
     * Asks TDLib for the window [pos, pos + AHEAD): a download already running has its offset and
     * limit updated. While [running] (a download heading this way) it is asked at most every [STEP].
     */
    private fun ask(fileId: Int, pos: Long, size: Long, running: Boolean) {
        if (running && askedFile == fileId && pos >= askedPos && pos - askedPos < STEP) return
        askedFile = fileId
        askedPos = pos
        val nf = Td.callBlocking(
            td("downloadFile", "file_id" to fileId, "priority" to 32, "offset" to pos, "limit" to minOf(AHEAD, size - pos), "synchronous" to false),
            30_000,
        )
        Td.files[fileId] = nf
    }

    /** A download is running from at or before [pos] and has come within 8 MB of it. */
    private fun coming(local: JsonObject?, pos: Long): Boolean {
        local ?: return false
        if (!local.bool("is_downloading_active")) return false
        val from = local.long("download_offset")
        return from <= pos && from + local.long("downloaded_prefix_size") >= pos - 8L * 1024 * 1024
    }

    // ------------------------------------------------------------------ pictures

    private fun picture(path: String, head: Boolean, out: OutputStream) {
        val seg = path.trim('/').split('/')
        val bytes = runCatching {
            if (seg.getOrNull(0) == "qr") {
                // qr/test.png: a sample, to check the rendering without a login going on
                if (seg.getOrNull(1) == "test.png") return@runCatching qrPng("tg://login?token=test")
                return@runCatching Auth.qrLink?.let { qrPng(it) }
            }
            runBlocking {
                Td.ensureReady()
                val fileId = when (seg.getOrNull(0)) {
                    "thumb" -> Tg.message(seg[1].toLong(), seg[2].toLong())?.thumbFileId ?: 0
                    "photo" -> Tg.chat(seg[1].toLong()).photoFileId
                    "msg" -> Tg.pictureFile(Tg.rawMessage(seg[1].toLong(), seg[2].toLong()), largest = false)
                    else -> 0
                }
                if (fileId == 0) return@runBlocking null
                val f = Td.call(td("downloadFile", "file_id" to fileId, "priority" to 1, "offset" to 0, "limit" to 0, "synchronous" to true))
                f.obj("local")?.str("path")?.takeIf { it.isNotEmpty() }?.let { File(it).readBytes() }
            }
        }.getOrNull() ?: return status(out, 404, "Not Found")
        val type = sniff(bytes)
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n" +
                "Cache-Control: ${if (seg.getOrNull(0) == "qr") "no-store" else "max-age=86400"}\r\n" +
                "Connection: close\r\n\r\n").toByteArray(),
        )
        if (!head) out.write(bytes)
        out.flush()
    }

    /** The QR code of [link], centered in a white 16:9 picture (thumbnails are cropped to 16:9). */
    fun qrPng(link: String): ByteArray {
        val size = 600
        val matrix = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
        val w = size * 16 / 9
        val bmp = Bitmap.createBitmap(w, size, Bitmap.Config.RGB_565)
        bmp.eraseColor(Color.WHITE)
        val left = (w - size) / 2
        val row = IntArray(size)
        for (y in 0 until size) {
            for (x in 0 until size) row[x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            bmp.setPixels(row, 0, size, left, y, size, 1)
        }
        val o = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, o)
        bmp.recycle()
        return o.toByteArray()
    }

    private fun sniff(b: ByteArray): String = when {
        b.size < 12 -> "image/jpeg"
        b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() -> "image/png"
        b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() -> "image/gif"
        b[0] == 'R'.code.toByte() && b[8] == 'W'.code.toByte() -> "image/webp"
        else -> "image/jpeg"
    }

    private fun status(out: OutputStream, code: Int, text: String) {
        out.write("HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 8192) return null
        }
    }
}
