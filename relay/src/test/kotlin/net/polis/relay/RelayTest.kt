package net.polis.relay

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.embeddedServer
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import net.polis.core.BridgeSocket
import net.polis.core.Crypto
import net.polis.core.MemoryStorage
import net.polis.core.PolisJson
import net.polis.core.PolisNode
import net.polis.core.TcpTransport
import net.polis.core.WebBridge
import net.polis.core.WebSessions
import net.polis.core.b64
import net.polis.core.utf8
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/** El puente une navegador y móvil, solo ve datos cifrados y aplica sus reglas. */
class RelayTest {
    private val port = 47711
    private val origin = "https://kosecanet.github.io"
    private val client = HttpClient(ClientCIO) { install(ClientWebSockets) }

    private class KtorSocket(val s: DefaultClientWebSocketSession) : BridgeSocket {
        override suspend fun send(bytes: ByteArray) = s.send(Frame.Binary(true, bytes))
        override suspend fun receive(): ByteArray? {
            try {
                while (true) { val f = s.incoming.receive(); if (f is Frame.Binary) return f.readBytes() }
            } catch (_: ClosedReceiveChannelException) { return null }
        }
        override fun close() { s.cancel() }
    }

    /** El navegador, hecho a mano con las mismas cuentas que web/crypto.js. */
    private class Web(val s: DefaultClientWebSocketSession, val priv: ByteArray, val kemPriv: ByteArray, val inv: WebBridge.Invite) {
        var keys: WebBridge.Keys? = null
        var rx = 0L
        var tx = 0L
        suspend fun next(): JsonObject {
            val f = s.incoming.receive() as Frame.Binary
            var data = f.readBytes()
            if (keys == null) {
                val phonePub = data.copyOfRange(0, 32)
                val ss = Crypto.mlkemDecapsulate(kemPriv, data.copyOfRange(32, 32 + WebBridge.KEM_CT)) ?: fail("ML-KEM")
                keys = WebBridge.deriveKeys(Crypto.x25519(priv, phonePub), ss, inv, phonePub)
                data = data.copyOfRange(32 + WebBridge.KEM_CT, data.size)
            }
            val plain = Crypto.aeadDecrypt(keys!!.send, WebBridge.nonce(rx++), data, ByteArray(0)) ?: fail("no se puede descifrar")
            return PolisJson.parseToJsonElement(plain.decodeToString()).jsonObject
        }
        suspend fun send(o: JsonObject) = s.send(Frame.Binary(true, Crypto.aeadEncrypt(keys!!.receive, WebBridge.nonce(tx++), o.toString().utf8(), ByteArray(0))))
        suspend fun html(contains: String): String = withTimeout(20_000) {
            var found: String? = null
            while (found == null) {
                val m = next()
                if (m["t"]?.jsonPrimitive?.content == "html") m["html"]!!.jsonPrimitive.content.takeIf { contains in it }?.let { found = it }
            }
            found!!
        }
    }

