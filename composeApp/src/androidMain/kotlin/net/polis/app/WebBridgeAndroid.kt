package net.polis.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import net.polis.core.BridgeSocket
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** Conexión con la sala del puente. Con Tor activo va por Tor: el puente no ve la IP del móvil. */
class OkHttpBridgeSocket private constructor(private val ws: WebSocket, private val incoming: Channel<ByteArray>) : BridgeSocket {
    override suspend fun send(bytes: ByteArray) {
        check(ws.send(bytes.toByteString())) { "Conexión con el puente cerrada" }
    }

    override suspend fun receive(): ByteArray? = incoming.receiveCatching().getOrNull()

    override fun close() { ws.close(1000, null); incoming.close() }

    companion object {
        suspend fun connect(app: PolisApplication, url: String): BridgeSocket {
            val socks = app.tor.socks
            val proxy = when {
                socks != null -> Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(socks.host, socks.port))
                app.tor.enabled -> error("Espera a que Tor esté conectado")
                else -> Proxy.NO_PROXY
            }
            val client = OkHttpClient.Builder()
                .proxy(proxy)
                .connectTimeout(60, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .build()
            val incoming = Channel<ByteArray>(Channel.UNLIMITED)
            val opened = CompletableDeferred<Unit>()
            val ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) { incoming.trySend(bytes.toByteArray()) }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); incoming.close() }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { incoming.close() }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    opened.completeExceptionally(IllegalStateException("No se puede conectar con el puente: ${t.message}"))
                    incoming.close()
                }
            })
            opened.await()
            return OkHttpBridgeSocket(ws, incoming)
        }
    }
}
