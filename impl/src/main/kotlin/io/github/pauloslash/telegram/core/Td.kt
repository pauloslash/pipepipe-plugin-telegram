package io.github.pauloslash.telegram.core

import android.app.Application
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.drinkless.tdlib.JsonClient
import org.schabi.newpipe.extractor.plugin.PluginPreferences
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * The TDLib client of the plugin. Nothing runs until the first request: then the library is
 * loaded (downloaded the first time, see [TdLib]) and the client started. After [IDLE_MS] without
 * use (and no video playing) the client is closed to give the memory back; the next request
 * opens it again.
 */
object Td {
    const val TAG = "TelegramPlugin"
    /** Telegram's test servers (phone numbers 99966XYYYY, code XXXXX): only for local tests. */
    private const val USE_TEST_DC = false
    private const val IDLE_MS = 10 * 60 * 1000L

    lateinit var app: Application
        private set
    /** The plugin's settings (shown by PipePipe): API keys, phone, code, password... */
    lateinit var settings: PluginPreferences
        private set
    /** Internal state, not shown to the user. */
    val prefs: SharedPreferences by lazy { app.getSharedPreferences("plugin_telegram", 0) }

    /**
     * What must survive "Clear cache": the login and the chat/message database, and the library.
     * Everything that can be fetched again (videos, thumbnails, photos, the log, the list cache)
     * lives in [cacheDir], which Android's "Clear cache" empties.
     */
    val dataDir: File get() = File(app.filesDir, "plugin-telegram")
    val cacheDir: File get() = File(app.cacheDir, "plugin-telegram")

    fun init(app: Application, settings: PluginPreferences) {
        this.app = app
        this.settings = settings
        // the settings password (none until set)
        // the VPN / proxy (its settings; applied to TDLib once it has its parameters)
        runCatching { Lists.init(settings) }
        runCatching { TgVpn.init(settings) }
        runCatching { SettingsLock.install(settings, "telegram_settings_lock", arrayOf("Senha das configurações", "Senha atual", "Nova senha (vazia = sem senha)", "Repita a nova senha", "Senha errada", "As senhas não são iguais", "Senha salva", "Senha removida", "Digite a senha das configurações", "Abra as configurações de novo e tente outra vez")) }
    }

    val apiId: Int get() = settings.getString("api_id")?.trim()?.toIntOrNull() ?: 0
    val apiHash: String get() = settings.getString("api_hash")?.trim() ?: ""

    @Volatile var loadError: String? = null
        private set
    @Volatile private var bridge: TdBridge? = null

    /** TDLib is loaded and its client open. */
    val open: Boolean get() = bridge?.let { !it.closed } ?: false

    /** Last authorizationState* object (its "@type": WaitPhoneNumber, WaitCode, Ready...). */
    @Volatile var auth: JsonObject? = null
        private set
    val authType: String get() = auth?.type ?: ""
    val ready: Boolean get() = authType == "authorizationStateReady"

    /** Latest state of the files (updateFile): the stream waits on [fileLock] for downloads. */
    val files = ConcurrentHashMap<Int, JsonObject>()
    val fileLock = Object()

    /** Last use: the client is closed after [IDLE_MS] without any. */
    @Volatile private var lastUse = System.currentTimeMillis()
    @Volatile private var idleStop = false
    /** Videos being served right now (see [Stream]): the client stays open meanwhile. */
    @Volatile var activeStreams = 0

    fun touch() {
        lastUse = System.currentTimeMillis()
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }

    fun toast(msg: String) {
        Log.i(TAG, "toast: $msg")
        main.post { runCatching { Toast.makeText(app, msg, Toast.LENGTH_LONG).show() } }
    }

