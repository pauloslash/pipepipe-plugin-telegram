package io.github.pauloslash.telegram

import android.app.Application
import io.github.pauloslash.telegram.core.Auth
import io.github.pauloslash.telegram.core.Td
import io.github.pauloslash.telegram.service.TelegramService
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.plugin.PluginContext

/** Called by the shim ([TelegramPlugin]) in the plugin's own class loader. Instant: no TDLib yet. */
object Impl {
    @JvmStatic
    fun create(serviceId: Int, context: PluginContext, app: Application): StreamingService {
        Td.init(app, context.preferences)
        context.preferences.addChangeListener { key -> Auth.onSetting(key) }
        return TelegramService(serviceId)
    }
}
