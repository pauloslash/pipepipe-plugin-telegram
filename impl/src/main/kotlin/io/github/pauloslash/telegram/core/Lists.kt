package io.github.pauloslash.telegram.core

import org.schabi.newpipe.extractor.plugin.PluginPreferences
import java.util.Calendar
import java.util.TimeZone

/**
 * A big chat (more than [BIG] videos) split in lists: by period (1 to 12 months each, 3 by default,
 * in the calendar: Jan–Mar, Apr–Jun...) or by number of videos. What a list holds is in its key, so
 * it opens without reading the rest of the chat, and saved ones stay the same.
 */
object Lists {
    const val BIG = 100
    const val PREF_ON = "split_lists"
    private const val PREF_BY = "split_by"
    private const val PREF_MONTHS = "split_months"
    private const val PREF_COUNT = "split_count"
    private const val DEFAULT_MONTHS = 3
    private const val DEFAULT_COUNT = 100
    private const val MAX_COUNT = 1000

    val on: Boolean get() = runCatching { Td.settings.getBoolean(PREF_ON) }.getOrDefault(true)
    val byCount: Boolean get() = Td.settings.getString(PREF_BY) == "count"
    val months: Int get() = Td.settings.getString(PREF_MONTHS)?.trim()?.toIntOrNull()?.coerceIn(1, 12) ?: DEFAULT_MONTHS
    val count: Int get() = Td.settings.getString(PREF_COUNT)?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.coerceIn(10, MAX_COUNT) ?: DEFAULT_COUNT

    /** The choices shown as a list in the settings (see [Pickers]). */
    val pickers: String
        get() {
            val hint = t("toque para escolher", "tap to choose")
            val labels = (1..12).joinToString { "\"" + (if (it == 1) t("1 mês", "1 month") else t("$it meses", "$it months")) + "\"" }
            return """[
              {"key": "$PREF_BY", "title": "${t("Dividir por", "Split by")}", "hint": "$hint",
               "labels": ["${t("Período (meses)", "Period (months)")}", "${t("Quantidade de vídeos", "Number of videos")}"], "values": ["period", "count"]},
              {"key": "$PREF_MONTHS", "title": "${t("Meses por lista", "Months per list")}", "hint": "$hint",
               "labels": [$labels], "values": [${(1..12).joinToString { "\"$it\"" }}]}
            ]"""
        }

    /** The picker marks the first choice when nothing is set: the default is written down. */
    fun init(p: PluginPreferences) {
        if (p.getString(PREF_MONTHS).isNullOrBlank()) p.putString(PREF_MONTHS, DEFAULT_MONTHS.toString())
    }

    /** The settings that change what the lists of a chat show. */
    fun affects(key: String) = key in setOf(PREF_ON, PREF_BY, PREF_MONTHS, PREF_COUNT, Limits.PREF, "gifs")

    sealed interface Key {
        val text: String
        val name: String
    }

    /** [months] months from [first] (months since year 0). */
    data class Period(val first: Int, val months: Int) : Key {
        override val text get() = "period.$first.$months"
        override val name: String
            get() {
                val last = first + months - 1
                val y1 = first / 12
                val y2 = last / 12
                return when {
                    months == 1 -> "${MONTHS[first % 12]} $y1"
                    months == 12 && first % 12 == 0 -> "$y1"
                    y1 == y2 -> "${MONTHS[first % 12]} – ${MONTHS[last % 12]} $y1"
                    else -> "${MONTHS[first % 12]} $y1 – ${MONTHS[last % 12]} $y2"
                }
            }

        fun start(tz: TimeZone = TimeZone.getDefault()) = startOf(first, tz)
        fun end(tz: TimeZone = TimeZone.getDefault()) = startOf(first + months, tz)
    }

    /** [count] videos from the message [newest] back, sent between [from] and [to] (ms). */
    data class Chunk(val newest: Long, val count: Int, val from: Long, val to: Long) : Key {
        override val text get() = "count.$newest.$count.${from / 1000}.${to / 1000}"
        override val name get() = Parts.span(from, to)
    }

    private val MONTHS get() = t("Jan Fev Mar Abr Mai Jun Jul Ago Set Out Nov Dez", "Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec").split(' ')

    private fun startOf(month: Int, tz: TimeZone): Long = Calendar.getInstance(tz).run {
        clear()
        set(month / 12, month % 12, 1)
        timeInMillis
    }

    /** The list of [months] months a date is in. */
    fun periodOf(ms: Long, months: Int, tz: TimeZone = TimeZone.getDefault()): Period {
        val c = Calendar.getInstance(tz).apply { timeInMillis = ms }
        val m = c.get(Calendar.YEAR) * 12 + c.get(Calendar.MONTH)
        return Period(m - m % months, months)
    }

    /** The key of one of these lists, or null (a group of [Tg.group]). */
    fun parse(key: String): Key? {
        val p = key.split('.')
        val n = p.drop(1).map { it.toLongOrNull() ?: return null }
        return when {
            p[0] == "period" && n.size == 2 && n[0] >= 0 && n[1] in 1..12 -> Period(n[0].toInt(), n[1].toInt())
            p[0] == "count" && n.size == 4 && n[1] in 1..MAX_COUNT -> Chunk(n[0], n[1].toInt(), n[2] * 1000, n[3] * 1000)
            else -> null
        }
    }

    fun chunk(vids: List<Vid>) = Chunk(vids.first().id, vids.size, vids.last().date, vids.first().date)
}

/** The pages PipePipe keeps in memory: the ones of this plugin dropped when a setting changes them. */
object AppCache {
    fun clear(serviceId: Int) = Pickers.clearAppCache(serviceId)
}
