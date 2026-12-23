package io.github.pauloslash.telegram.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.grack.nanojson.JsonParser
import org.schabi.newpipe.extractor.plugin.PluginPreferences
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * The plugin's VPN / proxy, with no change to the app. Telegram's traffic is TDLib's own: the proxy
 * (SOCKS5 or HTTP, with its login) is set in TDLib itself, which then never connects directly (and
 * with an address that is not valid, its network is turned off). With the Android VPN of a VPN app,
 * TDLib's network is off while that VPN does not carry the app. The videos and pictures come from
 * the plugin's own server (Stream), fed by TDLib: nothing else to route. The one-time download of
 * TDLib goes through the proxy too.
 *
 * Settings: on/off (with its state and last result), when the app opens (last state, always on,
 * always off), the kind, the proxy address and a test; turned on or changed, it is tested at once.
 */
object TgVpn {
    const val ON = "extsmith_vpn_on"
    const val START = "extsmith_vpn_start"
    const val MODE = "extsmith_vpn_mode"
    const val PROXY = "extsmith_vpn_proxy"
    const val TEST = "extsmith_vpn_test"
    const val VPNS = "extsmith_vpn_vpns"
    private const val LOCK = "telegram_settings_lock"

    private val PICKERS get() = """[
      {"key": "$START", "title": "${t("VPN ao abrir o app", "VPN when the app opens")}", "hint": "${t("toque para escolher", "tap to choose")}",
       "labels": ["${t("Lembrar o último estado", "Remember the last state")}", "${t("Sempre com a VPN ativa", "Always with the VPN on")}", "${t("Sempre com a VPN desativada", "Always with the VPN off")}"], "values": ["last", "on", "off"]},
      {"key": "$MODE", "title": "${t("Tipo de VPN", "VPN type")}", "hint": "${t("toque para escolher", "tap to choose")}",
       "labels": ["Proxy (SOCKS5 / HTTP)", "${t("VPN do Android (ligada num app de VPN)", "Android VPN (turned on in a VPN app)")}"], "values": ["proxy", "system"]}
    ]"""
    private val RETRY get() = t("Abra as configurações de novo e tente outra vez", "Open the settings again and try once more")

    private lateinit var s: PluginPreferences
    private val main by lazy { Handler(Looper.getMainLooper()) }

    val on: Boolean get() = ::s.isInitialized && s.getBoolean(ON)
    private val system: Boolean get() = s.getString(MODE) == "system"

    // ------------------------------------------------------------------ settings

    fun init(p: PluginPreferences) {
        if (::s.isInitialized) return
        s = p
        when (p.getString(START)) {
            "on" -> if (!p.getBoolean(ON)) p.putBoolean(ON, true)
            "off" -> if (p.getBoolean(ON)) p.putBoolean(ON, false)
        }
        seen = signature()
        runCatching {
            Pickers.marker = LOCK
            // one install per plugin: the lists of the other settings go along
            Pickers.install(p, JsonParser.array().from(PICKERS).apply { addAll(JsonParser.array().from(Lists.pickers)) }, RETRY)
            Pickers.action(p, TEST, null, null, RETRY) { test(true) }
            Pickers.action(p, VPNS, null, null, RETRY) { Pickers.openVpnSettings() }
            Pickers.summary(ON) { summary() }
        }
        p.addChangeListener { k -> if (k.startsWith("extsmith_vpn_") && k != TEST && k != VPNS) changedSoon() }
        watchAndroidVpn()
        // On when the app opens: tested quietly (a failure is told, as a drop)
        if (on) test(false)
    }

    @Volatile private var seen = ""

    private fun signature(): String = "$on|$system|" + (s.getString(PROXY) ?: "").trim()

    /** Turned on, or its address or kind changed while on: applied to TDLib and tested at once. */
    private fun changedSoon() {
        main.postDelayed({
            val sig = signature()
            if (sig == seen) return@postDelayed
            seen = sig
            status = ""
            down = false
            thread(name = "tg-vpn") { apply() }
            if (on) test(true) else refresh()
        }, 500)
    }

    private class Addr(val http: Boolean, val host: String, val port: Int, val user: String, val pass: String) {
        override fun toString() = (if (http) "http" else "socks5") + "://" + user + "@" + host + ":" + port + "#" + pass.hashCode()
    }

    private val ADDRESS = Regex(
        "^(?:([a-z0-9]+)://)?(?:([^:@/]*)(?::([^@/]*))?@)?(\\[[^\\]]+\\]|[^:/@\\s]+)(?::(\\d{1,5}))?/?$",
        RegexOption.IGNORE_CASE,
    )

