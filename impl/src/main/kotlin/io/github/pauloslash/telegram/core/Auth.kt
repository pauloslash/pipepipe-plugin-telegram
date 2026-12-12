package io.github.pauloslash.telegram.core

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Signing in. Two ways:
 * - QR code: shown on the plugin's main page (see the "Chats" kiosk); scanned with Telegram on a
 *   phone (Settings → Devices → Link Desktop Device).
 * - Phone: the plugin settings "1. Telefone", then "2. Código", then "3. Senha" (two-step
 *   password, only if the account has one). Each value is used once and then cleared.
 */
object Auth {
    const val PHONE = "phone"
    const val CODE = "code"
    const val PASSWORD = "password"
    const val LOGOUT = "logout"
    const val RESEND = "resend_code"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The last refusal of a login step (e.g. API_ID_INVALID), shown on the login page. */
    @Volatile var lastError: String? = null

    /** The tg://login link to show as a QR code, while waiting for it to be scanned. */
    val qrLink: String?
        get() = Td.auth?.takeIf { it.type == "authorizationStateWaitOtherDeviceConfirmation" }?.str("link")

    /** Called for every changed plugin setting. */
    fun onSetting(key: String) {
        Log.i(Td.TAG, "setting changed: $key")
        when (key) {
            "api_id", "api_hash" -> scope.launch {
                runCatching { Td.reconfigure() }
                // a phone typed before the keys: go on with it now
                failedPhone = null
                resumePhone()
            }
            "tdlib_url" -> Unit
            PHONE -> value(PHONE)?.let { phone ->
                failedPhone = null
                scope.launch { phone(phone) }
            }
            CODE -> value(CODE)?.let { code ->
                Td.settings.putString(CODE, "")
                scope.launch { checkCode(code.filter { it.isDigit() }.ifEmpty { code }) }
            }
            PASSWORD -> value(PASSWORD)?.let { pw ->
                // never keep the password
                Td.settings.putString(PASSWORD, "")
                scope.launch { checkPassword(pw) }
            }
            RESEND -> if (Td.settings.getBoolean(RESEND)) {
                Td.settings.putBoolean(RESEND, false)
                scope.launch {
                    step {
                        if (Td.authType != "authorizationStateWaitCode") {
                            error(t("Nenhum código pendente: informe o telefone primeiro (1. Telefone).", "No code pending: enter the phone first (1. Phone)."))
                        }
                        Td.call(td("resendAuthenticationCode", "reason" to td("resendCodeReasonUserRequest")))
                        waitCodeInfo()
                    }
                }
            }
            LOGOUT -> if (Td.settings.getBoolean(LOGOUT)) {
                Td.settings.putBoolean(LOGOUT, false)
                scope.launch { step(t("Saindo da conta…", "Signing out…")) { Td.call(td("logOut")) } }
            }
        }
    }

    private fun value(key: String): String? = Td.settings.getString(key)?.trim()?.takeIf { it.isNotEmpty() }

    private suspend fun step(ok: String = "", block: suspend () -> Unit) {
        try {
            block()
            if (ok.isNotEmpty()) Td.toast(ok)
        } catch (e: Exception) {
            Log.w(Td.TAG, "auth step", e)
            lastError = friendly(e.message)
            Td.toast("Telegram: $lastError")
        }
    }

    /**
     * A code in the settings that was not checked yet: Android does not report a value saved
     * again unchanged, so the login page (and new API keys) look for it too.
     */
    fun resumeCode() {
        val code = value(CODE) ?: return
        if (Td.authType != "authorizationStateWaitCode") return
        Log.i(Td.TAG, "pending code found in the settings")
        Td.settings.putString(CODE, "")
        scope.launch { checkCode(code.filter { it.isDigit() }.ifEmpty { code }) }
    }

    /** The two-step password saved while the change was not reported (see [resumeCode]). */
    fun resumePassword() {
        if (Td.authType != "authorizationStateWaitPassword") return
        val pw = value(PASSWORD) ?: return
        Log.i(Td.TAG, "pending password found in the settings")
        Td.settings.putString(PASSWORD, "")
        scope.launch { checkPassword(pw) }
    }

    private suspend fun checkPassword(pw: String) = step(t("Telegram: senha aceita, conectando…", "Telegram: password accepted, signing in…")) {
        Td.call(td("checkAuthenticationPassword", "password" to pw))
    }

    /** Sends the login code and always says what happened (success was silent before). */
    private suspend fun checkCode(code: String) = step {
        lastError = null
        Log.i(Td.TAG, "login code (${code.length} chars), state ${Td.authType}")
        Td.toast(t("Telegram: conferindo o código…", "Telegram: checking the code…"))
        Td.awaitState()
        if (Td.ready) {
            Td.toast(t("Telegram: já conectado.", "Telegram: already signed in."))
            return@step
        }
        if (Td.authType != "authorizationStateWaitCode") {
            error(t("Nenhum código pendente (${Td.statusText()}). Informe o telefone de novo (1. Telefone).", "No code pending (${Td.statusText()}). Enter the phone again (1. Phone)."))
        }
        Td.call(td("checkAuthenticationCode", "code" to code))
        // the new state comes right after the answer
        repeat(50) {
            when (Td.authType) {
                "authorizationStateReady" -> {
                    Td.toast(t("Telegram: conectado! Volte e atualize a página do Telegram.", "Telegram: signed in! Go back and refresh the Telegram page."))
                    return@step
                }
                "authorizationStateWaitPassword" -> {
                    Td.toast(t("Telegram: código aceito. Agora informe a senha de duas etapas (3. Senha).", "Telegram: code accepted. Now enter the two-step password (3. Password)."))
                    return@step
                }
                "authorizationStateWaitCode" -> Unit
                else -> {
                    Td.toast("Telegram: " + Td.statusText())
                    return@step
                }
            }
            delay(100)
        }
        Td.toast("Telegram: " + Td.statusText())
    }

