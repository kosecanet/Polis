package net.polis.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.polis.core.WebBridge.obj
import net.polis.core.WebBridge.str

/** Conexión con la sala del puente (WebSocket; en Android, por Tor). */
interface BridgeSocket {
    suspend fun send(bytes: ByteArray)
    /** null cuando se cierra. */
    suspend fun receive(): ByteArray?
    fun close()
}

/** [webOk]: null hasta que la web dice su versión; false si no es la que conoce esta app. */
data class WebSessionInfo(val id: String, val device: String, val since: Long, val relay: String, val web: String = "", val webOk: Boolean? = null)

/**
 * Sesiones web abiertas desde este móvil. Cada una es una pantalla remota: el móvil manda el HTML
 * cuando algo cambia y atiende lo que se pulsa. Caducan solas tras [IDLE_MS] sin actividad.
 */
class WebSessions(
    private val node: PolisNode,
    private val scope: CoroutineScope,
    private val connect: suspend (url: String) -> BridgeSocket,
    private val time: (Long) -> String,
    private val showNotes: () -> Boolean,
    /** Huella de la web que acompaña a esta versión de la app (vacía: no se comprueba). */
    private val expectedWeb: String = "",
    /** Único puente admitido (null: cualquiera, en pruebas). Un QR de otro sitio no abre sesión. */
    private val allowedRelay: String? = null,
    private val idleMs: Long = IDLE_MS,
) {
    private val _sessions = MutableStateFlow<List<WebSessionInfo>>(emptyList())
    val sessions: StateFlow<List<WebSessionInfo>> = _sessions
    private val jobs = MutableStateFlow<Map<String, Pair<Job, BridgeSocket>>>(emptyMap())

    /** Abre la sesión del QR escaneado. Lanza un error si el QR no es de Polis. */
    suspend fun open(qr: String): WebSessionInfo {
        val invite = WebBridge.Invite.parse(qr) ?: error("Este código no es de la web de Polis")
        check(allowedRelay == null || invite.relay.trimEnd('/') == allowedRelay.trimEnd('/')) { "Este código no es de tu web de Polis: usa otro puente (${invite.relay.take(60)})" }
        val socket = connect(invite.relay.trimEnd('/') + "/" + invite.roomId + "?r=phone")
        val id = Crypto.randomBytes(6).hex()
        val info = WebSessionInfo(id, "Navegador", nowMillis(), invite.relay)
        val job = scope.launch {
            try { run(invite, socket, id) } catch (_: Throwable) {} finally {
                socket.close()
                jobs.update { it - id }
                _sessions.update { list -> list.filter { it.id != id } }
            }
        }
        jobs.update { it + (id to (job to socket)) }
        _sessions.update { it + info }
        return info
    }

    fun close(id: String) {
        val j = jobs.value[id] ?: return
        jobs.update { it - id }
        j.second.close(); j.first.cancel()
        _sessions.update { list -> list.filter { it.id != id } }
    }

    fun closeAll() = jobs.value.keys.toList().forEach { close(it) }

    private suspend fun run(invite: WebBridge.Invite, socket: BridgeSocket, id: String) {
        // Lo primero que llega de la web es su clave ML-KEM; se comprueba con el resumen del QR.
        val webKem = withTimeoutOrNull(60_000) { socket.receive() } ?: error("La web no ha respondido")
        val session = WebBridge.Session(invite, webKem)
        val ui = WebUi(node, time, showNotes)
        val lock = Mutex()
        var lastHtml = ""
        var lastActivity = nowMillis()
        suspend fun send(msg: kotlinx.serialization.json.JsonObject) = lock.withLock { socket.send(session.seal(msg)) }
        suspend fun push(force: Boolean = false) {
            val html = ui.render()
            if (force || html != lastHtml) {
                lastHtml = html
                send(buildJsonObject { put("t", "html"); put("html", html); put("route", ui.route) })
            }
        }
        lock.withLock { socket.send(session.hello(buildJsonObject { put("t", "hello"); put("v", 1) })) }
        push(force = true)
        // Lo que cambia en el móvil (mensajes nuevos, votos…) se refleja en la web.
        val watcher = scope.launch {
            var last: NodeState? = null
            while (true) {
                delay(700)
                val st = node.state.value
                if (st !== last) { last = st; runCatching { push() } }
                if (nowMillis() - lastActivity > idleMs) { runCatching { send(WebBridge.msg("bye", "reason" to "Sesión caducada por inactividad")) }; socket.close(); break }
            }
        }
        try {
            while (true) {
                val frame = socket.receive() ?: break
                val msg = session.open(frame) ?: break // algo raro: se corta
                when (msg.str("t")) {
                    "act" -> {
                        // Solo cuenta lo que se pulsa: la señal periódica («ping») llega aunque no haya nadie delante.
                        lastActivity = nowMillis()
                        val reply = runCatching { ui.handle(msg.str("a"), msg.obj("v")) }
                        reply.onSuccess { r -> r.message?.let { send(it) } }
                            .onFailure { e -> send(WebBridge.msg("toast", "text" to (e.message ?: "No se pudo hacer"))) }
                        push()
                    }
                    "ping" -> send(WebBridge.msg("pong"))
                    "hi" -> {
                        val web = msg.str("web").take(64)
                        val ok = expectedWeb.isNotBlank() && web == expectedWeb
                        _sessions.update { list -> list.map { if (it.id == id) it.copy(web = web, webOk = ok) else it } }
                    }
                    "bye" -> break
                }
            }
        } finally {
            watcher.cancel()
        }
    }

    companion object {
        const val IDLE_MS = 30 * 60_000L
    }
}