    /** Loads TDLib and starts the client. Blocking (the first time it downloads the library). */
    @Synchronized
    fun start(): Boolean {
        touch()
        bridge?.let {
            if (it.closed) {
                idleStop = false
                it.open()
            }
            return true
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw IllegalStateException("Td.start() on the main thread")
        }
        try {
            val lib = TdLib.ensure(app, settings.getString("tdlib_url") ?: "")
            System.load(lib.absolutePath)
            loadError = null
            val c = JsonClient()
            moveOldFiles()
            val log = File(cacheDir, "td.log").apply { parentFile!!.mkdirs() }
            c.execute(td("setLogStream", "log_stream" to td("logStreamFile", "path" to log.absolutePath, "max_file_size" to 2_000_000, "redirect_stderr" to false)).toString())
            c.execute(td("setLogVerbosityLevel", "new_verbosity_level" to 1).toString())
            bridge = TdBridge(c) { onUpdate(it) }.also { b -> b.reopen = { !idleStop } }
            startIdleWatch()
        } catch (e: Throwable) {
            Log.e(TAG, "TDLib", e)
            loadError = when (e) {
                is UnsatisfiedLinkError -> t("Não foi possível carregar a TDLib (${e.message}). Feche e abra o app.", "Could not load TDLib (${e.message}). Restart the app.")
                else -> e.message ?: e.toString()
            }
            return false
        }
        return true
    }

    /**
     * Up to 1.1.0 the downloaded files and the log were kept with the app data (where "Clear cache"
     * does not reach): they are thrown away once, TDLib downloads again what it needs.
     */
    private fun moveOldFiles() {
        runCatching {
            File(dataDir, "files").takeIf { it.exists() }?.deleteRecursively()
            File(dataDir, "td.log").delete()
            File(dataDir, "td.log.old").delete()
        }
    }

    private fun startIdleWatch() = thread(name = "tdlib-idle", isDaemon = true) {
        while (true) {
            Thread.sleep(60_000)
            runCatching { Stream.releaseIdle() }
            val b = bridge ?: continue
            if (!b.closed && ready && activeStreams == 0 && System.currentTimeMillis() - lastUse > IDLE_MS) {
                Log.i(TAG, "closing TDLib (unused)")
                idleStop = true
                b.send(td("close").toString(), null)
            }
        }
    }

    private fun onUpdate(s: String) {
        try {
            val o = Json.parseToJsonElement(s).jsonObject
            when (o.type) {
                "updateAuthorizationState" -> o.obj("authorization_state")?.let { onAuth(it) }
                "updateConnectionState" -> TgVpn.onConnection(o.obj("state")?.type ?: "")
                "updateFile" -> o.obj("file")?.let { f ->
                    files[f.int("id")] = f
                    synchronized(fileLock) { fileLock.notifyAll() }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "update", e)
        }
    }

    private fun onAuth(state: JsonObject) {
        Log.i(TAG, "auth: ${state.type}")
        auth = state
        when (state.type) {
            "authorizationStateWaitTdlibParameters" -> sendParameters()
            "authorizationStateReady" -> Auth.onReady()
            "authorizationStateWaitPassword" -> Auth.onPasswordAsked()
        }
    }

    /** Sends the API keys and the database place (once the keys are set in the settings). */
    /** The API keys of the last setTdlibParameters, to restart only when they really change. */
    @Volatile private var sentKeys: String? = null

    fun sendParameters(): Boolean {
        val b = bridge ?: return false
        if (authType != "authorizationStateWaitTdlibParameters" || apiId == 0 || apiHash.isEmpty()) return false
        sentKeys = "$apiId:$apiHash"
        // VPN on: no network until it is set (TDLib takes requests in order), never straight first
        if (TgVpn.on) b.send(td("setNetworkType", "type" to td("networkTypeNone")).toString(), null)
        val req = td(
            "setTdlibParameters",
            "use_test_dc" to USE_TEST_DC,
            "database_directory" to File(dataDir, "db").absolutePath,
            "files_directory" to File(cacheDir, "files").absolutePath,
            "database_encryption_key" to "",
            "use_file_database" to true,
            "use_chat_info_database" to true,
            "use_message_database" to true,
            "use_secret_chats" to false,
            "api_id" to apiId,
            "api_hash" to apiHash,
            "system_language_code" to Locale.getDefault().language.ifEmpty { "en" },
            "device_model" to "PipePipe (${Build.MODEL})",
            "system_version" to "Android ${Build.VERSION.RELEASE}",
            "application_version" to "1.0",
        )
        b.send(req.toString()) { r ->
            val o = runCatching { Json.parseToJsonElement(r).jsonObject }.getOrNull() ?: return@send
            Log.i(TAG, "setTdlibParameters: ${o.type} ${o.str("message")}")
            // "Unexpected setTdlibParameters": the keys were already taken (sent twice), harmless
            if (o.type == "error" && !o.str("message").contains("Unexpected", ignoreCase = true)) {
                toast("Telegram: ${o.str("message")}")
            }
            // the VPN / proxy as set, now that TDLib takes requests
            thread(name = "tg-vpn") { TgVpn.apply(afterParameters = true) }
        }
        return true
    }

    /**
     * For "Apagar todos os dados": signs out of Telegram (this device's session ends on the
     * server too) or just closes the client, waits for it to close and keeps it closed.
     */
    fun shutdownForReset() {
        val b = bridge ?: return
        idleStop = true
        if (b.closed) return
        b.send(td(if (ready) "logOut" else "close").toString(), null)
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end && authType != "authorizationStateClosed") Thread.sleep(200)
    }