    /** socks5://user:password@server:port, socks://, http://; with no kind, SOCKS5. */
    private fun addr(): Addr? {
        val m = ADDRESS.matchEntire((s.getString(PROXY) ?: "").trim()) ?: return null
        val kind = m.groupValues[1].lowercase().ifEmpty { "socks5" }
        val http = kind == "http"
        if (!http && !kind.startsWith("socks")) return null
        val port = m.groupValues[5].toIntOrNull() ?: if (http) 8080 else 1080
        if (port !in 1..65535) return null
        val dec = { x: String -> runCatching { URLDecoder.decode(x, "UTF-8") }.getOrDefault(x) }
        return Addr(http, m.groupValues[4].removePrefix("[").removeSuffix("]"), port, dec(m.groupValues[2]), dec(m.groupValues[3]))
    }

    // ------------------------------------------------------------------ TDLib

    /**
     * The VPN as set, in TDLib: its proxy (or none), and its network off while nothing may go out.
     * Only while TDLib is open and has its parameters ([afterParameters]: just sent).
     */
    @Synchronized
    fun apply(afterParameters: Boolean = false) {
        if (!::s.isInitialized || !Td.open) return
        if (!afterParameters && (Td.authType.isEmpty() || Td.authType == "authorizationStateWaitTdlibParameters")) return
        try {
            if (!on) {
                runCatching { Td.callBlocking(td("disableProxy")) }
                network(true)
                return
            }
            if (system) {
                runCatching { Td.callBlocking(td("disableProxy")) }
                val ok = androidVpnOn()
                network(ok)
                if (ok) back() else lost(t("a VPN do Android está desligada", "the Android VPN is off"))
                return
            }
            val a = addr()
            if (a == null) {
                // Nothing goes out with an address that is not valid
                network(false)
                lost(t("o endereço do proxy não é válido", "the proxy address is not valid"))
                return
            }
            val key = a.toString()
            val oldId = Td.prefs.getInt("vpn_proxy_id", 0)
            if (oldId != 0 && Td.prefs.getString("vpn_proxy_key", "") == key &&
                runCatching { Td.callBlocking(td("enableProxy", "proxy_id" to oldId)) }.isSuccess
            ) {
                network(true)
                return
            }
            if (oldId != 0) runCatching { Td.callBlocking(td("removeProxy", "proxy_id" to oldId)) }
            val type = if (a.http) {
                td("proxyTypeHttp", "username" to a.user, "password" to a.pass, "http_only" to false)
            } else {
                td("proxyTypeSocks5", "username" to a.user, "password" to a.pass)
            }
            // The newer TDLib takes a "proxy" object, the older one its fields
            val r = runCatching {
                Td.callBlocking(td("addProxy", "proxy" to td("proxy", "server" to a.host, "port" to a.port, "type" to type), "enable" to true))
            }.recoverCatching {
                Td.callBlocking(td("addProxy", "server" to a.host, "port" to a.port, "enable" to true, "type" to type))
            }.getOrThrow()
            val id = r.int("id").takeIf { it != 0 } ?: r.obj("proxy")?.int("id") ?: 0
            Td.prefs.edit().putInt("vpn_proxy_id", id).putString("vpn_proxy_key", key).apply()
            network(true)
        } catch (e: Exception) {
            Log.w(Td.TAG, "vpn", e)
            // Not set: nothing goes out rather than straight
            runCatching { network(false) }
            lost(e.message ?: e.toString())
        }
    }

    private fun network(allowed: Boolean) {
        Td.callBlocking(td("setNetworkType", "type" to td(if (allowed) "networkTypeOther" else "networkTypeNone")))
    }

    /** TDLib's connection: stuck on the proxy for a while = down; ready = up. */
    @Volatile private var connection = ""

    fun onConnection(state: String) {
        connection = state
        if (!on) return
        when (state) {
            "connectionStateReady" -> back()
            "connectionStateConnectingToProxy" -> main.postDelayed({
                if (on && connection == "connectionStateConnectingToProxy") {
                    lost(t("o proxy não responde", "the proxy does not answer"))
                }
            }, 20_000)
        }
    }

    // ------------------------------------------------------------------ the Android VPN

    private fun cm(): ConnectivityManager = Td.app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    /** The Android VPN carries this app: its active network is a VPN. */
    private fun androidVpnOn(): Boolean = runCatching {
        val n = cm().activeNetwork ?: return false
        cm().getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }.getOrDefault(false)