    /** Telegram's error codes in words, for the most common login mistakes. */
    private fun friendly(msg: String?): String? = when {
        msg == null -> null
        msg.contains("PHONE_CODE_INVALID") -> t("código errado. Confira e digite de novo (2. Código).", "wrong code. Check it and type it again (2. Code).")
        msg.contains("PHONE_CODE_EXPIRED") -> t("código expirado. Informe o telefone de novo para receber outro.", "code expired. Enter the phone again to get a new one.")
        msg.contains("PASSWORD_HASH_INVALID") -> t("senha de duas etapas errada (3. Senha).", "wrong two-step password (3. Password).")
        msg.contains("PHONE_NUMBER_INVALID") -> t("número de telefone inválido (use +55 e o DDD).", "invalid phone number (include the country code).")
        msg.contains("FLOOD_WAIT") || msg.contains("Too Many Requests") -> t("muitas tentativas; espere um pouco e tente de novo ($msg).", "too many attempts; wait and try again ($msg).")
        else -> msg
    }

    @Volatile private var phoneBusy = false
    @Volatile private var failedPhone: String? = null

    /**
     * A phone number in the settings that was not sent yet (typed before the API keys, or the
     * same number saved again, which Android does not report as a change). Called when the keys
     * change and when the login page is shown.
     */
    fun resumePhone() {
        resumeCode()
        resumePassword()
        val phone = value(PHONE) ?: return
        if (phoneBusy || Td.ready || Td.apiId == 0 || Td.apiHash.isEmpty()) return
        // past the phone step (code accepted, password asked): nothing to resend
        if (Td.authType == "authorizationStateWaitPassword") return
        val sentTo = Td.auth?.obj("code_info")?.str("phone_number")?.filter { it.isDigit() }
        if (Td.authType == "authorizationStateWaitCode" && sentTo == phone.filter { it.isDigit() }) return
        // a number Telegram refused is not retried by itself (only when typed again)
        if (failedPhone == phone) return
        scope.launch { phone(phone) }
    }

    private suspend fun phone(phone: String) {
        if (phoneBusy) return
        phoneBusy = true
        try {
            phoneStep(phone)
            if (lastError != null) failedPhone = phone
        } finally {
            phoneBusy = false
        }
    }

    private suspend fun phoneStep(phone: String) = step {
        lastError = null
        Log.i(Td.TAG, "phone login")
        Td.awaitState()
        if (Td.ready) {
            Td.settings.putString(PHONE, "")
            return@step
        }
        if (Td.apiId == 0 || Td.apiHash.isEmpty()) error(Td.statusText())
        // TDLib only takes a phone number while it asks for one (or for a code, to change the
        // number). A pending QR code login (or a restart after new API keys) must end first.
        var waited = 0
        while (Td.authType !in PHONE_STATES && waited < 20_000) {
            if (Td.authType == "authorizationStateWaitOtherDeviceConfirmation") {
                runCatching { Td.call(td("close")) }
            }
            delay(200)
            waited += 200
            Td.start()
            Td.sendParameters()
        }
        if (Td.authType !in PHONE_STATES) error(Td.statusText())
        val number = phone.filter { it.isDigit() || it == '+' }
        Td.call(td("setAuthenticationPhoneNumber", "phone_number" to number, "settings" to null))
        waitCodeInfo()
    }

    /** Waits for the new login state and tells where the code went. */
    private suspend fun waitCodeInfo() {
        // updateAuthorizationState comes right after the answer
        repeat(30) {
            if (Td.authType == "authorizationStateWaitCode") {
                Td.toast("Telegram: " + Td.codeSentText())
                return
            }
            delay(100)
        }
    }

    private val PHONE_STATES = setOf("authorizationStateWaitPhoneNumber", "authorizationStateWaitCode")

    /**
     * Asks TDLib for a QR code login, unless a phone login is going on. Returns the link to show
     * (it changes every ~30 s; TDLib refreshes it by itself), or null.
     */
    suspend fun requestQr(): String? {
        if (Td.ready) return null
        Td.awaitState()
        if (Td.authType == "authorizationStateWaitPhoneNumber" && value(PHONE) == null) {
            runCatching { Td.call(td("requestQrCodeAuthentication", "other_user_ids" to emptyList<Long>())) }
                .onSuccess { lastError = null }
                .onFailure { Log.w(Td.TAG, "QR: ${it.message}"); lastError = it.message }
            repeat(50) {
                qrLink?.let { return it }
                delay(100)
            }
        }
        return qrLink
    }

    fun onPasswordAsked() {
        if (value(PASSWORD) != null) {
            resumePassword()
        } else {
            Td.toast(t("Informe a senha de duas etapas nas configurações do plugin Telegram.", "Enter the two-step password in the Telegram plugin settings."))
        }
    }

    fun onReady() {
        lastError = null
        Storage.autoTrim()
        Td.settings.putString(PHONE, "")
        Td.settings.putString(CODE, "")
        Td.settings.putString(PASSWORD, "")
    }
}
