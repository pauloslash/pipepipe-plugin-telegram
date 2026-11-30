package org.drinkless.tdlib

/**
 * The JNI side of libtdjsonjava.so (prebuilt by dev.g000sha256:tdl-coroutines). Its JNI_OnLoad
 * registers these methods on this exact class name, so neither the package nor the signatures can
 * change. The library is loaded by [io.github.pauloslash.telegram.core.Td] before the
 * first instance is created.
 */
class JsonClient {

    external fun createClientId(): Int

    external fun send(clientId: Int, request: String)

    external fun receive(timeoutInSeconds: Double): String?

    external fun execute(request: String): String?

    external fun setLogMessageHandler(maxVerbosityLevel: Int, logMessageHandler: LogMessageHandler?)

    fun interface LogMessageHandler {
        fun onLogMessage(verbosityLevel: Int, message: String)
    }
}
