package io.github.pauloslash.telegram.service

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import io.github.pauloslash.telegram.core.ChatInfo
import io.github.pauloslash.telegram.core.Td
import io.github.pauloslash.telegram.core.Tg
import io.github.pauloslash.telegram.core.t
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import java.lang.ref.WeakReference
import kotlin.concurrent.thread

/**
 * The chats of the side menu ("Chats no menu"), each one a list of its videos, and the setting
 * that hides "Chats" and "Recentes" ([LIST_KEY], on by default). With them hidden only the menu
 * chats can be reached: the search looks only in them and other chats do not open (with the
 * settings password, nobody can reach the others).
 */
object MenuChats {
    const val KEY = "menu_chats"
    const val PICK = "choose_menu_chats"
    const val LIST_KEY = "show_chat_list"

    /** PipePipe's main screen recreates itself on resume when this flag is set. */
    private const val HOST_RECREATE_FLAG = "key_theme_change"
    private const val HOST_MAIN_ACTIVITY = "org.schabi.newpipe.MainActivity"

    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var front: WeakReference<Activity>? = null
    @Volatile private var watching = false
    @Volatile private var busy = false
    @Volatile private var allowedCache: Pair<Long, Set<Long>>? = null

    /** The names (or ids) written in [KEY], in order. */
    fun names(): List<String> = runCatching { Td.settings.getString(KEY) ?: "" }.getOrDefault("")
        .split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    /** "Chats" and "Recentes" in the menu (on by default). */
    fun listShown(): Boolean = runCatching { Td.settings.getBoolean(LIST_KEY) }.getOrDefault(true)

    /** The chats of [all] named in [KEY], in its order (a title, or the chat's number). */
    fun resolve(all: List<ChatInfo>, wanted: List<String> = names()): List<ChatInfo> {
        val out = LinkedHashMap<Long, ChatInfo>()
        for (w in wanted) {
            val id = w.toLongOrNull()
            all.firstOrNull { c -> (id != null && c.id == id) || c.title.equals(w, ignoreCase = true) }
                ?.let { out.putIfAbsent(it.id, it) }
        }
        return out.values.toList()
    }

    /** The chats that may be shown: all (null), or with the list hidden only the menu ones. */
    suspend fun allowed(): Set<Long>? {
        if (listShown()) return null
        allowedCache?.let { (at, ids) -> if (System.currentTimeMillis() - at < 60_000) return ids }
        val ids = resolve(Tg.myChats()).map { it.id }.toSet()
        allowedCache = System.currentTimeMillis() to ids
        return ids
    }

    /** With the list hidden, a chat outside the menu does not open. */
    suspend fun check(chatId: Long) {
        val ids = allowed() ?: return
        if (chatId !in ids) {
            throw ContentNotAvailableException(t("Este chat não está liberado no menu.", "This chat is not allowed in the menu."))
        }
    }

    /** The chat of a menu entry (by its name), signed in. */
    suspend fun chatOf(name: String): ChatInfo {
        Td.awaitState()
        if (!Td.ready) {
            throw ContentNotAvailableException(t("Entre na conta do Telegram primeiro.", "Sign in to Telegram first."))
        }
        return resolve(Tg.myChats(), listOf(name)).firstOrNull()
            ?: throw ContentNotAvailableException(t("Chat não encontrado: $name", "Chat not found: $name"))
    }

    /** A setting of the menu changed: the menu rebuilt (now, or when going back to the main screen). */
    fun onSetting(key: String, app: Application) {
        if (key == KEY || key == LIST_KEY) {
            allowedCache = null
            main.post {
                runCatching {
                    val f = front?.get()
                    if (f != null && f.javaClass.name == HOST_MAIN_ACTIVITY && !f.isFinishing) {
                        f.recreate()
                    } else {
                        app.getSharedPreferences(app.packageName + "_preferences", Context.MODE_PRIVATE)
                            .edit().putBoolean(HOST_RECREATE_FLAG, true).apply()
                    }
                }
            }
        }
        if (key == PICK && runCatching { Td.settings.getBoolean(PICK) }.getOrDefault(false)) pick(app)
    }

    /** The activity in front (to show a dialog over it), if any. */
    fun frontActivity(): Activity? = front?.get()?.takeIf { !it.isFinishing }

    /** Keeps the activity in front, to show the list over it. */
    @Synchronized
    fun watch(app: Application) {
        if (watching) return
        watching = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                front = WeakReference(activity)
            }
            override fun onActivityPaused(activity: Activity) {
                if (front?.get() === activity) front = null
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    /** The list of the account's chats, to check the ones of the menu (written to [KEY]). */
    private fun pick(app: Application) {
        if (busy) return
        busy = true
        thread(name = "tg-menu-chats") {
            val chats = runCatching {
                Content.blocking {
                    Td.awaitState()
                    if (!Td.ready) throw Exception(t("entre na conta do Telegram primeiro", "sign in to Telegram first"))
                    Tg.myChats()
                }
            }
            main.post {
                val activity = front?.get()
                val list = chats.getOrNull()
                if (list == null || activity == null || activity.isFinishing) {
                    val why = chats.exceptionOrNull()?.message ?: t("abra as configurações de novo", "open the settings again")
                    Toast.makeText(activity ?: app, "Telegram: $why", Toast.LENGTH_LONG).show()
                    done()
                    return@post
                }
                show(activity, list)
            }
        }
    }

    private fun show(activity: Activity, all: List<ChatInfo>) {
        val chosen = resolve(all).map { it.id }.toMutableList()
        val titles = all.map { it.title }.toTypedArray()
        val checked = all.map { it.id in chosen }.toBooleanArray()
        try {
            AlertDialog.Builder(activity)
                .setTitle(t("Chats no menu", "Chats in the menu"))
                .setMultiChoiceItems(titles, checked) { _, i, on ->
                    val id = all[i].id
                    if (on) { if (id !in chosen) chosen += id } else chosen -= id
                }
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    // the order kept: the ones there before first, the new ones after
                    val byId = all.associateBy { it.id }
                    Td.settings.putString(KEY, chosen.mapNotNull { byId[it]?.title }.joinToString(", "))
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener { done() }
                .show()
        } catch (e: RuntimeException) {
            done()
        }
    }

    private fun done() {
        busy = false
        runCatching { Td.settings.putBoolean(PICK, false) }
    }
}