    /** New API keys: while signed out, restart the client so that it takes them. */
    fun reconfigure() {
        if (!start()) return
        if (sendParameters()) return
        // Saving the same keys again (or the other key of the pair) must not restart a login in course
        if (!ready && authType.isNotEmpty() && sentKeys != "$apiId:$apiHash") {
            bridge?.send(td("close").toString(), null)
        }
    }

    /** One TDLib request; an "error" answer becomes a [TdError]. */
    suspend fun call(req: JsonObject, timeoutMs: Long = 60_000): JsonObject {
        if (!start()) throw Exception(loadError ?: "TDLib")
        touch()
        val d = CompletableDeferred<JsonObject>()
        bridge!!.send(req.toString()) { s ->
            d.complete(runCatching { Json.parseToJsonElement(s).jsonObject }.getOrElse { td("error", "code" to 500, "message" to "bad answer") })
        }
        val r = withTimeout(timeoutMs) { d.await() }
        if (r.type == "error") {
            Log.w(TAG, "${req.type}: ${r.int("code")} ${r.str("message")}")
            throw TdError(r.int("code"), r.str("message"))
        }
        return r
    }

    fun callBlocking(req: JsonObject, timeoutMs: Long = 60_000): JsonObject = runBlocking { call(req, timeoutMs) }