    private fun watchAndroidVpn() {
        runCatching {
            cm().registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changedNetwork()
                override fun onLost(network: Network) = changedNetwork()
            })
        }
    }

    private fun changedNetwork() {
        if (on && system) thread(name = "tg-vpn") { apply() }
    }

    /** A plain connection (the TDLib download): through the VPN while on, or an IOException. */
    fun openConnection(url: URL): HttpURLConnection {
        if (!on) return url.openConnection() as HttpURLConnection
        if (system) {
            if (!androidVpnOn()) throw IOException(t("A VPN do Android está desligada", "The Android VPN is off"))
            return url.openConnection() as HttpURLConnection
        }
        val b = bridge() ?: throw IOException(t("O endereço do proxy não é válido", "The proxy address is not valid"))
        return url.openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getByName("127.0.0.1"), b.port()))) as HttpURLConnection
    }

    @Volatile private var bridge: VpnBridge? = null
    @Volatile private var bridgeKey = ""

    @Synchronized
    private fun bridge(): VpnBridge? {
        val a = addr() ?: return null
        if (a.toString() != bridgeKey || bridge == null) {
            bridge?.close()
            bridgeKey = a.toString()
            bridge = VpnBridge(a.http, a.host, a.port, a.user, a.pass, object : VpnBridge.Health {
                override fun up() = back()
                override fun down(why: String) = lost(why)
            })
        }
        return bridge
    }

    // ------------------------------------------------------------------ the state shown

    @Volatile private var status = ""
    @Volatile private var down = false
    private var downNoticeAt = 0L

    private fun time() = SimpleDateFormat("HH:mm", Locale.ROOT).format(Date())

    /** The on/off setting's text: on / off, the last result, then what it does. */
    private fun summary(): String {
        val head = if (on) t("Ativa", "On") + " · " + status.ifEmpty { t("testando…", "testing…") } else t("Desativada", "Off")
        return head + "\n\n" + t(
            "Ativa: tudo o que o Telegram acessa (chats, vídeos, fotos) passa pela VPN. Se ela cair, nada é acessado até ela voltar ou até você desativá-la aqui",
            "On: everything Telegram reaches (chats, videos, pictures) goes through the VPN. If it drops, nothing is reached until it is back or you turn it off here",
        )
    }

    private fun refresh() {
        runCatching { Pickers.refreshNow() }
    }

    /** It does not answer: told once a minute at most, nothing goes out meanwhile. */
    private fun lost(why: String) {
        if (!on) return
        val tell: Boolean
        synchronized(this) {
            val now = System.currentTimeMillis()
            tell = !down || now - downNoticeAt > 60_000L
            if (tell) downNoticeAt = now
            down = true
            status = t("caiu: $why (às ${time()}). Nada é acessado até ela voltar", "down: $why (at ${time()}). Nothing is reached until it is back")
        }
        if (tell) {
            Td.toast(t("VPN caiu: nada é acessado até ela voltar ou até você desativá-la nas configurações do plugin ($why)", "VPN down: nothing is reached until it is back or you turn it off in the plugin's settings ($why)"))
        }
        refresh()
    }

    /** It answers again after a drop. */
    private fun back() {
        if (!down) return
        synchronized(this) {
            if (!down) return
            down = false
            status = t("conectada de novo (às ${time()})", "connected again (at ${time()})")
        }
        Td.toast(t("VPN conectada de novo", "VPN connected again"))
        refresh()
    }

    /**
     * The IP the sites see through the VPN as set (on or off), and a warning when it is the same
     * as without; kept as the last result. [loud]: asked (or just set), so told in any case; else
     * (the app opening) only a failure is told, as a drop.
     */
    fun test(loud: Boolean) {
        if (loud) Td.toast(t("Testando a VPN…", "Testing the VPN…"))
        thread(name = "tg-vpn-test") {
            try {
                val via = if (system) {
                    if (!androidVpnOn()) throw IOException(t("a VPN do Android está desligada", "the Android VPN is off"))
                    ip(URL(IP_URL).openConnection() as HttpURLConnection)
                } else {
                    val b = bridge() ?: throw IOException(t("o endereço do proxy não é válido", "the proxy address is not valid"))
                    ip(URL(IP_URL).openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getByName("127.0.0.1"), b.port()))) as HttpURLConnection)
                }
                val direct = if (system) null else runCatching { ip(URL(IP_URL).openConnection() as HttpURLConnection) }.getOrNull()
                val same = via == direct
                status = if (same) {
                    t("conectada, mas os sites veem o mesmo IP de sem a VPN: $via (às ${time()})", "connected, but sites see the same IP as without the VPN: $via (at ${time()})")
                } else {
                    t("conectada, os sites veem o IP $via (às ${time()})", "connected, sites see the IP $via (at ${time()})")
                }
                down = false
                if (loud) {
                    Td.toast(if (same) t("Atenção: os sites veem o mesmo IP de sem a VPN ($via)", "Warning: sites see the same IP as without the VPN ($via)") else t("Funcionando: os sites veem o IP $via", "Working: sites see the IP $via"))
                }
                refresh()
            } catch (e: Exception) {
                val why = e.message ?: e.toString()
                if (loud) {
                    status = t("não conectou: $why (às ${time()})", "could not connect: $why (at ${time()})")
                    Td.toast(t("Não conectou: $why", "Could not connect: $why"))
                    refresh()
                } else {
                    lost(why)
                }
            }
        }
    }

    private const val IP_URL = "https://api.ipify.org"

    private fun ip(c: HttpURLConnection): String {
        c.connectTimeout = 15_000
        c.readTimeout = 15_000
        return try {
            c.inputStream.use { it.readBytes().toString(Charsets.UTF_8).trim() }
        } finally {
            c.disconnect()
        }
    }
}
