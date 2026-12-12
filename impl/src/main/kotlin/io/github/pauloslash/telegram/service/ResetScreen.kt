package io.github.pauloslash.telegram.service

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import io.github.pauloslash.telegram.core.Td
import io.github.pauloslash.telegram.core.t
import kotlin.concurrent.thread

/**
 * "Apagar todos os dados": a factory reset of the plugin. Uninstalling the plugin keeps its data
 * (PipePipe restores it on reinstall), so this is the way to start from zero: signs out of
 * Telegram, deletes the database, TDLib, the cache and every setting (the settings password too),
 * then restarts the app. Asked twice.
 */
object ResetScreen {
    const val KEY = "reset_all"
    private const val PLUGIN_ID = "io.github.pauloslash.telegram"

    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var busy = false

    fun onSetting(key: String, app: Application) {
        if (key != KEY || busy || !runCatching { Td.settings.getBoolean(KEY) }.getOrDefault(false)) return
        busy = true
        main.post {
            val activity = MenuChats.frontActivity()
            if (activity == null) {
                done()
                return@post
            }
            try {
                ask(activity, app)
            } catch (e: RuntimeException) {
                done()
            }
        }
    }

    private fun ask(activity: Activity, app: Application) {
        var going = false
        AlertDialog.Builder(activity)
            .setTitle(t("Apagar todos os dados do plugin?", "Delete all the plugin's data?"))
            .setMessage(
                t(
                    "Sai da conta do Telegram neste aparelho e apaga o banco de dados, a TDLib, o cache e todas as configurações do plugin (api_id, chats do menu, senha das configurações…), como recém-instalado. O PipePipe reinicia em seguida.",
                    "Signs out of Telegram on this device and deletes the database, TDLib, the cache and every setting of the plugin (api_id, menu chats, settings password…), as if just installed. PipePipe restarts afterwards.",
                ),
            )
            .setPositiveButton(t("Continuar", "Continue")) { _, _ ->
                going = true
                confirm(activity, app)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { if (!going) done() }
            .show()
    }

    private fun confirm(activity: Activity, app: Application) {
        AlertDialog.Builder(activity)
            .setTitle(t("Tem certeza?", "Are you sure?"))
            .setMessage(t("Não dá para desfazer.", "This cannot be undone."))
            .setPositiveButton(t("Apagar tudo", "Delete everything")) { _, _ -> reset(app) }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { done() }
            .show()
    }

    private fun reset(app: Application) {
        Toast.makeText(app, t("Telegram: apagando os dados…", "Telegram: deleting the data…"), Toast.LENGTH_LONG).show()
        thread(name = "tg-reset") {
            runCatching { Td.shutdownForReset() }.onFailure { Log.w(Td.TAG, "reset: shutdown", it) }
            runCatching { Td.dataDir.deleteRecursively() }
            runCatching { Td.cacheDir.deleteRecursively() }
            for (name in listOf("plugin_telegram", "plugin_$PLUGIN_ID")) {
                runCatching { app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit() }
            }
            main.post { restart(app) }
        }
    }

    /** Opens the app again in a new process (nothing of the old state left in memory). */
    private fun restart(app: Application) {
        val pm = app.packageManager
        val intent = (pm.getLaunchIntentForPackage(app.packageName) ?: pm.getLeanbackLaunchIntentForPackage(app.packageName))
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        runCatching { if (intent != null) (MenuChats.frontActivity() ?: app).startActivity(intent) }
        main.postDelayed({ Runtime.getRuntime().exit(0) }, 500)
    }

    private fun done() {
        busy = false
        runCatching { Td.settings.putBoolean(KEY, false) }
    }
}
