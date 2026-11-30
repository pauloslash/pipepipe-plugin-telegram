package io.github.pauloslash.telegram.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.drinkless.tdlib.JsonClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * The TDLib client: requests with their callbacks, and every update to [onUpdate]. After TDLib
 * closes a client (logout, or [Td] stopping it when unused) a new one is opened on the same
 * database by the next [send], or at once when [reopen] says so.
 */
class TdBridge(private val c: JsonClient, private val onUpdate: (String) -> Unit) {
    @Volatile private var clientId = 0
    @Volatile var closed = true
        private set
    private val counter = AtomicLong()
    private val callbacks = ConcurrentHashMap<String, (String) -> Unit>()

    /** Called when a client closed: true opens a new one right away. */
    @Volatile var reopen: () -> Boolean = { true }

    init {
        thread(name = "tdlib-receive", isDaemon = true) { loop() }
        open()
    }

    @Synchronized
    fun open() {
        if (!closed) return
        closed = false
        clientId = c.createClientId()
        // The first request starts the client; the answer is updateAuthorizationState
        c.send(clientId, td("getOption", "name" to "version").toString())
    }

    fun send(req: String, cb: ((String) -> Unit)?) {
        if (closed) open()
        val id = "b" + counter.incrementAndGet()
        if (cb != null) callbacks[id] = cb
        val body = req.trim().removeSuffix("}").trimEnd()
        c.send(clientId, body + (if (body.endsWith("{")) "" else ",") + "\"@extra\":\"$id\"}")
    }

    private companion object {
        const val CLOSED = "{\"@type\":\"error\",\"code\":500,\"message\":\"TDLib closed\"}"
    }

    private fun loop() {
        while (true) {
            val s = try {
                c.receive(10.0)
            } catch (e: Throwable) {
                null
            } ?: continue
            val o = runCatching { Json.parseToJsonElement(s).jsonObject }.getOrNull() ?: continue
            val extra = (o["@extra"] as? JsonPrimitive)?.contentOrNull
            if (extra != null) {
                callbacks.remove(extra)?.let { runCatching { it(s) } }
                continue
            }
            if (o.type == "updateAuthorizationState" &&
                o.obj("authorization_state")?.type == "authorizationStateClosed"
            ) {
                synchronized(this) { closed = true }
                runCatching { onUpdate(s) }
                // Pending requests of the closed client never get an answer: fail them now
                val pending = callbacks.values.toList()
                callbacks.clear()
                pending.forEach { runCatching { it(CLOSED) } }
                if (reopen()) open()
                continue
            }
            runCatching { onUpdate(s) }
        }
    }
}