    /** Starts TDLib and waits a little for its login state to be known. */
    suspend fun awaitState(ms: Long = 8_000) {
        if (!start()) throw Exception(loadError ?: "TDLib")
        sendParameters()
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            val s = authType
            if (s.isNotEmpty() && s != "authorizationStateWaitTdlibParameters" &&
                s != "authorizationStateClosed" && s != "authorizationStateClosing"
            ) return
            if (s == "authorizationStateWaitTdlibParameters" && (apiId == 0 || apiHash.isEmpty())) return
            delay(100)
        }
    }

    /** Waits for the login to be ready, or explains what is missing. */
    suspend fun ensureReady() {
        if (apiId == 0 || apiHash.isEmpty()) throw NotSignedIn(statusText())
        awaitState()
        if (!ready) throw NotSignedIn(statusText())
    }

    class NotSignedIn(msg: String) : Exception(msg)

    /** Where Telegram sent the login code, and what to do with it. */
    fun codeSentText(): String {
        val info = auth?.obj("code_info")
        val phone = info?.str("phone_number")?.takeIf { it.isNotEmpty() }?.let { "+" + it.removePrefix("+") } ?: ""
        val where = when (info?.obj("type")?.type) {
            "authenticationCodeTypeTelegramMessage" -> t(
                "como MENSAGEM NO APP TELEGRAM (conversa \"Telegram\", com o selo azul) de outro aparelho em que você já está conectado, não por SMS",
                "as a MESSAGE IN THE TELEGRAM APP (chat \"Telegram\", blue badge) on another device where you are signed in, not by SMS",
            )
            "authenticationCodeTypeSms", "authenticationCodeTypeSmsWord", "authenticationCodeTypeSmsPhrase" -> t("por SMS para $phone", "by SMS to $phone")
            "authenticationCodeTypeCall" -> t("por uma ligação para $phone", "by a phone call to $phone")
            "authenticationCodeTypeFlashCall", "authenticationCodeTypeMissedCall" ->
                t("por uma chamada perdida para $phone (o código são os últimos dígitos do número que ligou)", "by a missed call to $phone (the code is the last digits of the caller)")
            "authenticationCodeTypeFragment" -> t("pelo fragment.com", "through fragment.com")
            "authenticationCodeTypeFirebaseAndroid", "authenticationCodeTypeFirebaseIos" -> t("por SMS para $phone", "by SMS to $phone")
            else -> t("pelo Telegram", "by Telegram")
        }
        val resend = when (info?.obj("next_type")?.type) {
            null, "" -> ""
            "authenticationCodeTypeSms", "authenticationCodeTypeSmsWord", "authenticationCodeTypeSmsPhrase" ->
                t(" Não chegou? Ligue \"Reenviar o código\" para receber por SMS.", " Didn't arrive? Turn on \"Resend the code\" to get it by SMS.")
            "authenticationCodeTypeCall" -> t(" Não chegou? Ligue \"Reenviar o código\" para receber por ligação.", " Didn't arrive? Turn on \"Resend the code\" to get a call.")
            else -> t(" Não chegou? Ligue \"Reenviar o código\".", " Didn't arrive? Turn on \"Resend the code\".")
        }
        return t("Código enviado $where. Informe-o nas configurações do plugin (2. Código).", "Code sent $where. Enter it in the plugin settings (2. Code).") + resend
    }

    /** A readable line about the login state. */
    fun statusText(): String {
        loadError?.let { return it }
        val rawId = settings.getString("api_id")?.trim() ?: ""
        if (rawId.isNotEmpty() && apiId == 0) return t("api_id inválido: deve ser só o número de my.telegram.org.", "Invalid api_id: it must be just the number from my.telegram.org.")
        if (apiId == 0 || apiHash.isEmpty()) return t("Falta o api_id e o api_hash (my.telegram.org) nas configurações do plugin.", "Missing api_id and api_hash (my.telegram.org) in the plugin settings.")
        return when (authType) {
            "", "authorizationStateWaitTdlibParameters" -> t("Iniciando…", "Starting…")
            "authorizationStateWaitPhoneNumber" -> t("Desconectado.", "Signed out.")
            "authorizationStateWaitCode" -> codeSentText()
            "authorizationStateWaitPassword" -> t("Informe a senha de duas etapas nas configurações do plugin (3. Senha).", "Enter the two-step password in the plugin settings (3. Password).")
            "authorizationStateWaitOtherDeviceConfirmation" -> t("Escaneie o QR code com o Telegram do celular.", "Scan the QR code with Telegram on your phone.")
            "authorizationStateWaitEmailAddress", "authorizationStateWaitEmailCode" ->
                t("O Telegram pede um e-mail: entre uma vez pelo app oficial.", "Telegram asks for an e-mail: sign in once with the official app.")
            "authorizationStateWaitRegistration" -> t("Número sem conta no Telegram.", "This number has no Telegram account.")
            "authorizationStateReady" -> t("Conectado.", "Signed in.")
            "authorizationStateLoggingOut" -> t("Saindo…", "Signing out…")
            "authorizationStateClosing", "authorizationStateClosed" -> t("Reiniciando…", "Restarting…")
            else -> authType
        }
    }
}
