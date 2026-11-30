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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The last refusal of a login step (e.g. API_ID_INVALID), shown on the login page. */
    @Volatile var lastError: String? = null

    /** The tg://login link to show as a QR code, while waiting for it to be scanned. */
    val qrLink: String?
        get() = Td.auth?.takeIf { it.type == "authorizationStateWaitOtherDeviceConfirmation" }?.str("link")

    /** Called for every changed plugin setting. */
    fun onSetting(key: String) {
        when (key) {
            "api_id", "api_hash" -> scope.launch { runCatching { Td.reconfigure() } }
            "tdlib_url" -> Unit
            PHONE -> value(PHONE)?.let { phone -> scope.launch { phone(phone) } }
            CODE -> value(CODE)?.let { code ->
                Td.settings.putString(CODE, "")
                scope.launch { step { Td.call(td("checkAuthenticationCode", "code" to code)) } }
            }
            PASSWORD -> value(PASSWORD)?.let { pw ->
                // never keep the password
                Td.settings.putString(PASSWORD, "")
                scope.launch { step { Td.call(td("checkAuthenticationPassword", "password" to pw)) } }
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
            lastError = e.message
            Td.toast("Telegram: ${e.message}")
        }
    }

    private suspend fun phone(phone: String) = step(t("Código enviado pelo Telegram.", "Code sent by Telegram.")) {
        Td.awaitState()
        if (Td.ready) {
            Td.settings.putString(PHONE, "")
            return@step
        }
        // The QR code login is pending: TDLib only takes a phone number from a fresh client
        if (Td.authType == "authorizationStateWaitOtherDeviceConfirmation") {
            runCatching { Td.call(td("close")) }
            var waited = 0
            while (Td.authType != "authorizationStateWaitPhoneNumber" && waited < 10_000) {
                delay(100)
                waited += 100
                Td.start()
                Td.sendParameters()
            }
        }
        Td.call(td("setAuthenticationPhoneNumber", "phone_number" to phone, "settings" to null))
    }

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
        if (value(PASSWORD) == null) {
            Td.toast(t("Informe a senha de duas etapas nas configurações do plugin Telegram.", "Enter the two-step password in the Telegram plugin settings."))
        }
    }

    fun onReady() {
        lastError = null
        Td.settings.putString(PHONE, "")
        Td.settings.putString(CODE, "")
        Td.settings.putString(PASSWORD, "")
    }
}
