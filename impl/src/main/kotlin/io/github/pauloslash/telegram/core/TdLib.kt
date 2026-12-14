package io.github.pauloslash.telegram.core

import android.app.Application
import android.os.Build
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * TDLib (libtdjsonjava.so, 15–22 MB per ABI) does not fit in the plugin package: only the build
 * of this device's ABI is downloaded on first use, checked against the SHA-256 below and kept in
 * the app's files dir (read-only, as Android requires for code loaded at runtime).
 */
object TdLib {
    const val VERSION = "1.8.70"
    const val DEFAULT_BASE_URL =
        "https://github.com/pauloslash/pipepipe-plugin-telegram/releases/download/tdlib-$VERSION/"

    /** SHA-256 of the uncompressed libraries (from tgsource's telegram-anime.apk). */
    private val SHA256 = mapOf(
        "arm64-v8a" to "1f9308649279f8efcbec2d5932da8c6dd51f3370186d242d8ea1c860b3f8ff5a",
        "armeabi-v7a" to "823b7b602c77adbf093ef84d19eaf2402ec5bdf8abd1bb21d721688c37649176",
        "x86_64" to "9e46d646826e1695759956327bceac51f7192c0e9b54126f54dfd2dc833c97b5",
    )

    fun abi(): String? = Build.SUPPORTED_ABIS.firstOrNull { it in SHA256 }

    /** The library file, downloading it when missing. [baseUrl]: where the `.so.gz` files are. */
    fun ensure(app: Application, baseUrl: String): File {
        val abi = abi() ?: throw Exception(
            t("Arquitetura sem TDLib: ${Build.SUPPORTED_ABIS.joinToString()}", "No TDLib for ${Build.SUPPORTED_ABIS.joinToString()}"),
        )
        val sha = SHA256.getValue(abi)
        val dir = File(Td.dataDir, "lib").apply { mkdirs() }
        val out = File(dir, "libtdjsonjava-$VERSION-$abi-${sha.take(12)}.so")
        if (out.isFile) return out
        // older versions of the library
        dir.listFiles()?.forEach { if (it.name != out.name) it.delete() }
        val base = baseUrl.trim().ifEmpty { DEFAULT_BASE_URL }.let { if (it.endsWith("/")) it else "$it/" }
        val url = "${base}libtdjsonjava-$abi.so.gz"
        Log.i(Td.TAG, "downloading TDLib from $url")
        Td.toast(t("Baixando a TDLib (~8 MB, só uma vez)…", "Downloading TDLib (~8 MB, only once)…"))
        val tmp = File(dir, out.name + ".tmp")
        var link = URL(url)
        var conn: HttpURLConnection
        var redirects = 0
        while (true) {
            // through the VPN / proxy while it is on
            conn = TgVpn.openConnection(link)
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            if (code in 300..399 && redirects++ < 5) {
                link = URL(link, conn.getHeaderField("Location"))
                conn.disconnect()
                continue
            }
            if (code != 200) throw Exception("TDLib: HTTP $code ($url)")
            break
        }
        val md = MessageDigest.getInstance("SHA-256")
        conn.inputStream.use { raw ->
            GZIPInputStream(raw.buffered()).use { input ->
                tmp.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                        o.write(buf, 0, n)
                    }
                }
            }
        }
        val got = md.digest().joinToString("") { "%02x".format(it) }
        if (got != sha) {
            tmp.delete()
            throw Exception(t("TDLib baixada não confere (SHA-256).", "Downloaded TDLib does not match (SHA-256)."))
        }
        tmp.setReadOnly()
        if (!tmp.renameTo(out)) throw Exception("TDLib: cannot write $out")
        return out
    }
}
