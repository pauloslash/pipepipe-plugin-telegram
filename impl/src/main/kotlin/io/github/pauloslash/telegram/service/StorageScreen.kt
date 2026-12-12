package io.github.pauloslash.telegram.service

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.widget.TextView
import android.widget.Toast
import io.github.pauloslash.telegram.core.Storage
import io.github.pauloslash.telegram.core.Td
import io.github.pauloslash.telegram.core.Tg
import io.github.pauloslash.telegram.core.t
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread

/**
 * "Armazenamento": how much the plugin takes (cache and data) and, per chat, what its downloaded
 * files take; clears the checked chats, or everything that can come back by itself. The login and
 * the settings are never touched.
 */
object StorageScreen {
    const val KEY = "storage"

    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var busy = false

    fun onSetting(key: String, app: Application) {
        if (key == KEY && runCatching { Td.settings.getBoolean(KEY) }.getOrDefault(false)) open(app)
    }

    private fun open(app: Application) {
        if (busy) return
        busy = true
        thread(name = "tg-storage") {
            val result = runCatching {
                // starts TDLib (signed in, it gives the numbers per chat); without it the folders are measured
                runCatching { runBlocking { Td.awaitState() } }
                val report = Storage.report()
                val names = report.chats?.associate { c -> c.chatId to name(c.chatId) } ?: emptyMap()
                report to names
            }
            main.post {
                val activity = MenuChats.frontActivity()
                val (report, names) = result.getOrNull() ?: (null to null)
                if (report == null || names == null || activity == null) {
                    val why = result.exceptionOrNull()?.message ?: t("abra as configurações de novo", "open the settings again")
                    Toast.makeText(activity ?: app, "Telegram: $why", Toast.LENGTH_LONG).show()
                    done()
                    return@post
                }
                show(activity, app, report, names)
            }
        }
    }

    private fun name(chatId: Long): String =
        if (chatId == 0L) {
            t("Sem chat (fotos de perfil e outros)", "No chat (profile photos and others)")
        } else {
            runCatching { runBlocking { Tg.chat(chatId).title } }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Chat $chatId"
        }

    /** One line of the list, and what clearing it means. */
    private class Row(val label: String, val chatId: Long?, val listCache: Boolean = false)

    private fun show(activity: Activity, app: Application, r: Storage.Report, names: Map<Long, String>) {
        val f = Storage::fmt
        val limit = Storage.limitMb
        val header = buildString {
            append(t("Cache (o \"Limpar cache\" do Android também apaga): ", "Cache (Android's \"Clear cache\" empties it too): ")).append(f(r.cacheSize)).append('\n')
            append("  ").append(t("arquivos baixados ", "downloaded files ")).append(f(r.filesSize))
            append(" · ").append(t("listas salvas ", "saved lists ")).append(f(r.listCacheSize))
            append(" · log ").append(f(r.logSize)).append('\n')
            append(t("Dados (login, chats e mensagens; não se limpa aqui): ", "Data (login, chats and messages; not cleared here): "))
            append(f(r.databaseSize + r.librarySize)).append('\n')
            append("  ").append(t("banco ", "database ")).append(f(r.databaseSize)).append(" · TDLib ").append(f(r.librarySize)).append('\n')
            append(
                if (limit > 0) {
                    t("Limite automático do cache: $limit MB (ao entrar; \"Limite do cache\" nas configurações)", "Automatic cache limit: $limit MB (at sign-in; \"Limite do cache\" in the settings)")
                } else {
                    t("Sem limite automático do cache", "No automatic cache limit")
                },
            )
            if (r.chats == null) append('\n').append(t("Entre na conta para ver o espaço de cada chat.", "Sign in to see the space of each chat."))
        }
        val rows = ArrayList<Row>()
        if (r.listCacheSize > 0) {
            rows += Row(t("Listas salvas dos chats — ", "Saved chat lists — ") + f(r.listCacheSize), null, listCache = true)
        }
        r.chats?.forEach { c ->
            val types = c.byType.take(3).joinToString(", ") { (type, size) -> "${Storage.typeLabel(type)} ${f(size)}" }
            rows += Row("${names[c.chatId] ?: c.chatId} — ${f(c.size)}" + if (types.isNotEmpty()) " ($types)" else "", c.chatId)
        }
        val checked = BooleanArray(rows.size)
        val title = TextView(activity).apply {
            text = header
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad / 2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        try {
            val b = AlertDialog.Builder(activity).setCustomTitle(title)
            if (rows.isNotEmpty()) {
                b.setMultiChoiceItems(rows.map { it.label }.toTypedArray(), checked) { _, i, on -> checked[i] = on }
                b.setPositiveButton(t("Limpar marcados", "Clear checked")) { _, _ ->
                    val picked = rows.filterIndexed { i, _ -> checked[i] }
                    if (picked.isEmpty()) return@setPositiveButton
                    clear(app, picked.mapNotNull { it.chatId }, picked.any { it.listCache })
                }
            }
            b.setNeutralButton(t("Limpar tudo", "Clear all")) { _, _ -> clear(app, null, true) }
                .setNegativeButton(t("Fechar", "Close"), null)
                .setOnDismissListener { done() }
                .show()
        } catch (e: RuntimeException) {
            done()
        }
    }

    private fun clear(app: Application, chatIds: List<Long>?, listCache: Boolean) {
        thread(name = "tg-storage-clear") {
            val before = Storage.dirSize(Td.cacheDir)
            val msg = runCatching { Storage.clear(chatIds, listCache) }.fold(
                { t("Telegram: liberado ", "Telegram: freed ") + Storage.fmt(maxOf(0L, before - Storage.dirSize(Td.cacheDir))) },
                { "Telegram: ${it.message ?: it}" },
            )
            main.post { Toast.makeText(app, msg, Toast.LENGTH_LONG).show() }
        }
    }

    private fun done() {
        busy = false
        runCatching { Td.settings.putBoolean(KEY, false) }
    }
}