    @Test
    fun webAndPhoneTalkThroughTheRelay() = runBlocking {
        val server = embeddedServer(ServerCIO, port = port, host = "127.0.0.1") { Relay(Config(port = port, origins = setOf(origin), behindProxy = false)).install(this) }.start(wait = false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val node = PolisNode(MemoryStorage(), TcpTransport(47712), null, scope)
        try {
            withTimeout(120_000) {
                node.start()
                while (!node.state.value.ready) delay(50)
                node.createIdentity("puente_prueba")
                node.addNote("Nota solo del móvil", emptyList())
                val relay = "ws://127.0.0.1:$port/ws"

                // Una web que no es la autorizada no puede abrir sala.
                val evil = client.webSocketSession("$relay/${"A".repeat(22)}?r=web") { header("Origin", "https://malo.example") }
                assertTrue(runCatching { evil.incoming.receive() }.isFailure, "El puente rechaza otras webs")

                // El navegador abre la sala y enseña el QR.
                val kp = Crypto.x25519KeyPair()
                val kem = Crypto.mlkemKeyPair()
                val room = Crypto.randomBytes(16); val secret = Crypto.randomBytes(16)
                val qr = "POLISWEB2|$relay|${room.b64().trimEnd('=')}|${kp.public.b64().trimEnd('=')}|${secret.b64().trimEnd('=')}|${Crypto.sha256(kem.public).b64().trimEnd('=')}"
                val inv = WebBridge.Invite.parse(qr)!!
                val webSock = client.webSocketSession("$relay/${inv.roomId}?r=web") { header("Origin", origin) }
                webSock.send(Frame.Binary(true, kem.public))
                val web = Web(webSock, kp.private, kem.private, inv)

                // El móvil escanea el QR.
                val sessions = WebSessions(node, scope, { url -> KtorSocket(client.webSocketSession(url)) }, { it.toString() }, { true })
                sessions.open(qr)
                assertEquals("hello", web.next()["t"]!!.jsonPrimitive.content)
                web.html("Mensajes")
                web.send(buildJsonObject { put("t", "act"); put("a", "nav"); put("v", buildJsonObject { put("to", "notes") }) })
                web.html("Nota solo del móvil")
                // Una nota escrita desde la web se guarda en el móvil.
                web.send(buildJsonObject { put("t", "act"); put("a", "add-note"); put("v", buildJsonObject { put("text", "Desde el navegador") }) })
                web.html("Desde el navegador")
                assertTrue(node.state.value.notes.any { it.text == "Desde el navegador" })
                assertEquals(1, sessions.sessions.value.size)

                // Cerrar desde el móvil corta la web.
                sessions.closeAll()
                assertTrue(runCatching { withTimeout(10_000) { while (true) web.next() } }.isFailure)

                // Enlaces: el dominio reconoce a la app y, sin ella, se va a la página de ayuda.
                val http = HttpClient(ClientCIO) { followRedirects = false }
                val base = relay.replace("ws://", "http://").removeSuffix("/ws")
                val assets = http.get("$base/.well-known/assetlinks.json")
                assertTrue(assets.headers["Content-Type"].orEmpty().startsWith("application/json"))
                assertTrue(Regex("\"([0-9A-F]{2}:){31}[0-9A-F]{2}\"").containsMatchIn(assets.bodyAsText()) && "net.polis.app" in assets.bodyAsText())
                assertEquals("https://kosecanet.github.io/Polis/abrir.html", http.get("$base/a").headers["Location"])

                // Un QR que lleva a otro puente no abre sesión.
                val strict = WebSessions(node, scope, { error("no debe conectar") }, { it.toString() }, { true }, allowedRelay = "wss://polis.canetloroig.info/ws")
                assertTrue(runCatching { strict.open(qr) }.exceptionOrNull()?.message.orEmpty().contains("otro puente"))

                // Sin pulsar nada, la sesión caduca aunque la página siga mandando su señal periódica.
                val room2 = Crypto.randomBytes(16)
                val qr2 = qr.replace(room.b64().trimEnd('='), room2.b64().trimEnd('='))
                val inv2 = WebBridge.Invite.parse(qr2)!!
                val sock2 = client.webSocketSession("$relay/${inv2.roomId}?r=web") { header("Origin", origin) }
                sock2.send(Frame.Binary(true, kem.public))
                val web2 = Web(sock2, kp.private, kem.private, inv2)
                val short = WebSessions(node, scope, { url -> KtorSocket(client.webSocketSession(url)) }, { it.toString() }, { true }, idleMs = 4_000)
                short.open(qr2)
                assertEquals("hello", web2.next()["t"]!!.jsonPrimitive.content)
                withTimeout(20_000) {
                    while (short.sessions.value.isNotEmpty()) { runCatching { web2.send(buildJsonObject { put("t", "ping") }) }; kotlinx.coroutines.delay(500) }
                }

                // El límite por dirección mira la que añade el proxy, no la que escribe el cliente.
                val many = (1..8).map { i ->
                    client.webSocketSession("$relay/${"C".repeat(21)}$i?r=web") { header("Origin", origin); header("X-Forwarded-For", "10.0.0.$i, 203.0.113.9") }
                }
                kotlinx.coroutines.delay(1_500)
                assertTrue(many.count { it.incoming.isClosedForReceive } >= 3, "Con la misma dirección real no se abren más de 5")

                // El móvil no puede entrar en una sala que no existe.
                val ghost = client.webSocketSession("$relay/${"B".repeat(22)}?r=phone")
                assertTrue(runCatching { ghost.incoming.receive() }.isFailure)
            }
        } finally {
            node.stop(); scope.cancel(); server.stop(500, 1000); client.close()
        }
    }
}
