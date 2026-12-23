package io.github.pauloslash.telegram

import android.app.Application
import io.github.pauloslash.telegram.core.Auth
import io.github.pauloslash.telegram.core.AppCache
import io.github.pauloslash.telegram.core.Lists
import io.github.pauloslash.telegram.core.Td
import io.github.pauloslash.telegram.service.Content
import io.github.pauloslash.telegram.service.MenuChats
import io.github.pauloslash.telegram.service.ResetScreen
import io.github.pauloslash.telegram.service.StorageScreen
import io.github.pauloslash.telegram.service.TelegramService
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.plugin.PluginContext

/** Called by the shim ([TelegramPlugin]) in the plugin's own class loader. Instant: no TDLib yet. */
object Impl {
    @JvmStatic
    fun create(serviceId: Int, context: PluginContext, app: Application): StreamingService {
        Td.init(app, context.preferences)
        MenuChats.watch(app)
        context.preferences.addChangeListener { key ->
            Auth.onSetting(key)
            MenuChats.onSetting(key, app)
            StorageScreen.onSetting(key, app)
            ResetScreen.onSetting(key, app)
            if (Lists.affects(key)) {
                Content.forgetLists()
                AppCache.clear(serviceId)
            }
        }
        return TelegramService(serviceId)
    }
}
